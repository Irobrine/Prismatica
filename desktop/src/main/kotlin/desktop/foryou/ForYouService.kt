package desktop.foryou

import android.content.FilePrefsContext
import com.prism.music.data.db.GenreEntity
import com.prism.music.data.db.MetaDao
import com.prism.music.data.db.MotionArtEntity
import com.prism.music.data.foryou.Discover
import com.prism.music.data.foryou.Discovery
import com.prism.music.data.foryou.Exclusions
import com.prism.music.data.foryou.ForYou
import com.prism.music.data.foryou.GenreSource
import com.prism.music.data.foryou.Mix
import com.prism.music.data.foryou.MixMaker
import com.prism.music.data.foryou.RecFeedback
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.meta.MetaRepository
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.albumsFirst
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Related
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.soundproof.SoundProofSurface
import desktop.data.DesktopDatabase
import desktop.data.Dislikes
import desktop.player.PlayerController
import desktop.soundproof.SoundProofRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** What Home and the mix page see of Made for you. */
interface ForYouHome {
    /** Made for you (the time-of-day mix first, then the Daily Mixes); null until first read, empty when there are none. */
    val mixes: StateFlow<List<Mix>?>
    /** New to you and Deep cuts, by id. */
    val discovered: StateFlow<Map<String, Mix>>
    /** Whether New to you and Deep cuts are on Home: on the phone only once Customize Home adds them (off at first). */
    val discoverOnHome: Boolean
    /** Home came into view: what's saved shows at once, and what's due is made (off the UI thread). */
    fun onHomeShown()
    suspend fun mix(id: String): Mix?

    /** Nothing at all (tests of other pages, no database). */
    object None : ForYouHome {
        override val mixes: StateFlow<List<Mix>?> = MutableStateFlow(emptyList())
        override val discovered: StateFlow<Map<String, Mix>> = MutableStateFlow(emptyMap())
        override val discoverOnHome = false
        override fun onHomeShown() {}
        override suspend fun mix(id: String): Mix? = null
    }
}

/**
 * Made for you and radio on the desktop, put together: the mixes ([ForYou], [Discover]), their feedback and exclusions
 * (kept in `prefs` in the data folder, as the phone keeps them in its prefs), YouTube's radio ([YouTubeRadio]) and the
 * queue-end watcher ([QueueEndRadio]).
 */
