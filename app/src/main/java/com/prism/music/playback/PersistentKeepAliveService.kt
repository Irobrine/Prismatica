package com.prism.music.playback

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.prism.music.container
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Persistent media controls (1.8.5): keeps Prism's process up after its task is swiped away, the way Tasker does.
 *
 * Phones such as vivo's stop an app's foreground service when its task is dismissed, which takes the persistent
 * controls with it. Android keeps an enabled accessibility service's process running, and starts it again if it is
 * stopped: so this service only exists, and every time it comes up (and every little while) it makes sure the playback
 * service is running too. It reads nothing on screen and performs no gestures.
 */
class PersistentKeepAliveService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null

    /** Whether the persistent controls are on, as last read from the settings (main thread only). */
    private var controlsOn = false
    private val check = object : Runnable {
        override fun run() {
            ensurePlaying()
            // Only while the controls are on: with them off there's nothing to keep up, and the check used to wake the
            // phone every five seconds anyway. Turning them on starts it again (below).
            if (controlsOn) handler.postDelayed(this, EVERY_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i("PrismControl", "keep-alive: accessibility service connected")
        scope?.cancel()
        // The setting is followed rather than read on every check. The app's container (and its settings) is first
        // made off the main thread: it may be the first thing this process does.
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { s ->
            s.launch {
                runCatching {
                    applicationContext.container.settings.flow.map { it.persistent.controls }.distinctUntilChanged().collect { on ->
                        handler.post {
                            controlsOn = on
                            handler.removeCallbacks(check)
                            if (on) check.run()
                        }
                    }
                }.onFailure { if (it !is kotlinx.coroutines.CancellationException) Log.w("PrismControl", "keep-alive: couldn't read the settings: $it") }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        handler.removeCallbacks(check)
        scope?.cancel()
        scope = null
        Log.i("PrismControl", "keep-alive: accessibility service stopped")
        super.onDestroy()
    }

    /** Starts the playback service (and with it the persistent controls) when they're on and it isn't running. */
    private fun ensurePlaying() {
        if (!controlsOn || PlaybackServices.running != null) return
        val app = applicationContext
        val intent = Intent(app, PlaybackServices.target(app))
        runCatching { ContextCompat.startForegroundService(app, intent) }
            .recoverCatching { app.startService(intent) }
            .onSuccess { Log.i("PrismControl", "keep-alive: the playback service was started") }
            .onFailure { Log.w("PrismControl", "keep-alive: couldn't start the playback service: $it") }
    }

    companion object {
        /** How often the playback service is checked on (it may be stopped without the process going). */
        private const val EVERY_MS = 5_000L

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
