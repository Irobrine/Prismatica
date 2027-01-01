package desktop.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import desktop.data.DesktopDatabase
import java.io.File

/**
 * The database parts that Listening history and Scan results share, and the way a restore of one keeps the other:
 * the phone's BackupScans tables and row copy, on the desktop's bundled SQLite (before Room has opened the file).
 */
object BackupDb {
    /**
     * prism.db's tables of scan results: analysis and its tags, measurements, saved lyrics and readings, video matches
     * and the sleep votes/listening signals the scans read (matching the phone's BackupScans.MAIN_TABLES).
     */
    val SCAN_TABLES = listOf(
        "song_analysis", "song_auto_tags", "song_traits", "lyrics", "romanized", "video_songs", "sleep_votes", "song_signals",
    )

    /** prism_dedup.db's tables owned by Scan results; the rest of its tables belong to History/listener decisions. */
    val DEDUP_TABLES = listOf("dedup_fingerprints")

    private fun bookkeeping(table: String) =
        table == "android_metadata" || table == "room_master_table" || table.startsWith("sqlite_")

    /** Empties [db] of one part's rows: with [keepScans] everything but [tables], else those themselves. */
    fun strip(db: File, keepScans: Boolean, tables: List<String> = SCAN_TABLES) {
        val c = BundledSQLiteDriver().open(db.absolutePath)
        try {
            val all = c.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").use { st ->
                buildList { while (st.step()) add(st.getText(0)) }
            }.filterNot(::bookkeeping)
            c.execSQL("BEGIN IMMEDIATE")
            try {
                for (t in all) if ((t in tables) != keepScans) c.execSQL("DELETE FROM `$t`")
                c.execSQL("COMMIT")
            } catch (e: Throwable) {
                runCatching { c.execSQL("ROLLBACK") }
                throw e
            }
            c.execSQL("VACUUM")
        } finally {
            c.close()
        }
        DesktopDatabase.foldLog(db)
    }

    /** The dedup database split: SCANS keeps only fingerprints, HISTORY keeps the other tables. */
    fun stripDedup(db: File, keepScans: Boolean) = strip(db, keepScans, DEDUP_TABLES)

    /** Every ordinary table in [db] (Room's bookkeeping tables left out). */
    fun tablesOf(db: File): List<String> {
        val c = BundledSQLiteDriver().open(db.absolutePath)
        try {
            return c.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").use { st ->
                buildList { while (st.step()) add(st.getText(0)) }
            }.filterNot(::bookkeeping)
        } finally {
            c.close()
        }
    }

    /**
     * Puts [from]'s rows of [tables] in place of [into]'s, in the columns both have (one may be a version older). A table
     * either lacks is left as [into] has it, and so is one that won't copy (unless [strict], when the failure is thrown).
     */
    fun copyRows(into: File, from: File, tables: List<String> = SCAN_TABLES, strict: Boolean = false) {
        val c = BundledSQLiteDriver().open(into.absolutePath)
        try {
            c.prepare("ATTACH DATABASE ? AS src").use { st ->
                st.bindText(1, from.absolutePath)
                st.step()
            }
            try {
                for (t in tables) {
                    val mine = columns(c, "main", t)
                    val theirs = columns(c, "src", t).toSet()
                    val common = mine.filter { it in theirs }
                    if (common.isEmpty()) continue
                    val cols = common.joinToString(",") { "`$it`" }
                    c.execSQL("BEGIN IMMEDIATE")
                    try {
                        c.execSQL("DELETE FROM main.`$t`")
                        c.execSQL("INSERT OR REPLACE INTO main.`$t` ($cols) SELECT $cols FROM src.`$t`")
                        c.execSQL("COMMIT")
                    } catch (e: Exception) {
                        runCatching { c.execSQL("ROLLBACK") }
                        if (strict) throw e
                    }
                }
            } finally {
                runCatching { c.execSQL("DETACH DATABASE src") }
            }
        } finally {
            c.close()
        }
        DesktopDatabase.foldLog(into)
    }

    private fun columns(c: androidx.sqlite.SQLiteConnection, schema: String, table: String): List<String> =
        c.prepare("PRAGMA $schema.table_info(`$table`)").use { st ->
            buildList { while (st.step()) add(st.getText(1)) }
        }
}
