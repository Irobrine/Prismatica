package desktop.ui.state

import com.prism.music.data.model.Song
import desktop.feed.FeedController

/**
 * The shell's library/player callbacks handed to a feed controller created on visiting Explore's feed.
 * Main builds [desktop.feed.DesktopFeed] with its songs/audio sources and forwards these callbacks to
 * [desktop.feed.DesktopFeed.Callbacks].
 */
data class ShellFeedCallbacks(
    /** Like / unlike the song (LibraryActions.toggleLike). */
    val onLike: (Song) -> Unit = {},
    /** Store a "Not for me" dislike (LibraryActions.setDisliked(song, true)). */
    val onDislike: (Song) -> Unit = {},
    /** Play the whole song on the main player (the shell starts it and leaves the feed). */
    val onPlayWhole: (Song) -> Unit = {},
    /** The feed started sounding: pause the main player so two songs don't overlap. */
    val onPauseMain: () -> Unit = {},
)

/** Creates a [FeedController] for the shell's Feed route; Main supplies one wired to ForYou/radio/audio/lyrics. */
fun interface ShellFeedFactory {
    fun create(callbacks: ShellFeedCallbacks): FeedController
}
