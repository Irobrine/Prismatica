package desktop.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons
import java.util.Locale

/**
 * The search box at the top of a Library tab: matches as you type, with a clear button when something is written.
 * [tag] is on the text field itself so tests type into it with `performTextInput`.
 */
@Composable
fun LibrarySearchField(
    query: String,
    hint: String,
    onQueryChange: (String) -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth().testTag(tag),
        singleLine = true,
        leadingIcon = { Icon(PrismIcons.Search, null, Modifier.size(18.dp), tint = colors.material.onSurfaceVariant) },
        trailingIcon = if (query.isNotEmpty()) ({
            IconButton(onClick = { onQueryChange("") }, modifier = Modifier.testTag("${tag}_clear")) {
                Icon(PrismIcons.Close, null, Modifier.size(16.dp), tint = colors.material.onSurfaceVariant)
            }
        }) else null,
        placeholder = { Text(hint, style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        textStyle = MaterialTheme.typography.bodyMedium,
        shape = PrismDesktopTheme.shapes.searchBox,
    )
}

/**
 * The count (or other words) and the sort choices of a Library tab, on one line that scrolls sideways in a narrow
 * window. Each choice's tag is `"${tag}_${optionTag(it)}"`.
 */
@Composable
fun <T> LibrarySortBar(
    countText: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
    optionTag: (T) -> String = { label(it).lowercase(Locale.ROOT).replace(' ', '_') },
) {
    val colors = PrismDesktopTheme.colors
    Row(
        modifier = modifier.fillMaxWidth().testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (countText.isNotBlank()) Text(
            text = countText,
            style = MaterialTheme.typography.labelLarge,
            color = colors.material.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 4.dp),
        )
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { option ->
                LibraryChip(
                    label = label(option),
                    active = option == selected,
                    onClick = { onSelect(option) },
                    tag = "${tag}_${optionTag(option)}",
                )
            }
        }
    }
}

/** A chip like the phone's PrismChip: a FilterPill that can carry an icon, for filters and actions. */
@Composable
fun LibraryChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Row(
        modifier = modifier
            .clip(shapes.pill)
            .then(if (active) Modifier.background(colors.chipActiveBg) else Modifier.border(1.dp, colors.chipBorder, shapes.pill))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) Icon(
            icon, null, Modifier.size(15.dp),
            tint = if (active) colors.chipActiveText else colors.navText,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (active) colors.chipActiveText else colors.navText,
            maxLines = 1,
        )
    }
}

/** A small pill-shaped button for a row's or tile's extra actions (the desktop's long-press menus). */
@Composable
fun LibraryMoreButton(
    contentDescription: String,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Box(
        modifier = modifier
            .size(28.dp)
            .clip(shapes.pill)
            .clickable(onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(PrismIcons.MoreVert, contentDescription, Modifier.size(16.dp), tint = colors.material.onSurfaceVariant)
    }
}
