package com.prism.music.ui.player

import com.prism.music.R
import com.prism.music.data.prefs.CanvasPrefs
import com.prism.music.tr
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.prism.music.data.model.Song
import com.prism.music.data.MoreFrom
import com.prism.music.data.prefs.MenuAction
import com.prism.music.data.prefs.MenuGroup
import com.prism.music.data.prefs.PlayerButton
import com.prism.music.data.prefs.availableForLocal
import com.prism.music.data.prefs.episodeMenuFromPlayer
import com.prism.music.data.prefs.menuChoices
import com.prism.music.data.prefs.menuFolds
import com.prism.music.data.prefs.menuFromPlayer
import com.prism.music.data.prefs.menuLayout
import com.prism.music.data.prefs.orderFor
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Routes
import com.prism.music.ui.components.ActionGroup
import com.prism.music.data.shown
import com.prism.music.ui.components.ActionHeader
import com.prism.music.ui.components.ActionItem
import com.prism.music.ui.components.ActionSheet
import com.prism.music.ui.components.DragGrip
import com.prism.music.ui.components.Eyebrow
import com.prism.music.ui.components.PlaylistPicker
import com.prism.music.ui.components.QuickActionTile
import com.prism.music.ui.components.QuickActions
import com.prism.music.ui.components.ReorderList
import com.prism.music.ui.components.SheetIconButton
import com.prism.music.ui.components.pane
import com.prism.music.ui.components.runAction
import com.prism.music.ui.components.shareTarget
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalUi
import kotlinx.coroutines.launch

/**
 * The player's ⋯ menu, in the app's frosted look (the song's cover as frosted glass): like and share up top, four quick
 * tiles, then This song, Lyrics, Playing and Help (1.8.0). What the listener hid with "Edit this menu" folds under "More"
 * at the end, never gone; "Player settings" and "Edit this menu" always stay. What the player's hidden parts did (its
 * lyrics and queue buttons, previous / next…) shows under Playing, so hiding a part never takes a feature away.
 */
