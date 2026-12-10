package com.prism.music.playback

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.prism.music.container
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Persistent media controls (1.8.5): keeps Prism's process up after its task is swiped away, the way Tasker does.
 *
 * Phones such as vivo's stop an app's foreground service when its task is dismissed, which takes the persistent
 * controls with it. Android keeps an enabled accessibility service's process running, and starts it again if it is
 * stopped: so this service only exists, and when it connects (or whenever the playback service stops while the
 * controls are on) it starts the playback service again, sleeping completely while it is running. It reads nothing on
 * screen and performs no gestures.
 */
class PersistentKeepAliveService : AccessibilityService() {
    private var scope: CoroutineScope? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i("PrismControl", "keep-alive: accessibility service connected")
        scope?.cancel()
        // The setting and service running state are observed rather than polled: zero wakeups while PlaybackService
        // is already up. The app's container (and its settings) is first made off the main thread: it may be the first
        // thing this process does.
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { s ->
            s.launch {
                runCatching {
                    val controlsFlow = applicationContext.container.settings.flow
                        .map { it.persistent.controls }
                        .distinctUntilChanged()
                    combine(controlsFlow, PlaybackServices.runningFlow) { controlsOn, running ->
                        controlsOn && running == null
                    }.distinctUntilChanged().collectLatest { needsStart ->
                        if (!needsStart) return@collectLatest
                        for (waitMs in RETRY_BACKOFF_MS) {
                            ensurePlaying()
                            delay(waitMs)
                            if (PlaybackServices.running != null) return@collectLatest
                        }
                        while (PlaybackServices.running == null) {
                            ensurePlaying()
                            delay(RETRY_BACKOFF_MS.last())
                        }
                    }
                }.onFailure {
                    if (it !is kotlinx.coroutines.CancellationException) {
                        Log.w("PrismControl", "keep-alive: couldn't read the settings: $it")
                    }
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        Log.i("PrismControl", "keep-alive: accessibility service stopped")
        super.onDestroy()
    }

    /** Starts the playback service (and with it the persistent controls) when it isn't running. */
    private fun ensurePlaying() {
        if (PlaybackServices.running != null) return
        val app = applicationContext
        val intent = Intent(app, PlaybackServices.target(app))
        runCatching { ContextCompat.startForegroundService(app, intent) }
            .recoverCatching { app.startService(intent) }
            .onSuccess { Log.i("PrismControl", "keep-alive: the playback service was started") }
            .onFailure { Log.w("PrismControl", "keep-alive: couldn't start the playback service: $it") }
    }

    companion object {
        private val RETRY_BACKOFF_MS = longArrayOf(5_000L, 10_000L, 30_000L, 60_000L)

        /** Whether the listener has turned Prism's keep-alive accessibility service on. */
        fun enabled(context: android.content.Context): Boolean {
            val flat = runCatching {
                android.provider.Settings.Secure.getString(
                    context.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
            }.getOrNull() ?: return false
            val me = "${context.packageName}/${PersistentKeepAliveService::class.java.name}"
            return flat.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}
