package desktop.app

import com.prism.music.R
import com.prism.music.data.model.NextResult
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.ui.settings.SettingsRoutes
import desktop.ui.state.Route
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Path

/**
 * Parsed launch targets for B49 (Links and files): YouTube / YouTube Music links, `prism://` deep links,
 * and local audio files passed via CLI args, single-instance handoff, paste-into-search, or drag-and-drop.
 */
sealed interface LaunchTarget {
    /** [listId]: the link's own list, played from this song (the phone's I326). */
    data class Song(val videoId: String, val listId: String? = null) : LaunchTarget
    /** A `watch_videos?video_ids=…` link. */
    data class Videos(val videoIds: List<String>) : LaunchTarget
    data class Playlist(val listId: String, val autoPlay: Boolean = false) : LaunchTarget
    data class Album(val browseId: String) : LaunchTarget
    data class Podcast(val browseId: String) : LaunchTarget
    data class Artist(val channelId: String) : LaunchTarget
    data class PrismRoute(
        val route: Route?,
        val openPlayer: Boolean = false,
        val replayLink: String? = null,
        /** Open the Recognize dialog, starting to listen. */
        val recognize: Boolean = false,
        /** Open the Recognize dialog on its history (prism://recognized), without listening. */
        val recognizeHistory: Boolean = false,
        /** A short message for the window's status line (e.g. an unknown settings page). */
        val notice: String? = null,
    ) : LaunchTarget
    data class Files(val paths: List<Path>) : LaunchTarget
    /** A `.prismlook` file dropped or passed via Open with. */
    data class LookFile(val path: Path) : LaunchTarget
    /** A party by link (1.9.1), in [text]; read by the party's clock (desktop.connect.DesktopTogether.open). */
    data class Party(val text: String) : LaunchTarget
}

/** Shell commands Prism understands besides links/files (tray, Jump List, hotkeys, screensaver, ambient). */
enum class ShellCommand(val id: String) {
    AMBIENT("ambient"),
    PLAY_PAUSE("play_pause"),
    NEXT("next"),
    PREVIOUS("previous"),
    TOGGLE_LIKE("toggle_like"),
    SCREENSAVER_START("screensaver"),
    SCREENSAVER_PREVIEW("screensaver_preview"),
    SCREENSAVER_CONFIG("screensaver_config"),
}

/** A parsed shell command, with the parent window handle for Windows' screensaver `/p`/`/c` forms when given. */
data class ShellLaunch(val command: ShellCommand, val hwnd: Long? = null)

/** Supported music file extensions registered by the Windows installer and accepted by drag-and-drop / CLI. */
val SUPPORTED_AUDIO_EXTENSIONS: Set<String> = setOf(
    "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma", "webm",
)

/** Look files accepted from drag-and-drop and Open with. */
val LOOK_FILE_EXTENSIONS: Set<String> = setOf("prismlook", "zip")

/**
 * Links and files on their way to the window: each is handled once (a window opened again from the tray doesn't get
 * them again), and kept until there is a window to take it.
 */
class LaunchInbox {
    private val channel = Channel<List<String>>(16)
    val args: Flow<List<String>> = channel.receiveAsFlow()
    fun offer(args: List<String>) { channel.trySend(args) }
}

