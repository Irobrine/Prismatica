package com.prism.music.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.trp
import kotlinx.coroutines.launch
import com.prism.music.ui.theme.GlassSurface
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismIcons

/**
 * Select many (1.8.3, G141 / #381): long-press a song in a list to start picking, tap more, "All" for the whole list, and
 * act on them together from one bar. One selection for the app (MainActivity's, [LocalSongSelection]); a list takes part
 * by wrapping itself in [SelectableSongs], so lists that don't (Home's card shelves, a podcast's episodes) keep long-press
 * as the song's menu.
 */
@Stable
class SongSelection {
    /** The picked songs by id, in the order they were picked; null while not picking. */
    var picked by mutableStateOf<Map<String, Song>?>(null)
        private set
    val selecting: Boolean get() = picked != null

    /** The list the picking started in: its songs ("All") and how songs leave it, if they can. */
    var scope: SelectScope? by mutableStateOf(null)
        private set

    fun start(song: Song, scope: SelectScope?) {
        this.scope = scope
        picked = linkedMapOf(song.id to song)
    }

    fun toggle(song: Song) {
        val p = picked ?: return
        picked = if (song.id in p) p - song.id else p + (song.id to song)
    }

    /** Picks every song shown; with all of them picked already, unpicks them. Picks the list doesn't show now stay. */
    fun all() {
        val p = picked ?: return
        val songs = scope?.songs.orEmpty()
        picked = if (songs.isNotEmpty() && songs.all { it.id in p }) p - songs.map { it.id }.toSet() else LinkedHashMap(p).apply { songs.forEach { put(it.id, it) } }
    }

    fun clear() {
        picked = null
        scope = null
    }
}

/** A list taking part in Select many: what's in it now, and how songs come out of it (an own playlist). */
@Stable
class SelectScope {
    var songs: List<Song> by mutableStateOf(emptyList())
    var remover: SelectionRemover? by mutableStateOf(null)
}

/**
 * Taking songs out of the list they were picked in: a Prism playlist ([asks] false), or an own YouTube playlist, which
 * writes to the account, so it asks first. [label] names the button when it isn't "Remove from this playlist" (a tag).
 */
class SelectionRemover(val listName: String, val asks: Boolean, val label: String? = null, val remove: (List<Song>) -> Unit)

/** The app's selection; null (a TV, a test without one) leaves every list as it was. */
val LocalSongSelection = staticCompositionLocalOf<SongSelection?> { null }

/** The list a row is in, when that list takes part in Select many. */
val LocalSelectScope = staticCompositionLocalOf<SelectScope?> { null }

/**
 * A song in a list taking part in Select many, for rows that aren't a [com.prism.music.ui.components.SongRow] (an
 * artist's top songs): [tap] picks while picking and plays otherwise, [hold] starts picking or picks / unpicks, and
 * [picked] is what a row marks with a check (null while not picking).
 */
@Stable
class SongPick internal constructor(
    val picked: Boolean?,
    private val toggle: () -> Unit,
    private val start: () -> Unit,
    private val play: () -> Unit,
) {
    fun tap() { if (picked != null) toggle() else play() }
    fun hold() { if (picked != null) toggle() else start() }
}

/**
 * [song]'s tap and hold in a list taking part in Select many; null when it doesn't (a row that keeps its own menu).
 * [onPlay] is what a tap does while not picking.
 */
@Composable
fun rememberSongPick(song: Song, onPlay: () -> Unit): SongPick? {
    val selection = LocalSongSelection.current ?: return null
    val scope = LocalSelectScope.current ?: return null
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val play = rememberUpdatedState(onPlay)
    val picked by remember(song.id, selection) { derivedStateOf { selection.picked?.let { song.id in it } } }
    return remember(song, selection, scope, picked) {
        SongPick(
            picked,
            toggle = { selection.toggle(song) },
            start = {
                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                selection.start(song, scope)
            },
            play = { play.value() },
        )
    }
}

/**
 * Makes the song rows in [content] pickable: long-press picks, and [songs] is what "All" picks. A change of [resetKey]
 * (another tab of the same list) ends the picking that started here.
 */
