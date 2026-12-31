package desktop.foryou

import com.prism.music.R
import com.prism.music.data.OfflineMode
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.db.ReleaseEntity
import com.prism.music.data.foryou.ForYou
import com.prism.music.data.foryou.LocalRadio
import com.prism.music.data.foryou.MadeForYou
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.data.DesktopDatabase
import desktop.services.newReleasesText
import desktop.services.newReleasesTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One of the desktop's old `release_radar.json` rows (NewReleases), before it is moved into the releases table. */
@Serializable
private data class LegacyRelease(
    val id: String,
    val artistId: String = "",
    val artistName: String = "",
    val title: String = "",
    val kind: String = "Album",
    val year: Int = 0,
    val releaseDate: String? = null,
    val thumbnail: String? = null,
    val playlistId: String? = null,
    val firstSeenAt: Long = 0,
    val baseline: Boolean = false,
    val notifiedAt: Long = 0,
)

/** The whole old `release_radar.json` file. */
@Serializable
private data class LegacyKept(
    val releases: List<LegacyRelease> = emptyList(),
    val checked: Set<String> = emptySet(),
    val lastRun: Long = 0,
    val schema: Int = 1,
)

/**
 * The desktop's DB-backed Release Radar, following the phone's `data/foryou/ReleaseRadar.kt`:
 *
 * - releases live in the `releases` table ([ReleaseEntity]) through [DesktopDatabase], with the phone's baselines and
 *   `notifiedAt` rules;
 * - state lives in `prefs/release_radar.json` with the phone's preference keys (`last_run`, `checked`, `playlist_week`,
 *   `turn`, `page_seen`, `dz:<artist>`, `dz_at:<artist>`), so sync/backups and the phone can carry it;
 * - old desktop `release_radar.json` files (NewReleases) are migrated once, silently (schema 1 rows are marked notified,
 *   and a baseline row that is actually out within the last month is shown but not announced);
 * - every external piece (artist pages, Deezer, album tracks, the listener's artists, notifications, clock/network) is
 *   an injectable callback so tests and runs without a database/network are safe.
 */
