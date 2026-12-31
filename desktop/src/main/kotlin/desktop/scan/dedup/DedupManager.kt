package desktop.scan.dedup

import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupDatabase
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupScanner
import com.prism.music.data.dedup.DedupSettingsLogic
import com.prism.music.data.dedup.DedupStore
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Matcher
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.Relation
import com.prism.music.data.dedup.RelationSet
import com.prism.music.data.dedup.RelationSource
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.scan.ScanCheckpointStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The desktop coordinator: owns the persistent [DedupStore] and the (manual-only) [DedupScanner], keeps the current
 * groups and decisions in memory for the screens, and builds the filtered views for each scope.
 *
 * It never changes a song, a file, a playlist or the library. Everything it does is a view over those, plus its own
 * small database ([DesktopDedupDatabase], `<data dir>/prism_dedup.db`) of fingerprints and decisions.
 *
 * Differences from the phone manager are only its desktop sources ([DedupSources]): when the player wires
 * [DedupSources.playing] and [DedupSources.swapCurrent] (as Main does), a playing hidden version is swapped to its
 * group's representative just as on the phone. Without a player wired, playback swap stays off.
 */
class DedupManager(
    dataDir: File,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val sources: DedupSources,
    checkpoints: ScanCheckpointStore = ScanCheckpointStore(File(dataDir, "scan_checkpoints")),
    /** Test hook: replaces file decoding; the default uses the desktop decoders and DedupFingerprinter. */
    private val fingerprint: (suspend (DedupScanner.FileRef) -> AudioFingerprint)? = null,
    private val workers: Int = DedupScanner.fingerprintWorkers(),
    private val headroom: () -> Long = { DedupScanner.heapHeadroom() },
    private val now: () -> Long = System::currentTimeMillis,
    private val databaseOpener: (File) -> DedupDatabase = { DesktopDedupDatabase.open(it) },
    private val watchSources: Boolean = true,
    /** Watches the playing song for a hidden version and swaps it for the representative when a player is wired. */
    private val watchPlaying: Boolean = true,
) : DedupController {
    private val db: DedupDatabase = databaseOpener(DesktopDedupDatabase.fileIn(dataDir))
    val store = DedupStore(db.dao())
    @Volatile private var closed = false
    private var autoSwapJob: Job? = null

    private val _relations = MutableStateFlow<List<Relation>>(emptyList())
    override val groups: StateFlow<List<Grouping.Group>> get() = _groups
    private val _groups = MutableStateFlow<List<Grouping.Group>>(emptyList())
    override val suggestions: StateFlow<List<Relation>> get() = _suggestions
    private val _suggestions = MutableStateFlow<List<Relation>>(emptyList())
    override val pins: StateFlow<Set<String>> get() = _pins
    private val _pins = MutableStateFlow<Set<String>>(emptySet())
    override val exclusions: StateFlow<Set<String>> get() = _exclusions
    private val _exclusions = MutableStateFlow<Set<String>>(emptySet())
    override val failedCount: StateFlow<Int> get() = _failedCount
    private val _failedCount = MutableStateFlow(0)

    /**
     * Held while the stored statements are read, changed and written back. The scan's workers flag changed files at the
     * same time, and a person can edit a group meanwhile: without it, one write would put back a set read before
     * another's change, and that change would be lost.
     */
    private val relationsLock = Mutex()
    private val refreshLock = Mutex()

    val scanner = DedupScanner(
        scope,
        store,
        { sources.files() },
        { ref -> fingerprintRef(ref) },
        onAutomatic = { fresh ->
            relationsLock.withLock {
                val set = store.relationSet()
                set.replaceAuto(fresh)
                store.saveRelations(set)
            }
            refresh()
        },
        onFileChanged = { ref ->
            // Manual decisions are kept, but flagged: a person should re-listen to a pair whose file changed.
            relationsLock.withLock {
                val set = store.relationSet()
                set.markChanged(ref.songId, now())
                store.saveRelations(set)
            }
        },
        workers = workers,
        headroom = headroom,
        checkpoints = checkpoints,
        checkpointKind = ScanCheckpointStore.DEDUP,
        fingerprintCancellable = { ref, cancelled -> fingerprintRef(ref, cancelled) },
    )

    override val running: StateFlow<Boolean> get() = scanner.running
    override val progress: StateFlow<Pair<Int, Int>?> get() = scanner.progress
    override val indexOutdated: StateFlow<Boolean> get() = scanner.indexOutdated

    init {
        scope.launch(Dispatchers.IO) { runCatching { refresh() } }
        if (watchSources) {
            val changes = sources.changes
            if (changes != null) scope.launch(Dispatchers.IO) {
                changes.collectLatest { runCatching { refresh() } }
            }
        }
        // If the version that was playing becomes hidden (a scan grouped it, a page turned hiding on, or a pin moved),
        // play the group's representative in its place, keeping the queue and the position in the song.
        if (watchPlaying) {
            val playing = sources.playing
            if (playing != null) {
                autoSwapJob = scope.launchDedupAutoSwap(
                    playing = playing,
                    groups = _groups,
                    settings = settings.flow,
                    candidatesFor = { ids -> candidatesFor(ids) },
                    resolve = { active, targetId ->
                        knownSongs()[targetId] ?: songsById(listOf(targetId))[targetId] ?: active.copy(id = targetId)
                    },
                    swap = { song -> !closed && runCatching { sources.swapCurrent(song) }.getOrDefault(false) },
                    isClosed = { closed },
                )
            }
        }
    }

    /** Folds the dedup database's write-ahead log into its main file (for backups). */
    fun checkpoint() {
        if (closed) return
        runCatching { DesktopDedupDatabase.checkpoint(db) }
    }

    /** Reloads the persisted decisions and recomputes groups. Called after a scan, after every manual edit and by UI. */
    override suspend fun refresh(): Unit = refreshLock.withLock {
        withContext(Dispatchers.IO) {
            runCatching { sources.prepare() }
            // Also refreshes the "new files since the last scan" hint, without fingerprinting anything.
            try { scanner.pending() } catch (_: Exception) { Unit }
            val set = store.relationSet()
            _relations.value = set.all()
            _pins.value = store.pins()
            _exclusions.value = store.exclusions()
            _failedCount.value = runCatching { store.failedCount() }.getOrDefault(0)
            // "Play a different version" is an existing, manually chosen alternative-version relationship. It overrides
            // the fingerprint thresholds: a person who picked B for A has already said they belong together.
            val picked = sources.picks().mapNotNull { (songId, pickId) ->
                if (songId == pickId || set.hasPair(songId, pickId)) null
                else Relation(songId, pickId, RelationSource.MANUAL, at = 0L)
            }
            val statements = set.all() + picked
            val ids = (statements.flatMap { listOf(it.a, it.b) } + sources.files().map { it.songId }).toSet()
            val result = Grouping.build(ids, statements)
            _groups.value = result.groups
            _suggestions.value = result.suggestions
        }
    }

    private suspend fun fingerprintRef(ref: DedupScanner.FileRef): AudioFingerprint =
        fingerprintRef(ref) { !scanner.running.value }

    private suspend fun fingerprintRef(ref: DedupScanner.FileRef, cancelled: () -> Boolean): AudioFingerprint = withContext(Dispatchers.IO) {
        val injected = fingerprint
        if (injected != null) return@withContext injected(ref)
        if (ref.uri.isBlank()) error("the audio file is missing")
        DedupScanner.atNormalPriority {
            DedupFingerprinter.of(File(ref.uri), ref.durationMs, cancelled)
        }
    }

    override fun start(owner: String?, runId: String?) = scanner.start(owner, runId)

    override fun stop(expectedRunId: String?, requireMatch: Boolean) = scanner.stop(expectedRunId, requireMatch)

    override fun restoreInterrupted(expectedOwner: String?, expectedRunId: String?): Boolean =
        scanner.restoreInterrupted(expectedOwner, expectedRunId)

    /** Whether a scope is currently deduplicated: its override, or the global default when it inherits. */
    override fun enabled(scope: DedupScope): Boolean {
        val s = settings.current
        return DedupSettingsLogic.enabled(scope, s.behavior.dedup.enabled, DedupSettingsLogic.parse(s.behavior.dedup.overrides))
    }

    /** Stores this page's own hiding choice for [scope] in the shared settings (`dedup_overrides`). */
    override fun setOverride(scope: DedupScope, value: Boolean?) {
        settings.setDedupOverride(scope, value)
    }

    /** The filtered view of a collection, built from its current groups and the songs it displays. */
    override fun views(scope: DedupScope, candidates: List<Candidate>): DedupViews =
        DedupViews(_groups.value, candidates, enabled(scope))

    /** Candidate metadata for one list of songs, with the listener's pinned and picked versions marked. */
    override fun candidates(songs: List<Song>): List<Candidate> {
        val pinned = _pins.value
        val picks = sources.picks()
        return songs.map { s ->
            val pick = picks[s.id]
            Candidate(
                id = s.id,
                isVideo = s.isVideo,
                quality = qualityFor(s.id, s, pick),
                pinned = s.id in pinned,
                manuallyPreferred = pick != null,
            )
        }
    }

    /** Songs currently known to the app, for labels and for choosing between a group's versions. */
    override fun knownSongs(): Map<String, Song> = sources.knownSongs().associateBy { it.id }

    override val relations: StateFlow<List<Relation>> get() = _relations

    /** Candidate metadata for every version of a group, including ones the current screen doesn't display. */
    override fun candidatesFor(ids: Collection<String>): List<Candidate> {
        val known = knownSongs()
        val pinned = _pins.value
        val picks = sources.picks()
        return ids.map { id ->
            val song = known[id]
            val pick = picks[id]
            Candidate(
                id = id,
                isVideo = song?.isVideo ?: false,
                quality = qualityFor(id, song, pick),
                pinned = id in pinned,
                manuallyPreferred = pick != null,
            )
        }
    }

    override fun representative(members: Set<String>): String? =
        if (members.isEmpty()) null else Representative.select(candidatesFor(members), members)

    override suspend fun songsById(ids: List<String>): Map<String, Song> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyMap()
        runCatching { sources.songsById(ids) }.getOrDefault(emptyList()).associateBy { it.id }
    }

    /** Quality of the version that actually plays: the matched file when there is one, otherwise unknown. */
    override fun qualityOf(id: String): Quality = qualityFor(id, knownSongs()[id], sources.picks()[id])

    private fun qualityFor(id: String, song: Song?, pick: String?): Quality {
        val info = sources.fileInfo(pick?.takeIf { it.isNotBlank() } ?: id) ?: sources.fileInfo(id)
        if (info != null) return info.quality
        return if (song?.isLocal == true) Quality.of("MP3", 0, 0, 0) else Quality()
    }

    override fun fileInfo(id: String): DedupFileInfo? = sources.fileInfo(id)

    override fun fileKey(songId: String): String? = sources.fileKey(songId)

    override val canCompare: Boolean get() = sources.canPlay

    override fun comparePair(a: Song, b: Song): Boolean {
        if (!sources.canPlay) return false
        return runCatching {
            sources.play(listOf(a, b))
            true
        }.getOrDefault(false)
    }

    // ---- Manual edits: every one persists as an individual pairwise statement or pin. ----

    private suspend fun edit(block: (RelationSet) -> Unit) = withContext(Dispatchers.IO) {
        relationsLock.withLock {
            val set = store.relationSet()
            block(set)
            store.saveRelations(set)
        }
        refresh()
    }

    override suspend fun confirm(a: String, b: String) = edit { it.confirm(a, b, Matcher.HIGH_MIN_VOTES.toDouble(), now()) }

    override suspend fun addManual(a: String, b: String) = edit { it.addManual(a, b, now()) }

    /** Permanently separates two songs; no scan or manual merge may put them together again. */
    override suspend fun separate(a: String, b: String) = edit { it.separate(a, b, now()) }

    override suspend fun undoSeparation(a: String, b: String) = edit { it.undoSeparation(a, b) }

    /** Removes one person's membership but leaves automatic relationships alone. */
    override suspend fun removeMembership(a: String, b: String) = edit { it.removeManualMembership(a, b) }

    override suspend fun mergeGroups(a: Collection<String>, b: Collection<String>) = edit { it.mergeGroups(a, b, now()) }

    override suspend fun move(id: String, from: Collection<String>, to: Collection<String>) = edit { it.move(id, from, to, now()) }

    override suspend fun setPin(songId: String, on: Boolean) = withContext(Dispatchers.IO) {
        store.setPin(songId, on, now())
        refresh()
    }

    override suspend fun setExclusion(key: String, on: Boolean) = withContext(Dispatchers.IO) {
        store.setExclusion(key, on, "listener's choice", now())
        refresh()
    }

    override fun close() {
        if (closed) return
        closed = true
        autoSwapJob?.cancel()
        autoSwapJob = null
        runCatching { scanner.stop() }
        checkpoint()
        runCatching { sources.close() }
        runCatching { db.close() }
    }
}