object LaunchLinks {
    /**
     * Parses a single pasted or dropped link (`music.youtube.com`, `youtube.com`, `youtu.be`, or `prism://`).
     * Returns null for plain search queries or unsupported URLs.
     */
    fun parseLink(raw: String?): LaunchTarget? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        com.prism.music.playback.together.PartyLink.findIn(trimmed, System.currentTimeMillis())?.let { return LaunchTarget.Party(trimmed) }
        val url = extractUrl(trimmed) ?: return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        return when (scheme) {
            "prism" -> parsePrismUri(uri, url)
            "http", "https" -> parseYouTubeUri(uri)
            else -> null
        }
    }

    /**
     * Parses command-line arguments (or single-instance handoff arguments) into [LaunchTarget]s.
     * Local audio files are grouped into a single [LaunchTarget.Files] entry.
     */
    /**
     * Parses Prism's shell commands from arguments: `--ambient`; the Jump List/hotkey actions `--play-pause`,
     * `--next`, `--previous`, `--toggle-like`; and Windows' screensaver forms `/s` (start), `/p [hwnd]` (preview) and
     * `/c [hwnd]` (configure). Null when [args] hold no shell command.
     */
    fun parseShell(args: List<String>): ShellLaunch? {
        val cleaned = args.map { it.trim().trim('"') }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return null
        val lower = cleaned.map { it.lowercase() }
        if (lower.any { it == "--ambient" }) return ShellLaunch(ShellCommand.AMBIENT)
        if (lower.any { it == "--play-pause" }) return ShellLaunch(ShellCommand.PLAY_PAUSE)
        if (lower.any { it == "--next" }) return ShellLaunch(ShellCommand.NEXT)
        if (lower.any { it == "--previous" }) return ShellLaunch(ShellCommand.PREVIOUS)
        if (lower.any { it == "--toggle-like" || it == "--like" }) return ShellLaunch(ShellCommand.TOGGLE_LIKE)
        for ((i, a) in lower.withIndex()) {
            when {
                a == "/s" || a == "-s" || a == "--screensaver" -> return ShellLaunch(ShellCommand.SCREENSAVER_START)
                a == "/p" || a == "-p" || a.startsWith("/p:") -> {
                    val inline = if (a.startsWith("/p:")) cleaned[i].substringAfter(':') else cleaned.getOrNull(i + 1)
                    return ShellLaunch(ShellCommand.SCREENSAVER_PREVIEW, parseHwnd(inline))
                }
                a == "/c" || a == "-c" || a == "--screensaver-config" || a.startsWith("/c:") -> {
                    val inline = if (a.startsWith("/c:")) cleaned[i].substringAfter(':') else cleaned.getOrNull(i + 1)
                    return ShellLaunch(ShellCommand.SCREENSAVER_CONFIG, parseHwnd(inline))
                }
            }
        }
        return null
    }

    private fun parseHwnd(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        return if (s.startsWith("0x", ignoreCase = true)) s.drop(2).toLongOrNull(16) else s.toLongOrNull()
    }

    /**
     * Whether launching Prism with [args] is a background command: it should run in the already-running Prism without
     * bringing its main window to the front (screensaver start/preview, ambient, and player/hotkey actions).
     */
    fun isBackgroundLaunch(args: List<String>): Boolean = when (parseShell(args)?.command) {
        ShellCommand.AMBIENT, ShellCommand.PLAY_PAUSE, ShellCommand.NEXT, ShellCommand.PREVIOUS, ShellCommand.TOGGLE_LIKE,
        ShellCommand.SCREENSAVER_START, ShellCommand.SCREENSAVER_PREVIEW -> true
        else -> false
    }

    /**
     * Whether a notification link needs the window's own link handling (a YouTube/YouTube Music song or list, or any
     * non-Replay Prism deep link such as releases/account/recognize) rather than only [desktop.services.routeOf]'s route.
     */
    fun notificationLinkHandledByWindow(link: String): Boolean = when (val t = parseLink(link)) {
        is LaunchTarget.Song, is LaunchTarget.Videos, is LaunchTarget.Playlist, is LaunchTarget.Album,
        is LaunchTarget.Artist, is LaunchTarget.Podcast -> true
        is LaunchTarget.PrismRoute -> t.replayLink == null
        else -> false
    }

    /** Whether a notification link is a Replay/Rewind/Recap one, which opens its story on Replay instead of a route. */
    fun isReplayNotificationLink(link: String): Boolean {
        val t = parseLink(link)
        if (t is LaunchTarget.PrismRoute && t.replayLink != null) return true
        val host = link.trim().substringAfter("prism://", "").substringBefore('?').substringBefore('/')
        return host in setOf("replay", "rewind", "recap")
    }

    fun parseArgs(args: List<String>): List<LaunchTarget> {
        val targets = mutableListOf<LaunchTarget>()
        val files = mutableListOf<Path>()
        for (raw in args) {
            val arg = raw.trim().trim('"')
            if (arg.isEmpty()) continue
            // Shell flags and screensaver commands aren't links or files (parseShell reads them separately).
            if (parseShell(listOf(arg)) != null) continue
            val link = parseLink(arg)
            if (link != null) {
                targets += link
                continue
            }
            if (arg.startsWith("-")) continue
            val path = parseAudioPath(arg)
            if (path != null) {
                files.add(path)
            } else {
                parseLookPath(arg)?.let { targets += LaunchTarget.LookFile(it) }
            }
        }
        if (files.isNotEmpty()) {
            targets += LaunchTarget.Files(files)
        }
        return targets
    }

    /** Returns a [Path] if [arg] is a `file://` URI or local path with a supported audio extension. */
    fun parseAudioPath(arg: String): Path? = parsePathWith(arg, SUPPORTED_AUDIO_EXTENSIONS)

    /** Returns a [Path] if [arg] is a `.prismlook` (or zip) Look file. */
    fun parseLookPath(arg: String): Path? = parsePathWith(arg, LOOK_FILE_EXTENSIONS)

    private fun parsePathWith(arg: String, extensions: Set<String>): Path? {
        val candidate = if (arg.startsWith("file:", ignoreCase = true)) {
            runCatching { Path.of(URI(arg)) }.getOrNull() ?: return null
        } else {
            runCatching { Path.of(arg) }.getOrNull() ?: return null
        }
        val name = candidate.fileName?.toString() ?: return null
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext in extensions) candidate else null
    }

    /** Filters a list of arbitrary paths (e.g. from drag-and-drop) to supported audio files. */
    fun filterAudioPaths(paths: List<Path>): List<Path> =
        paths.filter { p ->
            val ext = p.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            ext in SUPPORTED_AUDIO_EXTENSIONS
        }

    /** Filters a list of arbitrary paths to `.prismlook`/zip Look files. */
    fun filterLookPaths(paths: List<Path>): List<Path> =
        paths.filter { p ->
            val ext = p.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            ext in LOOK_FILE_EXTENSIONS
        }

    private fun extractUrl(text: String): String? {
        if (text.startsWith("prism://", ignoreCase = true)) return text.substringBefore(' ')
        val m = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(text) ?: return null
        return m.value.trimEnd('.', ',', ')', '"', '\'')
    }

    private fun queryMap(uri: URI): Map<String, String> =
        uri.rawQuery.orEmpty().split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            if (key.isBlank()) null
            else key to runCatching { URLDecoder.decode(if (eq >= 0) part.substring(eq + 1) else "", "UTF-8") }.getOrDefault("")
        }.toMap()

    private fun pathSegments(uri: URI): List<String> =
        uri.path.orEmpty().split('/').filter { it.isNotBlank() }

    private fun parseYouTubeUri(uri: URI): LaunchTarget? {
        val host = uri.host?.lowercase() ?: return null
        val isYtm = host == "music.youtube.com"
        val isYt = host == "youtube.com" || host == "www.youtube.com" || host == "m.youtube.com"
        val isShort = host == "youtu.be"
        if (!isYtm && !isYt && !isShort) return null

        val path = pathSegments(uri)
        val q = queryMap(uri)
        val v = q["v"]?.takeIf { it.isNotBlank() }
        val list = q["list"]?.takeIf { it.isNotBlank() }

        val ids = com.prism.music.data.ShareLinks.watchVideoIds(path, q["video_ids"])
        return when {
            isShort -> path.firstOrNull()?.takeIf { it.isNotBlank() }?.let { LaunchTarget.Song(it) }
            ids.isNotEmpty() -> LaunchTarget.Videos(ids)
            v != null -> LaunchTarget.Song(v, list?.takeUnless { com.prism.music.data.ShareLinks.isSingleSongRadio(v, it) })
            path.firstOrNull() == "shorts" && path.size > 1 -> LaunchTarget.Song(path[1])
            list != null -> LaunchTarget.Playlist(list)
            path.firstOrNull() in setOf("live", "embed") && path.size > 1 && path[1] !in setOf("videoseries", "live_stream") -> LaunchTarget.Song(path[1])
            path.firstOrNull() == "browse" && path.size > 1 -> {
                val id = path[1]
                when {
                    id.startsWith("MPRE") -> LaunchTarget.Album(id)
                    id.startsWith("MPSP") -> LaunchTarget.Podcast(id)
                    id.startsWith("VL") -> LaunchTarget.Playlist(id.removePrefix("VL"))
                    else -> null
                }
            }
            path.firstOrNull() == "channel" && path.size > 1 -> LaunchTarget.Artist(path[1])
            else -> null
        }
    }

    private fun settingsTarget(key: String?, find: String?): LaunchTarget.PrismRoute {
        val target = SettingsRoutes.resolve(key, find)
        if (!target.known) {
            // Unknown pages land on the settings root (never Looks) with a notice.
            return LaunchTarget.PrismRoute(
                route = Route.Settings(page = null, find = target.find),
                notice = tr(R.string.d_settings_page_not_found),
            )
        }
        return LaunchTarget.PrismRoute(Route.Settings(target.page?.key, target.find))
    }

    private fun parsePrismUri(uri: URI, raw: String): LaunchTarget? {
        val host = uri.host?.lowercase().orEmpty()
        val path = pathSegments(uri)
        val q = queryMap(uri)
        return when (host) {
            "watch" -> q["v"]?.takeIf { it.isNotBlank() }?.let { LaunchTarget.Song(it) }
            "play" -> q["list"]?.takeIf { it.isNotBlank() }?.let { LaunchTarget.Playlist(it, autoPlay = true) }
                ?: q["v"]?.takeIf { it.isNotBlank() }?.let { LaunchTarget.Song(it) }
            "player" -> LaunchTarget.PrismRoute(route = null, openPlayer = true)
            "search" -> LaunchTarget.PrismRoute(Route.Search(q["q"].orEmpty()))
            "liked" -> LaunchTarget.PrismRoute(Route.PlaylistPage("LM"))
            "replay", "rewind", "recap" -> LaunchTarget.PrismRoute(Route.Replay, replayLink = raw)
            "releases" -> LaunchTarget.PrismRoute(Route.NewReleases)
            "home" -> LaunchTarget.PrismRoute(Route.Home)
            "explore" -> LaunchTarget.PrismRoute(Route.Explore)
            "library" -> LaunchTarget.PrismRoute(Route.Library)
            "podcasts" -> LaunchTarget.PrismRoute(Route.Podcasts)
            "downloads" -> LaunchTarget.PrismRoute(Route.Downloads)
            "saved", "saved-while-playing" -> LaunchTarget.PrismRoute(Route.SavedWhilePlaying)
            "moods" -> LaunchTarget.PrismRoute(Route.Moods)
            "feed" -> LaunchTarget.PrismRoute(Route.Feed)
            "account", "prism-account" -> LaunchTarget.PrismRoute(Route.PrismAccount(onboarding = false))
            "pick-artists", "pickartists" -> LaunchTarget.PrismRoute(Route.PickArtists(onboarding = false))
            "exclusions" -> LaunchTarget.PrismRoute(Route.Exclusions)
            "genres", "genre-playlists" -> LaunchTarget.PrismRoute(Route.GenrePlaylists(editId = path.firstOrNull()))
            "soundproof" -> LaunchTarget.PrismRoute(Route.SoundProof)
            "setup" -> LaunchTarget.PrismRoute(Route.Setup)
            "welcome" -> LaunchTarget.PrismRoute(Route.Welcome)
            "import" -> LaunchTarget.PrismRoute(Route.Settings("accounts_sharing"))
            "recognize" -> LaunchTarget.PrismRoute(route = null, recognize = true)
            "recognized" -> LaunchTarget.PrismRoute(route = null, recognizeHistory = true)
            "pair" -> LaunchTarget.PrismRoute(Route.Settings("speakers_tvs_browser"))
            "looks" -> settingsTarget("looks", q["find"])
            "bring" -> settingsTarget("accounts_sharing", q["find"])
            "connect" -> settingsTarget("connect", q["find"])
            "spotify" -> settingsTarget("spotify", q["find"])
            "lastfm" -> settingsTarget("lastfm", q["find"])
            "settings" -> settingsTarget(path.firstOrNull(), q["find"])
            "mix" -> path.firstOrNull()?.let { LaunchTarget.PrismRoute(Route.Mix(it)) }
            "blends" -> LaunchTarget.PrismRoute(Route.Blend)
            "blend" -> path.firstOrNull()?.let { LaunchTarget.PrismRoute(Route.BlendDetail(it)) } ?: LaunchTarget.PrismRoute(Route.Blend)
            else -> null
        }
    }
}

