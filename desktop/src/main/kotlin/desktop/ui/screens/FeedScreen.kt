package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.feed.DesktopFeed
import desktop.feed.FeedController
import desktop.ui.components.CoverArt
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.ScreenLoadingState
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons

/**
 * The desktop feed's full-screen page (the phone's FeedScreen, with desktop controls instead of touch swipes): one song
 * a card, each playing its best part as a 25-second clip. Up/Down (and PageUp/PageDown) move between cards,
 * Space pauses/resumes, Esc goes back, the mouse wheel moves the cards too, and the on-screen Previous/Next buttons do
 * the same for the mouse. The card's buttons call the controller; lending a song to a playlist goes through
 * [onAddToPlaylist]. No Android and no touch-only gestures.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun FeedScreen(
    controller: FeedController,
    onBack: () -> Unit,
    onAddToPlaylist: (Song) -> Unit,
    modifier: Modifier = Modifier,
    likedIds: Set<String> = emptySet(),
    offlineText: String = tr(R.string.you_re_offline_check_your_connection),
    /** False while a dialog over the feed can take typed keys (the shell passes addToPlaylistSong == null). */
    keyboardEnabled: Boolean = true,
    /** Tests may keep the controller alive across screens; the app closes it leaving the feed. */
    closeOnDispose: Boolean = true,
) {
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val cards by controller.cards.collectAsState()
    val loading by controller.loading.collectAsState()
    val paused by controller.paused.collectAsState()
    val failed by controller.failed.collectAsState()
    val current by controller.current.collectAsState()
    val focus = remember { FocusRequester() }

    DisposableEffect(controller, closeOnDispose) {
        onDispose { if (closeOnDispose) controller.close() }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    fun go(delta: Int) {
        val size = cards.size
        if (size <= 0) return
        val target = (current + delta).coerceIn(0, size - 1)
        if (target != current) controller.show(target)
    }

    Box(modifier.fillMaxSize().background(colors.material.background).testTag("feed")) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focus)
                .focusable()
                .testTag("feedPager")
                .onPreviewKeyEvent { e ->
                    if (!keyboardEnabled || e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    // Leave typing and app shortcuts (Ctrl/Alt combinations) to whatever has the keyboard.
                    if (e.isCtrlPressed || e.isAltPressed) return@onPreviewKeyEvent false
                    when (e.key) {
                        Key.DirectionDown, Key.PageDown -> {
                            go(1)
                            true
                        }
                        Key.DirectionUp, Key.PageUp -> {
                            go(-1)
                            true
                        }
                        Key.Spacebar -> {
                            controller.togglePause()
                            true
                        }
                        Key.Escape -> {
                            onBack()
                            true
                        }
                        else -> false
                    }
                }
                .onPointerEvent(PointerEventType.Scroll) { e ->
                    val change = e.changes.firstOrNull() ?: return@onPointerEvent
                    val dy = change.scrollDelta.y
                    if (dy == 0f) return@onPointerEvent
                    if (dy > 0f) go(1) else go(-1)
                    change.consume()
                },
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = spacing.xl, vertical = spacing.md),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("feedBack")) {
                        Icon(PrismIcons.Back, contentDescription = tr(R.string.back), tint = colors.material.onSurface)
                    }
                    Text(
                        text = tr(R.string.feed_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.material.onSurface,
                        modifier = Modifier.testTag("feedTitle"),
                    )
                    Spacer(Modifier.weight(1f))
                    if (cards.isNotEmpty()) {
                        val at = current.coerceIn(0, cards.lastIndex)
                        Text(
                            text = "${at + 1} / ${cards.size}",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.material.onSurfaceVariant,
                            modifier = Modifier.testTag("feedCount"),
                        )
                    }
                }
                Spacer(Modifier.height(spacing.md))
                when {
                    cards.isNotEmpty() -> {
                        val shown = cards
                        val at = current.coerceIn(0, shown.lastIndex)
                        val card = shown[at]
                        Box(
                            modifier = Modifier.weight(1f).fillMaxWidth().testTag("feedPage_${card.song.id}"),
                            contentAlignment = Alignment.Center,
                        ) {
                            FeedCardView(
                                card = card,
                                paused = paused,
                                failed = card.song.id in failed,
                                liked = card.song.id in likedIds,
                                onToggle = { controller.togglePause() },
                                onLike = { controller.like(card.song) },
                                onAdd = { onAddToPlaylist(card.song) },
                                onNotForMe = { controller.notForMe(card.song) },
                                onWhole = { controller.playWhole(card.song) },
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            IconButton(
                                onClick = { go(-1) },
                                enabled = at > 0,
                                modifier = Modifier.testTag("feedPrev"),
                            ) {
                                Icon(PrismIcons.SkipPrevious, contentDescription = tr(R.string.widget_previous), tint = colors.material.onSurface)
                            }
                            Spacer(Modifier.width(18.dp))
                            Text(
                                text = if (paused) tr(R.string.widget_play) else tr(R.string.widget_pause),
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.material.onSurfaceVariant,
                                modifier = Modifier.widthIn(min = 64.dp),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.width(18.dp))
                            IconButton(
                                onClick = { go(1) },
                                enabled = at < shown.lastIndex,
                                modifier = Modifier.testTag("feedNext"),
                            ) {
                                Icon(PrismIcons.SkipNext, contentDescription = tr(R.string.widget_next), tint = colors.material.onSurface)
                            }
                        }
                    }
                    loading == DesktopFeed.Loading.LOADING -> {
                        ScreenLoadingState(
                            label = tr(R.string.d_loading),
                            tag = "feedLoading",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    loading == DesktopFeed.Loading.OFFLINE -> {
                        ScreenEmptyState(
                            title = offlineText,
                            tag = "feedOffline",
                            actionLabel = tr(R.string.d_retry),
                            onAction = { controller.addMore() },
                            actionTag = "feedRetry",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    else -> {
                        ScreenEmptyState(
                            title = tr(R.string.feed_empty),
                            tag = "feedEmpty",
                            actionLabel = tr(R.string.d_retry),
                            onAction = { controller.addMore() },
                            actionTag = "feedRetry",
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** The feed's card: cover (click to pause/resume), title, artist, like / add-to-playlist / not-for-me and play-whole. */
@Composable
private fun FeedCardView(
    card: DesktopFeed.Card,
    paused: Boolean,
    failed: Boolean,
    liked: Boolean,
    onToggle: () -> Unit,
    onLike: () -> Unit,
    onAdd: () -> Unit,
    onNotForMe: () -> Unit,
    onWhole: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val spacing = PrismDesktopTheme.spacing
    val song = card.song
    Column(
        modifier = Modifier.fillMaxSize().testTag("feedCard"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(300.dp)
                .clip(shapes.art)
                .clickable(onClick = onToggle)
                .testTag("feedToggle"),
            contentAlignment = Alignment.Center,
        ) {
            CoverArt(
                thumbnail = song.thumbnail,
                seedKey = song.id,
                shape = shapes.art,
                modifier = Modifier.fillMaxSize(),
                contentDescription = song.title,
            )
            if (paused && !failed) {
                Box(
                    modifier = Modifier.size(64.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(PrismIcons.Play, contentDescription = tr(R.string.widget_play), tint = Color.White, modifier = Modifier.size(34.dp))
                }
            }
        }
        Spacer(Modifier.height(spacing.lg))
        Text(
            text = song.title,
            style = MaterialTheme.typography.headlineSmall,
            color = colors.material.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 520.dp).testTag("feedSongTitle"),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = song.artistText,
            style = MaterialTheme.typography.bodyLarge,
            color = colors.material.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 520.dp),
        )
        if (failed) {
            Text(
                text = tr(R.string.feed_failed),
                modifier = Modifier.padding(top = 8.dp).testTag("feedFailed"),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.material.error,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(spacing.md))
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onLike, modifier = Modifier.testTag("feedLike")) {
                Icon(
                    imageVector = if (liked) PrismIcons.HeartFilled else PrismIcons.HeartOutline,
                    contentDescription = if (liked) tr(R.string.remove_from_liked) else tr(R.string.like),
                    tint = if (liked) colors.material.primary else colors.material.onSurface,
                )
            }
            OutlinedButton(onClick = onAdd, modifier = Modifier.testTag("feedAdd")) {
                Text(tr(R.string.add_to_playlist))
            }
            OutlinedButton(onClick = onNotForMe, modifier = Modifier.testTag("feedNotForMe")) {
                Text(tr(R.string.not_for_me))
            }
        }
        Spacer(Modifier.height(12.dp))
        Button(onClick = onWhole, modifier = Modifier.testTag("feedWhole")) {
            Icon(PrismIcons.Play, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr(R.string.feed_play_whole))
        }
    }
}

/**
 * The feed's card at the top of Explore (the phone's FeedEntryCard): shows only while Settings -> Recommendations &
 * history -> "Swipe feed" (`behavior.swipeFeed`, key `swipe_feed`) is on. Explore can call this directly.
 */
@Composable
fun FeedEntryCard(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shapes.tile)
            .background(colors.tileSurface)
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("feedEntry"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PrismIcons.Explore, contentDescription = null, tint = colors.material.primary)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(tr(R.string.feed_title), style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
            Text(tr(R.string.feed_card_line), style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurfaceVariant)
        }
        Icon(PrismIcons.Forward, contentDescription = null, tint = colors.material.onSurfaceVariant)
    }
}
