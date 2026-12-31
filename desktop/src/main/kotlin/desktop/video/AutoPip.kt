package desktop.video

/**
 * Whether a playing music video in the full-window view should move to the small always-on-top window by itself
 * (the phone's "When you leave Prism" PiP mode): auto is on, a video is playing, the full-window view is showing, and
 * Prism's window is minimized or no longer focused. Pure: the shell feeds it the window's state.
 */
fun autoPipDue(
    autoEnabled: Boolean,
    videoOn: Boolean,
    playing: Boolean,
    where: MusicVideos.Where,
    appFocused: Boolean,
    minimized: Boolean,
): Boolean =
    autoEnabled && videoOn && playing && where == MusicVideos.Where.FULL_WINDOW && (minimized || !appFocused)

/**
 * The view to restore when auto-PiP ends: the view that was showing before auto-PiP moved the video to the small
 * window ([whereBefore]); null when it wasn't auto-PiP that switched it (nothing to restore).
 */
fun previousWhere(whereBefore: MusicVideos.Where, autoPip: Boolean): MusicVideos.Where? =
    if (autoPip) whereBefore.takeIf { it != MusicVideos.Where.SMALL_WINDOW } else null

/** The view to put back when the app is focused again (the saved [previous], else the player). */
fun restoreWhere(previous: MusicVideos.Where?): MusicVideos.Where = previous ?: MusicVideos.Where.PLAYER
