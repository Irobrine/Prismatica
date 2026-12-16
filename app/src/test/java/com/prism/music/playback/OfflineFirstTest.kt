package com.prism.music.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineFirstTest {
    @Test
    fun isOfflineFirst_onlyTrueWhenToggleOnAndOnlineAndMetered() {
        assertTrue(OfflineQueue.isOfflineFirst(offlineFirstMobile = true, online = true, metered = true))
        assertFalse(OfflineQueue.isOfflineFirst(offlineFirstMobile = false, online = true, metered = true))
        assertFalse(OfflineQueue.isOfflineFirst(offlineFirstMobile = true, online = false, metered = true))
        assertFalse(OfflineQueue.isOfflineFirst(offlineFirstMobile = true, online = true, metered = false))
    }

    @Test
    fun shouldSkipSong_skipsUnavailableWhenOfflineOrOfflineFirst() {
        assertTrue(
            OfflineQueue.shouldSkipSong(
                online = true,
                offlineFirst = true,
                isLive = false,
                followingHost = false,
                availableOffline = false,
                songId = "s1",
                playOnceId = null,
            ),
        )
        assertTrue(
            OfflineQueue.shouldSkipSong(
                online = false,
                offlineFirst = false,
                isLive = false,
                followingHost = false,
                availableOffline = false,
                songId = "s1",
                playOnceId = null,
            ),
        )
    }

    @Test
    fun shouldSkipSong_allowsAvailableLiveHostOrPlayOnce() {
        assertFalse(
            OfflineQueue.shouldSkipSong(
                online = true,
                offlineFirst = true,
                isLive = false,
                followingHost = false,
                availableOffline = true,
                songId = "s1",
                playOnceId = null,
            ),
        )
        assertFalse(
            OfflineQueue.shouldSkipSong(
                online = true,
                offlineFirst = true,
                isLive = false,
                followingHost = false,
                availableOffline = false,
                songId = "s1",
                playOnceId = "s1",
            ),
        )
        assertFalse(
            OfflineQueue.shouldSkipSong(
                online = true,
                offlineFirst = true,
                isLive = true,
                followingHost = false,
                availableOffline = false,
                songId = "s1",
                playOnceId = null,
            ),
        )
        assertFalse(
            OfflineQueue.shouldSkipSong(
                online = true,
                offlineFirst = true,
                isLive = false,
                followingHost = true,
                availableOffline = false,
                songId = "s1",
                playOnceId = null,
            ),
        )
        assertFalse(
            OfflineQueue.shouldSkipSong(
                online = true,
                offlineFirst = false,
                isLive = false,
                followingHost = false,
                availableOffline = false,
                songId = "s1",
                playOnceId = null,
            ),
        )
    }
}
