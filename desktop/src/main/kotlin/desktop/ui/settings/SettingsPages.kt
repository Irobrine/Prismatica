package desktop.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.ui.theme.PrismIcons

/**
 * Words the phone has no string for: a desktop version of a phone setting (the sidebar for the tab bar, keys and mouse
 * for gestures) or something only a window has. Resolved through `desktop_strings.xml` (`d_*` ids).
 */
object DesktopWords {
    val SIDEBAR_PLAYER_BAR: String get() = tr(R.string.d_sidebar_player_bar)
    val KEYS_MOUSE: String get() = tr(R.string.d_keys_mouse)
    val SIDEBAR: String get() = tr(R.string.d_sidebar)
    val PLAYER_BAR: String get() = tr(R.string.d_player_bar)
    val SIDEBAR_STYLE: String get() = tr(R.string.d_sidebar_style)
    val SIDEBAR_LABELS: String get() = tr(R.string.d_sidebar_labels)
    val SIDEBAR_ITEMS: String get() = tr(R.string.d_sidebar_items)
    val SIDEBAR_SIZE: String get() = tr(R.string.d_sidebar_size)
    val SIDEBAR_FILL: String get() = tr(R.string.d_sidebar_fill)
    val SIDEBAR_TINT: String get() = tr(R.string.d_sidebar_tint)
    val SIDEBAR_ICON_COLOR: String get() = tr(R.string.d_sidebar_icon_color)
    val SIDEBAR_MARK_HIDDEN: String get() = tr(R.string.d_sidebar_mark_hidden)
    val JOINED: String get() = tr(R.string.d_joined)
    val PLAYER_BAR_STYLE: String get() = tr(R.string.d_player_bar_style)
    val PLAYER_BAR_BUTTONS: String get() = tr(R.string.d_player_bar_buttons)
    val PLAYER_BAR_PROGRESS: String get() = tr(R.string.d_player_bar_progress)
    val PLAYER_BAR_COVER: String get() = tr(R.string.d_player_bar_cover)
    val COVER_CLICK: String get() = tr(R.string.d_cover_click)
    val COVER_DOUBLE_CLICK: String get() = tr(R.string.d_cover_double_click)
    val COVER_RIGHT_CLICK: String get() = tr(R.string.d_cover_right_click)
    val SCROLL_ON_COVER: String get() = tr(R.string.d_scroll_on_cover)
    val SIDE_SCROLL_LEFT: String get() = tr(R.string.d_side_scroll_left)
    val SIDE_SCROLL_RIGHT: String get() = tr(R.string.d_side_scroll_right)
    val BAR_SCROLL_LEFT: String get() = tr(R.string.d_bar_scroll_left)
    val BAR_SCROLL_RIGHT: String get() = tr(R.string.d_bar_scroll_right)
    val BAR_SCROLL_UP: String get() = tr(R.string.d_bar_scroll_up)
    val BAR_SCROLL_DOWN: String get() = tr(R.string.d_bar_scroll_down)
    val MEDIA_BUTTONS: String get() = tr(R.string.d_media_buttons)
    val HOVER_ADD: String get() = tr(R.string.d_hover_add)
    val WHOLE_PLAYER: String get() = tr(R.string.d_whole_player)
    val COVER_BESIDE_LYRICS: String get() = tr(R.string.d_cover_beside_lyrics)
    val CLOSE_BUTTON: String get() = tr(R.string.d_keep_playing_in_tray)
    val CLOSE_BUTTON_INFO: String get() = tr(R.string.d_keep_playing_in_tray_info)
    val PAUSE_CANVAS_HIDDEN: String get() = tr(R.string.d_pause_canvas_hidden)
    val PAUSE_CANVAS_HIDDEN_INFO: String get() = tr(R.string.d_pause_canvas_hidden_info)
    val PAUSE_ON_MUTE: String get() = tr(R.string.d_pause_on_mute)
    val WINDOWS_NOTIFICATION: String get() = tr(R.string.d_windows_notification)
    val FULL_WINDOW_VIEW: String get() = tr(R.string.d_full_window_view)
    val KEEP_SCREEN_ON: String get() = tr(R.string.d_keep_screen_on)
    val LYRICS_WINDOW: String get() = tr(R.string.d_lyrics_window)
    val COPY_LOOK_CODE: String get() = tr(R.string.d_copy_look_code)
    val ITEM_NAMES: String get() = tr(R.string.d_item_names)
    val PLAYER_BAR_PROGRESS_COLOR: String get() = tr(R.string.d_player_bar_progress_color)
    val EVERY_TAB: String get() = tr(R.string.d_every_tab)
    val ALWAYS_ON_TOP_LYRICS_INFO: String get() = tr(R.string.d_always_on_top_lyrics_info)
    val HUE: String get() = tr(R.string.d_hue)
    val LIGHTNESS: String get() = tr(R.string.d_lightness)
}

