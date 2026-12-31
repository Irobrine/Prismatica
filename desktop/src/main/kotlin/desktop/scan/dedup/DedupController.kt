package desktop.scan.dedup

import androidx.compose.runtime.staticCompositionLocalOf
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.Relation
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.StateFlow

/**
 * What the settings page and the duplicate-songs sheet see of the dedup manager: its groups and live scan state,
 * manual decisions, candidates and quality. [DedupManager] is the implementation; Main provides it through [LocalDedup].
 */
interface DedupController {
    val groups: StateFlow<List<Grouping.Group>>
    val suggestions: StateFlow<List<Relation>>
    val pins: StateFlow<Set<String>>
    val relations: StateFlow<List<Relation>>
    /** Whether Compare can play the two versions (a player is wired). */
    val canCompare: Boolean get() = false
    val exclusions: StateFlow<Set<String>>
    val running: StateFlow<Boolean>
    val progress: StateFlow<Pair<Int, Int>?>
    val indexOutdated: StateFlow<Boolean>
    val failedCount: StateFlow<Int>

    /** Starts the manual scan walk, or resumes a stopped one. */
    fun start(owner: String? = null, runId: String? = null)

    /** Stops the walk, keeping its count and set for the next press. */
    fun stop(expectedRunId: String? = null, requireMatch: Boolean = false)

    /** Resumes a walk left RUNNING by a closed app (only with the expected owner/run when given). */
    fun restoreInterrupted(expectedOwner: String? = null, expectedRunId: String? = null): Boolean

    /** Reloads persisted decisions/sources and recomputes groups and suggestions. */
    suspend fun refresh()

    /** Rebuilds the manager's view from persistence and sources (the same work as [refresh]). */
    suspend fun rebuild() = refresh()

    suspend fun confirm(a: String, b: String)
    suspend fun addManual(a: String, b: String)
    suspend fun separate(a: String, b: String)
    suspend fun undoSeparation(a: String, b: String)
    suspend fun removeMembership(a: String, b: String)
    suspend fun mergeGroups(a: Collection<String>, b: Collection<String>)
    suspend fun move(id: String, from: Collection<String>, to: Collection<String>)
    suspend fun setPin(songId: String, on: Boolean)
    suspend fun setExclusion(key: String, on: Boolean)

    /** Whether hiding is on for [scope] (its override, or the global default). */
    fun enabled(scope: DedupScope): Boolean

    /**
     * Stores this page's own hiding choice for [scope]: true hides here, false shows every version here, and null makes
     * it inherit the global default again. A default no-op keeps simple test fakes source-compatible.
     */
    fun setOverride(scope: DedupScope, value: Boolean?) {}

    /** The filtered view of a collection with the current groups and decisions. */
    fun views(scope: DedupScope, candidates: List<Candidate>): DedupViews

    /** Candidate metadata for one list of songs, marking pins and version picks. */
    fun candidates(songs: List<Song>): List<Candidate>

    /** Candidates for every version of a group, including ones not on the current screen. */
    fun candidatesFor(ids: Collection<String>): List<Candidate>

    /** The representative of [members], using the same pin/preference/audio/quality order as playback. */
    fun representative(members: Set<String>): String?

    /** Known songs for labels (may include liked/local/downloads/queue/playlists). */
    fun knownSongs(): Map<String, Song>

    /** Labels for the given song ids, querying the database for ids not in memory. */
    suspend fun songsById(ids: List<String>): Map<String, Song>

    /** File/duration/size/quality of one version, or null when it has no local/downloaded file. */
    fun fileInfo(id: String): DedupFileInfo?

    /** The dedup cache/exclusion key of a song's file, or null when it has none. */
    fun fileKey(songId: String): String?

    /** Sound quality of one version (unknown values are 0). */
    fun qualityOf(id: String): Quality

    /** Plays the two versions for Compare; false when this app has no player wired (hide the button). */
    fun comparePair(a: Song, b: Song): Boolean

    /** Releases the dedup database; the app calls this at exit. */
    fun close()
}

/** Main provides the live dedup manager here; null in a test or a run without one (the Scans group says so). */
val LocalDedup = staticCompositionLocalOf<DedupController?> { null }