@Composable
fun SelectableSongs(songs: List<Song>, remover: SelectionRemover? = null, resetKey: Any? = null, content: @Composable () -> Unit) {
    val selection = LocalSongSelection.current
    if (selection == null) { content(); return }
    val scope = remember { SelectScope() }
    SideEffect { scope.songs = songs; scope.remover = remover }
    // Leaving the page ends the picking that started in it.
    DisposableEffect(scope) { onDispose { if (selection.scope === scope) selection.clear() } }
    androidx.compose.runtime.LaunchedEffect(resetKey) { if (selection.scope === scope) selection.clear() }
    // Back ends the picking here, inside the page: a handler outside the NavHost is registered before the NavHost's
    // own, which then takes Back first and leaves the page.
    androidx.activity.compose.BackHandler(selection.selecting && selection.scope === scope) { selection.clear() }
    CompositionLocalProvider(LocalSelectScope provides scope, content = content)
}

/** What the bar's buttons do, worked out from the picked songs (no UI: the unit tests' side). */
object SelectionPlan {
    /** Like the ones that aren't yet; with every one liked already, unlike them all. Feed episodes have no likes. */
    fun like(songs: Collection<Song>, liked: Set<String>): Pair<Boolean, List<Song>> {
        val likable = songs.filter { !it.isRss }
        val allLiked = likable.isNotEmpty() && likable.all { it.id in liked }
        return if (allLiked) false to likable else true to likable.filter { it.id !in liked }
    }

    /**
     * Download the ones that aren't yet; with every one on the phone already, take the downloads off (asked first).
     * Files on the phone and feed episodes aren't downloaded.
     */
    fun download(songs: Collection<Song>, downloaded: (Song) -> Boolean): Pair<Boolean, List<Song>> {
        val loadable = songs.filter { !it.isLocal && !it.isRss }
        val allDown = loadable.isNotEmpty() && loadable.all(downloaded)
        return if (allDown) false to loadable else true to loadable.filterNot(downloaded)
    }

    /** What a Listen Together guest may send to the host's queue: not files on the phone, not feed episodes. */
    fun maySuggest(song: Song): Boolean = !song.isLocal && !song.isRss

    /** What may go into a playlist: not feed episodes (files on the phone only into Prism playlists, the picker's rule). */
    fun forPlaylist(songs: Collection<Song>): List<Song> = songs.filter { !it.isRss }

    /**
     * What a snooze applies to (1.8.5): songs, once each; not podcast episodes (a snooze is for a track, and a show is
     * not one). Already-snoozed songs are kept: snoozing them again only moves their days, never a second record.
     */
    fun snooze(songs: Collection<Song>): List<Song> = songs.filter { !it.isEpisode }.distinctBy { it.id }

    /**
     * Pin to the top of Library → Songs: if all selected eligible songs are already pinned, unpin them; otherwise pin
     * the unpinned eligible ones. Only music songs are eligible (no episodes, RSS feeds, or live streams).
     */
    fun pin(songs: Collection<Song>, pinnedIds: Set<String>): Pair<Boolean, List<Song>> =
        com.prism.music.data.PinnedSongs.selectionPlan(songs, pinnedIds)
}

