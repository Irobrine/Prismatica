package com.prism.music.bridge

/**
 * "Pause when the PC goes, play again when it's back, unless you said otherwise" (docs/pc-bridge.md, "Connection loss
 * and resume"). Only a pause the bridge made itself waits for the PC; any play or pause after it is the listener's and
 * cancels the wait, however long the PC is gone.
 */
internal class BridgeResume {
    /** The bridge paused playback and will play again when the PC is back. */
    var waiting = false
        private set
    /** The pause the bridge is about to make: its own callback isn't the listener's. */
    private var ownPause = false
    /** Likewise the play it makes on the PC's return. */
    private var ownPlay = false

    /**
     * The PC went while the player was [playing] (play when ready). Returns whether to pause now; the caller then pauses
     * (and its play-when-ready callback, reported to [changed], is taken as the bridge's own).
     */
    fun lost(playing: Boolean): Boolean {
        if (!playing) return false
        waiting = true
        ownPause = true
        return true
    }

    /** Play when ready changed to [playWhenReady]: unless it's the bridge's own change, the listener decided. */
    fun changed(playWhenReady: Boolean) {
        if (!playWhenReady && ownPause) { ownPause = false; return }
        if (playWhenReady && ownPlay) { ownPlay = false; return }
        ownPause = false
        ownPlay = false
        waiting = false
    }

    /**
     * The PC is back. Returns whether to play now ([canPlay]: there is something to play); the caller then plays, and
     * that callback is the bridge's own.
     */
    fun returned(canPlay: Boolean): Boolean {
        val play = waiting && canPlay
        waiting = false
        ownPause = false
        ownPlay = play
        return play
    }

    /** The bridge was turned off, the PC said goodbye for good, or the queue went: nothing to come back to. */
    fun cancel() {
        waiting = false
        ownPause = false
        ownPlay = false
    }
}