/** The songs a watch link with a list brings, where to start, and how to get the rest. */
internal class WatchList(val songs: List<Song>, val start: Int, val rest: suspend () -> List<Song>)

/**
 * The list of a `watch?v=…&list=…` link, from its song (the phone's `loadWatchQueue`); null when YouTube gives none.
 * A list that doesn't have the song in its first page plays after it.
 */
internal suspend fun loadWatchList(
    videoId: String,
    listId: String,
    next: suspend (videoId: String?, listId: String?, continuation: String?) -> NextResult,
): WatchList? {
    val clean = listId.removePrefix("VL")
    val first = runCatching { next(videoId, clean, null) }.getOrNull()?.takeIf { it.songs.isNotEmpty() } ?: return null
    val found = first.songs.indexOfFirst { it.id == videoId || first.counterparts[it.id] == videoId }
    val mix = com.prism.music.data.PrismLibrary.isMix(clean)
    var songs = first.songs
    if (found < 0 && !mix) {
        val linked = runCatching { next(videoId, null, null).songs.firstOrNull { it.id == videoId } }.getOrNull()
        songs = listOf(linked ?: Song(id = videoId, title = videoId)) + songs
    }
    val rest: suspend () -> List<Song> = {
        val more = ArrayList<Song>()
        var token = first.continuation.takeUnless { mix || first.isInfinite }
        val seen = HashSet<String>()
        while (token != null && first.songs.size + more.size < 1000 && seen.add(token)) {
            val page = runCatching { next(null, null, token) }.getOrNull() ?: break
            more += page.songs.filter { it.id != videoId || found >= 0 }
            token = page.continuation
        }
        more
    }
    return WatchList(songs, found.coerceAtLeast(0), rest)
}