class ForYouService(
    val forYou: ForYou,
    val discover: Discover?,
    private val radio: RadioSource,
    val queueEnd: QueueEndRadio?,
    private val scope: CoroutineScope,
    override val discoverOnHome: Boolean = false,
    /** Prism's own radio, whose reading is forgotten when a phone's library comes in. */
    private val ownRadio: OwnRadio? = null,
    /**
     * Which songs a song's radio may add beyond its seed (disliked, excluded artists and SoundProof AUTOPLAY are left
     * out; the phone's PlaybackService.startRadio). Defaults to everything.
     */
    private val allowed: (Song) -> Boolean = { true },
    /** The genre catalogue for custom genre playlists (null: a screen can still show the built-in genres). */
    val genreCatalog: GenreCatalog? = null,
) : ForYouHome {
    /** The listener's customizable genre playlists (the phone's `c.customGenrePlaylists`). */
    val customGenrePlaylists: CustomGenrePlaylists get() = forYou.customGenrePlaylists
    /** Custom genre playlist ids being built right now (the phone's `c.forYou.buildingCustomIds`). */
    val buildingCustomIds: StateFlow<Set<String>> get() = forYou.buildingCustomIds

    /** Builds or refreshes one custom genre playlist now (the phone's `c.forYou.refreshCustomGenre`). */
    suspend fun refreshCustomGenre(id: String, freshDraw: Boolean = false) = forYou.refreshCustomGenre(id, freshDraw)

    /** Deletes a custom genre playlist and its mix (the phone's `c.forYou.deleteCustomGenre`). */
    suspend fun deleteCustomGenre(id: String) = forYou.deleteCustomGenre(id)

    /** The song's radio being started ([startRadio]); a newer one stops it. */
    private var starting: Job? = null
    private val startLock = Any()

    override val mixes: StateFlow<List<Mix>?> get() = forYou.mixes
    override val discovered: StateFlow<Map<String, Mix>> get() = forYou.discovered

    override fun onHomeShown() {
        // In the app's scope, not Home's: leaving Home doesn't stop a mix half made.
        scope.launch(Dispatchers.Default) {
            runCatching { forYou.reload() }
            runCatching { forYou.refresh() }.onFailure { System.err.println("made for you: $it") }
            if (discoverOnHome) discover?.let { d ->
                runCatching { d.refresh(Discover.NEW); d.refresh(Discover.DEEP) }.onFailure { System.err.println("discover: $it") }
            }
        }
    }

    override suspend fun mix(id: String): Mix? = forYou.mix(id)

    /**
     * A song's radio (the phone's "Start radio"): YouTube's radio of [song], the song first, played at once; it carries
     * on by itself when it nears its end. False when YouTube had nothing.
     */
    suspend fun startRadio(song: Song): Boolean {
        // A radio asked for later wins: one asked for earlier and still waiting for YouTube is stopped.
        val me = coroutineContext[Job]
        synchronized(startLock) { starting?.takeIf { it !== me }?.cancel(); starting = me }
        val r = try {
            radio.radio(song.id, "RDAMVM${song.id}", null, true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            System.err.println("radio for ${song.id}: $e")
            null
        } ?: return false
        val songs = listOf(song) + r.songs.filter { it.id != song.id && allowed(it) }
        if (songs.size < 2) return false
        val watcher = queueEnd ?: return false
        synchronized(startLock) {
            if (starting !== me || me?.isActive == false) return false
            watcher.startSongRadio(songs, r.continuation)
            starting = null
        }
        forYou.recFeedback.served(songs.drop(1).map { it.id })
        return true
    }

    /**
     * Follows [database]: when a phone's library is swapped in, Prism's own radio forgets what it read and Made for you
     * is made again from the new history (and read from the new database).
     */
    fun followLibrary(database: DesktopDatabase): Job = scope.launch(Dispatchers.Default) {
        database.currentDb.drop(1).filterNotNull().collect {
            ownRadio?.forget()
            runCatching { forYou.refresh(force = true) }.onFailure { e ->
                if (e is CancellationException) throw e
                System.err.println("made for you, after a library came in: $e")
            }
        }
    }

    companion object {
        /**
         * Everything from the app's parts. The queue-end watcher follows [player] in [scope]; Autoplay and "songs only"
         * come from [settings] (both on by default, as on the phone).
         */
        fun create(
            database: DesktopDatabase,
            ytm: YouTubeMusic,
            http: OkHttpClient,
            settings: () -> AppSettings,
            player: PlayerController,
            scope: CoroutineScope,
            dataDir: File = desktop.data.DesktopPaths.dataDir,
            /** The songs heard this session (the player notes them): "No repeats this session". */
            heard: com.prism.music.playback.SessionHeard? = null,
            /** Songs' measured loudness (the player's): a radio tuned by energy goes by it. */
            loudness: desktop.player.LoudnessStore? = null,
            /** Whether YouTube Music can be reached: mixes made without it don't count as the day's. Null: always. */
            network: desktop.offline.DesktopNetwork? = null,
            /** The "Not for me" store to share with LibraryActions; null creates one over `prefs/dislikes.json`. */
            dislikes: Dislikes? = null,
            /** The SoundProof engine to share with badges/settings; null creates one on this client and data folder. */
            soundProof: SoundProofRepository? = null,
            /** Exclusions to share with other parts; null creates one over `prefs/exclusions.json`. */
            exclusions: Exclusions? = null,
        ): ForYouService {
            val ctx = FilePrefsContext.shared(File(dataDir, "prefs"))
            val feedback = RecFeedback(ctx)
            val blocked = exclusions ?: Exclusions(ctx)
            val dislikedStore = dislikes ?: Dislikes(ctx)
            val disliked: () -> Set<String> = { dislikedStore.dislikedIds.value }
            val sp = soundProof ?: SoundProofRepository(http, dataDir, { settings().soundProof })
            // Cached dump and statuses are read lazily off the caller's thread, as the phone's AppContainer warms it.
            scope.launch(Dispatchers.IO) { runCatching { sp.warm() } }
            val soundProofBlocks: (Song, SoundProofSurface) -> Boolean = { song, surface -> sp.blocks(song, surface) }
            val autoplayAllowed: (Song) -> Boolean = { song ->
                song.id !in disliked() && !blocked.blocks(song) && !soundProofBlocks(song, SoundProofSurface.AUTOPLAY)
            }
            val meta = MetaRepository(http, CurrentMetaDao(database))
            val genres = MetaGenres(meta)
            val radio = YouTubeRadio(ytm, { settings().radioSongsOnly }, disliked)
            // Smart Shuffle's picks: radios of the queue's own songs, with the phone's rules (SmartPicks).
            (player as? desktop.player.DesktopPlayer)?.smartSource =
                SmartPicks(radio, feedback, blocked, disliked, SmartPicks.recentFrom(database), soundProof = soundProofBlocks)
            val sources = { YouTubeMixSources(ytm, radio) }
            val customGenrePlaylists = CustomGenrePlaylists(ctx.getSharedPreferences(CustomGenrePlaylists.PREFS_NAME, 0))
            val genreCatalog = GenreCatalog.overHttp(ctx.getSharedPreferences(GenreCatalog.PREFS_NAME, 0), http)
            val genreSearch = YouTubeGenreSearch(ytm)
            val forYou = ForYou(
                database, sources, ctx, feedback, blocked, disliked, genres,
                online = { network == null || network.isOnline() || network.isOfflineMode() },
                soundProof = soundProofBlocks,
                customGenrePlaylists = customGenrePlaylists,
                genreSongs = { genreList, seed -> genreSearch.discover(genreList, seed) },
            )
            val discover = Discover(
                database, forYou, sources, ctx, disliked,
                online = { network == null || network.isOnline() },
                soundProof = soundProofBlocks,
            )
            val own = OwnRadio(database, feedback, blocked, disliked, genres, soundProof = soundProofBlocks)
            val feeder = RadioFeeder(
                radio, own, database, feedback, blocked, disliked,
                prefs = { RadioPrefs.of(settings()) },
                heard = heard,
                signals = { songs, tune ->
                    discover.radioSignals(songs, tune) { s ->
                        loudness?.measured(s.id)?.let { com.prism.music.data.foryou.RadioTuner.energyOf(null, it.lufs) }
                    }
                },
                soundProof = soundProofBlocks,
            )
            val watcher = QueueEndRadio(player, feeder::more, allowed = autoplayAllowed) { settings().autoplay }
            watcher.watch(scope)
            // Playlist edits/order changes show in Made for you without waiting for the next Home visit.
            scope.launch(Dispatchers.Default) {
                forYou.customGenrePlaylists.playlists.drop(1).collect {
                    runCatching { forYou.reload() }.onFailure { e -> if (e is CancellationException) throw e }
                }
            }
            return ForYouService(forYou, discover, radio, watcher, scope, ownRadio = own, allowed = autoplayAllowed, genreCatalog = genreCatalog)
                .also { it.followLibrary(database) }
        }
    }
}

/** The phone's genre lookups (Deezer and iTunes, kept in the database for good), as the mixes ask them. */
class MetaGenres(private val meta: MetaRepository) : GenreSource {
    override suspend fun cachedGenres(songs: List<Song>): Map<String, String> = meta.cachedGenres(songs)
    override suspend fun artistGenre(name: String): String? = meta.artistGenre(name)
}

/**
 * The genre cache on whichever database is current (a phone's library can be swapped in): read through
 * [DesktopDatabase.read], written through [DesktopDatabase.write], so a swap never closes the database under them.
 */
internal class CurrentMetaDao(private val database: DesktopDatabase) : MetaDao {
    private suspend fun <T> read(q: suspend (MetaDao) -> T) = withContext(Dispatchers.IO) { database.read { q(it.meta()) } }
    private suspend fun <T> write(q: suspend (MetaDao) -> T) = withContext(Dispatchers.IO) { database.write { q(it.meta()) } }
    override suspend fun genre(key: String) = read { it.genre(key) }
    override suspend fun genres(keys: List<String>) = read { it.genres(keys) }
    override suspend fun putGenre(e: GenreEntity) = write { it.putGenre(e) }
    override suspend fun clearGenresBefore(before: Long) = write { it.clearGenresBefore(before) }
    override suspend fun motion(key: String) = read { it.motion(key) }
    override suspend fun putMotion(e: MotionArtEntity) = write { it.putMotion(e) }
}

/**
 * Where new songs come from, as on the phone (ForYou.sources and Discover.Asks): YouTube Music's radio of a song, its
 * Related tab, its similar artists' top songs, and for Deep cuts an artist's page and albums. Each asked once per run.
 */
class YouTubeMixSources(private val ytm: YouTubeMusic, private val radio: RadioSource) : Discovery.Sources {
    private val radios = ConcurrentHashMap<String, List<Song>>()
    private val related = ConcurrentHashMap<String, Related>()
    private val tops = ConcurrentHashMap<String, List<Song>>()

    override suspend fun radio(seed: Song) = radios[seed.id] ?: radio.radio(seed.id, "RDAMVM${seed.id}", null, false).songs.also { radios[seed.id] = it }

    override suspend fun related(seed: Song) = related[seed.id] ?: withContext(Dispatchers.IO) { ytm.related(seed.id, seed.title) }.also { related[seed.id] = it }

    override suspend fun artistTop(artist: ArtistItem) = tops[artist.id] ?: withContext(Dispatchers.IO) { ytm.artistTopSongs(artist.id) }.also { tops[artist.id] = it }

    override suspend fun catalog(artist: Discovery.LovedArtist): Discovery.Catalog? = withContext(Dispatchers.IO) {
        val id = artist.id ?: ytm.artistIdByName(artist.name) ?: return@withContext null
        val shelves = ytm.artist(id).shelves
        val top = shelves.firstOrNull { s -> s.items.any { it is SongItem && !it.song.isVideo } }?.items.orEmpty().filterIsInstance<SongItem>().map { it.song }
        val all = shelves.flatMap { it.items }.filterIsInstance<AlbumItem>()
        // Albums, where it can tell: a single is mostly its hit.
        val albums = all.albumsFirst()
        Discovery.Catalog(top, albums)
    }

    override suspend fun album(item: AlbumItem) = withContext(Dispatchers.IO) { ytm.album(item.id) }
}

/**
 * YouTube Music's genre search for custom genre playlists (the phone's ForYou.discoverGenreSongs): per selected genre,
 * a song search and one or two YouTube Music playlists (featured first, falling back to community), three requests at a
 * time; the genres' results are taken in turn so every genre is represented fairly. Every individual request is
 * best-effort: offline or a failed search simply yields nothing for that part.
 */
class YouTubeGenreSearch(private val ytm: YouTubeMusic) {
    suspend fun discover(genres: List<String>, seed: Long): List<Song> {
        if (genres.isEmpty()) return emptyList()
        val gate = Semaphore(3)
        val perGenre = coroutineScope {
            genres.take(6).map { g ->
                async {
                    val out = ArrayList<Song>()
                    val songs = gate.withPermit {
                        attempt { withContext(Dispatchers.IO) { ytm.search(listOf(g, "music").joinToString(" "), SearchFilter.SONGS) } }
                    }
                    songs?.items?.filterIsInstance<SongItem>()?.forEach { out += it.song }

                    val playlists = gate.withPermit {
                        attempt { withContext(Dispatchers.IO) { ytm.search(g, SearchFilter.FEATURED_PLAYLISTS) } }
                    }?.items?.filterIsInstance<PlaylistItem>().orEmpty().ifEmpty {
                        gate.withPermit {
                            attempt { withContext(Dispatchers.IO) { ytm.search(listOf(g, "playlist").joinToString(" "), SearchFilter.PLAYLISTS) } }
                        }?.items?.filterIsInstance<PlaylistItem>().orEmpty()
                    }
                    val chosen = if (playlists.size <= 2) playlists else {
                        val start = Math.floorMod(seed.toInt() ushr 1, playlists.size)
                        listOf(playlists[start], playlists[(start + 1) % playlists.size])
                    }
                    for (pl in chosen) {
                        val page = gate.withPermit {
                            attempt { withContext(Dispatchers.IO) { ytm.playlist(pl.id) } }
                        }
                        page?.songs?.take(25)?.let { out.addAll(it) }
                    }
                    out
                }
            }.awaitAll()
        }
        val merged = ArrayList<Song>()
        val maxLen = perGenre.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (list in perGenre) list.getOrNull(i)?.let { merged += it }
        }
        return merged.distinctBy { com.prism.music.data.foryou.LocalRadio.sameSong(it) }
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
}
