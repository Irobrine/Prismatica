package desktop.scan

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Settings -> Scans -> Keep sets scanned: once a set has reached "Nothing left to scan" ([KeptScans]), the songs that
 * join it later are scanned soon after, by a keep-up ([FullScan.keepUp]) over only them.
 *
 * Desktop adaptation of the phone's `KeepSetsScanned` (data/KeptScans.kt). Nothing is watched while the switch is off
 * or no set is marked. Otherwise a change to any set (a download finished, a file found in the music folders, a like, a
 * play, which is what brings a song into the Library) is waited on for [settleMs], so a burst of them is one look;
 * Prism coming back on screen and its start are looked at the same way. A look works out each marked set's new songs,
 * and a set with none runs nothing.
 *
 * A keep-up starts only when nothing stands in the way, and waits otherwise: Prism on screen, online (its network steps
 * would be skipped), and no scan of the listener's under way or stopped part-way (theirs come first). Sets with
 * non-downloaded streams (Library, Liked) wait until online. One set at a time. Android battery/charging and mobile-data
 * receivers have no equivalent on a computer and are left out; the desktop's gentle walks throttle while music plays
 * through [ScanWorld.playing].
 */
class KeepSetsScanned(
    private val world: ScanWorld,
    private val scope: CoroutineScope,
    private val settleMs: Long = SETTLE_MS,
    private val retryMs: Long = RETRY_MS,
    private val phoneWaitMs: Long = PHONE_WAIT_MS,
) {
    @Volatile private var activeSet: MeasureScope? = null

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    fun watch() {
        scope.launch {
            combine(world.settings.flow.map { it.behavior.keepSetsScanned }, world.keptScans.marked) { on, marked ->
                on && marked.isNotEmpty()
            }
                .distinctUntilChanged()
                .collectLatest { watching ->
                    if (!watching) {
                        // Turned off: a keep-up under way stops too (the listener's own scans are left alone).
                        if (world.fullScan.keepingUp) world.fullScan.stop()
                        return@collectLatest
                    }
                    // The start counts as a change: what joined while Prism was closed is looked at too. A change while
                    // a look waits starts it over, with the sets as they are now.
                    merge(changes(), flowOf(Unit)).debounce(settleMs).collectLatest { keepUp() }
                }
        }
    }

    /** Every signal that a set's songs may have changed, or that the network now allows scanning streams. */
    private fun changes(): Flow<Unit> = merge(
        world.downloadedIds.distinctUntilChanged().drop(1).map { },
        world.localTracks.map { tracks -> tracks.map { it.song.id } }.distinctUntilChanged().drop(1).map { },
        world.likedIds.drop(1).map { },
        // A play makes a song part of the Library; the latest played song changes with it.
        world.recentPlay.distinctUntilChanged().drop(1).map { },
        world.visible.drop(1).filter { it }.map { },
        world.onlineFlow.distinctUntilChanged().drop(1).filter { it }.map { },
    )

    /**
     * Local sets (Downloaded, On this computer) can always be analysed/measured without fetching streams; Library and
     * Liked songs wait for the network: a desktop is never metered, so online is enough.
     */
    private fun canScanOnCurrentNetwork(set: MeasureScope): Boolean =
        set == MeasureScope.DOWNLOADED || set == MeasureScope.PHONE || world.online()

    /** Each marked set's new songs, each through a keep-up of its own once nothing stands in the way. */
    internal suspend fun keepUp() {
        sets@ for (set in MeasureScope.entries) {
            if (!world.settings.current.behavior.keepSetsScanned) return
            if (!world.keptScans.isMarked(set)) continue
            if (!canScanOnCurrentNetwork(set)) continue
            // Waited for before the set is read, not after: each change used to read every marked set out of sight, only
            // to wait for the moment anyway, by when a later change had started it over.
            waitForReady()
            if (!world.settings.current.behavior.keepSetsScanned) return
            if (!canScanOnCurrentNetwork(set)) continue
            val new = newSongsOf(set) ?: continue
            if (new.isEmpty()) continue
            // Started once nothing stands in the way; refused when something slipped in between, then tried again.
            while (true) {
                if (world.fullScan.keepUp(set, new)) {
                    activeSet = set
                    break
                }
                delay(retryMs)
                waitForReady()
                if (!world.settings.current.behavior.keepSetsScanned) return
                if (!canScanOnCurrentNetwork(set)) continue@sets
            }
            // One set at a time: the next waits for this one's end (finished, stopped or given up).
            try {
                world.fullScan.running.first { !it }
            } finally {
                activeSet = null
            }
        }
    }

    /** [set]'s songs not in its snapshot, after letting go of those that left it; null while the set can't be read. */
    private suspend fun newSongsOf(set: MeasureScope): List<String>? {
        // The computer's files may not be read yet: make sure the folder index is read first.
        if (set == MeasureScope.PHONE) withTimeoutOrNull(phoneWaitMs) { world.ensureLocal() }
        val ids = runCatching { withContext(Dispatchers.IO) { world.ids(set) } }
            .onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return null
        world.keptScans.prune(set, ids)
        return KeptScans.newSongs(ids, world.keptScans.snapshot(set))
    }

    /** Returns once Prism is on screen and online, and no scan is under way or stopped part-way. */
    private suspend fun waitForReady() {
        while (true) {
            world.visible.first { it }
            world.onlineFlow.first { it }
            if (world.fullScan.state.value == null && !world.fullScan.running.value && !world.fullScan.listenerBusy() &&
                world.visible.value && world.online()
            ) return
            delay(retryMs)
        }
    }

    companion object {
        /** How long a set's songs are left to settle after a change before they're looked at. */
        const val SETTLE_MS = 2 * 60_000L
        /** How often a keep-up waiting on music, a scan or a refusal looks again. */
        const val RETRY_MS = 30_000L
        const val PHONE_WAIT_MS = 60_000L
    }
}