/** The bar while songs are picked: how many, All, ✕, and what to do with them. Takes the place of the mini player and tabs. */
@Composable
fun SelectionBar(selection: SongSelection, modifier: Modifier = Modifier) {
    // Ending the selection empties [selection] at once; the bar keeps the last picks for its slide away, so leaving
    // Select many is a hand-over back to the tabs rather than the bar disappearing before its exit runs.
    val picks = selection.picked
    val last = remember { mutableStateOf<Map<String, Song>?>(null) }
    LaunchedEffect(picks) { if (picks != null) last.value = picks }
    val picked = picks ?: last.value ?: return
    val c = LocalContainer.current
    val context = LocalContext.current
    val songs = picked.values.toList()
    val liked by c.library.likedIds.collectAsState()
    val pinnedSongIds by c.library.pinnedSongIds.collectAsState()
    val downloads by c.downloadState.collectAsState()
    val standIns by c.downloadStandIns.collectAsState()
    val together by c.together.state.collectAsState()
    val guest = together as? com.prism.music.playback.together.TogetherState.Guest
    var addingTo by remember { mutableStateOf<List<Song>?>(null) }
    var asking by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var changingCover by remember { mutableStateOf<List<Song>?>(null) }
    var enhanceAsk by remember { mutableStateOf<com.prism.music.data.enhance.EnhanceModel?>(null) }
    var enhanceKind by remember { mutableStateOf<com.prism.music.data.enhance.EnhanceKind?>(null) }
    val enhanceScope = androidx.compose.runtime.rememberCoroutineScope()
    fun toast(text: String) = android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
    fun downloaded(s: Song) = com.prism.music.download.rowDownloaded(s, downloads, standIns, fromPhone = { c.downloads.playsFromPhone(it) })

    addingTo?.let { list ->
        PlaylistPicker(list, trp(R.plurals.n_songs, list.size)) { addingTo = null; selection.clear() }
    }
    var tagging by remember { mutableStateOf<List<Song>?>(null) }
    tagging?.let { list -> TagPicker(list, null) { tagging = null; selection.clear() } }
    // 1.8.3: artist, album and genre on every picked song at once.
    var editingMetadata by remember { mutableStateOf<List<Song>?>(null) }
    editingMetadata?.let { list -> MetadataEditorSheet(list) { editingMetadata = null; selection.clear() } }
    changingCover?.let { list ->
        CoverPickSheet(CoverFor.OfSongs(list, list.map { c.covers.songKey(it.id) })) { changingCover = null; selection.clear() }
    }
    asking?.let { (text, go) ->
        AlertDialog(
            onDismissRequest = { asking = null },
            text = { Text(text) },
            confirmButton = { PrismTextButton(onClick = { go(); asking = null; selection.clear() }) { Text(tr(R.string.remove)) } },
            dismissButton = { PrismTextButton(onClick = { asking = null }) { Text(tr(R.string.cancel)) } },
        )
    }
    enhanceAsk?.let { model ->
        AlertDialog(
            onDismissRequest = { enhanceAsk = null },
            text = { Text(tr(R.string.enhance_download_consent, model.title, com.prism.music.data.enhance.EnhanceModel.sizeText(model))) },
            confirmButton = {
                PrismTextButton(onClick = {
                    val kind = enhanceKind
                    enhanceAsk = null
                    enhanceScope.launch {
                        runCatching { c.enhance.download(model) }
                            .onSuccess {
                                if (kind != null) {
                                    c.enhance.enqueue(songs, setOf(kind))
                                    toast(tr(R.string.enhance_queued))
                                }
                            }
                            .onFailure { toast(it.message ?: tr(R.string.enhance_failed)) }
                        selection.clear()
                    }
                }) { Text(tr(R.string.enhance_download_and_continue)) }
            },
            dismissButton = { PrismTextButton(onClick = { enhanceAsk = null }) { Text(tr(R.string.cancel)) } },
        )
    }

    val glass = LocalAppSettings.current.glassEverywhere
    // The bar takes the theme's accent (and glass follows it), rather than the inverse colors of a passing note.
    val accent = MaterialTheme.colorScheme.primary
    val onAccent = MaterialTheme.colorScheme.onPrimary
    val (ink, action) = if (glass) MaterialTheme.colorScheme.onSurface to accent else onAccent to onAccent
    SelectionBarSurface(glass, RoundedCornerShape(24.dp), modifier.widthIn(max = 720.dp).fillMaxWidth().testTag("selectionBar")) {
        Column(
            // Every touch on the bar stays on it (the list under it mustn't get one).
            Modifier.holdsTouches().padding(vertical = 4.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { selection.clear() }) { Icon(PrismIcons.Close, tr(R.string.close), tint = ink) }
                Text(
                    trp(R.plurals.n_songs_picked, picked.size), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (selection.scope?.songs.orEmpty().size > 1) PrismTextButton({ selection.all() }) { Text(tr(R.string.all), color = action) }
            }
            val none = songs.isEmpty()
            val sendable = songs.filter(SelectionPlan::maySuggest)
            // A guest with nothing that can be sent gets no button to say it was.
            val mayQueue = if (guest != null) sendable.isNotEmpty() else !none
            val actions = ArrayList<BarAction>()
            actions += BarAction(PrismIcons.PlaylistPlay, tr(R.string.play_next), enabled = mayQueue) {
                if (guest != null) sendable.forEach { c.together.suggest(it, next = true) }
                else c.player.playNext(songs, null)
                toast(tr(R.string.playing_next)); selection.clear()
            }
            actions += BarAction(PrismIcons.QueueMusic, tr(R.string.add_to_queue), enabled = mayQueue) {
                if (guest != null) sendable.forEach { c.together.suggest(it, next = false) }
                else c.player.addToQueue(songs, null)
                toast(tr(R.string.added_to_queue)); selection.clear()
            }
            val forList = SelectionPlan.forPlaylist(songs)
            actions += BarAction(PrismIcons.PlaylistAdd, tr(R.string.add_to_playlist), enabled = forList.isNotEmpty()) { addingTo = forList }
            val (pinThem, pinWhich) = SelectionPlan.pin(songs, pinnedSongIds)
            actions += BarAction(
                if (pinThem) PrismIcons.Pin else PrismIcons.PinFilled,
                if (pinThem) tr(R.string.pin_to_the_top) else tr(R.string.unpin),
                enabled = pinWhich.isNotEmpty(),
            ) {
                c.library.setSongsPinned(pinWhich, pinThem)
                selection.clear()
            }
            val forTags = songs.filter(com.prism.music.data.TagStore::taggable)
            actions += BarAction(PrismIcons.Tag, tr(R.string.add_a_tag), enabled = forTags.isNotEmpty()) { tagging = forTags }
            actions += BarAction(PrismIcons.Edit, tr(R.string.edit_metadata), enabled = !none) { editingMetadata = songs }
            // Snooze (1.8.5): keeps the picked songs out of automatic queues, for the days Settings has (Player →
            // "Snooze for"). Songs already snoozed only have their days set again.
            val snoozable = SelectionPlan.snooze(songs)
            actions += BarAction(PrismIcons.Timer, tr(R.string.snooze), enabled = snoozable.isNotEmpty()) {
                c.snoozes.snooze(snoozable)
                toast(tr(R.string.snoozed_n_tracks, snoozable.size)); selection.clear()
            }
            // Change cover (1.8.3): one photo for every picked song that can have one (a live song's or an episode's
            // own picture isn't its cover). Each song keeps its own, so an album's others aren't changed with it.
            val forCover = songs.filter { !it.isEpisode && !it.isLive }
            actions += BarAction(PrismIcons.Photo, tr(R.string.change_cover), enabled = forCover.isNotEmpty()) { changingCover = forCover }
            // Lyrics enhancement: three separate operations, queued one at a time off the main thread.
            val forEnhance = songs.filter { !it.isLive && !it.isEpisode }
            actions += BarAction(PrismIcons.Lyrics, tr(R.string.enhance_sync_lyrics), enabled = forEnhance.isNotEmpty()) {
                if (c.enhance.alignerReady()) { c.enhance.enqueue(forEnhance, setOf(com.prism.music.data.enhance.EnhanceKind.LYRICS)); toast(tr(R.string.enhance_queued)); selection.clear() }
                else { enhanceKind = com.prism.music.data.enhance.EnhanceKind.LYRICS; enhanceAsk = com.prism.music.data.enhance.EnhanceModel.ALIGNER }
            }
            actions += BarAction(PrismIcons.Mic, tr(R.string.enhance_separate_voices), enabled = forEnhance.isNotEmpty()) {
                if (c.enhance.separatorReady()) { c.enhance.enqueue(forEnhance, setOf(com.prism.music.data.enhance.EnhanceKind.VOCALS)); toast(tr(R.string.enhance_queued)); selection.clear() }
                else { enhanceKind = com.prism.music.data.enhance.EnhanceKind.VOCALS; enhanceAsk = com.prism.music.data.enhance.EnhanceModel.SEPARATOR }
            }
            actions += BarAction(PrismIcons.Equalizer, tr(R.string.enhance_make_instrumental), enabled = forEnhance.isNotEmpty()) {
                if (c.enhance.separatorReady()) { c.enhance.enqueue(forEnhance, setOf(com.prism.music.data.enhance.EnhanceKind.INSTRUMENTAL)); toast(tr(R.string.enhance_queued)); selection.clear() }
                else { enhanceKind = com.prism.music.data.enhance.EnhanceKind.INSTRUMENTAL; enhanceAsk = com.prism.music.data.enhance.EnhanceModel.SEPARATOR }
            }
            val (likeThem, likeWhich) = SelectionPlan.like(songs, liked)
            actions += BarAction(
                if (likeThem) PrismIcons.Heart else PrismIcons.HeartFilled, if (likeThem) tr(R.string.like) else tr(R.string.unlike),
                enabled = likeWhich.isNotEmpty(),
            ) {
                // One after another (each also tells YouTube Music when signed in).
                c.library.setLiked(likeWhich, likeThem)
                selection.clear()
            }
            val (getThem, loadWhich) = SelectionPlan.download(songs, ::downloaded)
            actions += BarAction(
                if (getThem) PrismIcons.Download else PrismIcons.Delete, if (getThem) tr(R.string.download) else tr(R.string.remove_downloads),
                enabled = loadWhich.isNotEmpty(),
            ) {
                if (getThem) {
                    c.downloads.downloadAll(loadWhich)
                    toast(tr(R.string.downloading, com.prism.music.data.model.songCount(loadWhich.size))); selection.clear()
                } else asking = trp(R.plurals.remove_n_downloads_q, loadWhich.size) to {
                    c.downloads.removeMany(loadWhich.map { it.id })
                    toast(trp(R.plurals.removed_n_downloads, loadWhich.size))
                }
            }
            selection.scope?.remover?.let { r ->
                actions += BarAction(PrismIcons.PlaylistRemove, r.label ?: tr(R.string.remove_from_this_playlist), enabled = !none) {
                    if (r.asks) asking = trp(R.plurals.remove_n_from_youtube_playlist_q, songs.size, songs.size, r.listName) to { r.remove(songs) }
                    else { r.remove(songs); selection.clear() }
                }
            }
            BarActions(actions, ink, Modifier.fillMaxWidth().padding(horizontal = 8.dp))
        }
    }
}