/** The Settings root's groups, top to bottom: the phone's five (SettingsMap.kt's SettingsRootGroup). */
enum class SettingsRootGroup {
    MAKE_IT_YOURS, LISTENING, YOUR_MUSIC, CONNECTIONS, APP;

    val title: String get() = when (this) {
        MAKE_IT_YOURS -> tr(R.string.make_it_yours)
        LISTENING -> tr(R.string.root_listening)
        YOUR_MUSIC -> tr(R.string.your_music)
        CONNECTIONS -> tr(R.string.connections)
        APP -> tr(R.string.root_app)
    }
}

/**
 * The phone's 17 settings pages (SettingsMap.kt's SettingsPageId), in its order, with its keys, names and marks. Two
 * become their desktop version ([SIDEBAR_PLAYER_BAR], [KEYS_MOUSE]); two have nothing that means something on a
 * computer yet and aren't [shown] (Car: Android Auto; Speakers & TVs: waits for Connect on the desktop).
 */
enum class SettingsPage(val key: String, val group: SettingsRootGroup, val shown: Boolean = true) {
    LOOKS("looks", SettingsRootGroup.MAKE_IT_YOURS),
    THEME_COLORS("theme_colors", SettingsRootGroup.MAKE_IT_YOURS),
    TEXT_ICONS("text_icons", SettingsRootGroup.MAKE_IT_YOURS),
    PLAYER("player", SettingsRootGroup.MAKE_IT_YOURS),
    LYRICS_SING("lyrics_sing", SettingsRootGroup.MAKE_IT_YOURS),
    HOME_LIBRARY("home_library", SettingsRootGroup.MAKE_IT_YOURS),
    SIDEBAR_PLAYER_BAR("tabs_mini_player", SettingsRootGroup.MAKE_IT_YOURS),
    PLAYBACK("playback", SettingsRootGroup.LISTENING),
    SOUND_QUALITY("sound_quality", SettingsRootGroup.LISTENING),
    KEYS_MOUSE("gestures_buttons", SettingsRootGroup.LISTENING),
    DOWNLOADS_DATA("downloads_data", SettingsRootGroup.YOUR_MUSIC),
    SCANS("scans", SettingsRootGroup.YOUR_MUSIC),
    RECOMMENDATIONS_HISTORY("recommendations_history", SettingsRootGroup.YOUR_MUSIC),
    CAR("car", SettingsRootGroup.CONNECTIONS, shown = false),
    SPEAKERS_TVS_BROWSER("speakers_tvs_browser", SettingsRootGroup.CONNECTIONS),
    ACCOUNTS_SHARING("accounts_sharing", SettingsRootGroup.CONNECTIONS),
    LANGUAGE_REGION("language_region", SettingsRootGroup.APP),
    BACKUP_ABOUT("backup_about", SettingsRootGroup.APP);

    /** The page's name: the phone's, or its desktop version's. */
    val title: String get() = when (this) {
        LOOKS -> tr(R.string.looks)
        THEME_COLORS -> tr(R.string.root_theme_colors)
        TEXT_ICONS -> tr(R.string.root_text_icons)
        PLAYER -> tr(R.string.player)
        LYRICS_SING -> tr(R.string.lyrics_sing)
        HOME_LIBRARY -> tr(R.string.home_library)
        SIDEBAR_PLAYER_BAR -> DesktopWords.SIDEBAR_PLAYER_BAR
        PLAYBACK -> tr(R.string.playback)
        SOUND_QUALITY -> tr(R.string.root_sound_quality)
        KEYS_MOUSE -> DesktopWords.KEYS_MOUSE
        DOWNLOADS_DATA -> tr(R.string.root_downloads_data)
        SCANS -> tr(R.string.full_scan_group)
        RECOMMENDATIONS_HISTORY -> tr(R.string.root_recommendations_history)
        CAR -> tr(R.string.root_car)
        SPEAKERS_TVS_BROWSER -> tr(R.string.speakers_tvs_browser)
        ACCOUNTS_SHARING -> tr(R.string.root_accounts_sharing)
        LANGUAGE_REGION -> tr(R.string.language_and_region)
        BACKUP_ABOUT -> tr(R.string.backup_about)
    }

