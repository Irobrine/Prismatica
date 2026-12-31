package desktop.data.imports

import android.content.SharedPreferences
import com.prism.music.R
import com.prism.music.data.imports.ImportSource
import com.prism.music.tr
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date

/**
 * "Time for a fresh download?" reminders on the desktop: the phone's ImportReminders rules (data/imports/ImportReminders.kt)
 * over the same `imports` preferences file, so a backup carries them both ways. Only for a source the listener has
 * imported at least once; off (0), 1, 3 (the default) or 6 months since the last import and the last reminder, by the
 * calendar of [zone]. Pure policy here; the daily check is a job in Main (see the wiring report).
 */
object DesktopImportReminders {
    /** The sources that come as a download (Last.fm's scrobbles Prism asks for itself). */
    val SOURCES = listOf(ImportSource.SPOTIFY, ImportSource.TAKEOUT)
    val CHOICES = listOf(0, 1, 3, 6)
    const val DEFAULT_MONTHS = 3

    /** Where each source's fresh download is asked for. */
    fun requestUrl(source: ImportSource): String? = when (source) {
        ImportSource.SPOTIFY -> "https://www.spotify.com/account/privacy/"
        ImportSource.TAKEOUT -> "https://takeout.google.com/"
        else -> null
    }

    const val MONTHS = "remind_months"
    fun lastKey(s: ImportSource) = DesktopImports.lastKey(s)
    fun remindedKey(s: ImportSource) = DesktopImports.remindedKey(s)

    /** The listener's reminder choice: 0 (never), 1, 3 (the default) or 6 months. */
    fun months(prefs: SharedPreferences): Int =
        prefs.getInt(MONTHS, DEFAULT_MONTHS).takeIf { it in CHOICES } ?: DEFAULT_MONTHS

    /** When [s] was last brought in (null: never). */
    fun lastImport(prefs: SharedPreferences, s: ImportSource): Long? =
        prefs.getLong(lastKey(s), 0L).takeIf { it > 0L }

    /** When a reminder for [s] was last posted (null: never). */
    fun remindedAt(prefs: SharedPreferences, s: ImportSource): Long? =
        prefs.getLong(remindedKey(s), 0L).takeIf { it > 0L }

    /**
     * The sources a reminder is due for at [now]: imported once at least, [months] (0: never) since the last import
     * and since the last reminder, by the calendar of [zone].
     */
    fun due(
        now: Long,
        months: Int,
        lastImport: Map<ImportSource, Long>,
        reminded: Map<ImportSource, Long>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<ImportSource> {
        if (months <= 0) return emptyList()
        return SOURCES.filter { s ->
            val last = lastImport[s] ?: return@filter false
            val since = maxOf(last, reminded[s] ?: 0L)
            Instant.ofEpochMilli(since).atZone(zone).plusMonths(months.toLong()).toInstant().toEpochMilli() <= now
        }
    }

    fun due(prefs: SharedPreferences, now: Long, zone: ZoneId = ZoneId.systemDefault()): List<ImportSource> = due(
        now, months(prefs),
        SOURCES.mapNotNull { s -> lastImport(prefs, s)?.let { s to it } }.toMap(),
        SOURCES.mapNotNull { s -> remindedAt(prefs, s)?.let { s to it } }.toMap(),
        zone,
    )

    /** Whether reminders are wanted at all: on, and a download-kind source imported. */
    fun wanted(prefs: SharedPreferences): Boolean = months(prefs) > 0 && SOURCES.any { lastImport(prefs, it) != null }

    /** One reminder ready to show: the source, its title and text, and where it opens. */
    data class Reminder(val source: ImportSource, val title: String, val text: String, val link: String = "prism://bring")

    /** The reminder's words for [source] and its last import day [last]. */
    fun reminderFor(source: ImportSource, last: Long): Reminder {
        val day = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(last))
        val (title, text) = when (source) {
            ImportSource.TAKEOUT -> tr(R.string.imp_remind_takeout_title) to tr(R.string.imp_remind_takeout_text, day)
            else -> tr(R.string.imp_remind_spotify_title) to tr(R.string.imp_remind_spotify_text, day)
        }
        return Reminder(source, title, text)
    }

    /** The reminders due at [now], ready to show; doesn't mark them or call anything. */
    fun remindersDue(prefs: SharedPreferences, now: Long, zone: ZoneId = ZoneId.systemDefault()): List<Reminder> =
        due(prefs, now, zone).mapNotNull { s ->
            val last = lastImport(prefs, s) ?: return@mapNotNull null
            reminderFor(s, last)
        }

    /**
     * Builds the reminders due at [now], hands each to [notify], and marks them reminded at [now] so the next is months
     * away. A source is marked even when its notification wasn't shown (its switch off, no tray): the phone's rule.
     */
    fun remindDue(
        prefs: SharedPreferences,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        notify: (Reminder) -> Boolean = { false },
    ): List<Reminder> {
        val due = due(prefs, now, zone)
        if (due.isEmpty()) return emptyList()
        val reminders = due.mapNotNull { s ->
            val last = lastImport(prefs, s) ?: return@mapNotNull null
            reminderFor(s, last)
        }
        reminders.forEach { r -> runCatching { notify(r) } }
        prefs.edit().apply { due.forEach { putLong(remindedKey(it), now) } }.apply()
        return reminders
    }
}