/** One of the bar's buttons. */
internal class BarAction(val icon: ImageVector, val label: String, val enabled: Boolean = true, val onClick: () -> Unit)

/** Test tags of the bar's ⋯ button and the menu it opens (#567). */
object SelectionTags {
    const val MORE = "selectionMore"
    const val MORE_MENU = "selectionMoreMenu"
}

/**
 * The bar's buttons on one line (#567): as many as fit, in order, and the rest under a ⋯ button at the end, in a small
 * menu. A sideways scroll that nothing showed left all but three out of reach on a phone held upright.
 */
@Composable
internal fun BarActions(actions: List<BarAction>, ink: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    SubcomposeLayout(modifier) { constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val gap = 2.dp.roundToPx()
        val buttons = actions.mapIndexed { i, a ->
            subcompose("action$i") { BarButton(a.icon, a.label, ink, a.enabled, a.onClick) }.first().measure(loose)
        }
        val room = constraints.maxWidth
        val all = buttons.sumOf { it.width } + gap * (buttons.size - 1).coerceAtLeast(0)
        val shown = if (all <= room) buttons.size else {
            // The ⋯ button's width, measured from a stand-in that is never placed.
            val more = subcompose("moreProbe") { MoreButton(ink, emptyList(), probe = true) }.first().measure(loose).width
            var used = more
            var n = 0
            while (n < buttons.size && used + gap + buttons[n].width <= room) { used += gap + buttons[n].width; n++ }
            n
        }
        val more = if (shown < buttons.size) subcompose("more") { MoreButton(ink, actions.drop(shown)) }.first().measure(loose) else null
        val placed = buttons.take(shown) + listOfNotNull(more)
        val height = placed.maxOfOrNull { it.height } ?: 0
        val width = if (constraints.hasBoundedWidth) room else placed.sumOf { it.width } + gap * (placed.size - 1).coerceAtLeast(0)
        layout(width.coerceAtLeast(constraints.minWidth), height.coerceAtLeast(constraints.minHeight)) {
            var x = 0
            buttons.take(shown).forEach { it.placeRelative(x, (height - it.height) / 2); x += it.width + gap }
            // The ⋯ sits at the line's end, where the hidden buttons would have gone on.
            more?.placeRelative(width - more.width, (height - more.height) / 2)
        }
    }
}