    /** The page's mark on the root: the phone's drawing. */
    val icon: ImageVector get() = when (this) {
        LOOKS -> PrismIcons.Looks
        THEME_COLORS -> PrismIcons.Palette
        TEXT_ICONS -> PrismIcons.Signature
        PLAYER -> PrismIcons.PlayCircle
        LYRICS_SING -> PrismIcons.Lyrics
        HOME_LIBRARY -> PrismIcons.Home
        SIDEBAR_PLAYER_BAR -> PrismIcons.Customize
        PLAYBACK -> PrismIcons.PlaylistPlay
        SOUND_QUALITY -> PrismIcons.Equalizer
        KEYS_MOUSE -> PrismIcons.Touch
        DOWNLOADS_DATA -> PrismIcons.DownloadCircle
        SCANS -> PrismIcons.named("Sync")
        RECOMMENDATIONS_HISTORY -> PrismIcons.History
        CAR -> PrismIcons.Car
        SPEAKERS_TVS_BROWSER -> PrismIcons.Cast
        ACCOUNTS_SHARING -> PrismIcons.Groups
        LANGUAGE_REGION -> PrismIcons.Globe
        BACKUP_ABOUT -> PrismIcons.Info
    }

    companion object {
        /** The pages shown on this computer, in the root's order. */
        val onDesktop: List<SettingsPage> get() = entries.filter { it.shown }

        fun of(key: String?): SettingsPage? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Where a phone settings route (`prism://settings/<key>?find=<group>`) lands on this computer: the page's own key,
 * a key of before 1.8.4 (the phone's alias table), a hidden page (Android Auto's Car) sent to the nearest meaningful
 * page, or [Target.known] false for a page the desktop doesn't have. Never silently falls back to Looks.
 */
object SettingsRoutes {
    data class Target(val page: SettingsPage?, val find: String? = null, val known: Boolean = true)

    /** A page key of before 1.8.4: its page and, unless the link names its own group, the group it opens at. */
    private class Alias(val page: SettingsPage, val findRes: Int? = null, val findText: String? = null) {
        fun find(): String? = findRes?.let { tr(it) } ?: findText
    }

    // Resource ids and literals only: the words are resolved per call, so switching language never leaves stale strings.
    private val aliases: Map<String, Alias> = mapOf(
        "appearance" to Alias(SettingsPage.THEME_COLORS),
        "looks" to Alias(SettingsPage.LOOKS),
        "color" to Alias(SettingsPage.THEME_COLORS, findRes = R.string.spectrum),
        "glass" to Alias(SettingsPage.THEME_COLORS, findRes = R.string.backgrounds),
        "text" to Alias(SettingsPage.TEXT_ICONS),
        "icons" to Alias(SettingsPage.TEXT_ICONS, findRes = R.string.icons),
        "interface" to Alias(SettingsPage.SIDEBAR_PLAYER_BAR),
        "home" to Alias(SettingsPage.HOME_LIBRARY),
        "player" to Alias(SettingsPage.PLAYER),
        "lyrics_look" to Alias(SettingsPage.LYRICS_SING),
        "lyrics" to Alias(SettingsPage.LYRICS_SING, findRes = R.string.sources),
        "sound" to Alias(SettingsPage.PLAYBACK),
        "controls" to Alias(SettingsPage.KEYS_MOUSE),
        "library" to Alias(SettingsPage.RECOMMENDATIONS_HISTORY),
        "downloads" to Alias(SettingsPage.DOWNLOADS_DATA),
        "devices" to Alias(SettingsPage.SPEAKERS_TVS_BROWSER),
        "connect" to Alias(SettingsPage.SPEAKERS_TVS_BROWSER),
        "discord" to Alias(SettingsPage.ACCOUNTS_SHARING, findRes = R.string.discord),
        "lastfm" to Alias(SettingsPage.ACCOUNTS_SHARING, findText = "Last.fm"),
        "spotify" to Alias(SettingsPage.ACCOUNTS_SHARING, findRes = R.string.spotify),
        "language" to Alias(SettingsPage.LANGUAGE_REGION),
        "about" to Alias(SettingsPage.BACKUP_ABOUT),
        "licenses" to Alias(SettingsPage.BACKUP_ABOUT),
    )

    /**
     * An old group that moved to another page: from the old page keys, matching the group's title in any language (a
     * link written on a phone in French or German still opens the right page here) or its stable key.
     */
    private class Moved(
        val fromKeys: Set<String>,
        val ids: List<Int>,
        val keys: List<String>,
        val page: SettingsPage,
    ) {
        fun matches(group: String): Boolean {
            val g = normalize(group)
            if (keys.any { normalize(it) == g || normalize(it.replace('_', ' ')) == g }) return true
            return ids.any { id -> Strings.translations(id).any { normalize(it) == g } }
        }
    }

    private val movedGroups: List<Moved> = listOf(
        Moved(setOf("downloads"), listOf(R.string.full_scan_group), listOf("scans", "full_scan_group"), SettingsPage.SCANS),
        Moved(setOf("downloads"), listOf(R.string.music_videos), listOf("music_videos", "music_videos_label"), SettingsPage.SCANS),
        Moved(setOf("library"), listOf(R.string.analysis_group), listOf("analysis_group", "sound_analysis"), SettingsPage.SCANS),
        Moved(setOf("sound"), listOf(R.string.quality, R.string.sound), listOf("quality", "sound"), SettingsPage.SOUND_QUALITY),
        Moved(setOf("devices"), listOf(R.string.sharing_and_links), listOf("sharing_and_links"), SettingsPage.ACCOUNTS_SHARING),
        Moved(setOf("icons"), listOf(R.string.home_screen_widgets), listOf("home_screen_widgets"), SettingsPage.THEME_COLORS),
        Moved(setOf("library"), listOf(R.string.liked_songs), listOf("liked_songs"), SettingsPage.HOME_LIBRARY),
        Moved(setOf("library"), listOf(R.string.imp_title), listOf("imp_title", "bring_your_history"), SettingsPage.ACCOUNTS_SHARING),
        Moved(setOf("appearance"), listOf(R.string.customize_this), listOf("customize_this"), SettingsPage.LOOKS),
    )

    private fun normalize(text: String): String =
        text.trim().lowercase(java.util.Locale.ROOT).replace(Regex("\\s+"), " ")

    /** The page a group title belongs to now: the moved groups, then the page rows the search index knows. */
    private fun ownerOfGroup(group: String): SettingsPage? {
        movedGroups.firstOrNull { it.matches(group) }?.let { return it.page }
        val g = normalize(group)
        return SettingsIndexData.entries()
            .firstOrNull { it.second?.let(::normalize) == g }
            ?.let { SettingsPage.of(it.first) }
            ?.takeIf { it.shown }
    }

    fun resolve(key: String?, find: String? = null): Target {
        val group = find?.trim()?.takeIf { it.isNotBlank() }
        if (key.isNullOrBlank()) {
            if (group == null) return Target(null, null)
            // A link with only a group name opens the page that group lives on rather than falling back to Looks.
            return Target(ownerOfGroup(group), group)
        }
        val own = SettingsPage.of(key)
        if (own != null) {
            if (own.shown) return Target(own, group)
            // Hidden pages (Car is Android Auto only) land on a meaningful page rather than a blank one.
            val fallback = if (own == SettingsPage.CAR) SettingsPage.SPEAKERS_TVS_BROWSER else SettingsPage.onDesktop.firstOrNull()
            return Target(fallback, group)
        }
        if (group != null) {
            val moved = movedGroups.firstOrNull { key in it.fromKeys && it.matches(group) }
            if (moved != null) return Target(moved.page, group)
        }
        val alias = aliases[key] ?: return Target(null, group, known = false)
        return Target(alias.page, group ?: alias.find())
    }
}

/** What a page is, for the screen: its keys (for Reset this page and the reach test), its root line, its content. */
interface PageSpec {
    /** Every stored key this page's rows write (Reset this page puts them back). */
    val keys: List<String>

    /** The page's line on the root: its state in a few words. */
    fun value(s: AppSettings): String = ""

    @Composable
    fun Content(ctx: PageContext)
}
