package desktop.ui.library

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.DisplayRow
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Relation
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.PrismIcons
import desktop.scan.dedup.DedupController
import desktop.scan.dedup.LocalDedup
import desktop.ui.components.onSecondaryClick

/** One row of a deduplicated list: a lone song, or a group shown as its representative plus its alternatives. */
data class DedupLine(
    val song: Song,
    val groupId: String? = null,
    val alternatives: List<Song> = emptyList(),
    val representative: Boolean = false,
    val alternative: Boolean = false,
) {
    val isGroup: Boolean get() = groupId != null
    val count: Int get() = alternatives.size + 1
}

/**
 * Everything a collection screen needs to render and play a deduplicated list. Computed once per list change; when
 * the scope is off, [lines] is the songs unchanged and [hidden] is empty, so behavior and presentation are unchanged.
 */
class DedupListState(
    val lines: List<DedupLine>,
    /** Song ids a collection queue must skip (every alternative of every group). */
    val hidden: Set<String>,
    val enabled: Boolean,
    val groups: List<Grouping.Group>,
    val suggestions: List<Relation>,
) {
    /** The songs to hand to `playQueue`: representatives and ungrouped songs, in their displayed order. */
    fun queue(songs: List<Song>): List<Song> = if (!enabled) songs else songs.filterNot { it.id in hidden }
}

/**
 * Builds the view for one list and one scope. Kept as a plain function so it can be tested without Compose: the
 * composable below only supplies the collected controller state and live settings.
 */
internal fun buildDedupListState(
    songs: List<Song>,
    scope: DedupScope,
    expanded: Set<String> = emptySet(),
    buildLines: Boolean = true,
    controller: DedupController?,
    enabled: Boolean,
    groups: List<Grouping.Group>,
    suggestions: List<Relation>,
    preferredIds: List<String> = emptyList(),
): DedupListState {
    if (controller == null || !enabled) {
        // Lines are unused while hiding is off; callers that only need enabled/queue can skip the allocation.
        return if (buildLines) {
            DedupListState(songs.map(::DedupLine), emptySet(), false, groups, suggestions)
        } else {
            DedupListState(emptyList(), emptySet(), false, groups, suggestions)
        }
    }
    val byId = songs.associateBy { it.id }
    val views = if (preferredIds.isEmpty()) controller.views(scope, controller.candidates(songs))
        else DedupViews(groups, controller.candidates(songs), enabled = true, preferred = preferredIds)
    // One ids list for both passes below, rather than a new list of every song for each.
    val ids = songs.map { it.id }
    val rows = views.rows(ids)
    val lines = ArrayList<DedupLine>()
    rows.forEach { row ->
        when (row) {
            is DisplayRow.Single -> byId[row.id]?.let { lines += DedupLine(it) }
            is DisplayRow.Group -> {
                val rep = byId[row.representative] ?: return@forEach
                val alternatives = row.alternatives.mapNotNull { byId[it] }
                lines += DedupLine(rep, row.id, alternatives, representative = true)
                // Alternatives stay in the library and the playlist. They are only shown when the group is
                // opened here; playing one still plays that exact version.
                if (row.id in expanded) alternatives.forEach { lines += DedupLine(it, row.id, alternative = true) }
            }
        }
    }
    return DedupListState(lines, views.hidden(ids), true, groups, suggestions)
}

/**
 * Builds the view for one list and one scope, reading the current groups and settings from [LocalDedup] and
 * [LocalAppSettings]. Without a dedup controller (tests, or a run without one) and when the scope is off it is the
 * identity. `buildLines = false` skips the line allocation while hiding is off, for callers that only need the queue.
 */