@Composable
private fun MoreButton(ink: androidx.compose.ui.graphics.Color, hidden: List<BarAction>, probe: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, if (probe) Modifier.clearAndSetSemantics {} else Modifier.testTag(SelectionTags.MORE)) { Icon(PrismIcons.More, tr(R.string.more), tint = ink) }
        DropdownMenu(open, { open = false }, Modifier.testTag(SelectionTags.MORE_MENU)) {
            hidden.forEach { a ->
                DropdownMenuItem(
                    text = { Text(a.label) },
                    leadingIcon = { Icon(a.icon, null, Modifier.size(18.dp)) },
                    enabled = a.enabled,
                    onClick = { open = false; a.onClick() },
                )
            }
        }
    }
}

/** The Select many bar's surface: the theme's accent, in glass tinted with it when "Glass everywhere" is on. */
@Composable
private fun SelectionBarSurface(glass: Boolean, shape: RoundedCornerShape, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    if (glass) GlassSurface(modifier, shape = shape, tint = accent.copy(alpha = 0.40f), elevation = 6.dp) { content() }
    else Box(modifier.clip(shape).background(accent)) { content() }
}

@Composable
private fun BarButton(icon: ImageVector, label: String, ink: androidx.compose.ui.graphics.Color, enabled: Boolean = true, onClick: () -> Unit) {
    PrismTextButton(onClick, enabled = enabled) {
        Icon(icon, null, Modifier.size(18.dp), tint = if (enabled) ink else ink.copy(alpha = 0.38f))
        Spacer(Modifier.width(6.dp))
        Text(label, color = if (enabled) ink else ink.copy(alpha = 0.38f), maxLines = 1)
    }
}