class ReleaseRadar(
    private val database: DesktopDatabase? = null,
    dataDir: File? = null,
    private val forYou: ForYou? = null,
    private val http: OkHttpClient? = null,
    /** An artist's page (MusicSource::artist); null/failure skips that artist. */
    private val artistPage: suspend (String) -> ArtistPage? = { null },
    /** An album's tracks (MusicSource::album), for the playlist. */
    private val album: suspend (String) -> CollectionPage? = { null },
    /** Deezer's artist id for a name; default uses [http] when given. */
    private val deezerArtistId: suspend (String) -> String? = { name -> http?.let { Deezer.artistId(it, name) } },
    /** Deezer's title -> date map for an artist id; default uses [http] when given. */
    private val deezerReleases: suspend (String) -> Map<String, String> = { id -> http?.let { Deezer.releaseDates(it, id) } ?: emptyMap() },
    /** Shows one notification (title, text, link); wire DesktopNotifier with NoticeKind.NEW_RELEASES. */
    private val notify: (title: String, text: String, link: String) -> Boolean = { _, _, _ -> false },
    /** Starred artists with their names (for the watch list). */
    private val starred: () -> List<FavoriteRef> = { emptyList() },
    /** Starred artist ids (for notifications and the favorite-only filter); defaults to [starred]. */
    private val starredIds: () -> Set<String> = { starred().mapTo(HashSet()) { it.id } },
    /** The listener's most played artists lately (most first). */
    private val played: suspend () -> List<FavoriteRef> = { emptyList() },
    /** Followed artists on YouTube Music (signed in). */
    private val followed: suspend () -> List<FavoriteRef> = { emptyList() },
    /** Artists saved in the library. */
    private val library: suspend () -> List<FavoriteRef> = { emptyList() },
    /** Artists left out (Exclusions). */
    private val excluded: (FavoriteRef) -> Boolean = { false },
    /** Songs marked Not for me (Dislikes). */
    private val disliked: (String) -> Boolean = { false },
    /** Songs in a mix: up to 100 (settings.behavior.longMixes). */
    private val longMixes: () -> Boolean = { false },
    /** YouTube/network can be reached now. */
    private val online: () -> Boolean = { true },
    /** Data saver: stop a look between artists when true. */
    private val dataSaving: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    /** Per-request safety limit (artist page, Deezer, album); 0 waits without a timeout. */
    private val timeoutMs: Long = 15_000L,
    /** Pause between artist pages (the phone's one a second). */
    private val pageGapMs: Long = PAGE_GAP_MS,
    /** Pause before each Deezer request. */
    private val deezerGapMs: Long = DEEZER_GAP_MS,
) {
    private val prefs = PrefsFile(
        dataDir?.let { File(File(it, "prefs"), "release_radar.json") },
    )
    private val legacyFile = dataDir?.let { File(it, "release_radar.json") }
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val lock = Mutex()
    private val migrateLock = Mutex()
    @Volatile private var migrated = false
    private val memoryLock = Any()
    /** Fallback store when no database is wired (tests/no-DB runs); the real app always uses [database]. */
    private val memory = ArrayList<ReleaseEntity>()

    private val _running = MutableStateFlow(false)
    /** A look round the artists is under way (Home/the New releases page can show it). */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _freshReleases = MutableStateFlow<List<ReleaseEntity>>(emptyList())
    /** The last read of [fresh] (newest first, not baseline); call [reload] at start or after a refresh. */
    val freshReleases: StateFlow<List<ReleaseEntity>> = _freshReleases.asStateFlow()

    /** It's been three days or more since the last look round (or there's never been one). */
    fun due(): Boolean = now() - prefs.long(LAST_RUN, 0L) > 3 * 86_400_000L

    /** When the New releases page was last open. */
    val pageSeenAt: Long get() = prefs.long(PAGE_SEEN, 0L)

    /** The New releases page was opened (no FamilyDoor on the desktop). */
    fun pageSeen() {
        prefs.putString(PAGE_SEEN, now().toString())
    }

    /** The releases worth showing as new: from the last [days] days, newest first. */
    suspend fun fresh(days: Int = 90): List<ReleaseEntity> {
        ensureMigrated()
        val today = localToday()
        return freshRows(today.year - 1).filter { isRecent(it, today, days) }
    }

    /** Reads [freshReleases] again from the database (or the in-memory fallback). */
    suspend fun reload() {
        ensureMigrated()
        refreshFreshState()
    }

    /**
     * Looks round the listener's artists (if it hasn't for [minHours]), finds new releases, notifies and rebuilds the
     * radar playlist. The number of new releases found; -1 when no artist page answered (offline/YouTube down, so it
     * stays due); 0 when skipped (offline, minHours, no artists, data saving stop).
     */
    suspend fun refresh(minHours: Int = 0, stopWhenDataSaving: Boolean = false): Int = lock.withLock {
        ensureMigrated()
        val nowMs = now()
        if (minHours > 0 && nowMs - prefs.long(LAST_RUN, 0L) < minHours * 3_600_000L) return@withLock 0
        if (!canNetwork()) return@withLock 0
        _running.value = true
        try {
            val artists = artists()
            if (artists.isEmpty()) return@withLock 0
            val checked = prefs.strings(CHECKED).toMutableSet()
            val today = localToday()
            var found = 0
            var answered = 0
            for ((i, a) in artists.withIndex()) {
                if (stopWhenDataSaving && runCatching { dataSaving() }.getOrDefault(false)) {
                    prefs.putStrings(CHECKED, checked)
                    refreshFreshState()
                    return@withLock found
                }
                if (i > 0) pause(pageGapMs)
                val page = networkResult { artistPage(a.id) }?.getOrNull() ?: continue
                answered++
                val known = idsFor(a.id).toSet()
                val first = a.id !in checked
                val seen = discography(page).filter { it.id !in known }
                if (seen.isEmpty()) {
                    checked += a.id
                    if (i % 10 == 9) prefs.putStrings(CHECKED, checked)
                    continue
                }
                // Dates for this year's (and late last year's) releases; older ones are back catalogue whatever happens.
                val dates = if (seen.any { it.year >= today.year - 1 }) soft { deezerDates(page.name) } ?: emptyMap() else emptyMap()
                val rows = seen.map { r ->
                    val date = Deezer.dateFor(dates, r.title)?.takeIf { d -> d.startsWith(r.year.toString()) || r.year == 0 }
                    // Back catalogue on a first look, unless it's out within the last month (that's still news).
                    val recentlyOut = isRecentlyOut(date, today)
                    ReleaseEntity(
                        id = r.id,
                        artistId = a.id,
                        artistName = page.name.ifBlank { a.name },
                        title = r.title,
                        kind = r.kind,
                        year = r.year,
                        releaseDate = date,
                        thumbnail = r.thumbnail,
                        playlistId = r.playlistId,
                        firstSeenAt = nowMs,
                        baseline = first && !recentlyOut,
                        // Found on a first look: shown, never announced.
                        notifiedAt = if (first) nowMs else 0L,
                    )
                }
                persistRows(rows)
                found += rows.count { !it.baseline }
                checked += a.id
                // Kept as it goes: a look cut short (Prism closed, the phone busy) doesn't take a first look again.
                if (i % 10 == 9) prefs.putStrings(CHECKED, checked)
            }
            // Not one page answered (offline, YouTube down): that was no look, so it stays due.
            if (answered == 0) return@withLock -1
            prefs.update(
                mapOf(
                    CHECKED to json.encodeToString(listSerializer, checked.toList().sorted()),
                    LAST_RUN to nowMs.toString(),
                ),
            )
            notifyPending(nowMs)
            rebuildPlaylist(force = found > 0 && !prefs.contains(PLAYLIST_WEEK))
            refreshFreshState()
            found
        } finally {
            _running.value = false
        }
    }

    /**
     * The artists to keep an eye on: starred, played lately (up to 30), followed, then saved, with all but starred and
     * played taking turns ([turn]), less excluded ones. Up to [MAX_ARTISTS].
     */
    private suspend fun artists(): List<FavoriteRef> {
        val starredRefs = starredRefs()
        val playedRefs = (soft { played() } ?: emptyList()).filter { it.id.isNotBlank() }
        val followedRefs = if (canNetwork()) (soft { followed() } ?: emptyList()).filter { it.id.isNotBlank() } else emptyList()
        val libraryRefs = (soft { library() } ?: emptyList()).filter { it.id.isNotBlank() }
        val turn = prefs.int(TURN, 0)
        val list = watchList(starredRefs, playedRefs, followedRefs, libraryRefs, turn) { ref ->
            runCatching { excluded(ref) }.getOrDefault(false)
        }
        prefs.putString(TURN, (turn + 1).toString())
        return list
    }

    private fun starredRefs(): List<FavoriteRef> {
        val listed = runCatching { starred() }.getOrDefault(emptyList())
        val ids = runCatching { starredIds() }.getOrDefault(emptySet())
        val seen = HashSet<String>()
        val out = ArrayList<FavoriteRef>()
        for (r in listed) if (r.id.isNotBlank() && seen.add(r.id)) out += r
        for (id in ids) if (id.isNotBlank() && seen.add(id)) out += FavoriteRef(id, "")
        return out
    }

    /**
     * One notification for new releases by starred artists ("New from X, Y and 3 more"); every pending new release is
     * marked announced (starred or not), as on the phone.
     */
    private suspend fun notifyPending(at: Long) {
        val today = localToday()
        val pending = freshRows(today.year - 1).filter { it.notifiedAt == 0L }
        if (pending.isEmpty()) return
        val starredNow = runCatching { starredIds() }.getOrDefault(emptySet())
        val worth = pending.filter { it.artistId in starredNow }
        if (worth.isNotEmpty()) {
            val title = newReleasesTitle(worth.map { it.artistName })
            val text = newReleasesText(worth.map { it.title to it.kind })
            runCatching { notify(title, text, "prism://releases") }
        }
        val ids = pending.map { it.id }
        val db = database
        if (db != null) {
            dbWrite { it.releases().setNotified(ids, at) }
        } else {
            synchronized(memoryLock) {
                for (i in memory.indices) {
                    val r = memory[i]
                    if (r.id in ids && r.notifiedAt == 0L) memory[i] = r.copy(notifiedAt = at)
                }
            }
        }
    }

    /**
     * The Release Radar playlist, made once a week (the week starts on Friday) or when [force]d: new singles and EPs
     * whole, new albums' three most played songs, from the last 14 days, up to 40 (or 100 with longMixes).
     */
    suspend fun rebuildPlaylist(force: Boolean = false) {
        val today = localToday()
        val week = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.FRIDAY)).toString()
        val fy = forYou ?: return
        val existing = if (database != null) dbRead { it.mixes().get(MadeForYou.RADAR) } else null
        if (!force && prefs.str(PLAYLIST_WEEK) == week && existing != null) return
        val releases = freshRows(today.year - 1).filter { isRecent(it, today, 14) }
        val size = if (runCatching { longMixes() }.getOrDefault(false)) MadeForYou.LONG_MIX else MAX_SONGS
        val songs = radarSongs(releases, size, { id -> runCatching { disliked(id) }.getOrDefault(false) }) { r ->
            networkResult { album(r.id) }?.getOrNull()
        }
        val artists = releases.map { it.artistName }.distinct()
        fy.saveMix(
            MadeForYou.RADAR,
            tr(R.string.release_radar),
            if (songs.isEmpty()) tr(R.string.new_music_from_your_artists_will) else tr(R.string.new_from, MadeForYou.namesLine(artists)),
            artists.take(4),
            RADAR_COLOR,
            songs,
        )
        prefs.putString(PLAYLIST_WEEK, week)
    }

    // ------------------------------------------------------------------ Deezer dates

    /**
     * The artist's releases on Deezer, normalized title -> release date ("2026-10-16"); the artist's Deezer id is kept
     * in the phone's `dz:<name>` / `dz_at:<name>` prefs keys. Offline/failed calls answer empty and cache nothing.
     */
    suspend fun deezerDates(artist: String): Map<String, String> {
        val name = norm(artist)
        val key = "dz:$name"
        val atKey = "dz_at:$name"
        val nowMs = now()
        val known = prefs.str(key)?.takeUnless { it.isEmpty() && nowMs - prefs.long(atKey, 0L) > NOT_ON_DEEZER_MS }
        val id = if (known != null) known else {
            pause(deezerGapMs)
            val attempt = networkResult { deezerArtistId(artist) }
            if (attempt == null || attempt.isFailure) return emptyMap()
            val value = attempt.getOrNull() ?: ""
            prefs.update(mapOf(key to value, atKey to nowMs.toString()))
            value
        }
        if (id.isEmpty()) return emptyMap()
        pause(deezerGapMs)
        val attempt = networkResult { deezerReleases(id) }
        return if (attempt == null || attempt.isFailure) emptyMap() else attempt.getOrNull() ?: emptyMap()
    }

    /** Deezer's public API (no key), paced gently. */
    object Deezer {
        private val json = Json { ignoreUnknownKeys = true }

        private suspend fun get(http: OkHttpClient, url: HttpUrl): JsonObject = suspendCancellableCoroutine { cont ->
            val call = http.newCall(Request.Builder().url(url).build())
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        if (!r.isSuccessful) {
                            if (cont.isActive) cont.resumeWithException(IOException("Deezer answered HTTP ${r.code}"))
                            return
                        }
                        val text = try {
                            r.body.string()
                        } catch (e: Throwable) {
                            if (cont.isActive) cont.resumeWithException(e)
                            return
                        }
                        val el = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse {
                            if (cont.isActive) cont.resumeWithException(it)
                            return
                        }
                        if (cont.isActive) cont.resume(el)
                    }
                }
            })
        }

        /** The artist of exactly that name with the most fans (null when there's none). */
        suspend fun artistId(http: OkHttpClient, name: String): String? {
            val url = "https://api.deezer.com/search/artist".toHttpUrl().newBuilder()
                .addQueryParameter("q", name).addQueryParameter("limit", "10").build()
            return artistIdFromObject(get(http, url), name)
        }

        /**
         * The artist's releases' dates, by title: under its exact title ("=..."), and under its loose one ([norm])
         * with the earliest date among editions sharing it. Look up with [dateFor].
         */
        suspend fun releaseDates(http: OkHttpClient, artistId: String): Map<String, String> {
            val url = "https://api.deezer.com/artist/$artistId/albums".toHttpUrl().newBuilder()
                .addQueryParameter("limit", "60").build()
            return releaseDatesFromObject(get(http, url))
        }

        /** [title]'s date in [dates] ([releaseDates]): the exact title's, else the loose one's. */
        fun dateFor(dates: Map<String, String>, title: String): String? =
            dates["=" + exact(title)] ?: dates[norm(title)]

        /** Pure parse of Deezer's `/search/artist` answer. */
        fun artistIdFromJson(text: String, name: String): String? =
            runCatching { artistIdFromObject(json.parseToJsonElement(text).jsonObject, name) }.getOrNull()

        /** Pure parse of Deezer's `/artist/<id>/albums` answer. */
        fun releaseDatesFromJson(text: String): Map<String, String> =
            runCatching { releaseDatesFromObject(json.parseToJsonElement(text).jsonObject) }.getOrDefault(emptyMap())

        private fun artistIdFromObject(root: JsonObject, name: String): String? {
            val wanted = norm(name)
            if (wanted.isEmpty()) return null
            return root.data().mapNotNull { it as? JsonObject }
                .filter { norm(it.strOrNull("name") ?: "") == wanted }
                .maxByOrNull { it.strOrNull("nb_fan")?.toLongOrNull() ?: 0L }
                ?.strOrNull("id")
                ?.takeIf { it.isNotBlank() }
        }

        private fun releaseDatesFromObject(root: JsonObject): Map<String, String> {
            val out = HashMap<String, String>()
            root.data().mapNotNull { it as? JsonObject }.forEach { a ->
                val title = a.strOrNull("title") ?: return@forEach
                val date = a.strOrNull("release_date") ?: return@forEach
                out.merge("=" + exact(title), date) { old, new -> minOf(old, new) }
                out.merge(norm(title), date) { old, new -> minOf(old, new) }
            }
            return out
        }

        private fun JsonObject.data(): JsonArray = this["data"] as? JsonArray ?: JsonArray(emptyList())

        private fun JsonObject.strOrNull(key: String): String? {
            val p = this[key] as? JsonPrimitive ?: return null
            if (p === JsonNull) return null
            return p.content
        }

        private fun exact(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
    }

    // ------------------------------------------------------------------ database / prefs helpers

    private suspend fun ensureMigrated() {
        if (migrated) return
        migrateLock.withLock {
            if (migrated) return
            val ok = runCatching { migrateLegacy() }.isSuccess
            if (ok) migrated = true
        }
    }

    /**
     * Moves an old desktop `release_radar.json` (NewReleases) into the releases table and the phone-keyed prefs, once.
     * Schema 1 rows are marked notified silently; a baseline row with a release date in the last month becomes a
     * shown (non-baseline) row, still already notified.
     */
    private suspend fun migrateLegacy() {
        val legacy = legacyFile?.takeIf { it.isFile } ?: return
        if (prefs.contains(LAST_RUN)) return
        val text = runCatching { legacy.readText() }.getOrNull() ?: return
        val k = runCatching { json.decodeFromString(LegacyKept.serializer(), text) }.getOrNull() ?: return
        val nowMs = now()
        val today = localToday()
        val rows = k.releases.filter { it.id.isNotBlank() }.map { r ->
            val recentlyOut = isRecentlyOut(r.releaseDate, today)
            val legacyNotified = if (k.schema < LEGACY_SCHEMA) {
                r.firstSeenAt.takeIf { it > 0 } ?: k.lastRun.takeIf { it > 0 } ?: nowMs
            } else {
                r.notifiedAt
            }
            ReleaseEntity(
                id = r.id,
                artistId = r.artistId,
                artistName = r.artistName,
                title = r.title,
                kind = r.kind,
                year = r.year,
                releaseDate = r.releaseDate?.takeIf { it.isNotBlank() },
                thumbnail = r.thumbnail,
                playlistId = r.playlistId,
                firstSeenAt = r.firstSeenAt,
                baseline = r.baseline && !recentlyOut,
                notifiedAt = legacyNotified,
            )
        }
        if (rows.isNotEmpty()) persistRows(rows)
        prefs.update(
            mapOf(
                CHECKED to json.encodeToString(listSerializer, k.checked.toList().sorted()),
                LAST_RUN to k.lastRun.toString(),
            ),
        )
    }

    private suspend fun <T> dbRead(block: suspend (PrismDatabase) -> T): T? {
        val db = database ?: return null
        return try {
            withContext(Dispatchers.IO) { db.read(block) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun dbWrite(block: suspend (PrismDatabase) -> Unit): Boolean {
        val db = database ?: return false
        return try {
            withContext(Dispatchers.IO) { db.write(block) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun persistRows(rows: List<ReleaseEntity>) {
        if (rows.isEmpty()) return
        val db = database
        if (db != null) {
            dbWrite { it.releases().insertAll(rows) }
            return
        }
        synchronized(memoryLock) {
            val ids = memory.mapTo(HashSet()) { it.id }
            for (r in rows) if (r.id !in ids) {
                memory += r
                ids += r.id
            }
        }
    }

    private suspend fun idsFor(artistId: String): List<String> {
        val db = database
        if (db != null) return dbRead { it.releases().idsFor(artistId) } ?: emptyList()
        return synchronized(memoryLock) { memory.filter { it.artistId == artistId }.map { it.id } }
    }

    private suspend fun freshRows(minYear: Int): List<ReleaseEntity> {
        val db = database
        if (db != null) return dbRead { it.releases().fresh(minYear) } ?: emptyList()
        return synchronized(memoryLock) {
            memory.filter { !it.baseline && it.year >= minYear }
                .sortedWith(compareByDescending<ReleaseEntity> { it.releaseDate ?: "" }.thenByDescending { it.firstSeenAt })
        }
    }

    private suspend fun refreshFreshState() {
        val today = localToday()
        _freshReleases.value = freshRows(today.year - 1).filter { isRecent(it, today, DAYS_SHOWN) }
    }

    private fun localToday(): LocalDate = Instant.ofEpochMilli(now()).atZone(zone()).toLocalDate()

    // ------------------------------------------------------------------ network safety

    private fun canNetwork(): Boolean {
        if (OfflineMode.active) return false
        return runCatching { online() }.getOrDefault(true)
    }

    /** Runs [block] with the timeout; null when offline, failed or timed out. Outer cancellation still propagates. */
    private suspend fun <T> networkResult(block: suspend () -> T): Result<T>? {
        if (!canNetwork()) return null
        return try {
            val value = if (timeoutMs > 0) withTimeout(timeoutMs) { block() } else block()
            Result.success(value)
        } catch (e: TimeoutCancellationException) {
            Result.failure(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    /** A local/network callback that may fail (never throws, except outer cancellation). */
    private suspend fun <T> soft(block: suspend () -> T): T? = try {
        if (timeoutMs > 0) withTimeoutOrNull(timeoutMs) { block() } else block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun pause(ms: Long) {
        if (ms > 0) delay(ms)
    }

    // ------------------------------------------------------------------ small JSON prefs file

    /** The desktop's own phone-keyed prefs file (same `{key: "text"}` shape as FilePrefs). */
    private class PrefsFile(private val file: File?) {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val mapSerializer = MapSerializer(String.serializer(), String.serializer())
        private val listSerializer = ListSerializer(String.serializer())
        private val memory = HashMap<String, String>()

        @Synchronized
        private fun load(): MutableMap<String, String> {
            if (file == null) return HashMap(memory)
            return try {
                if (file.isFile) HashMap(json.decodeFromString(mapSerializer, file.readText())) else HashMap<String, String>()
            } catch (_: Throwable) {
                HashMap<String, String>()
            }
        }

        @Synchronized
        private fun save(map: Map<String, String>) {
            val target = file
            if (target == null) {
                memory.clear()
                memory.putAll(map)
                return
            }
            runCatching {
                target.parentFile?.mkdirs()
                val part = File(target.path + ".part")
                part.writeText(json.encodeToString(mapSerializer, map))
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }
        }

        fun str(key: String, def: String? = null): String? = load()[key] ?: def

        fun long(key: String, def: Long): Long = str(key)?.toLongOrNull() ?: def

        fun int(key: String, def: Int): Int = str(key)?.toIntOrNull() ?: def

        fun contains(key: String): Boolean = load().containsKey(key)

        fun strings(key: String): Set<String> = str(key)?.let { text ->
            runCatching { json.decodeFromString(listSerializer, text).toSet() }.getOrNull()
        } ?: emptySet()

        fun putString(key: String, value: String) = update(mapOf(key to value))

        fun putStrings(key: String, values: Set<String>) =
            putString(key, json.encodeToString(listSerializer, values.toList().sorted()))

        @Synchronized
        fun update(values: Map<String, String?>) {
            val map = load()
            for ((k, v) in values) if (v == null) map.remove(k) else map[k] = v
            save(map)
        }

    }

    // ------------------------------------------------------------------ public helpers (the phone's rules)

    data class FavoriteRef(val id: String, val name: String)

    /** One release seen on an artist's page. */
    data class Seen(val id: String, val title: String, val kind: String, val year: Int, val thumbnail: String?, val playlistId: String?)

    companion object {
        private const val LAST_RUN = "last_run"
        private const val CHECKED = "checked"
        private const val PLAYLIST_WEEK = "playlist_week"
        private const val TURN = "turn"
        private const val PAGE_SEEN = "page_seen"
        private const val LEGACY_SCHEMA = 2
        private val BRACKETED = Regex("""\s*[(\[][^)\]]*[)\]]""")
        private val DASH_TAG = Regex("""\s+-\s+(single|ep)$""")
        private val END_TAG = Regex("""\s+(ep|single)$""")

        /** Artists looked at in one go (about a second each): 200 since 1.8.1. */
        const val MAX_ARTISTS = 200
        /** Followed and library artists looked at each time however many are starred and played. */
        private const val MIN_ROTATING = 50
        const val MAX_SONGS = 40
        const val DAYS_SHOWN = 90
        const val PAGE_GAP_MS = 1_000L
        const val DEEZER_GAP_MS = 250L
        const val NOT_ON_DEEZER_MS = 30L * 86_400_000
        private const val RADAR_COLOR = 0xFF2E7D6B.toInt()

        private val listSerializer = ListSerializer(String.serializer())

        /**
         * Release Radar's songs from [releases] (newest first): [MAX_SONGS] as ever. A longer [size] carries on down the
         * same releases, no song twice (nor another upload of it), opening at most as many again as the first
         * [MAX_SONGS] took.
         */
        suspend fun radarSongs(
            releases: List<ReleaseEntity>,
            size: Int,
            disliked: (String) -> Boolean,
            album: suspend (ReleaseEntity) -> CollectionPage?,
        ): List<Song> {
            val songs = ArrayList<Song>()
            var asked = 0
            var limit = Int.MAX_VALUE
            for (r in releases) {
                if (songs.size >= size || asked >= limit) break
                asked++
                val page = album(r) ?: continue
                val tracks = page.songs.filter { !disliked(it.id) }
                val picked = if (r.kind == "Album") tracks.sortedByDescending { page.trackPlays[it.id] ?: 0L }.take(3) else tracks
                for (song in picked) {
                    if (songs.size >= size) break
                    val extra = songs.size >= MAX_SONGS
                    if (songs.none { it.id == song.id } && (!extra || songs.none { LocalRadio.sameSong(it) == LocalRadio.sameSong(song) })) songs += song
                    if (songs.size == MAX_SONGS && limit == Int.MAX_VALUE) limit = asked * 2
                }
            }
            return songs
        }

        /**
         * Who to look at this time ([turn] counts the looks): starred and the 30 most played always; followed and
         * library artists past the cap take turns, a different stretch each look.
         */
        fun watchList(
            starred: List<FavoriteRef>, played: List<FavoriteRef>, followed: List<FavoriteRef>, library: List<FavoriteRef>,
            turn: Int, max: Int = MAX_ARTISTS, excluded: (FavoriteRef) -> Boolean = { false },
        ): List<FavoriteRef> {
            val must = (starred + played.take(30)).distinctBy { it.id }.filterNot(excluded)
            val mustIds = must.map { it.id }.toSet()
            val rest = (followed + library).distinctBy { it.id }.filter { it.id !in mustIds && !excluded(it) }
            val room = (max - must.size).coerceAtLeast(MIN_ROTATING)
            if (rest.size <= room) return must + rest
            val start = ((turn.toLong() * room) % rest.size).toInt()
            return must + (rest.drop(start) + rest.take(start)).take(room)
        }

        /** The releases on an artist's page: its shelves of albums (Albums, Singles & EPs, in any language). */
        fun discography(page: ArtistPage): List<Seen> = page.shelves
            .filter { s -> s.items.isNotEmpty() && s.items.all { it is AlbumItem } }
            .flatMap { s -> s.items.filterIsInstance<AlbumItem>() }
            .distinctBy { it.id }
            .map { a ->
                val (kind, year) = kindAndYear(a.subtitle)
                Seen(a.id, a.title, kind, year, a.thumbnail, a.playlistId)
            }

        /** "Single • 2026" -> (Single, 2026); "2024" (an album) -> (Album, 2024); "EP • 2025" -> (EP, 2025). */
        fun kindAndYear(subtitle: String): Pair<String, Int> {
            val parts = subtitle.split('•', '·').map { it.trim() }.filter { it.isNotEmpty() }
            val year = parts.lastOrNull { it.length == 4 && it.all(Char::isDigit) }?.toInt() ?: 0
            val kind = when (parts.firstOrNull()?.lowercase()) { "single" -> "Single"; "ep" -> "EP"; else -> "Album" }
            return kind to year
        }

        /** A title (or name) to match by: lower case, without bracketed parts, an "EP"/"Single" tag, or punctuation. */
        fun norm(s: String): String = s.lowercase()
            .replace(BRACKETED, "")
            .replace(DASH_TAG, "")
            .replace(END_TAG, "")
            .filter { it.isLetterOrDigit() }

        /** The New releases page's "Favorite artists only" (kept with its other filters). */
        const val STARRED_ONLY = "releases:starred_only"

        /** The releases by the starred artists ([starred], their ids). */
        fun fromFavorites(releases: List<ReleaseEntity>, starred: Set<String>): List<ReleaseEntity> =
            releases.filter { it.artistId in starred }

        /**
         * The artists to pick one of on the New releases page: those with releases in [releases], the ones played
         * most lately ([mostPlayed], artist ids, most first) leading, then by name; as (id, name).
         */
        fun artistsToPick(releases: List<ReleaseEntity>, mostPlayed: List<String>, max: Int = 12): List<Pair<String, String>> {
            val rank = mostPlayed.withIndex().associate { (i, id) -> id to i }
            return releases.distinctBy { it.artistId }
                .sortedWith(compareBy<ReleaseEntity> { rank[it.artistId] ?: Int.MAX_VALUE }.thenBy { it.artistName.lowercase() })
                .take(max)
                .map { it.artistId to it.artistName }
        }

        /** Out within the last [days] days, by its date where known, else by when Prism first saw it. */
        fun isRecent(r: ReleaseEntity, today: LocalDate, days: Int): Boolean {
            val date = r.releaseDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                ?: Instant.ofEpochMilli(r.firstSeenAt).atZone(ZoneId.systemDefault()).toLocalDate()
            val age = ChronoUnit.DAYS.between(date, today)
            return age in -7L..days.toLong()
        }

        /** Out within the last 30 days (including a week of pre-releases), by its date where known. */
        fun isRecentlyOut(date: String?, today: LocalDate): Boolean {
            val d = date?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return false
            return ChronoUnit.DAYS.between(d, today) in 0L..30L
        }
    }
}