@Composable
fun rememberDedupList(
    songs: List<Song>,
    scope: DedupScope,
    expanded: Set<String> = emptySet(),
    buildLines: Boolean = true,
    preferredIds: List<String> = emptyList(),
): DedupListState {
    val controller = LocalDedup.current
    val settings = LocalAppSettings.current
    val groups: List<Grouping.Group>
    val suggestions: List<Relation>
    if (controller != null) {
        val viewerGroups by controller.groups.collectAsState()
        val viewerSuggestions by controller.suggestions.collectAsState()
        groups = viewerGroups
        suggestions = viewerSuggestions
    } else {
        groups = emptyList()
        suggestions = emptyList()
    }
    // Read the live settings so a change to the global switch or a page override recomposes and asks the controller
    // again, even when the controller reads its own settings repository.
    val dedupSettings = settings.behavior.dedup
    val enabled = controller?.enabled(scope) == true
    return remember(controller, songs, scope, groups, suggestions, enabled, expanded, buildLines, dedupSettings, preferredIds) {
        buildDedupListState(
            songs = songs,
            scope = scope,
            expanded = expanded,
            buildLines = buildLines,
            controller = controller,
            enabled = enabled,
            groups = groups,
            suggestions = suggestions,
            preferredIds = preferredIds,
        )
    }
}

/**
 * The per-scope header toggle: a click switches hiding for [scope] (stored as that page's own override), a right-click
 * opens the duplicate-songs manager, and a slash across the icon marks it when hiding is on. Mirrors the phone's
 * DedupToggle; when no dedup controller is provided it is a disabled, harmless control.
 */
@Composable
fun DedupToggle(
    scope: DedupScope,
    enabled: Boolean,
    onOpenManager: () -> Unit,
    modifier: Modifier = Modifier,
    controller: DedupController? = null,
) {
    val c = controller ?: LocalDedup.current
    val label = tr(R.string.dedup_hide)
    val tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (c != null) 1f else 0.38f)
    Box(
        modifier = modifier
            .size(42.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
            .clickable(enabled = c != null, onClickLabel = label) { c?.setOverride(scope, !enabled) }
            .onSecondaryClick(onOpenManager)
            .testTag("dedup_toggle_${scope.setting}"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(PrismIcons.Copy, label, Modifier.size(22.dp), tint = tint)
        if (enabled) DedupSlash(tint)
    }
}

/** A stroke from the top left of the icon to its bottom right, in the icon's colour. */
@Composable
private fun DedupSlash(color: Color) = Canvas(Modifier.size(22.dp)) {
    val inset = 2.dp.toPx()
    drawLine(
        color = color,
        start = Offset(inset, inset),
        end = Offset(size.width - inset, size.height - inset),
        strokeWidth = 2.dp.toPx(),
        cap = StrokeCap.Round,
    )
}

/**
 * The "new files — scan to find their duplicates" hint shown under a deduplicated list while the index is outdated.
 * Draws nothing when hiding is off, no controller is wired, or the index is current.
 */
@Composable
fun DedupOutdatedLine(
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    controller: DedupController? = null,
) {
    val c = controller ?: LocalDedup.current ?: return
    val outdated by c.indexOutdated.collectAsState()
    if (enabled && outdated) {
        Text(
            tr(R.string.dedup_index_outdated),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier,
        )
    }
}

/** The expand/collapse action label for a group line, matching the phone's collection list. */
fun DedupLine.groupActionLabel(expanded: Set<String>): String? {
    val id = groupId ?: return null
    return if (id in expanded) tr(R.string.dedup_off) else tr(R.string.dedup_versions, count)
}

/** Adds or removes [groupId] from the expanded set, as the phone's group action does. */
fun toggleDedupGroup(expanded: Set<String>, groupId: String): Set<String> =
    if (groupId in expanded) expanded - groupId else expanded + groupId

/** The trailing badge for a dedup line: a representative's version count, or an alternative's group label. */
fun DedupLine.badgeText(): String? = when {
    representative -> tr(R.string.dedup_versions, count)
    alternative -> tr(R.string.dedup_group)
    else -> null
}
