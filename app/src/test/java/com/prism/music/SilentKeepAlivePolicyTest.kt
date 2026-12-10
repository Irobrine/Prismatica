package com.prism.music

import com.prism.music.playback.SilentKeepAlivePolicy
import com.prism.music.playback.SilentPulseAction
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Compatibility mode's silent keep-alive policy: pulses briefly on a lit screen to keep the media card registered,
 * stops and releases its AudioTrack as soon as the screen turns off, and never steals focus from a call or another
 * app's audio.
 */
class SilentKeepAlivePolicyTest {
    private fun decide(
        wanted: Boolean = true,
        screenOn: Boolean = true,
        pulsed: Boolean = false,
        hasFocus: Boolean = false,
        cardMissing: Boolean = false,
        inCall: Boolean = false,
        otherMusicActive: Boolean = false,
        respectOtherAudio: Boolean = true,
    ) = SilentKeepAlivePolicy.decide(
        wanted = wanted,
        screenOn = screenOn,
        pulsed = pulsed,
        hasFocus = hasFocus,
        cardMissing = cardMissing,
        inCall = inCall,
        otherMusicActive = otherMusicActive,
        respectOtherAudio = respectOtherAudio,
    )

    @Test fun whenNotWantedStopsEverything() {
        assertEquals(SilentPulseAction.STOP_ALL, decide(wanted = false, screenOn = true, pulsed = true, hasFocus = true))
        assertEquals(SilentPulseAction.STOP_ALL, decide(wanted = false, screenOn = false, pulsed = false, hasFocus = false, cardMissing = true))
    }

    @Test fun screenOffReleasesTrackAndNeverPulses() {
        assertEquals(SilentPulseAction.RELEASE_TRACK, decide(screenOn = false, pulsed = false, hasFocus = false))
        assertEquals(SilentPulseAction.RELEASE_TRACK, decide(screenOn = false, pulsed = true, hasFocus = true, cardMissing = true))
    }

    @Test fun screenOnFirstTimePulses() {
        assertEquals(SilentPulseAction.PULSE, decide(screenOn = true, pulsed = false, hasFocus = false))
    }

    @Test fun alreadyPulsedWithFocusAndCardPresentStaysIdle() {
        assertEquals(SilentPulseAction.KEEP, decide(screenOn = true, pulsed = true, hasFocus = true, cardMissing = false))
    }

    @Test fun focusLostOrCardMissingOnScreenOnRepulses() {
        assertEquals(SilentPulseAction.PULSE, decide(screenOn = true, pulsed = true, hasFocus = false, cardMissing = false))
        assertEquals(SilentPulseAction.PULSE, decide(screenOn = true, pulsed = true, hasFocus = true, cardMissing = true))
    }

    @Test fun inCallNeverStealsFocusOrPulses() {
        assertEquals(SilentPulseAction.KEEP, decide(inCall = true, respectOtherAudio = true))
        assertEquals(SilentPulseAction.KEEP, decide(inCall = true, respectOtherAudio = false))
    }

    @Test fun otherAppAudioIsRespectedUnlessOwnPlaybackJustStopped() {
        assertEquals(SilentPulseAction.KEEP, decide(otherMusicActive = true, respectOtherAudio = true))
        assertEquals(SilentPulseAction.PULSE, decide(otherMusicActive = true, respectOtherAudio = false))
    }
}
