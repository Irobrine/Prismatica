package com.prism.music.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/** What kind of phone Prism is on, for offering Performance mode (1.7.6). Nothing here leaves the phone. */
object DevicePower {
    /** 4 GB phones report a little under 4 GB to apps; this takes them in. */
    private const val SMALL_MEMORY = 4_400_000_000L
    /** 6 GB phones report a little under 6 GB to apps; this takes them in. */
    private const val CONSTRAINED_MEMORY = 6_600_000_000L

    /**
     * Android 9 or older, a phone that calls itself low on memory, or one with 4 GB or less: the phones GitHub's
     * slowness reports since 1.7 came from (a Galaxy Note 8 on Android 9, an Honor X6a).
     */
    fun mayBeSlow(context: Context): Boolean {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) return true
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        if (am.isLowRamDevice) return true
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return info.totalMem in 1 until SMALL_MEMORY
    }

    /** True on low-power CPU or 4–6 GB RAM devices that benefit from smaller buffers and staggered startup. */
    fun isConstrained(context: Context): Boolean {
        if (mayBeSlow(context)) return true
        if (Runtime.getRuntime().availableProcessors() <= 4) return true
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        if (am.memoryClass <= 256) return true
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return info.totalMem in 1 until CONSTRAINED_MEMORY
    }

    fun backupChunkBytes(context: Context): Int =
        if (isConstrained(context)) 256 * 1024 else BackupCrypto.CHUNK

    fun backupBufferBytes(context: Context): Int =
        if (isConstrained(context)) 32 * 1024 else 64 * 1024

    fun startupDelayMs(context: Context): Long = when {
        mayBeSlow(context) -> 2_500L
        isConstrained(context) -> 1_200L
        else -> 0L
    }
}
