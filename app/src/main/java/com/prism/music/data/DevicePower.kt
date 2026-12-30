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
        return littleMemory(context)
    }

    /** Calls itself low on memory, or has 4 GB or less. */
    private fun littleMemory(context: Context): Boolean {
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        if (am.isLowRamDevice) return true
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return info.totalMem in 1 until SMALL_MEMORY
    }

    /** True on low-power CPU or 4–6 GB RAM devices that benefit from smaller buffers and staggered startup. */
    fun isConstrained(context: Context): Boolean {
        val am = context.getSystemService(ActivityManager::class.java)
        val totalMem = if (am != null) ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem else 0L
        return isConstrained(
            sdkInt = Build.VERSION.SDK_INT,
            lowRam = am?.isLowRamDevice == true,
            totalMem = totalMem,
            cores = Runtime.getRuntime().availableProcessors(),
            memoryClass = am?.memoryClass ?: 0,
        )
    }

    internal fun isConstrained(sdkInt: Int, lowRam: Boolean, totalMem: Long, cores: Int, memoryClass: Int): Boolean {
        if (sdkInt <= Build.VERSION_CODES.P || lowRam || cores <= 4) return true
        if (totalMem > 0L) return totalMem < CONSTRAINED_MEMORY
        return memoryClass in 1..128
    }

    fun backupChunkBytes(context: Context): Int =
        if (isConstrained(context)) 256 * 1024 else BackupCrypto.CHUNK

    fun backupBufferBytes(context: Context): Int {
        if (isConstrained(context)) return 32 * 1024
        val am = context.getSystemService(ActivityManager::class.java)
        val totalMem = if (am != null) ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem else 0L
        return if (totalMem >= 8_000_000_000L) 128 * 1024 else 64 * 1024
    }

    fun startupDelayMs(context: Context): Long = when {
        mayBeSlow(context) -> 2_500L
        isConstrained(context) -> 1_200L
        else -> 0L
    }

    /** A phone (not a tablet or a TV, whose screens hold more and larger covers) with 4 GB or less, like the Galaxy A16. */
    fun smallPhone(context: Context): Boolean =
        !com.prism.music.ui.tv.TvDevice.isTv(context) && context.resources.configuration.smallestScreenWidthDp < 600 && littleMemory(context)
}
