package com.prism.music.playback

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.container
import com.prism.music.data.FullScan
import com.prism.music.data.Notifications
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanRestoreCoordinator
import com.prism.music.tr
import com.prism.music.ui.screens.settings.SettingsPageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps Settings' "Scan a set of songs" ([FullScan]) going with Prism out of sight, the way [MeasureService] keeps a
 * measuring walk going: one foreground service and one wake lock for the whole chain, so a step that starts with the
 * screen off isn't a service Android refuses to start from the background. Its notification says the step and that
 * step's count, with a Stop; when the scan ends, finished or stopped, the service goes with it.
 */
class FullScanService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private var batteryGuard: Job? = null
    @Volatile private var stopRequested = false
    @Volatile private var stopRunId: String? = null
    private var wake: android.os.PowerManager.WakeLock? = null
    /** When [wake] was last taken (elapsed realtime): see [keepAwake]. */
    private var wakeAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val c: AppContainer = applicationContext.container
        createChannel()
        wake = getSystemService(android.os.PowerManager::class.java)
            ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "prism:fullscan")
            ?.apply { setReferenceCounted(false) }
        keepAwake()
        startForeground(ID, notification(c.fullScan.state.value))
        scope.launch {
            if (!ScanRestoreCoordinator.restoreKind(applicationContext, ScanCheckpointStore.FULL_SCAN, startService = false)) {
                stopSelf()
                return@launch
            }
            if (stopRequested) {
                ScanRestoreCoordinator.stopKind(applicationContext, ScanCheckpointStore.FULL_SCAN, stopRunId)
                stopSelf()
                return@launch
            }
            watcher = scope.launch {
                var lastNotifiedAt = 0L
                var lastStep: FullScan.Step? = null
                combine(c.fullScan.running, c.fullScan.state) { running, state -> running to state }
                    .collect { (running, state) ->
                        if (!running) {
                            stopSelf()
                            return@collect
                        }
                        keepAwake()
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (state?.step != lastStep || now - lastNotifiedAt >= NOTIFY_MIN_GAP_MS) {
                            lastStep = state?.step
                            lastNotifiedAt = now
                            NotificationManagerCompat.from(this@FullScanService).notify(ID, notification(state))
                        }
                    }
            }
            // Keep-up scans (whether started by KeepSetsScanned or restored after process death) must never hold
            // this foreground service or prism:fullscan indefinitely off-screen on battery.
            batteryGuard = scope.launch {
                combine(c.fullScan.running, c.visible, chargingFlow()) { running, vis, chg ->
                    running && c.fullScan.keepingUp && !vis && !chg
                }.distinctUntilChanged().collectLatest { shouldStop ->
                    if (shouldStop) {
                        delay(KEEP_UP_BG_GRACE_MS)
                        if (c.fullScan.keepingUp && !c.visible.value && !isCharging()) {
                            c.fullScan.stop()
                        }
                    }
                }
            }
        }
    }

    private fun isCharging(): Boolean = runCatching {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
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
            ContextCompat.registerReceiver(this@FullScanService, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        }.getOrDefault(false)
        awaitClose {
            if (registered) runCatching { unregisterReceiver(receiver) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRunId = ScanRestoreCoordinator.requestStop(applicationContext, ScanCheckpointStore.FULL_SCAN)
            stopRequested = true
            scope.launch { ScanRestoreCoordinator.stopKind(applicationContext, ScanCheckpointStore.FULL_SCAN, stopRunId) }
        }
        return if (applicationContext.container.fullScan.keepingUp) START_NOT_STICKY else START_STICKY
    }

    /**
     * The wake lock is taken for [WAKE_MS] at a time and taken again as the walk reports progress, so a long walk keeps
     * it while one that has stopped moving (or a service left behind) can't keep the phone awake for good.
     */
    private fun keepAwake() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (wakeAt != 0L && now - wakeAt < WAKE_RENEW_MS) return
        wakeAt = now
        wake?.let { runCatching { it.acquire(WAKE_MS) } }
    }

    override fun onDestroy() {
        batteryGuard?.cancel()
        watcher?.cancel()
        scope.cancel()
        wake?.let { runCatching { if (it.isHeld) it.release() } }
        wake = null
        super.onDestroy()
    }

    /**
     * A keep-up's (Keep sets scanned) goes in a category of its own, so the listener can quiet or hide Prism's own scans
     * and still see the ones they start. Asked of the scan too: a keep-up's first state is set a moment after it starts.
     */
    private fun notification(state: FullScan.State?): Notification {
        val keepUp = state?.keepUp ?: applicationContext.container.fullScan.keepingUp
        return NotificationCompat.Builder(this, if (keepUp) KEEP_UP_CHANNEL else CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr(if (keepUp) R.string.keep_sets_scanned else R.string.full_scan))
            .setContentText(state?.let { fullScanText(it) })
            .setProgress(state?.progress?.second ?: 0, state?.progress?.first ?: 0, state?.progress == null)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            // A tap lands on the row that started it.
            .setContentIntent(Notifications.openIntent(this, Notifications.settingsLink(SettingsPageId.SCANS.key, tr(R.string.scans_everything_at_once)), 6))
            .addAction(
                0, tr(R.string.stop),
                PendingIntent.getService(
                    this, 1, Intent(this, FullScanService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
    }

    private fun createChannel() {
        val nm = NotificationManagerCompat.from(this)
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(tr(R.string.full_scan)).build(),
        )
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(KEEP_UP_CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(tr(R.string.keep_sets_scanned)).build(),
        )
    }

    companion object {
        const val ACTION_STOP = "com.prism.music.fullscan.STOP"
        private const val CHANNEL = "full_scan"
        private const val KEEP_UP_CHANNEL = "keep_sets_scanned"
        private const val ID = 1006

        /** Starts the service that keeps a scan going; the scan itself is [FullScan]'s, started already. */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, FullScanService::class.java))
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not start full-scan service", e)
            false
        }

        private const val TAG = "PrismFullScan"

        /**
         * "Step 2 of 5: Analyse now · 12 of 300, 3 under way": the step, its count once it has one, and the songs it has
         * in hand (several long songs at once can be a while before the first is counted).
         */
        fun fullScanText(state: FullScan.State): String {
            val step = tr(R.string.full_scan_step, state.index, state.count, state.step.title)
            val count = state.progress?.let { step + " · " + tr(R.string.full_scan_n_of_n, it.first, it.second) } ?: step
            val text = if (state.underWay > 0) count + ", " + tr(R.string.full_scan_under_way, state.underWay) else count
            // A keep-up (Keep sets scanned) says whose set, as the listener didn't start it.
            return if (state.keepUp) tr(R.string.keep_sets_scanned_running, state.set.title, text) else text
        }
    }
}

/** How long the scan's wake lock lasts without progress, and how often progress renews it. */
private const val WAKE_MS = 10 * 60_000L
private const val WAKE_RENEW_MS = 60_000L
/** Minimum gap between progress notification updates within the same scan step. */
private const val NOTIFY_MIN_GAP_MS = 2_000L
/** Grace before stopping an automatic keep-up that went off-screen while unplugged on battery. */
private const val KEEP_UP_BG_GRACE_MS = 30_000L
