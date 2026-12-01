package com.prism.music.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeResumeTest {
    /** Playing when the PC goes: the bridge pauses, its own pause doesn't count as the listener's, and play resumes. */
    @Test fun playingWhenThePcGoesPausesAndResumesWhenItsBack() {
        val r = BridgeResume()
        assertTrue("pause now", r.lost(playing = true))
        r.changed(false) // the bridge's own pause
        assertTrue(r.waiting)
        assertTrue("play on", r.returned(canPlay = true))
        r.changed(true) // the bridge's own play
        assertFalse(r.waiting)
    }

    /** Already paused when the PC goes: nothing to resume, and it doesn't start playing when the PC is back. */
    @Test fun pausedWhenThePcGoesStaysPaused() {
        val r = BridgeResume()
        assertFalse(r.lost(playing = false))
        assertFalse(r.waiting)
        assertFalse(r.returned(canPlay = true))
    }

    /** A pause pressed while the PC is away (after the bridge's own) is the listener's: no resume. */
    @Test fun aManualPauseMeanwhileCancelsTheResume() {
        val r = BridgeResume()
        r.lost(playing = true)
        r.changed(false)
        // Played on the phone, then paused again: both the listener's.
        r.changed(true)
        r.changed(false)
        assertFalse(r.waiting)
        assertFalse(r.returned(canPlay = true))
    }

    /** Playing on the phone meanwhile also cancels it: the PC coming back doesn't press Play over the listener. */
    @Test fun aManualPlayMeanwhileCancelsTheResume() {
        val r = BridgeResume()
        r.lost(playing = true)
        r.changed(false)
        r.changed(true)
        assertFalse(r.returned(canPlay = true))
    }

    /** However long the PC is away, the resume waits (only the listener or the bridge being turned off ends it). */
    @Test fun theWaitHasNoTimeLimitButTurningOffEndsIt() {
        val r = BridgeResume()
        r.lost(playing = true)
        r.changed(false)
        assertTrue(r.waiting)
        r.cancel()
        assertFalse(r.returned(canPlay = true))
    }

    /** The queue emptied meanwhile: nothing to play, and the wait is over. */
    @Test fun nothingToPlayOnReturnDoesntPlay() {
        val r = BridgeResume()
        r.lost(playing = true)
        r.changed(false)
        assertFalse(r.returned(canPlay = false))
        assertFalse(r.waiting)
    }

    /** The bridge's play on return isn't mistaken for the listener's: a later loss pauses and resumes again. */
    @Test fun aSecondLossAfterAResumeWorksTheSame() {
        val r = BridgeResume()
        r.lost(true); r.changed(false); r.returned(true); r.changed(true)
        assertTrue(r.lost(true))
        r.changed(false)
        assertTrue(r.returned(true))
    }
}
