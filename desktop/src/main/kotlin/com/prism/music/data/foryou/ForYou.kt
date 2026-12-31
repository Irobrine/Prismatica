package com.prism.music.data.foryou

import android.content.Context
import android.util.Log
import com.prism.music.R
import com.prism.music.data.db.MixEntity
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.model.Song
import com.prism.music.data.soundproof.SoundProofSurface
import com.prism.music.download.PlayLikelihood
import com.prism.music.tr
import com.prism.music.data.openHelper
import com.prism.music.data.runInTransaction
import desktop.data.DesktopDatabase
import desktop.foryou.CustomGenreLogic
import desktop.foryou.CustomGenrePlaylist
import desktop.foryou.CustomGenrePlaylists
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/*
 * Desktop version of the phone's ForYou.kt (app/.../data/foryou/ForYou.kt): the same rules, ids, recipes, names and
 * colors, driving the same shared maths (MixMaker, Variety, MadeForYou). What differs is only where things come from:
 * the desktop's database instead of AppContainer, its own plays only (no imported histories yet), and the genre
 * lookups through [GenreSource]. Kept in the phone's package because MadeForYou (shared) asks ForYou.isMixId.
 */

/** A mix as the screens use it. */
data class Mix(
    val id: String,
    val title: String,
    val subtitle: String,
    val artists: List<String>,
    val color: Int,
    val createdAt: Long,
    val songs: List<Song>,
) {
    /** Up to four different covers for its picture. */
    val covers: List<String> get() = songs.mapNotNull { it.thumbnail }.distinct().take(4)
}

/** Artists' and songs' genres (Prism's genre buckets), as the phone's MetaRepository gives them. */
interface GenreSource {
    /** The genres already looked up, by song id; nothing is asked of anyone. */
    suspend fun cachedGenres(songs: List<Song>): Map<String, String>
    /** An artist's genre, looked up if it isn't known yet; null when nobody knows. */
    suspend fun artistGenre(name: String): String?

    /** No genres at all: the Daily Mixes group by listening alone, and the time mix is called "… mix". */
    object None : GenreSource {
        override suspend fun cachedGenres(songs: List<Song>): Map<String, String> = emptyMap()
        override suspend fun artistGenre(name: String): String? = null
    }
}

/**
 * Made for you, all on this computer from the listener's own plays (YouTube is only asked for radios to find new songs):
 * - **Daily Mixes** (up to six): the listener's artists grouped by what goes together ([MadeForYou.clusters]), each a
 *   50-song mix of songs they know by those artists and new ones like them. Made once a day.
 * - **The time-of-day mix**: what they play at this time of day, plus more like it ("Your Tuesday evening hip-hop"),
 *   made again when the part of the day changes.
 * Disliked songs and excluded artists never appear; what was heard or served lately rests ([MixMaker], [Variety]).
 */