@Composable
fun PlayerOptionsSheet(
    song: Song,
    hasCanvas: Boolean,
    statsShown: Boolean,
    hasNext: Boolean,
    onLyricsSource: () -> Unit,
    onLyricsTiming: () -> Unit,
    onRedownloadLyrics: () -> Unit,
    /** 1.8.9 (S1): the song has plain or synced lyrics that the listener can sync line by line. */
    canSyncLyrics: Boolean = false,
    onSyncLyrics: () -> Unit = {},
    /** 1.8.9 (S2): the song's current lyrics are the listener's own sync, ready to share to LRCLIB. */
    canShareLrclib: Boolean = false,
    onShareLrclib: () -> Unit = {},
    /** 1.8.9 (S2): opens Sync it yourself on the current lyrics' adjust step, whose save offers Share to LRCLIB. */
    onReportWrongLyrics: () -> Unit = {},
    onToggleStats: () -> Unit,
    onSleepTimer: () -> Unit,
    onCollapse: () -> Unit,
    /** Speed & pitch for songs (1.7.8, R12). */
    onSpeedPitch: () -> Unit = {},
    /** The lyrics have lines in a script other than Latin letters: romanizing them is offered. */
    romanizable: Boolean = false,
    /** The song has Japanese lyrics: Japanese word mining toggle is offered in the menu. */
    japaneseLyrics: Boolean = false,
    onSing: () -> Unit = {},
    onEnhance: () -> Unit = {},
    // What the player's hidden parts did (1.8.0).
    onOpenLyrics: () -> Unit = {},
    onOpenQueue: () -> Unit = {},
    videoMode: Boolean = false,
    videoAvailable: Boolean = false,
    onVideoMode: (Boolean) -> Unit = {},
    onButton: (PlayerButton) -> Unit = {},
    /** 1.8.6: the loop from the song's music video the player shows now, if that is what it shows. */
    shownClip: com.prism.music.data.canvas.VideoClip? = null,
    /** #632: automatic translation failed/was refused, so tapping Translate asks again. */
    translateFailed: Boolean = false,
    onRetryTranslate: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val c = LocalContainer.current
    val nav = LocalNavigator.current
    val context = LocalContext.current
    val liked by c.library.likedIds.collectAsState()
    val pinnedSongIds by c.library.pinnedSongIds.collectAsState()
    val downloads by c.downloadState.collectAsState()
    val videos by c.videoState.collectAsState()
    // The song's two Canvas switches: its animated cover off ([hidden]), its loop from the music video off ([hiddenLoops]).
    val hidden by c.canvas.hidden.collectAsState()
    val hiddenLoops by c.canvas.hiddenLoops.collectAsState()
    val hiddenSpotify by c.canvas.hiddenSpotify.collectAsState()
    val saved by c.canvas.saved.collectAsState()
    val clipChanges by c.canvasClips.changes.collectAsState()
    val clipRow by androidx.compose.runtime.produceState<com.prism.music.data.db.CanvasClipEntity?>(null, song.id, clipChanges) { value = c.canvasClips.row(song.id) }
    var canvasParts by remember { mutableStateOf(false) }
    var canvasUse by remember { mutableStateOf(false) }
    var canvasVideos by remember { mutableStateOf(false) }
    val sleepAt by c.player.sleepAt.collectAsState()
    val sleepEnd by c.player.sleepEndOfSong.collectAsState()
    val together by c.together.state.collectAsState()
    val disliked by c.library.dislikedIds.collectAsState()
    var pickPlaylist by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    // 1.8.6: how many songs "More from this…" adds, asked by holding either of them in the menu.
    var moreFromCountFor by remember { mutableStateOf<MoreFrom?>(null) }

    var outputs by remember { mutableStateOf(false) }
    var credits by remember { mutableStateOf(false) }
    if (credits) { com.prism.music.ui.components.SongCreditsSheet(song) { credits = false; onDismiss() }; return }
    if (canvasParts) { CanvasPartsSheet(song) { canvasParts = false; onDismiss() }; return }
    if (canvasVideos) { CanvasVideosSheet(song, clipRow?.videoId) { canvasVideos = false; onDismiss() }; return }
    if (canvasUse) { CanvasUseSheet(song, canvasUseNow(c.settings.current, clipRow, spotifys = c.canvas.spotifyAsked() && song.id !in hiddenSpotify && c.canvas.cached(song, spotifyOk = true, prismOk = false) != null)) { canvasUse = false; onDismiss() }; return }
    var details by remember { mutableStateOf(false) }
    if (details) { com.prism.music.ui.components.SongDetailsSheet(song) { details = false; onDismiss() }; return }
    var soundProfile by remember { mutableStateOf(false) }
    if (soundProfile) { com.prism.music.ui.components.SoundProfileSheet(song) { soundProfile = false; onDismiss() }; return }
    // Playlists people made around this song: a search by its title and artist, asked only when the row is picked.
    var relatedPlaylists by remember { mutableStateOf(false) }
    if (relatedPlaylists) {
        // A playlist picked here closes the player to the mini player, then opens its page: the page is what was asked
        // for, not the player it was picked from.
        com.prism.music.ui.components.RelatedPlaylistsSheet(
            song,
            onDismiss = { relatedPlaylists = false; onDismiss() },
            onBeforeOpen = onCollapse,
        )
        return
    }
    // 1.8.3: the listener's own title, artist, album and genre, kept on this phone (for YouTube songs too).
    var editingMetadata by remember { mutableStateOf(false) }
    if (editingMetadata) { com.prism.music.ui.components.MetadataEditorSheet(listOf(song)) { editingMetadata = false; onDismiss() }; return }
    var versions by remember { mutableStateOf(false) }
    val picks by c.versions.picks.collectAsState()
    if (versions) { com.prism.music.ui.components.SongVersionsSheet(song) { versions = false; onDismiss() }; return }
    // #305: the song's own cover, in the menu's place.
    var coverPick by remember { mutableStateOf(false) }
    if (coverPick) { com.prism.music.ui.components.CoverPickSheet(com.prism.music.ui.components.CoverFor.OfSong(song, c.covers.songKey(song.id))) { coverPick = false; onDismiss() }; return }
    if (pickPlaylist) { PlaylistPicker(song) { pickPlaylist = false; onDismiss() }; return }
    var tagging by remember { mutableStateOf(false) }
    if (tagging) { com.prism.music.ui.components.TagPicker(listOf(song), song.title) { tagging = false; onDismiss() }; return }
    val songTags by remember(song.id) { c.tags.tagsOf(song.id) }.collectAsState(emptyList())
    // Speakers and TVs, from the menu too (Reddit 1.7: "where's the cast button?").
    if (outputs) {
        val profile by c.account.profile.collectAsState()
        val name = (profile?.name ?: c.settings.current.accountName).trim().split(" ").firstOrNull()?.takeIf { it.isNotBlank() }?.let { tr(R.string.s_phone, it) } ?: tr(R.string.this_phone)
        OutputPickerSheet(name) { outputs = false; onDismiss() }
        return
    }
    if (sharing) { com.prism.music.ui.components.ShareSheet(song.shareTarget()) { sharing = false; onDismiss() }; return }
    // Edit this menu, in its place; done, the menu comes back as it now is. A file on the phone opens on its own tab.
    if (editing) { MenuEditorSheet(initialLocal = song.isLocal) { editing = false }; return }

    val isLiked = song.id in liked
    val dl = downloads[song.id]?.takeIf { it.state != androidx.media3.exoplayer.offline.Download.STATE_FAILED }
    val downloaded = dl?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED
    fun toast(text: String) = android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
    val sleepMin = if (sleepAt > 0) ((sleepAt - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1 else 0
    val sleeping = sleepAt > 0 || sleepEnd
    val sleepOvertime = sleepEnd && sleepAt <= System.currentTimeMillis()
    val inSession = together !is com.prism.music.playback.together.TogetherState.Idle
    val downloadItem = ActionItem(
        if (downloaded) PrismIcons.DownloadDone else PrismIcons.Download, tr(R.string.download),
        value = when { downloaded -> tr(R.string.downloaded); dl != null -> "${dl.percent.toInt().coerceAtLeast(0)}%"; else -> null },
        // Closes with the tap when the "Waiting for Wi-Fi" bar is about to show: the sheet is a window over it (I296).
        active = downloaded, keepOpen = dl != null || !c.downloads.wouldHint(song),
    ) { if (dl != null) c.downloads.remove(song.id) else c.downloads.downloadFromTap(song) }
    val sleepItem = ActionItem(
        PrismIcons.Moon, tr(R.string.sleep_timer),
        value = when { sleepOvertime -> tr(R.string.song_end); sleepAt > 0 -> tr(R.string.min, sleepMin); else -> null },
        active = sleeping, onClick = onSleepTimer,
    )

    val speed by c.player.episodeSpeed.collectAsState()
    val statsItem = ActionItem(PrismIcons.Stats, tr(R.string.stats_for_nerds), active = statsShown, onClick = onToggleStats)
    if (song.isEpisode) {
        val speeds = EPISODE_SPEEDS
        val episode = listOfNotNull(
            ActionItem(
                PrismIcons.Speed, tr(R.string.playback_speed_2), value = "${speed.toString().removeSuffix(".0")}×", active = speed != 1f, keepOpen = true,
            ) { c.player.setEpisodeSpeed(speeds[(speeds.indexOf(speed) + 1) % speeds.size]) },
            song.podcastId?.let { id -> ActionItem(PrismIcons.Podcasts, tr(R.string.go_to_podcast)) { onCollapse(); nav.go(Routes.podcast(id)) } },
            // What the episode's hidden row did (1.8.0): its queue.
            if (MenuAction.OPEN_QUEUE in c.settings.flow.collectAsState().value.episodeMenuFromPlayer())
                ActionItem(PrismIcons.Queue, tr(R.string.up_next), onClick = onOpenQueue) else null,
            statsItem,
        )
        ActionSheet(com.prism.music.data.PlaylistCovers.artOf(song), onDismiss) { close ->
            ActionHeader(com.prism.music.data.PlaylistCovers.artOf(song), song.shown.title, song.shown.artistText) {
                // (A feed's episode has no address on YouTube to share, and doesn't download.)
                if (!song.isRss) SheetIconButton(PrismIcons.Share, tr(R.string.share)) { sharing = true }
            }
            // An episode has no radio and goes in no playlist: download and sleep.
            QuickActions(listOfNotNull(downloadItem.takeIf { !song.isRss }, sleepItem.tile(MenuAction.SLEEP))) { runAction(it, close) }
            ActionGroup(tr(R.string.episode), episode) { runAction(it, close) }
        }
        return
    }

    val settings = c.settings.flow.collectAsState().value
    val translating = settings.lyrics.translate
    // Says which language, so turning it on for a song already in it explains itself.
    val translateInto = translateTargetName(settings)
    val singOn = c.sing.on.collectAsState().value
    val djOn = c.dj.on.collectAsState().value
    val cover = com.prism.music.data.canvas.CanvasRepository.albumKey(song)
    val musicSpeed by c.player.musicSpeed.collectAsState()
    val musicPitch by c.player.musicPitch.collectAsState()
    val local = song.isLocal
    val fromPlayer = settings.menuFromPlayer().toSet()
    // As it shows: a picked version's artists and album, with the listener's own edits (#328).
    val shown = song.shown

    // Every action this song has, by what it is ("Go to" one row per artist). A file on the phone has no download,
    // music video or speed (a Prism playlist is fine); its radio is Prism's own, from the listener's music.
    val items = linkedMapOf<MenuAction, List<ActionItem>>()
    fun put(a: MenuAction, item: ActionItem?) { if (item != null) items[a] = listOf(item) }
    // This song
    put(MenuAction.ADD_TO_PLAYLIST, ActionItem(PrismIcons.PlaylistAdd, tr(R.string.add_to_playlist), keepOpen = true) { pickPlaylist = true })
    if (com.prism.music.data.PinnedSongs.isEligible(song)) {
        val isPinned = song.id in pinnedSongIds
        put(
            MenuAction.PIN,
            ActionItem(
                if (isPinned) PrismIcons.PinFilled else PrismIcons.Pin,
                if (isPinned) tr(R.string.unpin) else tr(R.string.pin_to_the_top),
                active = isPinned,
            ) { c.library.setSongPinned(song, !isPinned) },
        )
    }
    put(MenuAction.TAGS, ActionItem(PrismIcons.Tag, tr(R.string.add_a_tag), value = com.prism.music.ui.components.tagsValue(songTags), active = songTags.isNotEmpty(), keepOpen = true) { tagging = true })
    // A YouTube song shows its edits on this phone just as a file does (the file and YouTube Music stay as they are).
    put(MenuAction.EDIT_METADATA, ActionItem(PrismIcons.Edit, tr(R.string.edit_metadata), active = c.metadata.of(song.id) != null, keepOpen = true) { editingMetadata = true })
    put(MenuAction.RADIO, ActionItem(PrismIcons.Radio, tr(R.string.start_radio)) { c.player.playRadio(song, announce = true) })
    if (!local) put(MenuAction.DOWNLOAD, downloadItem)
    // A file's album and artist are the phone's: their pages are in Local files.
    val localTrack = if (local && shown.isLocal) c.localMusic.track(shown.id) else null
    if (localTrack != null) {
        if (shown.album?.title?.isNotBlank() == true) put(
            MenuAction.ALBUM, ActionItem(PrismIcons.Album, tr(R.string.go_to_album)) { onCollapse(); com.prism.music.ui.screens.localAlbumRoute(c, shown)?.let { nav.go(it) } },
        )
        shown.primaryArtist.takeIf { it.isNotBlank() }?.let { name ->
            items[MenuAction.ARTIST] = listOf(ActionItem(PrismIcons.Person, tr(R.string.go_to, name)) { onCollapse(); com.prism.music.ui.screens.localArtistRoute(c, shown)?.let { nav.go(it) } })
        }
    } else {
        put(MenuAction.ALBUM, shown.album?.id?.let { id -> ActionItem(PrismIcons.Album, tr(R.string.go_to_album)) { onCollapse(); nav.go(Routes.album(id)) } })
        com.prism.music.ui.components.goToArtists(shown) { route -> onCollapse(); nav.go(route) }.takeIf { it.isNotEmpty() }?.let { items[MenuAction.ARTIST] = it }
    }
    // 1.8.6: a shuffled handful of the artist's or the album's songs, right after this one. Holding either asks how many.
    val moreFromCount = settings.view.parts.moreFromCount
    if (!song.isEpisode && shown.artists.isNotEmpty()) put(
        MenuAction.MORE_FROM_ARTIST,
        ActionItem(
            PrismIcons.Person, tr(R.string.more_from_this_artist), value = com.prism.music.data.model.songCount(moreFromCount),
            onLongClick = { moreFromCountFor = MoreFrom.ARTIST }, longClickLabel = tr(R.string.more_from_how_many),
        ) { addMoreFrom(c, shown, MoreFrom.ARTIST) },
    )
    if (!song.isEpisode && shown.album?.let { it.id != null || local } == true) put(
        MenuAction.MORE_FROM_ALBUM,
        ActionItem(
            PrismIcons.Album, tr(R.string.more_from_this_album), value = com.prism.music.data.model.songCount(moreFromCount),
            onLongClick = { moreFromCountFor = MoreFrom.ALBUM }, longClickLabel = tr(R.string.more_from_how_many),
        ) { addMoreFrom(c, shown, MoreFrom.ALBUM) },
    )
    // Playlists people made around the song: discovery beyond the artist's own page and the radio.
    if (!song.isEpisode && !local && !song.isLive && !song.isUpload) put(
        MenuAction.PLAYLISTS_WITH_SONG,
        ActionItem(PrismIcons.QueueMusic, tr(R.string.playlists_with_this_song), keepOpen = true) { relatedPlaylists = true },
    )
    if (!song.isEpisode && !local && !song.isLive) put(MenuAction.CREDITS, ActionItem(PrismIcons.Info, tr(R.string.song_credits), keepOpen = true) { credits = true })
    // As in the song menu: YouTube has nothing to say about the listener's own uploads.
    if (!song.isEpisode && !local && !song.isLive && !song.isUpload) put(MenuAction.DETAILS, ActionItem(PrismIcons.Replay, tr(R.string.song_details), keepOpen = true) { details = true })
    // The sound analysis: its sleep score and why, its tags (files on the phone most of all).
    if (!song.isEpisode && !song.isLive) put(MenuAction.SOUND_PROFILE, ActionItem(PrismIcons.Equalizer, tr(R.string.sound_profile), keepOpen = true) { soundProfile = true })
    // Another recording in its place (Reddit 1.7.9: an album song played as someone's cover).
    if (!local && !song.isLive && together !is com.prism.music.playback.together.TogetherState.Guest) put(
        MenuAction.VERSION, ActionItem(PrismIcons.SwapVertical, tr(R.string.play_a_different_version), active = song.id in picks, keepOpen = true) { versions = true },
    )
    // #305: a cover of the listener's choosing (a photo, another version's, or back to its own).
    if (!song.isLive) put(MenuAction.COVER, ActionItem(PrismIcons.Photo, tr(R.string.change_cover), active = c.covers.custom(c.covers.songKey(song.id)) != null, keepOpen = true) { coverPick = true })
    put(
        MenuAction.NOT_FOR_ME,
        if (song.id in disliked) ActionItem(PrismIcons.ThumbDownFilled, tr(R.string.not_for_me), active = true, keepOpen = true) { c.library.setDisliked(song, false) }
        else ActionItem(PrismIcons.ThumbDown, tr(R.string.not_for_me)) {
            c.library.setDisliked(song, true)
            toast(tr(R.string.got_it_prism_will_steer_clear))
            if (hasNext) c.player.next()
        },
    )
    // Lyrics
    put(MenuAction.SING, ActionItem(PrismIcons.Mic, tr(R.string.sing), value = if (singOn) tr(R.string.on_2) else null, active = singOn, onClick = onSing))
    put(MenuAction.LYRICS_SOURCE, ActionItem(PrismIcons.Lyrics, tr(R.string.lyrics_source), onClick = onLyricsSource))
    // Live streams have no file to enhance: the sheet would only ever say the song isn't on the phone.
    if (!song.isEpisode && !song.isLive) put(MenuAction.ENHANCE, ActionItem(PrismIcons.Lyrics, tr(R.string.enhance_lyrics_enhancement), onClick = onEnhance))
    put(MenuAction.LYRICS_TIMING, ActionItem(PrismIcons.Timer, tr(R.string.lyrics_timing), onClick = onLyricsTiming))
    if (canSyncLyrics) put(MenuAction.SYNC_LYRICS, ActionItem(PrismIcons.Sync, tr(R.string.sync_these_lyrics), onClick = onSyncLyrics))
    if (canShareLrclib) put(MenuAction.SHARE_LYRICS_LRCLIB, ActionItem(PrismIcons.Upload, tr(R.string.share_to_lrclib), onClick = onShareLrclib))
    if (canSyncLyrics) put(MenuAction.REPORT_WRONG_LYRICS, ActionItem(PrismIcons.Edit, tr(R.string.report_wrong_lyrics), onClick = onReportWrongLyrics))
    items[MenuAction.TRANSLATE] = translateMenuItems(
        translating = translating,
        translateFailed = translateFailed,
        translateInto = translateInto,
        onRetry = onRetryTranslate,
        onSetTranslate = { turningOn ->
            c.settings.setLyricsTranslate(turningOn)
            if (turningOn && (translateFailed || c.translator.hasResting())) onRetryTranslate()
        },
    )
    // This song in Latin letters, or not (whatever Settings → Lyrics says for songs in general).
    if (romanizable) {
        val romanOn = romanizeMode(song.id) != com.prism.music.data.prefs.RomanizeMode.OFF
        put(MenuAction.ROMANIZE, ActionItem(PrismIcons.Romanize, tr(R.string.romanize_lyrics), value = if (romanOn) tr(R.string.on_2) else tr(R.string.off), active = romanOn, keepOpen = true) {
            c.romanizer.setOverride(song.id, !romanOn)
        })
    }
    if (japaneseLyrics || settings.lyricsVocabMining) {
        val miningOn = settings.lyricsVocabMining
        put(MenuAction.VOCAB_MINING, ActionItem(
            PrismIcons.Bookmark, tr(R.string.vocab_mining), value = if (miningOn) tr(R.string.on_2) else tr(R.string.off), active = miningOn, keepOpen = true,
        ) { c.settings.setLyricsVocabMining(!miningOn) })
    }
    // 1.8.9.5 (L1): captions on the playing music video, switched here while one plays (the same switch as in Settings).
    if (videoMode) {
        val onVideos = settings.lyrics.onVideos
        put(MenuAction.LYRICS_ON_VIDEOS, ActionItem(
            PrismIcons.Lyrics, tr(R.string.look_lyrics_on_videos), value = if (onVideos) tr(R.string.on_2) else tr(R.string.off), active = onVideos, keepOpen = true,
        ) { c.settings.setLyricsOnVideos(!onVideos) })
    }
    put(MenuAction.LYRICS_AGAIN, ActionItem(PrismIcons.Refresh, tr(R.string.download_lyrics_again)) { onRedownloadLyrics(); toast(tr(R.string.downloading_lyrics_again)) })
    // Into your own FLAC / MP3 file, for other players (#16).
    if (local || c.downloads.downloads.value[song.id]?.lossless == true) put(MenuAction.LYRICS_INTO_FILE, ActionItem(PrismIcons.Download, tr(R.string.save_lyrics_into_the_file)) { c.lyricsToFiles.request(listOf(song)) })
    // Playing: first what the player's hidden parts did.
    if (MenuAction.OPEN_LYRICS in fromPlayer) put(MenuAction.OPEN_LYRICS, ActionItem(PrismIcons.Lyrics, tr(R.string.show_lyrics), onClick = onOpenLyrics))
    if (MenuAction.OPEN_QUEUE in fromPlayer) put(MenuAction.OPEN_QUEUE, ActionItem(PrismIcons.Queue, tr(R.string.up_next), onClick = onOpenQueue))
    if (MenuAction.VIDEO_SWITCH in fromPlayer && !local && (videoAvailable || videoMode)) put(
        MenuAction.VIDEO_SWITCH, ActionItem(PrismIcons.Video, if (videoMode) tr(R.string.back_to_the_song) else tr(R.string.music_video_3), active = videoMode) { onVideoMode(!videoMode) },
    )
    if (MenuAction.PREVIOUS in fromPlayer) put(MenuAction.PREVIOUS, ActionItem(PrismIcons.Previous, tr(R.string.previous_song), keepOpen = true) { c.player.previous() })
    if (MenuAction.NEXT in fromPlayer && hasNext) put(MenuAction.NEXT, ActionItem(PrismIcons.Next, tr(R.string.next_song), keepOpen = true) { c.player.next() })
    if (MenuAction.DJ in fromPlayer) put(MenuAction.DJ, ActionItem(if (djOn) PrismIcons.TurntableFilled else PrismIcons.Turntable, tr(R.string.dj_mode), active = djOn, keepOpen = true) { c.dj.setOn(!djOn) })
    if (MenuAction.EQUALIZER in fromPlayer) put(MenuAction.EQUALIZER, ActionItem(PrismIcons.Equalizer, tr(R.string.equalizer)) { onButton(PlayerButton.EQUALIZER) })
    put(MenuAction.SLEEP, sleepItem)
    if (!local && !song.isLive) put(
        MenuAction.SPEED_PITCH,
        ActionItem(
            PrismIcons.Speed, tr(R.string.speed_pitch_2),
            value = if (musicSpeed == 1f && musicPitch == 0) null else "${com.prism.music.ui.screens.speedText(musicSpeed)} · ${com.prism.music.ui.screens.pitchText(musicPitch)}",
            active = musicSpeed != 1f || musicPitch != 0, onClick = onSpeedPitch,
        ),
    )
    put(MenuAction.OUTPUT, ActionItem(PrismIcons.Cast, tr(R.string.play_on_a_speaker_or_tv), keepOpen = true) { outputs = true })
    // The cover fills the screen with the lyrics over it; a tap there brings this back.
    val immersive = settings.immersivePlayer
    put(MenuAction.IMMERSIVE, ActionItem(PrismIcons.Fullscreen, tr(R.string.immersive_mode), value = if (immersive) tr(R.string.on_2) else null, active = immersive) { c.settings.setImmersivePlayer(!immersive) })
    if (!local) put(MenuAction.VIDEO_DOWNLOAD, com.prism.music.ui.components.videoDownloadAction(song, videos[song.id]))
    if (!local) put(MenuAction.LISTEN_TOGETHER, ActionItem(PrismIcons.Groups, tr(R.string.listen_together), value = if (inSession) tr(R.string.on_2) else null, active = inSession) { onCollapse(); nav.go(Routes.TOGETHER) })
    // Where Best part takes you in this song (also: hold the Best part button).
    if (!song.isLive) put(
        MenuAction.BEST_PART,
        ActionItem(PrismIcons.Flame, tr(R.string.your_best_part), value = c.bestParts.mine(song.id)?.let { "%d:%02d".format(it / 60_000, it / 1000 % 60) }) { BestPartEditor.open = true },
    )
    // Which video the song's loop comes from: offered for every song while Canvas uses music videos, also one with no
    // loop yet (the listener may know a video Prism didn't find or wouldn't take).
    val storedSettings by c.settings.stored.collectAsState()
    val strain by rememberPhoneStrain()
    val perfPausedCanvas = storedSettings.performancePauses(com.prism.music.data.prefs.PerformancePart.CANVAS)
    val canvasHeld = canvasHeldReason(
        perfPausedCanvas, strain.powerSave, strain.hot, storedSettings.behavior.canvas.movesInSaver,
        critical = strain.critical, movesWarm = storedSettings.behavior.canvas.movesWarm,
    )
    val canvasPrefs = if (perfPausedCanvas) storedSettings.behavior.canvas else settings.behavior.canvas
    val isSong = com.prism.music.data.canvas.ClipGate.isSong(song)
    val coverOff = song.id in hidden
    val loopOff = song.id in hiddenLoops
    val spotifyOff = song.id in hiddenSpotify
    val hasVideo = clipRow?.videoId != null
    // 1.8.7.6 (owner, 2026-11-16): three switches for the song, each on its own. Spotify's canvas, Prism's animated
    // cover (Apple Music, Tidal) and Prism Canvas (the loop from the music video); Spotify's shows first in the cover's
    // place, and "Animated covers" and Canvas (Prism's own) may both be off while it does.
    val spotifyCanvas = c.canvas.spotifyAsked()
    val spotifyKnown = if (spotifyCanvas) c.canvas.cached(song, spotifyOk = true, prismOk = false) else null
    val prismCover = c.canvas.cached(song, spotifyOk = false, prismOk = true)
    // What the cover's place shows for this song: Spotify's canvas unless switched off, else Prism's animated cover.
    val known = spotifyKnown.takeIf { !spotifyOff } ?: prismCover.takeIf { !coverOff }
    val hasCover = known != null
    val prismCovers = com.prism.music.data.canvas.prismCoversOn(if (perfPausedCanvas) storedSettings else settings)
    val coversKind = prismCovers || spotifyCanvas
    val canvasOn = canvasPrefs.enabled || spotifyCanvas
    if (canvasVideoPickShown(settings.behavior.canvas.enabled, settings.behavior.canvas.useVideos, isSong, loopOff)) {
        put(MenuAction.CANVAS_VIDEO, ActionItem(PrismIcons.Video, tr(R.string.canvas_pick_video), keepOpen = true) { canvasVideos = true })
    }
    // Each switch stays after it was switched off for the song, the only way back.
    val spotifySwitch = canvasSpotifySwitchShown(spotifyCanvas, spotifyKnown != null, spotifyOff)
    val coverSwitch = canvasCoverSwitchShown(canvasPrefs.enabled, prismCovers, prismCover != null, coverOff)
    val loopSwitch = canvasLoopSwitchShown(canvasPrefs.enabled, canvasPrefs.useVideos, isSong, hasVideo || perfPausedCanvas, loopOff)
    if ((hasCanvas || spotifySwitch || coverSwitch || loopSwitch) && !local) {
        if (coverSwitch) put(MenuAction.ANIMATED_COVER, canvasToggleItem(!coverOff, tr(R.string.animated_cover), PrismIcons.AnimatedCover, value = if (!coverOff) canvasHeld else null) { c.canvas.setHidden(song.id, !coverOff) })
        if (spotifySwitch && loopSwitch && spotifyKnown != null) {
            // With Spotify's canvas there, only the one of the two loops that shows is checked; turning one on makes it
            // the song's choice, so the other reads as off without being switched off for the song.
            val pair = canvasPairShown(spotifyOff, loopOff, canvasUseNow(settings, clipRow, spotifys = true))
            put(MenuAction.SPOTIFY_CANVAS, canvasToggleItem(pair.spotify, tr(R.string.spotify_canvas), PrismIcons.AnimatedCover, value = if (pair.spotify) canvasHeld else null) {
                if (pair.spotify) c.canvas.setSpotifyHidden(song.id, true)
                else { c.canvas.setSpotifyHidden(song.id, false); c.scope.launch { c.canvasClips.setChoice(song.id, com.prism.music.data.canvas.CanvasSource.COVER) } }
            })
            put(MenuAction.CANVAS, canvasToggleItem(pair.prism, value = if (pair.prism) canvasHeld else null) {
                if (pair.prism) c.canvas.setLoopHidden(song.id, true)
                else { c.canvas.setLoopHidden(song.id, false); c.scope.launch { c.canvasClips.setChoice(song.id, com.prism.music.data.canvas.CanvasSource.VIDEO) } }
            })
        } else {
            if (spotifySwitch) put(MenuAction.SPOTIFY_CANVAS, canvasToggleItem(!spotifyOff, tr(R.string.spotify_canvas), PrismIcons.AnimatedCover, value = if (!spotifyOff) canvasHeld else null) { c.canvas.setSpotifyHidden(song.id, !spotifyOff) })
            if (loopSwitch) put(MenuAction.CANVAS, canvasToggleItem(!loopOff, value = if (!loopOff) canvasHeld else null) { c.canvas.setLoopHidden(song.id, !loopOff) })
        }
        // A loop from the song's music video shows: another part of it, or not this video at all.
        if (shownClip != null && !loopOff) {
            put(MenuAction.CANVAS_PART, ActionItem(PrismIcons.Carousel, tr(R.string.canvas_pick_part), keepOpen = true) { canvasParts = true })
            put(MenuAction.CANVAS_NOT_THIS_VIDEO, ActionItem(PrismIcons.Block, tr(R.string.canvas_not_this_video)) {
                c.scope.launch { c.canvasClips.rejectVideo(song.id) }
            })
        }
        // The song has both an animated cover and a video loop: which one it uses, whatever "When a song has both" says.
        if (canvasUseShown(canvasOn, coversKind, settings.behavior.canvas.enabled && canvasPrefs.useVideos, hasCover, hasVideo, coverOff = false, loopOff = loopOff)) {
            val now = canvasUseNow(settings, clipRow, spotifys = known?.spotify == true)
            put(MenuAction.CANVAS_USE, ActionItem(PrismIcons.Video, tr(R.string.canvas_use), value = canvasSourceName(now), keepOpen = true) { canvasUse = true })
        }
        // Only a song that has an animated cover (a loop from its video is kept by itself, and with its download). Not
        // while Spotify's canvas is the one shown: it is never saved (1.8.7.6, plan D5).
        if (known != null && !known.spotify) put(
            MenuAction.SAVE_ANIMATED_COVER,
            if (saved.has(song.id, cover)) ActionItem(PrismIcons.Download, tr(R.string.animated_cover_saved), active = true, keepOpen = true) { c.canvasStore.unsave(song) }
            else ActionItem(PrismIcons.Download, tr(R.string.save_animated_cover), keepOpen = true) {
                c.canvasStore.save(song)
                toast(tr(R.string.saving_animated_covers_for_this_album))
            },
        )
    }
    // Help
    put(MenuAction.STATS, statsItem)
    // Playback diagnostics are on (Settings → About): the listener marks the moment they heard a stutter.
    if (settings.audioDiagnostics) put(MenuAction.MARK_STUTTER, ActionItem(PrismIcons.Info, tr(R.string.mark_a_stutter)) {
        val at = c.player.position
        com.prism.music.playback.AudioDiagnostics.log("mark", stutterNote(song.title, song.artistText, song.id, at))
        toast(tr(R.string.marked_at_d_02d).format(at / 60_000, at / 1000 % 60))
    })

    val layout = settings.view.parts.menuLayout(items.keys, settings.menuFolds(), local)
    var moreOpen by remember { mutableStateOf(false) }
    // 1.8.6: the number a held "More from this…" asks for, over the menu.
    moreFromCountFor?.let { from -> MoreFromCountDialog(from) { moreFromCountFor = null } }
    ActionSheet(com.prism.music.data.PlaylistCovers.artOf(song), onDismiss) { close ->
        ActionHeader(com.prism.music.data.PlaylistCovers.artOf(song), song.shown.title, song.shown.artistText) {
            SheetIconButton(if (isLiked) PrismIcons.HeartFilled else PrismIcons.Heart, if (isLiked) tr(R.string.remove_from_liked) else tr(R.string.widget_like), active = isLiked) {
                c.library.toggleLike(song)
            }
            if (!local) SheetIconButton(PrismIcons.Share, tr(R.string.share)) { sharing = true }
        }
        QuickActions(layout.tiles.mapNotNull { a -> items[a]?.firstOrNull()?.tile(a) }) { runAction(it, close) }
        val extraTranslateOff = if (MenuAction.TRANSLATE in layout.tiles) items[MenuAction.TRANSLATE]?.drop(1).orEmpty() else emptyList()
        layout.groups.forEach { (group, actions) ->
            val groupItems = actions.flatMap { items[it].orEmpty() } + if (group == MenuGroup.LYRICS) extraTranslateOff else emptyList()
            ActionGroup(group.label, groupItems) { runAction(it, close) }
        }
        // Hidden with Edit this menu: folded here, a tap away.
        if (layout.more.isNotEmpty()) {
            val fold = ActionItem(if (moreOpen) PrismIcons.ChevronUp else PrismIcons.ChevronDown, tr(R.string.more), value = if (moreOpen) null else "${layout.more.size}", keepOpen = true) { moreOpen = !moreOpen }
            ActionGroup(null, listOf(fold) + if (moreOpen) layout.more.flatMap { items[it].orEmpty() } else emptyList()) { runAction(it, close) }
        }
        // The player's look, changed right here over the player ("Customize this", 1.7.3), with the whole Player page a
        // tap further; Settings → Player where there's no sheet to open. Edit this menu beside it. Both always stay.
        val customize = com.prism.music.ui.components.LocalCustomize.current
        val settingsRow = ActionItem(PrismIcons.Settings, tr(R.string.player_settings)) {
            if (customize != null) customize(com.prism.music.ui.components.CustomizeTarget.PLAYER, null)
            else { onCollapse(); nav.go(Routes.settings(com.prism.music.ui.screens.SettingsSection.PLAYER.key)) }
        }
        val editRow = ActionItem(PrismIcons.Edit, tr(R.string.edit_this_menu), keepOpen = true) { editing = true }
        ActionGroup(null, listOf(settingsRow, editRow)) { runAction(it, close) }
    }
}

/** [item] as a quick tile for [a], in the song row's menu too ([ActionItem.tile]). */
internal fun asTile(item: ActionItem, a: MenuAction): ActionItem = item.tile(a)

/** A tile's own short word where the row's would be long (the menu's first four, as they always read). */
private fun ActionItem.tile(a: MenuAction): ActionItem {
    val short = when (a) {
        MenuAction.RADIO -> tr(R.string.radio_2)
        MenuAction.ADD_TO_PLAYLIST -> tr(R.string.playlist)
        MenuAction.SLEEP -> tr(R.string.sleep)
        // Their value is the number of songs they add (a row's right side); a tile names what it does instead.
        MenuAction.MORE_FROM_ARTIST, MenuAction.MORE_FROM_ALBUM ->
            return ActionItem(icon, label, null, active, keepOpen, danger, onLongClick, longClickLabel, toggle, onClick)
        else -> return this
    }
    return ActionItem(icon, short, value, active, keepOpen, danger, onLongClick, longClickLabel, toggle, onClick)
}

/**
 * Menu rows for "Translate lyrics" (#632, I126): when automatic translation is on and failed,
 * offers both "Try again" and turning translation off so the listener is never stuck retrying.
 */
internal fun translateMenuItems(
    translating: Boolean,
    translateFailed: Boolean,
    translateInto: String,
    onRetry: () -> Unit,
    onSetTranslate: (Boolean) -> Unit,
): List<ActionItem> = if (translating && translateFailed) {
    listOf(
        ActionItem(
            PrismIcons.Refresh, tr(R.string.translate_lyrics),
            value = tr(R.string.try_again),
            keepOpen = false,
            onClick = onRetry,
        ),
        ActionItem(
            PrismIcons.Translate, tr(R.string.turn_off_translation),
            value = tr(R.string.off),
            keepOpen = true,
            onClick = { onSetTranslate(false) },
        ),
    )
} else {
    listOf(
        ActionItem(
            PrismIcons.Translate, tr(R.string.translate_lyrics),
            value = if (translating) tr(R.string.into, translateInto) else tr(R.string.off),
            active = translating,
            keepOpen = true,
            onClick = { onSetTranslate(!translating) },
        ),
    )
}

/** An action's icon and name in Edit this menu, whatever song is playing. */
internal fun menuIcon(a: MenuAction): ImageVector = when (a) {
    MenuAction.ADD_TO_PLAYLIST -> PrismIcons.PlaylistAdd
    MenuAction.PIN -> PrismIcons.Pin
    MenuAction.TAGS -> PrismIcons.Tag
    MenuAction.EDIT_METADATA -> PrismIcons.Edit
    MenuAction.RADIO -> PrismIcons.Radio
    MenuAction.DOWNLOAD -> PrismIcons.Download
    MenuAction.ALBUM -> PrismIcons.Album
    MenuAction.ARTIST -> PrismIcons.Person
    MenuAction.MORE_FROM_ARTIST -> PrismIcons.Person
    MenuAction.MORE_FROM_ALBUM -> PrismIcons.Album
    MenuAction.PLAYLISTS_WITH_SONG -> PrismIcons.QueueMusic
    MenuAction.CREDITS -> PrismIcons.Info
    MenuAction.DETAILS -> PrismIcons.Replay
    MenuAction.SOUND_PROFILE -> PrismIcons.Equalizer
    MenuAction.VERSION -> PrismIcons.SwapVertical
    MenuAction.COVER -> PrismIcons.Photo
    MenuAction.NOT_FOR_ME -> PrismIcons.ThumbDown
    MenuAction.SING -> PrismIcons.Mic
    MenuAction.LYRICS_SOURCE -> PrismIcons.Lyrics
    MenuAction.ENHANCE -> PrismIcons.Lyrics
    MenuAction.LYRICS_TIMING -> PrismIcons.Timer
    MenuAction.SYNC_LYRICS -> PrismIcons.Sync
    MenuAction.SHARE_LYRICS_LRCLIB -> PrismIcons.Upload
    MenuAction.REPORT_WRONG_LYRICS -> PrismIcons.Edit
    MenuAction.TRANSLATE -> PrismIcons.Translate
    MenuAction.ROMANIZE -> PrismIcons.Romanize
    MenuAction.LYRICS_ON_VIDEOS -> PrismIcons.Lyrics
    MenuAction.VOCAB_MINING -> PrismIcons.Bookmark
    MenuAction.LYRICS_AGAIN -> PrismIcons.Refresh
    MenuAction.LYRICS_INTO_FILE -> PrismIcons.Download
    MenuAction.OPEN_LYRICS -> PrismIcons.Lyrics
    MenuAction.OPEN_QUEUE -> PrismIcons.Queue
    MenuAction.VIDEO_SWITCH -> PrismIcons.Video
    MenuAction.PREVIOUS -> PrismIcons.Previous
    MenuAction.NEXT -> PrismIcons.Next
    MenuAction.DJ -> PrismIcons.Turntable
    MenuAction.EQUALIZER -> PrismIcons.Equalizer
    MenuAction.SLEEP -> PrismIcons.Moon
    MenuAction.SPEED_PITCH -> PrismIcons.Speed
    MenuAction.OUTPUT -> PrismIcons.Cast
    MenuAction.IMMERSIVE -> PrismIcons.Fullscreen
    MenuAction.VIDEO_DOWNLOAD -> PrismIcons.Video
    MenuAction.LISTEN_TOGETHER -> PrismIcons.Groups
    MenuAction.BEST_PART -> PrismIcons.Flame
    MenuAction.SPOTIFY_CANVAS -> PrismIcons.AnimatedCover
    MenuAction.ANIMATED_COVER -> PrismIcons.AnimatedCover
    MenuAction.CANVAS -> PrismIcons.Video
    MenuAction.CANVAS_PART -> PrismIcons.Carousel
    MenuAction.CANVAS_VIDEO -> PrismIcons.Video
    MenuAction.CANVAS_USE -> PrismIcons.Video
    MenuAction.CANVAS_NOT_THIS_VIDEO -> PrismIcons.Block
    MenuAction.SAVE_ANIMATED_COVER -> PrismIcons.Download
    MenuAction.STATS -> PrismIcons.Stats
    MenuAction.MARK_STUTTER -> PrismIcons.Info
}

internal fun menuLabel(a: MenuAction): String = when (a) {
    MenuAction.ADD_TO_PLAYLIST -> tr(R.string.add_to_playlist)
    MenuAction.PIN -> tr(R.string.pin_to_the_top)
    MenuAction.TAGS -> tr(R.string.add_a_tag)
    MenuAction.EDIT_METADATA -> tr(R.string.edit_metadata)
    MenuAction.RADIO -> tr(R.string.start_radio)
    MenuAction.DOWNLOAD -> tr(R.string.download)
    MenuAction.ALBUM -> tr(R.string.go_to_album)
    MenuAction.ARTIST -> tr(R.string.go_to_artist)
    MenuAction.MORE_FROM_ARTIST -> tr(R.string.more_from_this_artist)
    MenuAction.MORE_FROM_ALBUM -> tr(R.string.more_from_this_album)
    MenuAction.PLAYLISTS_WITH_SONG -> tr(R.string.playlists_with_this_song)
    MenuAction.CREDITS -> tr(R.string.song_credits)
    MenuAction.DETAILS -> tr(R.string.song_details)
    MenuAction.SOUND_PROFILE -> tr(R.string.sound_profile)
    MenuAction.VERSION -> tr(R.string.play_a_different_version)
    MenuAction.COVER -> tr(R.string.change_cover)
    MenuAction.NOT_FOR_ME -> tr(R.string.not_for_me)
    MenuAction.SING -> tr(R.string.sing)
    MenuAction.LYRICS_SOURCE -> tr(R.string.lyrics_source)
    MenuAction.ENHANCE -> tr(R.string.enhance_lyrics_enhancement)
    MenuAction.LYRICS_TIMING -> tr(R.string.lyrics_timing)
    MenuAction.SYNC_LYRICS -> tr(R.string.sync_these_lyrics)
    MenuAction.SHARE_LYRICS_LRCLIB -> tr(R.string.share_to_lrclib)
    MenuAction.REPORT_WRONG_LYRICS -> tr(R.string.report_wrong_lyrics)
    MenuAction.TRANSLATE -> tr(R.string.translate_lyrics)
    MenuAction.ROMANIZE -> tr(R.string.romanize_lyrics)
    MenuAction.LYRICS_ON_VIDEOS -> tr(R.string.look_lyrics_on_videos)
    MenuAction.VOCAB_MINING -> tr(R.string.vocab_mining)
    MenuAction.LYRICS_AGAIN -> tr(R.string.download_lyrics_again)
    MenuAction.LYRICS_INTO_FILE -> tr(R.string.save_lyrics_into_the_file)
    MenuAction.OPEN_LYRICS -> tr(R.string.show_lyrics)
    MenuAction.OPEN_QUEUE -> tr(R.string.up_next)
    MenuAction.VIDEO_SWITCH -> tr(R.string.music_video_3)
    MenuAction.PREVIOUS -> tr(R.string.previous_song)
    MenuAction.NEXT -> tr(R.string.next_song)
    MenuAction.DJ -> tr(R.string.dj_mode)
    MenuAction.EQUALIZER -> tr(R.string.equalizer)
    MenuAction.SLEEP -> tr(R.string.sleep_timer)
    MenuAction.SPEED_PITCH -> tr(R.string.speed_pitch_2)
    MenuAction.OUTPUT -> tr(R.string.play_on_a_speaker_or_tv)
    MenuAction.IMMERSIVE -> tr(R.string.immersive_mode)
    MenuAction.VIDEO_DOWNLOAD -> tr(R.string.download_video)
    MenuAction.LISTEN_TOGETHER -> tr(R.string.listen_together)
    MenuAction.BEST_PART -> tr(R.string.your_best_part)
    MenuAction.SPOTIFY_CANVAS -> tr(R.string.spotify_canvas)
    MenuAction.ANIMATED_COVER -> tr(R.string.animated_cover)
    MenuAction.CANVAS -> tr(R.string.prism_canvas)
    MenuAction.CANVAS_PART -> tr(R.string.canvas_pick_part)
    MenuAction.CANVAS_VIDEO -> tr(R.string.canvas_pick_video)
    MenuAction.CANVAS_USE -> tr(R.string.canvas_use)
    MenuAction.CANVAS_NOT_THIS_VIDEO -> tr(R.string.canvas_not_this_video)
    MenuAction.SAVE_ANIMATED_COVER -> tr(R.string.save_animated_cover)
    MenuAction.STATS -> tr(R.string.stats_for_nerds)
    MenuAction.MARK_STUTTER -> tr(R.string.mark_a_stutter)
}

/**
 * Edit this menu (1.8.0): the quick tiles as they'll look, then every action in its group, each with a pin (one of the
 * tiles, up to four) and a switch (in the menu, or folded under "More"). YouTube songs and files on the phone keep their
 * own menus, one tab each. From the ⋯ menu itself and Settings → Player.
 */
@Composable
fun MenuEditorSheet(initialLocal: Boolean = false, onDismiss: () -> Unit) {
    ActionSheet(null, onDismiss) { close -> MenuEditor(onDone = { close {} }, initialLocal = initialLocal) }
}

/** The editor's content, on its own for [MenuEditorSheet]. */
@Composable
fun MenuEditor(onDone: () -> Unit, initialLocal: Boolean = false) {
    val prefs = LocalContainer.current.settings
    val s = prefs.flow.collectAsState().value
    MenuEditorContent(
        s.view.parts, onDone,
        onShown = { a, on, local -> prefs.setMenuShown(a, on, local) },
        onTiles = { tiles, local -> prefs.setMenuTiles(tiles, local) },
        onOrder = { order, local -> prefs.setMenuOrder(order, local) },
        onReset = { local -> prefs.resetMenu(local) },
        fromPlayer = s.menuFromPlayer(), folds = s.menuFolds(),
        initialLocal = initialLocal,
    )
}

/** [MenuEditor] as it draws [parts] (the renders draw it without the app). */
@Composable
fun MenuEditorContent(
    parts: com.prism.music.data.prefs.PlayerParts,
    onDone: () -> Unit,
    onShown: (MenuAction, Boolean, Boolean) -> Unit,
    onTiles: (List<MenuAction>, Boolean) -> Unit,
    onOrder: (List<MenuAction>, Boolean) -> Unit,
    onReset: (Boolean) -> Unit,
    /** What the player's hidden parts bring to the menu now ([menuFromPlayer]): the foldable ones are listed too (#345). */
    fromPlayer: Collection<MenuAction> = emptyList(),
    /** Of those, the ones that may go under "More" now ([menuFolds]); the others stay, as the player's only way there. */
    folds: Set<MenuAction> = emptySet(),
    /** A file on the phone: open on its menu's tab. */
    initialLocal: Boolean = false,
) {
    // YouTube songs and files on the phone keep their own quick tiles, hidden actions and order: one tab each.
    var local by remember { mutableStateOf(initialLocal) }
    val (hidden, chosenTiles) = parts.menuChoices(local)
    val order = parts.orderFor(local)
    val ordered = (order + MenuAction.entries).distinct()
    val ownTiles = if (local) MenuAction.LOCAL_DEFAULT_TILES else MenuAction.DEFAULT_TILES
    val scheme = MaterialTheme.colorScheme
    // A group's new order, put into the menu's: the actions this group shows keep the places they had, the rest stay.
    fun saveOrder(before: List<MenuAction>, after: List<MenuAction>) {
        if (before.size != after.size) return
        val old = before.toSet()
        val slots = ordered.withIndex().filter { it.value in old }.map { it.index }
        if (slots.size != before.size) return
        val next = ordered.toMutableList()
        slots.forEachIndexed { i, at -> next[at] = after[i] }
        onOrder(next, local)
    }
    Column(Modifier.fillMaxWidth().testTag("menuEditor")) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr(R.string.edit_this_menu), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            com.prism.music.ui.components.PrismTextButton(onDone) { Text(tr(R.string.done)) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.prism.music.ui.components.PrismChip(!local, { local = false }, tr(R.string.youtube), Modifier.testTag("menuEditorTab:youtube"))
            com.prism.music.ui.components.PrismChip(local, { local = true }, tr(R.string.local_files), Modifier.testTag("menuEditorTab:local"))
        }
        // The tiles as the menu will show them; a tap takes one off, a hold and drag moves it.
        com.prism.music.ui.screens.Label(
            tr(R.string.quick_tiles),
            info = tr(R.string.up_to_four_actions_as_tiles_at_the_top) + " · " + tr(R.string.drag_to_move),
        )
        if (chosenTiles.isEmpty()) Text(
            tr(R.string.no_quick_tiles), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        ) else ReorderQuickTiles(chosenTiles, local, onTiles)
        MenuGroup.entries.forEach { g ->
            val actions = ordered.filter {
                it.group == g && (!it.fromPlayer || (it.foldable && it in fromPlayer)) && (!local || it.availableForLocal())
            }
            if (actions.isEmpty()) return@forEach
            Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 14.dp)) {
                Eyebrow(g.label, Modifier.padding(start = 8.dp, bottom = 8.dp))
                Column(Modifier.fillMaxWidth().pane(LocalUi.current.card)) {
                    ReorderList(actions, { it }, { after -> saveOrder(actions, after) }) { a, i, _, mod ->
                        Column(mod) {
                            if (i > 0) HorizontalDivider(Modifier.padding(start = 54.dp), color = scheme.onSurface.copy(alpha = 0.07f))
                            val tile = a in chosenTiles
                            // From the player (#345): never a tile; while it's the player's only way there, it stays.
                            val stays = a.fromPlayer && a !in folds
                            MenuEditRow(
                                a, shown = tile || stays || a !in hidden, tile = tile,
                                canTile = !a.fromPlayer && (tile || chosenTiles.size < MenuAction.MAX_TILES),
                                onShown = { onShown(a, it, local) },
                                onTile = { on -> onTiles(if (on) chosenTiles + a else chosenTiles - a, local); if (on) onShown(a, true, local) },
                                stays = stays,
                                grip = Modifier.dragHandle(),
                            )
                        }
                    }
                }
            }
        }
        // Player settings and this row always stay: said once, under the ⓘ of the tiles' heading.
        if (chosenTiles != ownTiles || hidden.isNotEmpty() || order != MenuAction.entries) com.prism.music.ui.components.PrismTextButton(
            { onReset(local) }, Modifier.padding(start = 20.dp, top = 10.dp),
        ) { Text(tr(R.string.back_to_prism_s_menu)) }
    }
}

