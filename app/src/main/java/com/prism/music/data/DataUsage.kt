package com.prism.music.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.app.NotificationCompat
import com.prism.music.R
import com.prism.music.data.prefs.CapAction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.LocalDate
import java.time.YearMonth

enum class UsageCategory {
    AUDIO,
    VIDEO,
    ARTWORK,
    CANVAS,
    OTHER,
}

data class CategoryBytes(
    val audio: Long = 0L,
    val video: Long = 0L,
    val artwork: Long = 0L,
    val canvas: Long = 0L,
    val other: Long = 0L,
) {
    val total: Long get() = audio + video + artwork + canvas + other

    fun get(category: UsageCategory): Long = when (category) {
        UsageCategory.AUDIO -> audio
        UsageCategory.VIDEO -> video
        UsageCategory.ARTWORK -> artwork
        UsageCategory.CANVAS -> canvas
        UsageCategory.OTHER -> other
    }
}

data class DataUsageSnapshot(
    val periodKey: String = "",
    val mobile: CategoryBytes = CategoryBytes(),
    val wifi: CategoryBytes = CategoryBytes(),
    val warned90: Boolean = false,
    val reached100: Boolean = false,
)

enum class CapTrigger {
    NONE,
    WARN_90,
    REACHED_100,
}

data class CapRolloverUndo(
    val turnOffDataSaver: Boolean = false,
    val turnOffOfflineFirst: Boolean = false,
    val clearByCapFlag: Boolean = false,
)

/**
 * Pure period & cap math, extracted for JVM unit testing.
 */
object DataUsageLogic {
    /**
     * Returns the start date of the billing/usage period containing [now],
     * given [resetDay] clamped to 1..28.
     */
    fun periodStart(now: LocalDate, resetDay: Int): LocalDate {
        val day = resetDay.coerceIn(1, 28)
        return if (now.dayOfMonth >= day) {
            LocalDate.of(now.year, now.month, day)
        } else {
            val prev = YearMonth.from(now).minusMonths(1)
            LocalDate.of(prev.year, prev.month, day)
        }
    }

    fun periodKey(now: LocalDate, resetDay: Int): String = periodStart(now, resetDay).toString()

    fun evaluateCapTrigger(
        mobileBytes: Long,
        capMb: Int,
        alreadyWarned90: Boolean,
        alreadyReached100: Boolean,
    ): CapTrigger {
        if (capMb <= 0) return CapTrigger.NONE
        val capBytes = capMb.toLong() * 1024L * 1024L
        val pct90 = (capBytes * 9L) / 10L
        return when {
            mobileBytes >= capBytes && !alreadyReached100 -> CapTrigger.REACHED_100
            mobileBytes >= pct90 && !alreadyWarned90 && !alreadyReached100 -> CapTrigger.WARN_90
            else -> CapTrigger.NONE
        }
    }

    fun evaluateRolloverUndo(
        dataSaverByCap: Boolean,
        capAction: CapAction,
        currentDataSaver: Boolean,
        currentOfflineFirstMobile: Boolean,
    ): CapRolloverUndo {
        if (!dataSaverByCap) return CapRolloverUndo()
        return CapRolloverUndo(
            turnOffDataSaver = capAction == CapAction.DATA_SAVER && currentDataSaver,
            turnOffOfflineFirst = capAction == CapAction.OFFLINE_FIRST && currentOfflineFirstMobile,
            clearByCapFlag = true,
        )
    }

