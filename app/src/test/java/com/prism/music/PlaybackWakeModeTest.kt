package com.prism.music

import androidx.media3.common.C
import com.prism.music.playback.playbackWakeMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The player keeps Wi-Fi awake only while the music may need the network: a whole evening of downloaded songs used to
 * hold the Wi-Fi lock throughout. Anything that may need the network keeps it.
 */
class PlaybackWakeModeTest {
    private fun mode(current: Boolean = true, next: Boolean? = true, casting: Boolean = false, together: Boolean = false, downloading: Boolean = false) =
        playbackWakeMode(current, next, casting, together, downloading)

    @Test fun songsOnThePhoneKeepOnlyTheProcessorAwake() {
        assertEquals(C.WAKE_MODE_LOCAL, mode())
        // The last song: nothing after it to load.
        assertEquals(C.WAKE_MODE_LOCAL, mode(next = null))
    }

    @Test fun aStreamedSongNowOrNextKeepsWifiAwake() {
        assertEquals(C.WAKE_MODE_NETWORK, mode(current = false))
        assertEquals(C.WAKE_MODE_NETWORK, mode(next = false))
        assertEquals(C.WAKE_MODE_NETWORK, mode(current = false, next = null))
    }

    @Test fun castingListenTogetherAndDownloadsKeepWifiAwake() {
        assertEquals(C.WAKE_MODE_NETWORK, mode(casting = true))
        assertEquals(C.WAKE_MODE_NETWORK, mode(together = true))
        assertEquals(C.WAKE_MODE_NETWORK, mode(downloading = true))
    }
}
