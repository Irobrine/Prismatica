package com.prism.music.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.prism.music.container
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Best-effort autostart (1.8.5): after a restart (or Prism's own update), bring persistent media controls and any scan
 * that was genuinely running back. Android 15+ can refuse foreground-service starts from BOOT_COMPLETED; the scan
 * worker keeps its RUNNING checkpoint and retries, and opening Prism is the next chance. Phones with their own
 * Autostart switch may also stop this.
 */
class PersistentBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val result = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // A scan that was actually running when Prism stopped is taken up again after a reboot or app update.
                runCatching { com.prism.music.data.scan.ScanRestoreWorker.schedule(app) }
                if (app.container.settings.flow.first().persistent.controls) {
                    runCatching { context.startService(Intent(context, PlaybackServices.target(context))) }
                }
            } finally {
                result.finish()
            }
        }
    }
}
