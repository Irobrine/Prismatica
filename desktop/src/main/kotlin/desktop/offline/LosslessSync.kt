package desktop.offline

import android.content.FilePrefsContext
import android.content.SharedPreferences
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.local.LocalLossless
import com.prism.music.data.local.OwnFiles
import com.prism.music.data.local.PlaySourceRule
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json

/**
 * Lossless sync on the desktop (the phone's download/LosslessSync, adapted to LocalLibrary): the listener's lossless
 * files (with lossless playback on) and own MP3/AAC/Ogg files ("Use your own song files") are matched to songs and
 * shown in Downloads as songs, playing from the file. Unlike the phone's MediaStore scan this watches
 * [LocalLibrary.tracks] and the settings' [OwnFiles.kinds]; lookups into YouTube Music are strict for own files
 * ([OwnFiles.sameSong]) and optional (no ytm: matches already in `lossless_links` still show and play, lookups are
 * skipped, never an error).
 *
 * Prefs live in `<data>/prefs`: `lossless_links` (file key -> Song JSON), `lossless_misses` (file key -> when a lookup
 * found nothing) and `lossless_hidden` (song ids removed from Downloads by hand). Removing only hides: the listener's
 * file is never touched or deleted. Downloading a hidden song again unhides it.
 */
class LosslessSync(
    dataDir: File,
    private val local: LocalLibrary,
    private val settings: () -> AppSettings?,
    private val scope: CoroutineScope,
    private val ytm: YouTubeMusic? = null,
    private val mayFetch: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
    private var downloads: DesktopDownloads? = null,
    /** Settings' flow for kinds changes (optional; Offline passes its repository's flow). */
    private val settingsFlow: Flow<AppSettings>? = null,
    /** The files to scan (defaults to [LocalLibrary.tracks]; injectable for tests). */
    private val tracksOf: () -> List<LocalTrack> = { local.tracks.value },
) : AutoCloseable {
    private val prefsCtx = FilePrefsContext.shared(File(dataDir, "prefs"))
    private val links: SharedPreferences = prefsCtx.getSharedPreferences(LINKS, 0)
    private val misses: SharedPreferences = prefsCtx.getSharedPreferences(MISSES, 0)
    private val hiddenPrefs: SharedPreferences = prefsCtx.getSharedPreferences(HIDDEN, 0)

    private val _songs = MutableStateFlow<Map<String, SyncedLossless>>(emptyMap())
    /** Synced local lossless/lossy songs, by song id, with the file each plays from. Hidden ones are left out. */
    val songs: StateFlow<Map<String, SyncedLossless>> = _songs

    private val _hidden = MutableStateFlow(readHidden())
    /** Song ids hidden from Downloads by hand. */
    val hidden: StateFlow<Set<String>> = _hidden

    private val _working = MutableStateFlow(false)
    /** True while files are being looked up. */
    val working: StateFlow<Boolean> = _working

    private val mutex = Mutex()
    private var loop: Job? = null
    @Volatile private var started = false
    @Volatile private var lastTracks: List<LocalLossless.Track> = emptyList()
    /** Song id -> its matched local file (for [PlaySourceRule] choice and playback). */
    @Volatile var linked: Map<String, String> = emptyMap()
        private set
    /** The raw tracks matched to each song now (playback/quality label). */
    @Volatile var matchedTracks: Map<String, LocalLossless.Track> = emptyMap()
        private set

    /**
     * For tests (the phone's lookUpForTest): finds the song for a file instead of YouTube Music, and lets a sync look
     * files up while offline. Null in the app.
     */
    @Volatile var lookUpFor: (suspend (LocalLossless.Track) -> Song?)? = null

    /** For tests: delay between lookups (400 ms in the app, so YouTube Music isn't hammered). */
    internal var pauseMs: Long = 400L
    /** For tests: cap of lookups in one sync (the phone's MAX_LOOKUPS). */
    internal var maxLookups: Int = MAX_LOOKUPS

    private val read = HashMap<String, Pair<String, Song>>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    init {
        attachDownloads(downloads)
    }

    /** Hooks this sync into [DesktopDownloads], so its songs are listed and played as downloads. */
    fun attachDownloads(d: DesktopDownloads?) {
        downloads = d
        if (d != null) {
            d.losslessSync = this
            d.losslessProvider = { songs.value }
            d.refreshLossless()
        }
    }

    private fun readHidden(): Set<String> = hiddenPrefs.all.filter { (_, v) -> (v as? String)?.toBoolean() == true }.keys.toSet()

    private fun kinds(): OwnFiles.Kinds = settings()?.let { OwnFiles.kinds(it) } ?: OwnFiles.Kinds(false, false)

    /** Syncs now and whenever the local files or the settings' OwnFiles kinds change. */
    fun start() {
        if (started) return
        started = true
        loop = scope.launch(Dispatchers.IO) {
            // Files added/removed/changed: rescan after a short settle (the phone's syncSoon, shorter here).
            launch {
                local.tracks.drop(1).map { list -> list.map { it.path to it.modified }.hashCode() }.distinctUntilChanged()
                    .collect { delay(800); sync() }
            }
            if (settingsFlow != null) launch {
                settingsFlow.map { OwnFiles.kinds(it) }.distinctUntilChanged().drop(1).collect { sync() }
            }
            runCatching { sync() }
        }
    }

    /**
     * Rescans the local files and adds any new matches to Downloads. [lookUp] false reads and publishes only, with no
     * network asks (startup without a screen, or the hidden list changing).
     */
    suspend fun sync(lookUp: Boolean = true) = mutex.withLock {
        val k = kinds()
        val tracks = tracksOf().mapNotNull { lt ->
            val t = lt.forMatching
            when {
                t.lossy -> if (k.lossy && PlaySourceRule.beatsStream(t)) t else null
                k.lossless -> t
                else -> null
            }
        }
        // Files gone take their link/miss away, only for the kinds this scan looked at; a kind with no file at all is
        // more likely a card/folder away than everything gone, so nothing is removed for it (the phone's rule).
        val present = tracks.map { it.key }.toSet()
        val anyLossy = k.lossy && tracks.any { it.lossy }
        val anyLossless = k.lossless && tracks.any { !it.lossy }
        fun scanned(key: String) = if (OwnFiles.isOwnKey(key)) anyLossy else anyLossless
        links.all.keys.filter { it !in present && scanned(it) }.let { gone ->
            if (gone.isNotEmpty()) links.edit().apply { gone.forEach { remove(it) } }.apply()
        }
        misses.all.keys.filter { it !in present && scanned(it) }.let { gone ->
            if (gone.isNotEmpty()) misses.edit().apply { gone.forEach { remove(it) } }.apply()
        }
        publish(tracks)
        if (!k.any) {
            linked = emptyMap()
            matchedTracks = emptyMap()
            _songs.value = emptyMap()
            downloads?.refreshLossless()
            return@withLock
        }

        val useInjected = lookUpFor != null
        if (!lookUp || (!useInjected && (ytm == null || !mayFetch() || com.prism.music.data.OfflineMode.active))) return@withLock
        val tNow = now()
        val todo = tracks.filter { t ->
            val key = t.key
            !links.all.containsKey(key) && tNow - missOf(key) > (if (t.lossy) OwnFiles.MISS_RETRY_MS else 7 * 86_400_000L)
        }.take(maxLookups)
        if (todo.isEmpty()) return@withLock
        _working.value = true
        var found = 0
        var unanswered = 0
        try {
            for (t in todo) {
                currentCoroutineContext().ensureActive()
                val song = try {
                    lookUp(t).also { unanswered = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A failed lookup (network) is not an answer: the file isn't put off; stop after a few in a row.
                    if (e is IOException) {
                        if (++unanswered >= MAX_UNANSWERED) break
                        continue
                    }
                    null
                }
                val key = t.key
                if (song != null) {
                    links.edit().putString(key, json.encodeToString(Song.serializer(), song)).apply()
                    found++
                    if (found % 5 == 0) publish(tracks)
                } else {
                    misses.edit().putString(key, tNow.toString()).apply()
                }
                if (!useInjected && pauseMs > 0) delay(pauseMs)
            }
        } finally {
            _working.value = false
            publish(tracks)
        }
    }

    private fun missOf(key: String): Long = misses.getString(key, null)?.toLongOrNull() ?: 0L

    /** Publishes the synced songs from the links and [tracks]; hidden ones left out. */
    private fun publish(tracks: List<LocalLossless.Track>) = publishImpl(tracks)

    @Synchronized
    private fun publishImpl(tracks: List<LocalLossless.Track>) {
        lastTracks = tracks
        val byKey = tracks.associateBy { it.key }
        val out = LinkedHashMap<String, SyncedLossless>()
        val tracksFor = HashMap<String, LocalLossless.Track>()
        val all = links.all
        read.keys.retainAll(all.keys)
        for ((key, raw) in all) {
            val txt = raw as? String ?: continue
            val track = byKey[key] ?: continue
            val song = read[key]?.takeIf { it.first == txt }?.second
                ?: runCatching { json.decodeFromString(Song.serializer(), txt).also { read[key] = txt to it } }.getOrNull()
                ?: continue
            val had = out[song.id]
            if (had == null || PlaySourceRule.choose(listOf(tracksFor[song.id]!!, track)) !== tracksFor[song.id]) {
                out[song.id] = SyncedLossless(
                    song = song, path = track.uri, lossless = !track.lossy,
                    addedAt = if (track.modified > 0) track.modified * 1000L else now(), bytes = track.size,
                )
                tracksFor[song.id] = track
            }
        }
        linked = out.mapValues { it.value.path }
        matchedTracks = tracksFor
        _songs.value = out.filterKeys { it !in _hidden.value }
        downloads?.refreshLossless()
    }

    /** The YouTube Music song for a file, by the phone's rules (strict for own lossy files). */
    private suspend fun lookUp(t: LocalLossless.Track): Song? {
        lookUpFor?.let { return it(t) }
        val y = ytm ?: return null
        if (t.lossy) return lookUpOwn(t, y)
        val title = LocalLossless.norm(t.title).ifBlank { return null }
        val artist = LocalLossless.norm(t.artist.substringBefore(";").substringBefore(","))
        val results = y.search("${t.artist} ${t.title}".trim(), SearchFilter.SONGS).items
            .mapNotNull { (it as? SongItem)?.song }.filter { !it.isVideo }
        fun lengthOk(s: Song, slack: Int) = s.durationSec <= 0 || t.durationMs <= 0 || kotlin.math.abs(t.durationMs / 1000 - s.durationSec) <= slack
        fun titleOk(s: Song) = LocalLossless.norm(s.title).let { it == title || it.contains(title) || title.contains(it) }
        fun artistOk(s: Song) = artist.isBlank() || s.artists.any { a -> LocalLossless.norm(a.name).let { it.isNotBlank() && (it.contains(artist) || artist.contains(it)) } }
        return results.firstOrNull { titleOk(it) && artistOk(it) && lengthOk(it, 4) }
            ?: results.firstOrNull { titleOk(it) && lengthOk(it, 2) && t.durationMs > 0 && it.durationSec > 0 }
    }

    private suspend fun lookUpOwn(t: LocalLossless.Track, y: YouTubeMusic): Song? {
        val tags = OwnFiles.clean(t.title, t.artist)
        if (tags.artist.isBlank() || LocalLossless.norm(tags.title).isBlank() || t.durationMs <= 0) return null
        val results = y.search("${tags.artist} ${tags.title}".trim(), SearchFilter.SONGS).items
            .mapNotNull { (it as? SongItem)?.song }
        return pickOwn(t, results)
    }

    /** Takes songs out of Downloads; their files stay where they are (never deleted). */
    fun hide(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val target = ids.filter { it in _songs.value || it in linked }.toSet()
        if (target.isEmpty()) return
        val e = hiddenPrefs.edit()
        target.forEach { e.putString(it, "true") }
        e.apply()
        _hidden.value = readHidden()
        _songs.value = _songs.value - target
        downloads?.refreshLossless()
    }

    /**
     * Puts a hidden song back in Downloads. True if it has a local file linked to it (the phone's rule: downloading it
     * again just shows the file again).
     */
    fun unhide(id: String): Boolean {
        if (id !in _hidden.value || id !in linked) return false
        hiddenPrefs.edit().remove(id).apply()
        _hidden.value = readHidden()
        publishImpl(lastTracks)
        scope.launch(Dispatchers.IO) { runCatching { sync(lookUp = false) } }
        return true
    }

    /** Unhides every song hidden by hand (Settings/Downloads "Show local files in Downloads" or clear hidden). */
    fun clearHidden() {
        hiddenPrefs.edit().clear().apply()
        _hidden.value = readHidden()
        publishImpl(lastTracks)
    }

    /** Forgets all matched files and misses (the files are untouched; the next sync looks them up again). */
    fun clearLinks() {
        links.edit().clear().apply()
        misses.edit().clear().apply()
        read.clear()
        publishImpl(lastTracks)
    }

    /** Forgets only the "looked up, found nothing" notes, so the next sync asks YouTube Music again. */
    fun clearMisses() {
        misses.edit().clear().apply()
    }

    /** Rescans now (Settings/Downloads UI's "Scan your files again"). */
    suspend fun rescan(lookUp: Boolean = true) = sync(lookUp)

    override fun close() {
        loop?.cancel()
    }

    companion object {
        const val LINKS = "lossless_links"
        const val MISSES = "lossless_misses"
        const val HIDDEN = "lossless_hidden"
        /** Lookups per sync; a big library fills in over a few runs. */
        const val MAX_LOOKUPS = 300
        /** Lookups in a row without an answer before a sync stops asking. */
        const val MAX_UNANSWERED = 3

        /** Of a search's songs, the one your file [t] is, strictly ([OwnFiles.sameSong]); videos never. */
        fun pickOwn(t: LocalLossless.Track, results: List<Song>): Song? =
            results.firstOrNull { !it.isVideo && OwnFiles.sameSong(t.title, t.artist, t.durationMs, it) }
    }
}