/**
 * The editor's quick tiles: a tap takes one off; a hold and drag moves it (or, without touch, its "Move up" and
 * "Move down" actions).
 */
@Composable
private fun ReorderQuickTiles(tiles: List<MenuAction>, local: Boolean, onTiles: (List<MenuAction>, Boolean) -> Unit) {
    if (tiles.isEmpty()) return
    val haptics = LocalHapticFeedback.current
    var shown by remember { mutableStateOf(tiles) }
    var dragKey by remember { mutableStateOf<MenuAction?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var rowWidth by remember { mutableIntStateOf(0) }
    val pad = with(LocalDensity.current) { 10.dp.toPx() }
    // A tile from elsewhere (a pin, a tab switch, a reset) replaces the order; a drag being carried keeps its own.
    LaunchedEffect(tiles) { if (dragKey == null) shown = tiles }
    fun slot() = if (shown.isEmpty()) 0f else (rowWidth - 2 * pad) / shown.size
    // Where the finger went down and which place the carried tile started from, in the row's own coordinates: they stay
    // put while the tile moves (a tile's own coordinates moved with it, and its drag stalled after one place).
    var startX by remember { mutableFloatStateOf(0f) }
    var startIndex by remember { mutableIntStateOf(0) }
    fun start(x: Float) {
        val width = slot()
        if (width <= 0f || shown.isEmpty()) return
        startIndex = ((x - pad) / width).toInt().coerceIn(0, shown.lastIndex)
        startX = x
        dragKey = shown[startIndex]; dragOffset = 0f
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    fun move(x: Float) {
        val a = dragKey ?: return
        val width = slot()
        if (width <= 0f) return
        val travel = x - startX
        val at = shown.indexOf(a)
        if (at < 0) return
        // The place the tile's middle is over now.
        val to = (startIndex + kotlin.math.round(travel / width).toInt()).coerceIn(0, shown.lastIndex)
        if (to != at) {
            shown = shown.toMutableList().apply { add(to, removeAt(at)) }
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        // Under the finger, from wherever its place now is.
        dragOffset = travel - (to - startIndex) * width
    }
    // A tile's drag outlives the composition it started in (its listener isn't restarted as the order changes): what it
    // compares and saves against is read as it is now.
    val tilesNow by androidx.compose.runtime.rememberUpdatedState(tiles)
    val onTilesNow by androidx.compose.runtime.rememberUpdatedState(onTiles)
    val localNow by androidx.compose.runtime.rememberUpdatedState(local)
    fun end(keep: Boolean) {
        val next = shown
        dragKey = null; dragOffset = 0f
        if (keep) { if (next != tilesNow) onTilesNow(next, localNow) } else shown = tilesNow
    }
    fun moveBy(a: MenuAction, by: Int) {
        val at = shown.indexOf(a)
        val to = at + by
        if (at < 0 || to !in shown.indices) return
        val next = shown.toMutableList().apply { add(to, removeAt(at)) }
        shown = next
        onTiles(next, local)
    }
    Row(
        Modifier.fillMaxWidth().onSizeChanged { rowWidth = it.width }
            // The hold and drag is the row's (see startX); a tap still goes to the tile under it.
            .pointerInput(Unit) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { start(it.x) },
                    onDrag = { change, _ -> change.consume(); move(change.position.x) },
                    onDragEnd = { end(true) },
                    onDragCancel = { end(false) },
                )
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        shown.forEachIndexed { i, a -> androidx.compose.runtime.key(a) {
            val held = dragKey == a
            val step = if (shown.size <= 4) 2 else 1
            val moves = buildList {
                if (i > 0) add(CustomAccessibilityAction(tr(R.string.move_up)) { moveBy(a, -1); true })
                if (i < shown.lastIndex) add(CustomAccessibilityAction(tr(R.string.move_down)) { moveBy(a, 1); true })
            }
            QuickActionTile(
                ActionItem(menuIcon(a), menuLabel(a), onClick = {}), i * step,
                Modifier.weight(1f)
                    .testTag("menuTile:${a.name}")
                    .zIndex(if (held) 1f else 0f)
                    .graphicsLayer { translationX = if (held) dragOffset else 0f }
                    .semantics { customActions = moves },
            ) { if (dragKey == null) onTiles(shown - a, local) }
        } }
    }
}

/** One action in Edit this menu: the row shows or hides it, the pin makes it a tile, its grip moves it. */
@Composable
private fun MenuEditRow(
    a: MenuAction, shown: Boolean, tile: Boolean, canTile: Boolean, onShown: (Boolean) -> Unit, onTile: (Boolean) -> Unit,
    /** The player's only way to what it does (#345): it stays in the menu, its switch on and still. */
    stays: Boolean = false,
    /** The grip's modifiers (a [ReorderList]'s [com.prism.music.ui.components.ReorderScope.dragHandle]); null when it can't move. */
    grip: Modifier? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val label = menuLabel(a)
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            // A tile is in the menu already: its switch stays on until it's unpinned.
            Modifier.weight(1f).testTag("menuEdit:${a.name}")
                .toggleable(shown, enabled = !tile && !stays, role = Role.Switch, onValueChange = onShown),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(menuIcon(a), null, Modifier.size(22.dp), tint = if (shown) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = 0.6f))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge, color = if (shown) scheme.onSurface else scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!shown) Text(tr(R.string.under_more), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                else if (stays) Text(tr(R.string.menu_lyrics_only_way), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            val pinLabel = tr(R.string.quick_tile_s, label)
            Icon(
                if (tile) PrismIcons.PinFilled else PrismIcons.Pin, null,
                Modifier.size(44.dp)
                    .toggleable(tile, enabled = canTile, role = Role.Checkbox, onValueChange = onTile)
                    .semantics { contentDescription = pinLabel }
                    .padding(11.dp),
                tint = when { tile -> scheme.onSurface; canTile -> scheme.onSurfaceVariant; else -> scheme.onSurfaceVariant.copy(alpha = 0.3f) },
            )
            com.prism.music.ui.components.PrismSwitch(shown, null)
        }
        if (grip != null) {
            Spacer(Modifier.width(2.dp))
            DragGrip(grip, tr(R.string.drag, label))
        }
    }
}

/** The diagnostics line for a stutter heard [at] ms in. The text is formatted twice, so a "%" in a name is doubled. */
internal fun stutterNote(title: String, artist: String, id: String, at: Long): String {
    fun safe(s: String) = s.replace("%", "%%")
    return tr(R.string.the_listener_heard_a_stutter_in, safe(title), safe(artist), safe(id)).format(at / 60_000, at / 1000 % 60)
}
