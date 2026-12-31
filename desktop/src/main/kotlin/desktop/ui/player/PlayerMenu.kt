package desktop.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.MenuAction
import com.prism.music.data.prefs.MenuLayout
import com.prism.music.data.prefs.PlayerButton
import com.prism.music.data.prefs.PlayerPart
import com.prism.music.data.prefs.menuFolds
import com.prism.music.data.prefs.menuLayout
import com.prism.music.data.prefs.shows
import com.prism.music.tr
import desktop.ui.settings.pages.menuLabel

/** The ⋯ menu's actions the desktop can do now, for the song playing (each with what it does and how it shows). */
class PlayerMenuActions(
    val run: Map<MenuAction, () -> Unit>,
    /** Words that follow the state (e.g. Download / Remove download). */
    val labels: Map<MenuAction, String> = emptyMap(),
    /** Actions shown as on (checked / highlighted). */
    val active: Set<MenuAction> = emptySet(),
    /** Values shown beside an action ("1.25× · +4", "3 songs"). */
    val values: Map<MenuAction, String> = emptyMap(),
    /** A second action offered on a row (e.g. the More from count dialog). */
    val secondary: Map<MenuAction, () -> Unit> = emptyMap(),
    val secondaryLabels: Map<MenuAction, String> = emptyMap(),
)

/**
 * The player's [MenuAction.fromPlayer] set as the desktop's player can offer it: the actions whose part of the player is
 * hidden here (no lyrics/queue/previous-next, and DJ / Equalizer buttons the desktop's row can't draw while Settings →
 * Player → Buttons has them picked). Unlike the phone's list, a picked DJ or Equalizer button always counts as hidden.
 */
fun desktopFromPlayer(s: AppSettings): Set<MenuAction> {
    val row = PlayerLook.buttons(s).toSet()
    return buildSet {
        if (PlayerButton.LYRICS !in row) add(MenuAction.OPEN_LYRICS)
        if (PlayerButton.QUEUE !in row) add(MenuAction.OPEN_QUEUE)
        if (s.showVideoSwitch && PlayerButton.VIDEO !in row) add(MenuAction.VIDEO_SWITCH)
        if (!s.shows(PlayerPart.PREV_NEXT)) { add(MenuAction.PREVIOUS); add(MenuAction.NEXT) }
        if (PlayerButton.DJ in s.player.buttons && PlayerButton.DJ !in row) add(MenuAction.DJ)
        if (PlayerButton.EQUALIZER in s.player.buttons && PlayerButton.EQUALIZER !in row) add(MenuAction.EQUALIZER)
    }
}

/**
 * The player's ⋯ menu laid out as Settings → Player → Edit this menu sets it (the phone's menuLayout): the quick tiles
 * first, then each group's actions, the hidden ones folded under More. Only actions the desktop has; the ones from the
 * player (Up next, previous / next…) only while their part of the player is hidden.
 */
fun playerMenuLayout(s: AppSettings, can: Set<MenuAction>): MenuLayout {
    val fromPlayer = desktopFromPlayer(s)
    val available = can.filter { !it.fromPlayer || it in fromPlayer }
    return s.view.parts.menuLayout(available, s.menuFolds())
}

/** The ⋯ menu itself, as a window's drop-down. */
@Composable
fun PlayerMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    s: AppSettings,
    actions: PlayerMenuActions,
    onAmbient: (() -> Unit)? = null,
    /** Actions whose word changes with their state (e.g. Download / Remove download); others use [menuLabel]. */
    labels: Map<MenuAction, String> = emptyMap(),
    /** Actions shown as on; defaults to [PlayerMenuActions.active]. */
    active: Set<MenuAction> = actions.active,
    /** Values shown beside an action; defaults to [PlayerMenuActions.values]. */
    values: Map<MenuAction, String> = actions.values,
    /** Second actions on a row; defaults to [PlayerMenuActions.secondary]. */
    secondary: Map<MenuAction, () -> Unit> = actions.secondary,
) {
    val layout = playerMenuLayout(s, actions.run.keys)
    var more by remember(expanded) { mutableStateOf(false) }
    fun word(a: MenuAction): String = labels[a] ?: actions.labels[a] ?: menuLabel(a)
    fun value(a: MenuAction): String? = values[a] ?: actions.values[a]
    fun isActive(a: MenuAction): Boolean = a in active || a in actions.active
    fun second(a: MenuAction): (() -> Unit)? = secondary[a] ?: actions.secondary[a]
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, modifier = Modifier.testTag("player_menu")) {
        fun go(a: MenuAction) { onDismiss(); actions.run[a]?.invoke() }
        if (layout.tiles.isNotEmpty()) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                layout.tiles.forEach { a ->
                    Text(
                        word(a), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (isActive(a)) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.width(84.dp).clip(RoundedCornerShape(12.dp))
                            .background(if (isActive(a)) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                            .semantics { selected = isActive(a) }
                            .clickable { go(a) }
                            .padding(horizontal = 6.dp, vertical = 10.dp).testTag("player_menu_tile_${a.name.lowercase()}"),
                    )
                }
            }
        }
        layout.groups.forEachIndexed { i, (_, list) ->
            if (i > 0 || layout.tiles.isNotEmpty()) HorizontalDivider()
            list.forEach { a ->
                MenuRow(
                    a, { word(it) }, { value(it) }, { isActive(it) }, { go(it) }, { second(it) },
                    actions.secondaryLabels, "player_menu_${a.name.lowercase()}",
                )
            }
        }
        if (onAmbient != null) {
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(tr(R.string.tv_ambient_screen)) },
                onClick = { onDismiss(); onAmbient() },
                modifier = Modifier.testTag("player_menu_ambient"),
            )
        }
        if (layout.more.isNotEmpty()) {
            HorizontalDivider()
            if (!more) DropdownMenuItem(text = { Text(tr(R.string.more)) }, onClick = { more = true }, modifier = Modifier.testTag("player_menu_more"))
            else Column {
                layout.more.forEach { a ->
                    MenuRow(
                        a, { word(it) }, { value(it) }, { isActive(it) }, { go(it) }, { second(it) },
                        actions.secondaryLabels, "player_menu_${a.name.lowercase()}",
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuRow(
    a: MenuAction,
    word: (MenuAction) -> String,
    value: (MenuAction) -> String?,
    active: (MenuAction) -> Boolean,
    go: (MenuAction) -> Unit,
    second: (MenuAction) -> (() -> Unit)?,
    secondaryLabels: Map<MenuAction, String>,
    tag: String,
) {
    val v = value(a)
    val on = active(a)
    val sec = second(a)
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(word(a), color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                if (!v.isNullOrBlank()) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        v, style = MaterialTheme.typography.labelMedium,
                        color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("${tag}_value"),
                    )
                }
            }
        },
        onClick = { go(a) },
        trailingIcon = if (sec == null) null else {
            {
                Box(
                    Modifier.clip(RoundedCornerShape(8.dp)).clickable { sec() }
                        .padding(horizontal = 8.dp, vertical = 6.dp).testTag("${tag}_secondary"),
                    contentAlignment = Alignment.Center,
                ) { Text(secondaryLabels[a] ?: "...", style = MaterialTheme.typography.labelLarge) }
            }
        },
        modifier = Modifier.testTag(tag).semantics(mergeDescendants = true) { selected = on },
    )
}
