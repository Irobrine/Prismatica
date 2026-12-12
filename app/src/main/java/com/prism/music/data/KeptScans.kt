package com.prism.music.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.prism.music.AppContainer
import com.prism.music.playback.FullScanService
import com.prism.music.ui.screens.settings.MeasureScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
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
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Which of the four sets of songs ([MeasureScope]) "Scan a set of songs" has left with nothing to scan, and the set's
 * songs at that moment (the snapshot): what Settings → Scans → Keep sets scanned keeps up with ([KeepSetsScanned]).
 *
 * A set is marked when the picker says "Nothing left to scan" for it, or when a scan of it goes through every step, and
 * that whether or not the switch is on: turned on later, it already knows which sets were scanned through. A keep-up
 * then adds the songs it went through ([keptUp]), and songs that left the set are let go ([prune]), so the snapshot is
 * always "the set's songs that have been seen to".
 *
 * Kept in their own preferences ("kept_scans", the backup's Scan results): one switch and one list of ids per set. The
 * Library can be several thousand ids, so each set's list is read only when asked for.
 */
class KeptScans(private val prefs: SharedPreferences) {
    private val _marked = MutableStateFlow(MeasureScope.entries.filter { prefs.getBoolean(markedKey(it), false) }.toSet())
    /** The sets scanned through, which the picker says are kept scanned (with the switch on). */
    val marked: StateFlow<Set<MeasureScope>> = _marked

    fun isMarked(set: MeasureScope): Boolean = set in _marked.value

    /** [set]'s songs when it was last seen to: scanned through, or kept up. Empty for a set never marked. */
    fun snapshot(set: MeasureScope): Set<String> = prefs.getStringSet(idsKey(set), null)?.toHashSet() ?: emptySet()

    /** Marks [set] as scanned through, with [ids] its songs then (in place of any snapshot it had). */
    fun mark(set: MeasureScope, ids: Collection<String>) = synchronized(this) {
        prefs.edit().putBoolean(markedKey(set), true).putStringSet(idsKey(set), ids.toHashSet()).apply()
        _marked.value = _marked.value + set
    }

    /** Adds [ids], the new songs a keep-up went through, to [set]'s snapshot; nothing for a set not marked. */
    fun keptUp(set: MeasureScope, ids: Collection<String>) = synchronized(this) {
        if (!isMarked(set) || ids.isEmpty()) return@synchronized
        prefs.edit().putStringSet(idsKey(set), snapshot(set) + ids).apply()
    }

    /**
     * Lets go of the snapshot's songs no longer in [set] ([current], its songs now), so one that leaves and comes back is
     * new again. Nothing when [current] is empty: a set not read yet (the phone's files at launch) mustn't empty it.
     */
    fun prune(set: MeasureScope, current: Collection<String>) = synchronized(this) {
        if (!isMarked(set) || current.isEmpty()) return@synchronized
        val had = snapshot(set)
        val kept = pruned(had, current)
        if (kept.size != had.size) prefs.edit().putStringSet(idsKey(set), kept).apply()
    }

    companion object {
        /** The preferences file (the backup's Scan results part). */
        const val PREFS = "kept_scans"

        private fun markedKey(set: MeasureScope) = "marked_" + set.name
        private fun idsKey(set: MeasureScope) = "ids_" + set.name

        /** The songs of [current] not in [snapshot], in [current]'s order, each once: what a keep-up scans. */
        fun newSongs(current: Collection<String>, snapshot: Set<String>): List<String> =
            current.asSequence().filter { it !in snapshot }.distinct().toList()

        /** [snapshot] less the songs no longer in [current]. */
        fun pruned(snapshot: Set<String>, current: Collection<String>): Set<String> {
            val now = current as? Set<String> ?: current.toHashSet()
            return snapshot.filterTo(HashSet()) { it in now }
        }
    }
}

/**
 * Settings → Scans → Keep sets scanned: once a set has reached "Nothing left to scan" ([KeptScans]), the songs that join
 * it later are scanned soon after, by a keep-up ([FullScan.keepUp]) over only them.
 *
 * Nothing is watched while the switch is off or no set is marked. Otherwise a change to any set (a download finished, a
 * file found on the phone, a like, a play, which is what brings a song into the Library) is waited on for
 * [SETTLE_MS], so a burst of them is one look; Prism coming back on screen and its start are looked at the same way
 * (the Library has no signal of its own for a song tagged). A look works out each marked set's new songs, and a set with
 * none runs nothing.
 *
 * A keep-up starts only when nothing stands in the way, and waits otherwise: Prism on screen (its foreground service
 * can't be started from the background), online (its network steps would be skipped), and no scan of the listener's
 * under way or stopped part-way (theirs come first). Sets with non-downloaded streams (Library, Liked) wait for an
 * unmetered network unless mobile-data scanning is allowed. One set at a time.
 */
class KeepSetsScanned(private val c: AppContainer, private val scope: CoroutineScope) {
    @OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun watch() {
        scope.launch {
            combine(c.settings.flow.map { it.behavior.keepSetsScanned }, c.keptScans.marked) { on, marked -> on && marked.isNotEmpty() }
                .distinctUntilChanged()
                .collectLatest { watching ->
                    if (!watching) {
                        // Turned off: a keep-up under way stops too (the listener's own scans are left alone).
                        if (c.fullScan.keepingUp) c.fullScan.stop()
                        return@collectLatest
                    }
                    // The start counts as a change: what joined while Prism was closed is looked at too. A change while
                    // a look waits starts it over, with the sets as they are now.
                    merge(changes(), flowOf(Unit)).debounce(SETTLE_MS).collectLatest { keepUp() }
                }
        }
    }

    /** Every signal that a set's songs may have changed, or that the network/setting now allows scanning streams. */
    private fun changes() = merge(
        c.downloads.downloads.map { all -> all.filterValues { it.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED }.keys }
            .distinctUntilChanged().drop(1).map { },
        c.localMusic.tracks.map { tracks -> tracks.map { it.song.id } }.distinctUntilChanged().drop(1).map { },
        c.library.likedIds.drop(1).map { },
        // A play makes a song part of the Library; the latest played song changes with it.
        c.db.songs().recentFlow(1).map { it.firstOrNull()?.id }.distinctUntilChanged().drop(1).map { },
        c.visible.drop(1).filter { it }.map { },
        c.network.metered.drop(1).filter { !it }.map { },
        c.settings.flow.map { it.mixTempoOnCellular }.distinctUntilChanged().drop(1).filter { it }.map { },
        chargingFlow().distinctUntilChanged().drop(1).filter { it }.map { },
    )

    private fun isCharging(): Boolean = runCatching {
        val battery = c.app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }.getOrDefault(false)

    private fun isPowerSave(): Boolean = runCatching {
        c.app.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
    }.getOrDefault(false)

    private fun chargingFlow(): Flow<Boolean> = callbackFlow {
        trySend(isCharging())
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> trySend(true)
                    Intent.ACTION_POWER_DISCONNECTED -> trySend(false)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(c.app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        }.getOrDefault(false)
        awaitClose {
            if (registered) runCatching { c.app.unregisterReceiver(receiver) }
        }
    }

    /**
     * Local sets (Downloaded, On this phone) can always be analysed/measured without fetching streams; Library and
     * Liked songs wait for Wi-Fi unless mobile-data scanning is enabled.
     */
    private fun canScanOnCurrentNetwork(set: MeasureScope): Boolean =
        set == MeasureScope.DOWNLOADED || set == MeasureScope.PHONE ||
            c.analyseSongs.network(c.settings.current.mixTempoOnCellular)

    /** Each marked set's new songs, each through a keep-up of its own once nothing stands in the way. */
    private suspend fun keepUp() {
        sets@ for (set in MeasureScope.entries) {
            if (!c.settings.current.behavior.keepSetsScanned) return
            if (!c.keptScans.isMarked(set)) continue
            if (!canScanOnCurrentNetwork(set)) continue
            // Waited for before the set is read, not after: each change used to read every marked set (the whole
            // library's songs, every download) out of sight, only to wait for the moment anyway, by when a later
            // change had started it over.
            waitForReady()
            if (!c.settings.current.behavior.keepSetsScanned) return
            if (!canScanOnCurrentNetwork(set)) continue
            val new = newSongsOf(set) ?: continue
            if (new.isEmpty()) continue
            // Started once nothing stands in the way; refused when something slipped in between, then tried again.
            while (true) {
                if (c.fullScan.keepUp(set, new)) {
                    FullScanService.start(c.app)
                    break
                }
                delay(RETRY_MS)
                waitForReady()
                if (!c.settings.current.behavior.keepSetsScanned) return
                if (!canScanOnCurrentNetwork(set)) continue@sets
            }
            // One set at a time: the next waits for this one's end (finished, stopped or given up).
            // Stop an automatic keep-up if the app stays off-screen on battery past a short grace so it doesn't hold
            // prism:fullscan and burn CPU in the background while unplugged.
            coroutineScope {
                val batteryGuard = launch {
                    combine(c.visible, chargingFlow()) { vis, chg -> vis || chg }
                        .distinctUntilChanged()
                        .collectLatest { allowed ->
                            if (!allowed) {
                                delay(BACKGROUND_BATTERY_GRACE_MS)
                                if (c.fullScan.keepingUp && !c.visible.value && !isCharging()) {
                                    c.fullScan.stop()
                                }
                            }
                        }
                }
                try {
                    c.fullScan.running.first { !it }
                } finally {
                    batteryGuard.cancel()
                }
            }
        }
    }

    /** [set]'s songs not in its snapshot, after letting go of those that left it; null while the set can't be read. */
    private suspend fun newSongsOf(set: MeasureScope): List<String>? {
        // The phone's files are read a while after the start: until then the set looks empty.
        if (set == MeasureScope.PHONE && withTimeoutOrNull(PHONE_WAIT_MS) { c.localMusic.scanned.first { it } } == null) return null
        val ids = runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { set.ids(c) } }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull() ?: return null
        c.keptScans.prune(set, ids)
        return KeptScans.newSongs(ids, c.keptScans.snapshot(set))
    }

    /** Returns once Prism is on screen and online, and no scan is under way or stopped part-way. */
    private suspend fun waitForReady() {
        while (true) {
            c.visible.first { it }
            c.network.online.first { it }
            if (c.fullScan.state.value == null && !c.fullScan.running.value && !c.fullScan.listenerBusy() &&
                c.visible.value && c.network.isOnline() && (isCharging() || !isPowerSave())
            ) return
            delay(RETRY_MS)
        }
    }

    private companion object {
        /** How long a set's songs are left to settle after a change before they're looked at. */
        const val SETTLE_MS = 2 * 60_000L
        /** How often a keep-up waiting on music, a scan or a refusal looks again. */
        const val RETRY_MS = 30_000L
        const val PHONE_WAIT_MS = 60_000L
        /** Grace before stopping an automatic keep-up that went off-screen while unplugged on battery. */
        const val BACKGROUND_BATTERY_GRACE_MS = 30_000L
    }
}