class ForYou(
    private val database: DesktopDatabase,
    /** Where new songs come from; a fresh one per run (each asks YouTube once per seed). */
    private val sources: () -> MixMaker.Sources,
    context: Context,
    val recFeedback: RecFeedback,
    val exclusions: Exclusions,
    private val disliked: () -> Set<String> = { emptySet() },
    private val genres: GenreSource = GenreSource.None,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    /** YouTube can be asked now, or the listener chose Offline mode (their mixes are then made without it). */
    private val online: () -> Boolean = { true },
    /** SoundProof's filter for mixes (the phone's `c.soundProof.blocks(song, MIXES)`); false when SoundProof is off. */
    private val soundProof: (Song, SoundProofSurface) -> Boolean = { _, _ -> false },
    /** User-configured genre playlists (the phone's `c.customGenrePlaylists`), in the same prefs file by default. */
    val customGenrePlaylists: CustomGenrePlaylists = CustomGenrePlaylists(
        context.getSharedPreferences(CustomGenrePlaylists.PREFS_NAME, Context.MODE_PRIVATE),
    ),
    /**
     * YouTube Music's genre search for custom genre playlists (the phone's `discoverGenreSongs`); ForYouService wires
     * the real search, tests inject a fake, and the default answers nothing.
     */
    private val genreSongs: suspend (genres: List<String>, seed: Long) -> List<Song> = { _, _ -> emptyList() },
) {
    private val prefs = context.getSharedPreferences("for_you", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val songList = ListSerializer(Song.serializer())
    private val lock = Mutex()
    private var retitledAt = 0L

    /** New to you and Deep cuts, made again with the mixes on [refresh] (force). */
    @Volatile var discover: Discover? = null

    private val _mixes = MutableStateFlow<List<Mix>?>(null)
    /** Made for you: the time-of-day mix first, then the Daily Mixes. Null until first read ([reload]). */
    val mixes: StateFlow<List<Mix>?> = _mixes

    private val _discovered = MutableStateFlow<Map<String, Mix>>(emptyMap())
    /** New to you and Deep cuts ([Discover]): their own sections, not part of Made for you. */
    val discovered: StateFlow<Map<String, Mix>> = _discovered

    private val _buildingCustomIds = MutableStateFlow<Set<String>>(emptySet())
    /** Custom genre playlist IDs currently being built (the phone's `ForYou.buildingCustomIds`). */
    val buildingCustomIds: StateFlow<Set<String>> = _buildingCustomIds

    /** Reads the saved mixes again into [mixes] and [discovered], keeping custom genre mixes in playlist order. */
    suspend fun reload() {
        val all = withContext(Dispatchers.IO) { database.read { it.mixes().all() } }
        val custom = customGenrePlaylists.playlists.value
        val customOrder = custom.withIndex().associate { MadeForYou.customGenre(it.value.id) to it.index }
        _mixes.value = all
            .filterNot { Discover.isDiscover(it.id) || (MadeForYou.isCustomGenre(it.id) && it.id !in customOrder) }
            .map(::toMix)
            .sortedBy { order(it, customOrder) }
        _discovered.value = all.filter { Discover.isDiscover(it.id) }.map(::toMix).associateBy { it.id }
    }

    suspend fun mix(id: String): Mix? = withContext(Dispatchers.IO) { database.read { it.mixes().get(id) } }?.let(::toMix)

    private fun toMix(e: MixEntity) = Mix(
        e.id, e.title, e.subtitle, e.seedArtists.split('|').filter { it.isNotBlank() }, e.color, e.createdAt,
        runCatching { json.decodeFromString(songList, e.songsJson) }.getOrDefault(emptyList())
            .filterNot { soundProof(it, SoundProofSurface.MIXES) },
    )

    /** Time-of-day first, then Daily Mixes, then user-configured genre playlists (in user order), then the rest. */
    private fun order(m: Mix, customOrder: Map<String, Int> = emptyMap()) = when {
        m.id == MadeForYou.TIME -> 0
        m.id.startsWith("daily:") -> 1 + (m.id.substringAfter(':').toIntOrNull() ?: 9)
        MadeForYou.isCustomGenre(m.id) -> 20 + (customOrder[m.id] ?: 900)
        else -> 1000
    }

    fun saveMix(id: String, title: String, subtitle: String, artists: List<String>, color: Int, songs: List<Song>) {
        val e = MixEntity(id, title, subtitle, artists.joinToString("|"), color, now(), json.encodeToString(songList, songs))
        database.write { it.mixes().put(e) }
    }

    private fun deleteOthers(pattern: String, keep: List<String>) = database.write { it.mixes().deleteOthers(pattern, keep) }

    private fun today(): LocalDate = Instant.ofEpochMilli(now()).atZone(zone()).toLocalDate()
    private fun hourOf(at: Long): Int = Instant.ofEpochMilli(at).atZone(zone()).hour

    /**
     * Makes whatever is due: the Daily Mixes once a day, custom genre playlists once a day, and the time-of-day mix
     * when the part of the day changes.
     */
    suspend fun refresh(force: Boolean = false) {
        lock.withLock {
            // New history (a phone's library brought in): New to you and Deep cuts are made again too.
            if (force) discover?.markStale()
            val today = today().toString()
            val bucket = MadeForYou.TimeBucket.of(hourOf(now()))
            val dailyDue = force || prefs.getString(DAILY_DAY, null) != today
            val timeDue = force || prefs.getString(TIME_KEY, null) != "$today|${bucket.name}"
            val customPlaylists = customGenrePlaylists.playlists.value
            val customDue = customPlaylists.isNotEmpty() && (force || prefs.getString(CUSTOM_DAY, null) != today)
            // Asked each time Home opens: the name is looked at again every ten minutes.
            if (!timeDue && now() - retitledAt > 10 * 60_000L) {
                retitledAt = now()
                runCatching { retitleTimeMix() }.onFailure { Log.w(TAG, "time mix title failed", it) }
            }
            if (dailyDue || timeDue || customDue) {
                val online = online()
                // Mixes made with nothing reachable would take the good ones' place. Custom genre playlists alone can
                // still be built from YouTube's genre search when online (the phone's rule).
                if (!force && !online && !customDue && withContext(Dispatchers.IO) { database.read { it.mixes().all() } }.any { !Discover.isDiscover(it.id) }) return@withLock
                val data = withContext(Dispatchers.IO) { load() }
                if (data != null) {
                    // Made offline: not counted as done, so they're made again once online.
                    if (dailyDue) runCatching { makeDaily(data) }.onFailure { Log.w(TAG, "daily mixes failed", it) }
                        .onSuccess { prefs.edit().putString(DAILY_DAY, today.takeIf { online }).apply() }
                    if (timeDue) runCatching { makeTimeMix(data, bucket) }.onFailure { Log.w(TAG, "time mix failed", it) }
                        .onSuccess { prefs.edit().putString(TIME_KEY, "$today|${bucket.name}".takeIf { online }).apply() }
                }
                if (customDue) runCatching { makeCustomGenres(customPlaylists, data, today) }
                    .onFailure { Log.w(TAG, "custom genre mixes failed", it) }
                    .onSuccess { prefs.edit().putString(CUSTOM_DAY, today.takeIf { online }).apply() }
            }
        }
        reload()
    }

    /** Builds or refreshes a single user-configured genre playlist immediately (after create, edit, or manual refresh). */
    suspend fun refreshCustomGenre(id: String, freshDraw: Boolean = false) {
        val playlist = customGenrePlaylists.byId(id) ?: return
        _buildingCustomIds.update { it + id }
        try {
            val data = withContext(Dispatchers.IO) { load() }
            val day = today().toString() + if (freshDraw) "|${now()}" else ""
            buildCustomGenreMix(
                playlist, data, day, MixMaker(sources()),
                data?.let { taste(it) },
                data?.let { genres.cachedGenres(it.songs.values.toList()) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "custom genre mix $id failed", t)
        } finally {
            _buildingCustomIds.update { it - id }
            runCatching { reload() }
        }
    }

    /** Deletes a custom genre playlist configuration and its generated mix from the database. */
    suspend fun deleteCustomGenre(id: String) {
        customGenrePlaylists.delete(id)
        val mixId = MadeForYou.customGenre(id)
        withContext(Dispatchers.IO) {
            database.read { db ->
                db.runInTransaction {
                    db.openHelper.writableDatabase.execSQL("DELETE FROM mixes WHERE id = ?", arrayOf<Any?>(mixId))
                }
            }
        }
        reload()
    }

    /** Builds every user-configured genre playlist and prunes removed ones from the database. */
    private suspend fun makeCustomGenres(playlists: List<CustomGenrePlaylist>, data: Listening?, day: String) {
        val maker = MixMaker(sources())
        val taste = data?.let { taste(it) }
        val bySong = data?.let { genres.cachedGenres(it.songs.values.toList()) }
        val keep = ArrayList<String>(playlists.size)
        for (pl in playlists) {
            keep += pl.mixId
            try {
                buildCustomGenreMix(pl, data, day, maker, taste, bySong)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "custom genre mix ${pl.id} failed", t)
            }
        }
        deleteOthers("${MadeForYou.CUSTOM_GENRE_PREFIX}%", keep.ifEmpty { listOf("-") })
    }

    /**
     * Builds one customizable genre playlist (the phone's buildCustomGenreMix):
     * - Broad Prism genres match familiar songs from the listener's history directly and blend with [MixMaker] discoveries.
     * - Specific MusicBrainz subgenres (or sparse libraries) also search YouTube Music directly for each selected genre.
     */
    private suspend fun buildCustomGenreMix(
        playlist: CustomGenrePlaylist,
        data: Listening?,
        day: String,
        maker: MixMaker,
        taste: MixMaker.Taste?,
        bySong: Map<String, String>?,
    ) {
        val recipe = CustomGenreLogic.recipe(playlist)
        val sel = CustomGenreLogic.classify(playlist.genres)
        val seed = Variety.daySeed(day, recipe.id)
        val libraryOnly = recipe.freshShare <= 0.05

        // Familiar songs matching the selected genre(s) from the listener's history.
        val familiarPool: List<MixMaker.Known> = if (taste != null && bySong != null) {
            val matchCategories = if (libraryOnly || sel.directCore.isNotEmpty()) {
                sel.directCore + if (libraryOnly) sel.fallbackCore else emptySet()
            } else {
                emptySet()
            }
            taste.known.filter { k ->
                val g = bySong[k.song.id]
                g != null && g in matchCategories && isUsableMixSong(k.song) && !taste.refused(k.song, true)
            }.distinctBy { LocalRadio.sameSong(it.song) }
        } else {
            emptyList()
        }

        val wantFamiliar = if (libraryOnly) recipe.size else (recipe.size * (1.0 - recipe.freshShare)).toInt() + 4
        val familiar = if (familiarPool.isNotEmpty() && wantFamiliar > 0) {
            Variety.sample(familiarPool, wantFamiliar, seed, sharpness = 1.5) {
                it.score * Variety.rest(it.playsLately, it.hoursSinceLast, it.servedDaysAgo)
            }.map { it.song }
        } else {
            emptyList()
        }

        // Fresh songs: from MixMaker radio/related when we have direct familiar seeds, plus YouTube Music genre search
        // for specific MusicBrainz subgenres or whenever we need more songs.
        val fresh = ArrayList<Song>()
        val seenKeys = familiar.map { LocalRadio.sameSong(it) }.toMutableSet()
        if (!libraryOnly) {
            val wantFresh = (recipe.size * recipe.freshShare).toInt() + 10
            if (taste != null && familiar.isNotEmpty() && sel.directCore.isNotEmpty() && !sel.hasSubgenres) {
                val seeds = Variety.roundRobin(familiar) { it.primaryArtist }.take(recipe.seeds)
                val mixArtists = familiarPool.map { it.song.primaryArtist.lowercase() }.toSet()
                val discovered = maker.discover(seeds, recipe, taste, mixArtists, seed, exclude = seenKeys, want = wantFresh)
                for (s in discovered) if (seenKeys.add(LocalRadio.sameSong(s))) fresh += s
            }
            if (fresh.size < wantFresh) {
                val searched = discoverGenreSongs(playlist.genres, seed)
                val fb = recFeedback
                val filtered = searched.filter { s ->
                    isUsableMixSong(s) &&
                        !exclusions.isSongExcluded(s.id) &&
                        !fb.turnedDown(s.id, false) &&
                        seenKeys.add(LocalRadio.sameSong(s))
                }
                val sampled = Variety.sample(filtered, (wantFresh - fresh.size).coerceAtLeast(recipe.size), seed + 7, sharpness = 1.1) { s ->
                    val served = fb.servedDaysAgo(s.id)?.let { d -> if (d <= 1) 0.25 else if (d <= 3) 0.6 else 1.0 } ?: 1.0
                    served * (1.0 - fb.artistDoubt(s.primaryArtist))
                }
                fresh += sampled
            }
        }

        val effectiveShare = when {
            familiar.isEmpty() -> 1.0
            fresh.isEmpty() -> 0.0
            else -> recipe.freshShare
        }
        val songs = Variety.arrange(familiar, fresh, recipe.size, effectiveShare, recipe.perArtist) { it.primaryArtist.lowercase() }
        if (songs.isEmpty()) return

        val artists = songs.map { it.primaryArtist }.filter { it.isNotBlank() }.distinct()
        val title = playlist.resolvedTitle { g -> tr(R.string.genre_mix_default, com.prism.music.data.meta.Genres.shown(g)) }
        val subtitle = MadeForYou.namesLine(artists).ifBlank { playlist.genres.joinToString(", ") }
        saveMix(playlist.mixId, title, subtitle, artists.take(4), playlist.resolvedColor(), songs)
        recFeedback.served(songs.map { it.id })
        Log.i(TAG, "custom genre mix ${playlist.id} ($title): ${familiar.size} known, ${fresh.size} new -> ${songs.size} songs")
    }

    /** The genre search for custom playlists (the phone's discoverGenreSongs); the fetch itself is injected. */
    internal suspend fun discoverGenreSongs(genres: List<String>, seed: Long): List<Song> {
        if (genres.isEmpty()) return emptyList()
        val found = try {
            genreSongs(genres.take(6), seed)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "genre search failed", t)
            emptyList()
        }
        return found.distinctBy { LocalRadio.sameSong(it) }
    }

    private fun isUsableMixSong(s: Song) =
        ok(s, disliked()) && !s.isVideo && (s.durationSec == 0 || s.durationSec in 60..900)

    /** What the mixes are made from: 90 days of plays that count towards taste, the songs, likes, and a play model. */
    private class Listening(
        val events: List<PlayEventEntity>,
        val songs: Map<String, Song>,
        val liked: List<Song>,
        val model: PlayLikelihood,
        val now: Long,
    ) {
        val played90 = events.map { it.songId }.toSet()
    }

    private suspend fun load(): Listening? = database.read { db -> load(db) }

    private suspend fun load(db: com.prism.music.data.db.PrismDatabase): Listening? {
        val now = now()
        val events = db.plays().tasteEventsSince(now - 90 * DAY)
        val liked = db.songs().liked().map { it.toSong() }
        if (events.isEmpty() && liked.isEmpty()) return null
        val songs = events.map { it.songId }.distinct().chunked(500).flatMap { db.songs().getAll(it) }.associate { it.id to it.toSong() }.toMutableMap()
        liked.forEach { songs.putIfAbsent(it.id, it) }
        return Listening(events, songs, liked, PlayLikelihood(events, songs, liked.map { it.id }.toSet(), now), now)
    }

    private fun ok(s: Song, dislikes: Set<String>) =
        !s.isLocal && !s.isEpisode && !s.isLive && s.id !in dislikes && !exclusions.blocks(s) &&
            !soundProof(s, SoundProofSurface.MIXES)

    /**
     * The listener as the mix maker sees them: every song they know scored, with how much it's been heard and served
     * lately, what's been played (never "new"), and what they've turned down.
     */
    private fun taste(data: Listening): MixMaker.Taste {
        val now = data.now
        val dislikes = disliked()
        val lately = data.events.filter { now - it.timestamp < Variety.LATELY_DAYS * DAY }.groupingBy { it.songId }.eachCount()
        val last = HashMap<String, Long>()
        data.events.forEach { e -> if (e.timestamp > (last[e.songId] ?: 0L)) last[e.songId] = e.timestamp }
        val fb = recFeedback
        val known = data.songs.values.filter { ok(it, dislikes) }.map { s ->
            MixMaker.Known(
                s, data.model.score(s), lately[s.id] ?: 0,
                last[s.id]?.let { (now - it) / 3_600_000.0 }, fb.servedDaysAgo(s.id),
            )
        }
        val played = data.played90 + data.played90.mapNotNull { data.songs[it] }.map { LocalRadio.sameSong(it) }
        return MixMaker.Taste(
            known, played,
            refused = { s, knownSong -> !ok(s, dislikes) || exclusions.isSongExcluded(s.id) || fb.turnedDown(s.id, knownSong) },
            artistDoubt = fb::artistDoubt,
            servedDaysAgo = fb::servedDaysAgo,
        )
    }

    private suspend fun makeDaily(data: Listening) {
        val day = today().toString()
        val plays = data.events.mapNotNull { e -> data.songs[e.songId]?.let { MadeForYou.Play(e.songId, it.primaryArtist, e.timestamp) } } +
            data.liked.map { MadeForYou.Play(it.id, it.primaryArtist, data.now - 7 * DAY, 0.5) }
        val genres = artistGenres(MadeForYou.topArtists(plays.filter { it.artist.isNotBlank() }, data.now), data)
        val clusters = MadeForYou.clusters(plays.filter { it.artist.isNotBlank() }, genres, data.now)
        val taste = taste(data)
        val maker = MixMaker(sources())
        val made = ArrayList<String>()
        val served = ArrayList<String>()
        for (cl in clusters) {
            // Numbered by the mixes actually made: a group without enough songs is skipped without leaving a gap.
            val n = made.size + 1
            val members = cl.artists.map { it.lowercase() }.toSet()
            val recipe = MadeForYou.dailyRecipe(MadeForYou.daily(n), members.size)
            val mix = maker.make(recipe, taste, day) { it.song.primaryArtist.lowercase() in members }
            if (mix.songs.size < 10) continue
            saveMix(MadeForYou.daily(n), tr(R.string.daily_mix, n), MadeForYou.namesLine(cl.artists), cl.artists.take(4), COLORS[(n - 1) % COLORS.size], mix.songs)
            made += MadeForYou.daily(n)
            served += mix.songs.map { it.id }
            Log.i(TAG, "daily mix $n: ${mix.familiar.size} known, ${mix.fresh.size} new")
        }
        recFeedback.served(served)
        // Mixes from a day with more groups than today's go.
        deleteOthers("daily:%", made.ifEmpty { listOf("-") })
    }

    private suspend fun makeTimeMix(data: Listening, bucket: MadeForYou.TimeBucket) {
        val day = today().toString() + bucket.name
        val weight = HashMap<String, Double>()
        for (e in data.events) {
            if (hourOf(e.timestamp) !in bucket) continue
            weight.merge(e.songId, 1.0, Double::plus)
        }
        val top = weight.values.maxOrNull() ?: 0.0
        if (weight.size < 5) { deleteOthers(MadeForYou.TIME, listOf("-")); return }
        // What's played at this time of day, in proportion to how often: the time counts as much as the liking.
        val base = taste(data)
        val taste = MixMaker.Taste(
            base.known.map { k -> k.copy(score = k.score * (0.4 + 0.6 * (weight[k.song.id] ?: 0.0) / top)) },
            base.played, base.refused, base.artistDoubt, base.servedDaysAgo,
        )
        val mix = MixMaker(sources()).make(MadeForYou.timeRecipe, taste, day) { it.song.id in weight }
        if (mix.familiar.size < 5) { deleteOthers(MadeForYou.TIME, listOf("-")); return }
        val songs = mix.songs
        recFeedback.served(songs.map { it.id })
        // Artists whose genre isn't known yet are looked up first (briefly), so the name has the whole mix to go by.
        withTimeoutOrNull(6_000) {
            val known = genres.cachedGenres(songs)
            val missing = songs.filter { it.id !in known }.map { it.primaryArtist }.filter { it.isNotBlank() }.distinct()
            coroutineScope { missing.map { a -> async { runCatching { genres.artistGenre(a) } } }.awaitAll() }
        }
        val weekday = today().dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
        val artists = mix.familiar.map { it.primaryArtist }.distinct()
        saveMix(MadeForYou.TIME, MadeForYou.timeTitle(weekday, bucket, timeGenre(songs)), MadeForYou.namesLine(artists),
            artists.take(4), TIME_COLORS.getValue(bucket), songs)
    }

    /** The genre word in the time-of-day mix's name ("indie", "hip-hop"), or null for "mix". */
    private suspend fun timeGenre(songs: List<Song>): String? {
        val g = genres.cachedGenres(songs)
        return MadeForYou.mainGenre(songs.map { g[it.id] })
    }

    /** The time-of-day mix named again from what's known of its songs' genres now (the phone's retitleTimeMix). */
    private suspend fun retitleTimeMix() {
        val e = withContext(Dispatchers.IO) { database.read { it.mixes().get(MadeForYou.TIME) } } ?: return
        val made = Instant.ofEpochMilli(e.createdAt).atZone(zone())
        val bucket = MadeForYou.TimeBucket.of(made.hour)
        val title = MadeForYou.timeTitle(made.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault()), bucket, timeGenre(toMix(e).songs))
        if (title != e.title) database.write { it.mixes().put(e.copy(title = title)) }
    }

    /** Each artist's genre, from what's been looked up; the ones not known yet are looked up (briefly). */
    private suspend fun artistGenres(artists: List<String>, data: Listening): Map<String, String?> {
        val bySong = genres.cachedGenres(data.songs.values.toList())
        val out = HashMap<String, String?>()
        val votes = HashMap<String, HashMap<String, Int>>()
        for (s in data.songs.values) bySong[s.id]?.let { g -> votes.getOrPut(s.primaryArtist) { HashMap() }.merge(g, 1, Int::plus) }
        for (a in artists) out[a] = votes[a]?.maxByOrNull { it.value }?.key
        val missing = artists.filter { out[it] == null }
        if (missing.isNotEmpty()) coroutineScope {
            missing.map { a -> async { a to withTimeoutOrNull(15_000) { runCatching { genres.artistGenre(a) }.getOrNull() } } }.awaitAll()
        }.forEach { (a, g) -> if (g != null) out[a] = g }
        return out
    }

    companion object {
        /** A queue started from one of Prism's mixes (a Daily Mix, the time mix, Release Radar, custom genre mixes, or a mix from your music). */
        fun isMixId(id: String) = id.startsWith("daily:") || id == MadeForYou.TIME || id == MadeForYou.RADAR || MadeForYou.isCustomGenre(id) || id.startsWith("lib:") || Discover.isDiscover(id)

        private const val TAG = "ForYou"
        private const val DAILY_DAY = "daily_day"
        private const val TIME_KEY = "time_key"
        private const val CUSTOM_DAY = "custom_genre_day"
        private const val DAY = 86_400_000L
        private val COLORS = listOf(0xFFE0533D, 0xFF3D7BE0, 0xFF8E44AD, 0xFF27AE60, 0xFFD4A017, 0xFFD6336C).map { it.toInt() }
        private val TIME_COLORS = mapOf(
            MadeForYou.TimeBucket.MORNING to 0xFFF2A541.toInt(),
            MadeForYou.TimeBucket.AFTERNOON to 0xFF4FB3BF.toInt(),
            MadeForYou.TimeBucket.EVENING to 0xFFE76F51.toInt(),
            MadeForYou.TimeBucket.NIGHT to 0xFF5C6BC0.toInt(),
            MadeForYou.TimeBucket.LATE to 0xFF37474F.toInt(),
        )
    }
}
