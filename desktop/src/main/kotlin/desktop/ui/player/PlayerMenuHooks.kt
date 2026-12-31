package desktop.ui.player

import com.prism.music.R
import com.prism.music.data.MoreFrom
import com.prism.music.data.SongMetadata
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.MenuAction
import com.prism.music.tr
import desktop.player.NerdStats

/** One action of the player's ⋯ menu: what it does and how it shows (label, value, active, secondary action). */
data class PlayerMenuEntry(
    val onClick: () -> Unit,
    val label: String? = null,
    val value: String? = null,
    val active: Boolean = false,
    /** A second action on the row (e.g. "More from this…" count dialog, or Not for me's other state). */
    val secondary: (() -> Unit)? = null,
    val secondaryLabel: String? = null,
)

/**
 * Lyrics, tags and other player-menu hooks the desktop integration supplies (the phone's PlayerOptions actions):
 * a null hook isn't registered, so no dead action shows. [entries] overrides any already-registered action's look, and
 * [extra] adds further actions (Canvas, video download, etc.).
 */
class PlayerMenuHooks(
    val tags: (() -> Unit)? = null,
    val lyricsSource: (() -> Unit)? = null,
    val lyricsTiming: (() -> Unit)? = null,
    val translate: (() -> Unit)? = null,
    val romanize: (() -> Unit)? = null,
    val enhance: (() -> Unit)? = null,
    val lyricsAgain: (() -> Unit)? = null,
    val lyricsIntoFile: (() -> Unit)? = null,
    val lyricsOnVideos: (() -> Unit)? = null,
    val vocabMining: (() -> Unit)? = null,
    val soundProfile: (() -> Unit)? = null,
    val videoDownload: (() -> Unit)? = null,
    val extra: Map<MenuAction, PlayerMenuEntry> = emptyMap(),
    val entries: Map<MenuAction, PlayerMenuEntry> = emptyMap(),
)

/** Session speed/pitch actions for the full player (the Speed & pitch dialog and the episode speed cycle). */
class PlayerSpeedActions(
    val setMusicSpeed: (Float) -> Unit,
    val setMusicPitch: (Int) -> Unit,
    val setEpisodeSpeed: (Float) -> Unit,
    /** "Start like this every time": keeps this speed/pitch as Settings → Playback's defaults. */
    val setMusicDefaults: ((Float, Int) -> Unit)? = null,
    /** The current Settings → Playback defaults (for the "Use as default" state). */
    val defaults: () -> Pair<Float, Int> = { 1f to 0 },
) {
    /** The next episode speed in the phone's order: 1 → 1.25 → 1.5 → 1.75 → 2 → 0.75 → 1. */
    fun cycleEpisode(current: Float) = setEpisodeSpeed(nextEpisodeSpeed(current))
}

/** The episode speeds a tap cycles through (the phone's EPISODE_SPEEDS). */
val EPISODE_SPEEDS = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 0.75f)

/** The next episode speed for [current] in [EPISODE_SPEEDS]'s order. */
fun nextEpisodeSpeed(current: Float): Float =
    EPISODE_SPEEDS[(EPISODE_SPEEDS.indexOf(current) + 1).mod(EPISODE_SPEEDS.size)]

/** "Not for me" from the player menu: the disliked state and what happens when it is newly marked. */
class NotForMeHook(
    val isDisliked: (Song) -> Boolean = { false },
    val setDisliked: (Song, Boolean) -> Unit = { _, _ -> },
    /** Called after a song is newly marked (the phone plays the next song); null: FullPlayerView calls onNext when there is one. */
    val onDisliked: (() -> Unit)? = null,
)

/**
 * Extra sources and hooks the desktop integration can give the full player's ⋯ menu (metadata editor, More from…,
 * related playlists, Not for me, Speed & pitch, Stats for nerds, lyric tools). Everything is optional: without it the
 * menu stays as before.
 */
class PlayerExtras(
    val hooks: PlayerMenuHooks = PlayerMenuHooks(),
    val speed: PlayerSpeedActions? = null,
    /** The shared SongMetadata store (Edit metadata and its active state). */
    val metadata: SongMetadata? = null,
    /** Looks up each song's genre (desktop ListeningData.genres). */
    val genres: (suspend (List<Song>, (Map<String, String>) -> Unit) -> Unit)? = null,
    /** "More from this artist/album" service (DesktopMoreFrom). */
    val moreFrom: DesktopMoreFrom? = null,
    val moreFromCount: Int = MoreFrom.DEFAULT_COUNT,
    val onMoreFromCountChange: ((Int) -> Unit)? = null,
    /** Puts found songs right after the song playing (player.playNext). */
    val playNext: (List<Song>) -> Unit = {},
    /** Community playlists made around a song (YouTubeMusic.relatedPlaylists). */
    val relatedPlaylists: (suspend (Song) -> List<PlaylistItem>)? = null,
    val onOpenPlaylist: (PlaylistItem) -> Unit = {},
    val notForMe: NotForMeHook? = null,
    /** Opens Settings → Sound & quality → Equalizer. */
    val onEqualizer: (() -> Unit)? = null,
    /** Opens Listen together. */
    val onListenTogether: (() -> Unit)? = null,
    val listenTogetherOn: () -> Boolean = { false },
    /** Music video / song switch for the song playing (optional). */
    val onVideoMode: ((Boolean) -> Unit)? = null,
    val videoMode: Boolean = false,
    val videoAvailable: Boolean = false,
    /** Stats for nerds' live snapshot; null falls back to a minimal snapshot from [desktop.player.PlayerState]. */
    val nerdStats: (() -> NerdStats?)? = null,
    /** Sound analysis' sleep score for the song playing (0..100), when available. */
    val sleepScore: ((String) -> Int?)? = null,
)

/** The phone's stutterNote (PlayerOptions.kt): a playback diagnostics line for where the listener heard a stutter. */
fun stutterNote(title: String, artist: String, id: String, at: Long): String {
    fun safe(s: String) = s.replace("%", "%%")
    return tr(R.string.the_listener_heard_a_stutter_in, safe(title), safe(artist), safe(id)).format(at / 60_000, at / 1000 % 60)
}
