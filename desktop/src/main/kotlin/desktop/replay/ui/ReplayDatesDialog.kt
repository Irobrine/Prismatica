package desktop.replay.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.db.MonthTotal
import com.prism.music.tr
import com.prism.music.ui.screens.CalendarGrid
import com.prism.music.ui.screens.Period
import com.prism.music.ui.screens.replayDaySelectable
import com.prism.music.ui.theme.PrismIcons
import desktop.ui.theme.PrismDesktopTheme
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

/** Test tags of Replay's "Other dates" dialog. */
object ReplayDatesTags {
    const val DIALOG = "replay_dates_dialog"
    const val MONTHS = "replay_dates_months"
    const val CALENDAR = "replay_dates_calendar"
    const val PREV_MONTH = "replay_dates_prev_month"
    const val NEXT_MONTH = "replay_dates_next_month"
    const val MONTH_LABEL = "replay_dates_month_label"
    const val SHOW = "replay_dates_show"
    const val CANCEL = "replay_dates_cancel"
    internal fun month(p: Period) = "replay_dates_month_${p.key}"
    fun day(d: LocalDate) = "replay_dates_day_$d"
}

/** The months Replay has listening in, newest first, as month periods (the phone's ReplayDatesSheet). */
internal fun replayMonthPeriods(months: List<MonthTotal>): List<Period> = months
    .mapNotNull { m -> m.month.split("-").mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 }?.let { (y, mo) -> Period.monthOf(y, mo - 1) } }
    .sortedWith(compareByDescending<Period> { it.year }.thenByDescending { it.month })

/** The stretch from [start] to [end] (or just [start]): days since 1970, timezone-safe. */
internal fun replayDateRange(start: LocalDate, end: LocalDate? = null): Period =
    Period.days(start.toEpochDay(), (end ?: start).toEpochDay())

/**
 * The desktop's "Other dates" dialog (the phone's ReplayDatesSheet): the months with listening on the left and a
 * calendar range picker on the right. Days after [today] can't be picked ([replayDaySelectable]); a single day is
 * allowed; Show confirms the pick as a [Period.days] stretch. Days are LocalDates (epoch days), never zoned instants.
 */
@Composable
internal fun ReplayDatesDialog(
    months: List<Period>,
    today: LocalDate,
    initial: Period? = null,
    onPick: (Period) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val firstDay = firstDayOfWeek()
    val locale = Locale.getDefault()
    val initialMonth = remember(initial, today) {
        when (initial?.kind) {
            Period.Kind.DAYS -> runCatching { YearMonth.from(LocalDate.ofEpochDay(initial.fromDay)) }.getOrDefault(YearMonth.from(today))
            Period.Kind.MONTH_OF -> runCatching { YearMonth.of(initial.year, initial.month + 1) }.getOrDefault(YearMonth.from(today))
            else -> YearMonth.from(today)
        }
    }
    var shown by remember { mutableStateOf(initialMonth) }
    var start by remember { mutableStateOf<LocalDate?>(null) }
    var end by remember { mutableStateOf<LocalDate?>(null) }
    val todayMonth = YearMonth.from(today)

    fun pickDay(day: LocalDate) {
        val s = start
        if (s == null || end != null) {
            start = day
            end = null
        } else if (day < s) {
            start = day
            end = s
        } else {
            end = day
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(min = 560.dp, max = 760.dp).testTag(ReplayDatesTags.DIALOG),
        title = { Text(tr(R.string.other_dates)) },
        text = {
            Row(Modifier.fillMaxWidth().heightIn(max = 430.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(
                    Modifier.width(220.dp).fillMaxSize().verticalScroll(rememberScrollState()).testTag(ReplayDatesTags.MONTHS),
                ) {
                    if (months.isNotEmpty()) Text(
                        tr(R.string.a_month), style = MaterialTheme.typography.labelLarge, color = colors.material.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                    months.forEach { m ->
                        Text(
                            m.label, style = MaterialTheme.typography.bodyLarge, color = colors.material.onSurface,
                            modifier = Modifier.fillMaxWidth().clip(PrismDesktopTheme.shapes.rounded(8.dp))
                                .clickable { onPick(m) }.padding(horizontal = 10.dp, vertical = 9.dp)
                                .testTag(ReplayDatesTags.month(m)),
                        )
                    }
                }
                Column(Modifier.weight(1f).testTag(ReplayDatesTags.CALENDAR)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { shown = shown.minusMonths(1) },
                            modifier = Modifier.testTag(ReplayDatesTags.PREV_MONTH),
                        ) { Icon(PrismIcons.ChevronRight, tr(R.string.previous_song), Modifier.rotate(180f), tint = colors.material.onSurface) }
                        Text(
                            shown.month.getDisplayName(TextStyle.FULL_STANDALONE, locale).replaceFirstChar { it.titlecase(locale) } + " " + shown.year,
                            modifier = Modifier.weight(1f).testTag(ReplayDatesTags.MONTH_LABEL),
                            style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface, textAlign = TextAlign.Center,
                        )
                        IconButton(
                            onClick = { shown = shown.plusMonths(1) },
                            enabled = shown < todayMonth,
                            modifier = Modifier.testTag(ReplayDatesTags.NEXT_MONTH),
                        ) { Icon(PrismIcons.ChevronRight, tr(R.string.next_song), tint = colors.material.onSurface) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth()) {
                        for (col in 0..6) {
                            val d = DayOfWeek.of(((firstDay.value - 1 + col) % 7) + 1)
                            Text(
                                d.getDisplayName(TextStyle.NARROW, locale), modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.labelSmall, color = colors.material.onSurfaceVariant, textAlign = TextAlign.Center,
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    val weeks = CalendarGrid.weeks(shown, firstDay)
                    for (row in 0 until weeks) {
                        Row(Modifier.fillMaxWidth()) {
                            for (col in 0..6) {
                                val day = CalendarGrid.dayAt(shown, firstDay, col, row)
                                Box(Modifier.weight(1f).height(34.dp).padding(2.dp)) {
                                    if (day != null) {
                                        val selectable = replayDaySelectable(day.toEpochDay() * 86_400_000L, today)
                                        val isStart = day == start
                                        val isEnd = day == end
                                        val inRange = start != null && end != null && day > start!! && day < end!!
                                        val bg = when {
                                            isStart || isEnd -> colors.material.primary
                                            inRange -> colors.material.primary.copy(alpha = 0.18f)
                                            else -> Color.Transparent
                                        }
                                        val ink = when {
                                            isStart || isEnd -> colors.material.onPrimary
                                            !selectable -> colors.material.onSurface.copy(alpha = 0.3f)
                                            else -> colors.material.onSurface
                                        }
                                        Box(
                                            Modifier.fillMaxSize().clip(CircleShape).background(bg)
                                                .then(if (selectable) Modifier.clickable { pickDay(day) } else Modifier)
                                                .testTag(ReplayDatesTags.day(day)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                "${day.dayOfMonth}", style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = if (isStart || isEnd) FontWeight.Bold else FontWeight.Normal, color = ink,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val picked = start
                    Text(
                        when {
                            picked == null -> tr(R.string.pick_days_on_a_calendar)
                            end == null -> picked.format(java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM))
                            else -> replayDateRange(picked, end).label
                        },
                        style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            val picked = start
            TextButton(
                onClick = { picked?.let { onPick(replayDateRange(it, end)) } },
                enabled = picked != null,
                modifier = Modifier.testTag(ReplayDatesTags.SHOW),
            ) { Text(tr(R.string.show)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(ReplayDatesTags.CANCEL)) { Text(tr(R.string.cancel)) }
        },
    )
}
