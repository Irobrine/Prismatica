package com.prism.music.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.prism.music.R
import com.prism.music.data.friendlyMessage
import com.prism.music.data.innertube.Comment
import com.prism.music.data.innertube.CommentsPage
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.ui.Load
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.components.PrismSpinner
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The song's YouTube comments, read from its watch page. Opened by the Comments button in the player's row (Settings →
 * Player → Buttons in the row). Local files have no watch page, so the button is off for them; songs whose comments are
 * turned off simply have none to show.
 */
@Composable
fun CommentsSheet(song: Song, onDismiss: () -> Unit) {
    val c = LocalContainer.current
    val scope = rememberCoroutineScope()
    // null while the first page loads; a failure is what the listener is told instead.
    var page by remember(song.id) { mutableStateOf<Load<CommentsPage>?>(null) }
    var more by remember(song.id) { mutableStateOf<List<Comment>>(emptyList()) }
    var continuation by remember(song.id) { mutableStateOf<String?>(null) }
    var loadingMore by remember(song.id) { mutableStateOf(false) }
    var moreError by remember(song.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(song.id) {
        val loaded = if (!c.network.isOnline()) Load.Err(tr(R.string.you_re_offline))
        else withContext(Dispatchers.IO) { runCatching { c.ytm.comments(song.id) } }
            .fold({ Load.Ok(it) }, { Load.Err(it.friendlyMessage()) })
        page = loaded
        continuation = (loaded as? Load.Ok)?.value?.continuation
    }

    fun loadMore() {
        val token = continuation ?: return
        if (loadingMore) return
        scope.launch {
            loadingMore = true
            moreError = null
            withContext(Dispatchers.IO) { runCatching { c.ytm.commentsPage(token) } }
                .fold(
                    { next ->
                        more = (more + next.comments).distinctBy { it.id }
                        continuation = next.continuation
                    },
                    { moreError = it.friendlyMessage() },
                )
            loadingMore = false
        }
    }

    PrismSheet(onDismiss) { _ ->
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Column(Modifier.padding(horizontal = 22.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.comments), style = MaterialTheme.typography.titleLarge)
                        Text(
                            listOf(song.title, song.artistText).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    ((page as? Load.Ok<*>)?.value as? CommentsPage)?.total?.let { total ->
                        Text(total, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            when (val current = page) {
                null, Load.Loading -> Box(Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
                    PrismSpinner(Modifier.size(24.dp))
                }
                is Load.Err -> Text(
                    current.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 20.dp),
                )
                is Load.Ok<*> -> {
                    val loaded = current.value as CommentsPage
                    val comments = (loaded.comments + more).distinctBy { it.id }
                    if (comments.isEmpty()) Text(
                        tr(R.string.no_comments_yet), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 20.dp),
                    ) else LazyColumn(
                        Modifier.fillMaxWidth().heightIn(max = 480.dp),
                        contentPadding = PaddingValues(top = 8.dp, bottom = 10.dp),
                    ) {
                        items(comments, key = { it.id }) { comment ->
                            CommentRow(comment)
                            HorizontalDivider(
                                Modifier.padding(start = 72.dp, end = 22.dp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f),
                            )
                        }
                        if (continuation != null || moreError != null) item(key = "more") {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp)) {
                                moreError?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (continuation != null) PrismTextButton(::loadMore, enabled = !loadingMore) {
                                    if (loadingMore) PrismSpinner(Modifier.size(18.dp), stroke = 2.dp)
                                    else Text(tr(R.string.show_more))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One top-level comment; its replies are loaded only when the listener asks for them. */
@Composable
private fun CommentRow(comment: Comment) {
    val c = LocalContainer.current
    val scope = rememberCoroutineScope()
    var expanded by remember(comment.id) { mutableStateOf(false) }
    var showReplies by remember(comment.id) { mutableStateOf(false) }
    var replies by remember(comment.id) { mutableStateOf<List<Comment>>(emptyList()) }
    var replyContinuation by remember(comment.id) { mutableStateOf<String?>(null) }
    var loadingReplies by remember(comment.id) { mutableStateOf(false) }
    var repliesError by remember(comment.id) { mutableStateOf<String?>(null) }

    fun loadReplies(token: String, replace: Boolean) {
        if (loadingReplies) return
        showReplies = true
        scope.launch {
            loadingReplies = true
            repliesError = null
            withContext(Dispatchers.IO) { runCatching { c.ytm.commentsPage(token) } }
                .fold(
                    { next ->
                        replies = (if (replace) next.comments else replies + next.comments).distinctBy { it.id }
                        replyContinuation = next.continuation
                    },
                    { repliesError = it.friendlyMessage() },
                )
            loadingReplies = false
        }
    }

    Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 22.dp, top = 10.dp, bottom = 10.dp)) {
        Row {
            Avatar(comment.avatar, comment.author)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        comment.author, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                    if (comment.isCreator) {
                        Spacer(Modifier.width(6.dp))
                        Icon(PrismIcons.CheckCircle, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    comment.publishedTime?.let {
                        Spacer(Modifier.width(8.dp))
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.size(4.dp))
                val long = comment.content.length > 280 || comment.content.count { it == '\n' } >= 5
                Text(
                    comment.content, style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (expanded || !long) Int.MAX_VALUE else 8, overflow = TextOverflow.Ellipsis,
                )
                if (long) Text(
                    tr(if (expanded) R.string.show_less else R.string.show_more),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { expanded = !expanded }.padding(top = 2.dp),
                )
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    comment.likes?.let { likes ->
                        Icon(
                            PrismIcons.ThumbDown, null, Modifier.size(14.dp).graphicsLayer { rotationZ = 180f },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(likes, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    comment.repliesLabel?.takeIf { comment.repliesToken != null }?.let { label ->
                        Spacer(Modifier.width(16.dp))
                        Text(
                            if (showReplies && repliesError == null) tr(R.string.show_less) else label,
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable {
                                when {
                                    repliesError != null -> comment.repliesToken?.let { loadReplies(it, replace = replies.isEmpty()) }
                                    showReplies -> showReplies = false
                                    replies.isEmpty() -> comment.repliesToken?.let { loadReplies(it, replace = true) }
                                    else -> showReplies = true
                                }
                            },
                        )
                    }
                }
                repliesError?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
                if (showReplies) {
                    if (loadingReplies && replies.isEmpty()) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                            PrismSpinner(Modifier.size(18.dp), stroke = 2.dp)
                        }
                    } else {
                        replies.forEach { reply ->
                            ReplyRow(reply)
                        }
                        if (replyContinuation != null) PrismTextButton(
                            { replyContinuation?.let { loadReplies(it, replace = false) } }, enabled = !loadingReplies,
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                        ) {
                            if (loadingReplies) PrismSpinner(Modifier.size(16.dp), stroke = 2.dp) else Text(tr(R.string.show_more))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReplyRow(comment: Comment) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Avatar(comment.avatar, comment.author, size = 26.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    comment.author, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                comment.publishedTime?.let {
                    Spacer(Modifier.width(8.dp))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(comment.content, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 2.dp))
            comment.likes?.let { likes ->
                Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        PrismIcons.ThumbDown, null, Modifier.size(12.dp).graphicsLayer { rotationZ = 180f },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(likes, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Avatar(url: String?, name: String, size: androidx.compose.ui.unit.Dp = 36.dp) {
    Box(
        Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        if (url != null) AsyncImage(
            model = url, contentDescription = null, modifier = Modifier.size(size),
            contentScale = ContentScale.Crop,
        ) else Text(
            name.trim().trimStart('@').firstOrNull()?.uppercase() ?: "",
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