    fun categorizeUrl(url: String): UsageCategory {
        val lower = url.lowercase()
        return when {
            "canvaz" in lower || "canvas" in lower -> UsageCategory.CANVAS
            "ytimg.com" in lower || "googleusercontent.com" in lower || "ggpht.com" in lower -> UsageCategory.ARTWORK
            "googlevideo.com" in lower -> {
                if ("mime=video" in lower || "mime%3dvideo" in lower) UsageCategory.VIDEO else UsageCategory.AUDIO
            }
            else -> UsageCategory.OTHER
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(java.util.Locale.US, "%.2f GB", gb)
    }
}

class DataUsageTracker(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val isMetered: () -> Boolean,
    private val getCapMb: () -> Int,
    private val getResetDay: () -> Int,
    private val getCapAction: () -> CapAction,
    private val getDataSaver: () -> Boolean,
    private val getOfflineFirstMobile: () -> Boolean,
    private val getDataSaverByCap: () -> Boolean,
    private val setDataSaver: (Boolean) -> Unit,
    private val setOfflineFirstMobile: (Boolean) -> Unit,
    private val setDataSaverByCap: (Boolean) -> Unit,
) {
    private val lock = Any()
    private val _snapshot = MutableStateFlow(loadSnapshot())
    val snapshot: StateFlow<DataUsageSnapshot> = _snapshot

    init {
        checkRollover()
    }

    private fun loadSnapshot(): DataUsageSnapshot {
        val key = prefs.getString(KEY_PERIOD, "") ?: ""
        return DataUsageSnapshot(
            periodKey = key,
            mobile = CategoryBytes(
                audio = prefs.getLong(KEY_MOBILE_AUDIO, 0L),
                video = prefs.getLong(KEY_MOBILE_VIDEO, 0L),
                artwork = prefs.getLong(KEY_MOBILE_ARTWORK, 0L),
                canvas = prefs.getLong(KEY_MOBILE_CANVAS, 0L),
                other = prefs.getLong(KEY_MOBILE_OTHER, 0L),
            ),
            wifi = CategoryBytes(
                audio = prefs.getLong(KEY_WIFI_AUDIO, 0L),
                video = prefs.getLong(KEY_WIFI_VIDEO, 0L),
                artwork = prefs.getLong(KEY_WIFI_ARTWORK, 0L),
                canvas = prefs.getLong(KEY_WIFI_CANVAS, 0L),
                other = prefs.getLong(KEY_WIFI_OTHER, 0L),
            ),
            warned90 = prefs.getBoolean(KEY_WARNED_90, false),
            reached100 = prefs.getBoolean(KEY_REACHED_100, false),
        )
    }

    fun checkRollover(now: LocalDate = LocalDate.now()) {
        val currentKey = DataUsageLogic.periodKey(now, getResetDay())
        synchronized(lock) {
            val prev = _snapshot.value
            if (prev.periodKey == currentKey) return
            if (prev.periodKey.isNotEmpty()) {
                val undo = DataUsageLogic.evaluateRolloverUndo(
                    dataSaverByCap = getDataSaverByCap(),
                    capAction = getCapAction(),
                    currentDataSaver = getDataSaver(),
                    currentOfflineFirstMobile = getOfflineFirstMobile(),
                )
                if (undo.turnOffDataSaver) setDataSaver(false)
                if (undo.turnOffOfflineFirst) setOfflineFirstMobile(false)
                if (undo.clearByCapFlag) setDataSaverByCap(false)
            }
            val fresh = DataUsageSnapshot(periodKey = currentKey)
            saveSnapshotLocked(fresh)
            _snapshot.value = fresh
        }
    }

    fun record(category: UsageCategory, bytes: Long, metered: Boolean = isMetered()) {
        if (bytes <= 0L) return
        checkRollover()
        var trigger = CapTrigger.NONE
        synchronized(lock) {
            val cur = _snapshot.value
            val updated = if (metered) {
                cur.copy(mobile = addBytes(cur.mobile, category, bytes))
            } else {
                cur.copy(wifi = addBytes(cur.wifi, category, bytes))
            }
            if (metered) {
                trigger = DataUsageLogic.evaluateCapTrigger(
                    mobileBytes = updated.mobile.total,
                    capMb = getCapMb(),
                    alreadyWarned90 = updated.warned90,
                    alreadyReached100 = updated.reached100,
                )
            }
            val finalSnap = when (trigger) {
                CapTrigger.WARN_90 -> updated.copy(warned90 = true)
                CapTrigger.REACHED_100 -> updated.copy(warned90 = true, reached100 = true)
                CapTrigger.NONE -> updated
            }
            saveSnapshotLocked(finalSnap)
            _snapshot.value = finalSnap
        }
        when (trigger) {
            CapTrigger.WARN_90 -> notifyCap(isReached = false)
            CapTrigger.REACHED_100 -> {
                applyCapAction()
                notifyCap(isReached = true)
            }
            CapTrigger.NONE -> Unit
        }
    }

    fun reset() {
        val currentKey = DataUsageLogic.periodKey(LocalDate.now(), getResetDay())
        synchronized(lock) {
            val fresh = DataUsageSnapshot(periodKey = currentKey)
            saveSnapshotLocked(fresh)
            _snapshot.value = fresh
        }
    }

    private fun applyCapAction() {
        when (getCapAction()) {
            CapAction.DATA_SAVER -> {
                if (!getDataSaver()) {
                    setDataSaver(true)
                    setDataSaverByCap(true)
                }
            }
            CapAction.OFFLINE_FIRST -> {
                if (!getOfflineFirstMobile()) {
                    setOfflineFirstMobile(true)
                    setDataSaverByCap(true)
                }
            }
            CapAction.NOTIFY_ONLY -> Unit
        }
    }

    private fun notifyCap(isReached: Boolean) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    com.prism.music.tr(R.string.data_usage),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                nm.createNotificationChannel(ch)
            }
            val title = if (isReached) {
                com.prism.music.tr(R.string.cap_reached_notif_title)
            } else {
                com.prism.music.tr(R.string.cap_90_notif_title)
            }
            val body = if (isReached) {
                com.prism.music.tr(R.string.cap_reached_notif_body)
            } else {
                com.prism.music.tr(R.string.cap_90_notif_body, getCapMb())
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .build()
            nm.notify(if (isReached) NOTIF_ID_100 else NOTIF_ID_90, notif)
        }
    }

    private fun addBytes(cb: CategoryBytes, category: UsageCategory, bytes: Long): CategoryBytes = when (category) {
        UsageCategory.AUDIO -> cb.copy(audio = cb.audio + bytes)
        UsageCategory.VIDEO -> cb.copy(video = cb.video + bytes)
        UsageCategory.ARTWORK -> cb.copy(artwork = cb.artwork + bytes)
        UsageCategory.CANVAS -> cb.copy(canvas = cb.canvas + bytes)
        UsageCategory.OTHER -> cb.copy(other = cb.other + bytes)
    }

    private fun saveSnapshotLocked(s: DataUsageSnapshot) {
        prefs.edit()
            .putString(KEY_PERIOD, s.periodKey)
            .putLong(KEY_MOBILE_AUDIO, s.mobile.audio)
            .putLong(KEY_MOBILE_VIDEO, s.mobile.video)
            .putLong(KEY_MOBILE_ARTWORK, s.mobile.artwork)
            .putLong(KEY_MOBILE_CANVAS, s.mobile.canvas)
            .putLong(KEY_MOBILE_OTHER, s.mobile.other)
            .putLong(KEY_WIFI_AUDIO, s.wifi.audio)
            .putLong(KEY_WIFI_VIDEO, s.wifi.video)
            .putLong(KEY_WIFI_ARTWORK, s.wifi.artwork)
            .putLong(KEY_WIFI_CANVAS, s.wifi.canvas)
            .putLong(KEY_WIFI_OTHER, s.wifi.other)
            .putBoolean(KEY_WARNED_90, s.warned90)
            .putBoolean(KEY_REACHED_100, s.reached100)
            .apply()
    }

    companion object {
        private const val CHANNEL_ID = "data_usage_cap"
        private const val NOTIF_ID_90 = 9001
        private const val NOTIF_ID_100 = 9002
        private const val KEY_PERIOD = "period_key"
        private const val KEY_MOBILE_AUDIO = "m_audio"
        private const val KEY_MOBILE_VIDEO = "m_video"
        private const val KEY_MOBILE_ARTWORK = "m_art"
        private const val KEY_MOBILE_CANVAS = "m_canvas"
        private const val KEY_MOBILE_OTHER = "m_other"
        private const val KEY_WIFI_AUDIO = "w_audio"
        private const val KEY_WIFI_VIDEO = "w_video"
        private const val KEY_WIFI_ARTWORK = "w_art"
        private const val KEY_WIFI_CANVAS = "w_canvas"
        private const val KEY_WIFI_OTHER = "w_other"
        private const val KEY_WARNED_90 = "warned_90"
        private const val KEY_REACHED_100 = "reached_100"
    }
}
