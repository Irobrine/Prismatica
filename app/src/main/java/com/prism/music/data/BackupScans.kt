package com.prism.music.data

import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * The backup's "Scan results" part ([BackupPart.SCANS]): what the scans found (Update music videos, Get missing lyrics,
 * Analyse now, Measure songs now, Find duplicate songs now), apart from the listening history it used to travel with.
 *
 * Most of it lives in tables of the two databases ([MAIN_TABLES], [DEDUP_TABLES]), which a backup carries as files. A
 * backup of one of the two parts carries a copy of each database holding only that part's rows ([strip]); restoring one
 * of the two merges it with this phone's database ([copyRows]), so the other part stays this phone's own. Everything
 * here works on database files before Room has opened them (the restore runs first thing at launch), with SQLite alone.
 */
internal object BackupScans {
    /** The manifest's mark that Scan results is a part of its own ([BackupPart.SCANS]); 0 in backups made before. */
    const val VERSION = 1

    /** prism.db's tables of scan results: analysis and its tags, measurements, saved lyrics and readings, video matches, sleep votes and listening signals. */
    val MAIN_TABLES = listOf(
        "song_analysis", "song_auto_tags", "song_traits", "lyrics", "romanized", "video_songs",
        "sleep_votes", "song_signals",
    )

    /** prism_dedup.db's: the fingerprints. The pairs, pins and set-aside files are the listener's decisions (History). */
    val DEDUP_TABLES = listOf("dedup_fingerprints")

    /**
     * The scans' saved preferences, each with the part a backup made before [VERSION] filed it under: such a backup is
     * read the way it was written, so a restore of it takes (and replaces) exactly what it used to.
     */
    val PREFS_LEGACY: Map<String, BackupPart> = mapOf(
        "mix_tempo" to BackupPart.HISTORY, "song_loudness" to BackupPart.HISTORY, "song_loudness_version" to BackupPart.HISTORY,
        "song_peak" to BackupPart.HISTORY, "song_key" to BackupPart.HISTORY,
        "mix_skipped" to BackupPart.SETTINGS, "video_list_songs" to BackupPart.SETTINGS,
        "download_lyrics" to BackupPart.DOWNLOADS,
    )

    /** Preferences keyed by song (or recording) id that hold scan results: what's checked for the phone's own files. */
    val SONG_PREFS = listOf("mix_tempo", "song_loudness", "song_loudness_version", "song_peak", "song_key", "mix_skipped")

    fun tablesOf(dbName: String): List<String> = if (dbName.startsWith("prism_dedup")) DEDUP_TABLES else MAIN_TABLES

    /** SQLite's own and Room's bookkeeping: never emptied. */
    private fun bookkeeping(table: String) =
        table == "android_metadata" || table == "room_master_table" || table.startsWith("sqlite_")

    /**
     * Copies database [name] from [fromDir] (its main file and write-ahead log, which may hold its latest rows) into
     * [toDir] and folds it into one file ([settle]); null when there's no such database.
     */
    fun copyOf(fromDir: File, name: String, toDir: File): File? {
        val main = File(fromDir, name)
        if (!main.isFile) return null
        toDir.mkdirs()
        val copy = File(toDir, name)
        listOf("", "-wal").forEach { suffix ->
            val src = File(fromDir, name + suffix)
            val dst = File(toDir, name + suffix)
            dst.delete()
            if (src.isFile) src.copyTo(dst, overwrite = true)
        }
        // A copy's index of the log is rebuilt from the log itself; the original's is this phone's running state.
        File(toDir, "$name-shm").delete()
        settle(copy)
        return copy
    }

    /** Folds [db]'s write-ahead log into its main file and leaves it as that one file (no -wal, -shm or -journal). */
    fun settle(db: File) {
        open(db).use { d -> d.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() } }
        listOf("-wal", "-shm", "-journal").forEach { File(db.path + it).delete() }
    }

    /**
     * Empties [db] of one part's rows: with [keepScans] everything but [scanTables] (a Scan results backup without the
     * history), otherwise [scanTables] themselves (the history without the scans). Then compacts it, so what was taken
     * out isn't left in its free pages either.
     */
    fun strip(db: File, scanTables: List<String>, keepScans: Boolean) {
        open(db).use { d ->
            val tables = d.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }.filterNot(::bookkeeping)
            d.beginTransaction()
            try {
                for (t in tables) if ((t in scanTables) != keepScans) d.execSQL("DELETE FROM `$t`")
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
            d.execSQL("VACUUM")
        }
        settle(db)
    }

    /**
     * Puts [from]'s rows of [tables] in place of [into]'s, in the columns both have (one may be a version older). A table
     * either lacks is left as [into] has it, and so is one that won't copy (unless [strict], when the failure is thrown):
     * its rows stay rather than half of each. Restore/merge passes `strict = true` so a failed merge refuses the restore.
     */
    fun copyRows(into: File, from: File, tables: List<String>, strict: Boolean = false) {
        open(into).use { d ->
            d.execSQL("ATTACH DATABASE ? AS src", arrayOf(from.path))
            try {
                for (t in tables) {
                    val mine = columns(d, "main", t)
                    val theirs = columns(d, "src", t).toSet()
                    val common = mine.filter { it in theirs }
                    if (common.isEmpty()) continue
                    val cols = common.joinToString(",") { "`$it`" }
                    d.beginTransaction()
                    try {
                        d.execSQL("DELETE FROM main.`$t`")
                        d.execSQL("INSERT OR REPLACE INTO main.`$t` ($cols) SELECT $cols FROM src.`$t`")
                        d.setTransactionSuccessful()
                    } catch (e: Exception) {
                        if (strict) throw e
                        android.util.Log.w("PrismBackup", "scan results of $t not merged: $e")
                    } finally {
                        d.endTransaction()
                    }
                }
            } finally {
                d.execSQL("DETACH DATABASE src")
            }
        }
        settle(into)
    }

    private fun columns(d: SQLiteDatabase, schema: String, table: String): List<String> =
        d.rawQuery("PRAGMA $schema.table_info(`$table`)", null).use { c ->
            val name = c.getColumnIndex("name")
            buildList { while (c.moveToNext()) add(c.getString(name)) }
        }

    private fun open(db: File): SQLiteDatabase =
        SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READWRITE)

    private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /** True when [file] starts with the 16-byte SQLite 3 magic header. */
    internal fun isSqliteFile(file: File): Boolean {
        if (!file.isFile || file.length() < SQLITE_HEADER.size) return false
        return runCatching {
            val head = ByteArray(SQLITE_HEADER.size)
            file.inputStream().use { it.read(head) == head.size } && head.contentEquals(SQLITE_HEADER)
        }.getOrDefault(false)
    }

    /**
     * Runs `PRAGMA quick_check` on [db]. Non-SQLite placeholder files (e.g. unit-test fixtures) return true;
     * real SQLite files must open and return `"ok"`.
     */
    internal fun isHealthy(db: File): Boolean {
        if (!isSqliteFile(db)) return true
        return runCatching {
            SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
                d.rawQuery("PRAGMA quick_check", null).use { c ->
                    c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)
                }
            }
        }.getOrDefault(false)
    }

    /** True if [db] is a SQLite file and any of [tables] contains at least one row (fails safe to true on error). */
    internal fun hasAnyRows(db: File, tables: List<String>): Boolean {
        if (!isSqliteFile(db)) return false
        return runCatching {
            SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
                val existing = d.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                    buildSet { while (c.moveToNext()) add(c.getString(0)) }
                }
                for (t in tables) {
                    if (t !in existing) continue
                    d.rawQuery("SELECT 1 FROM `$t` LIMIT 1", null).use { c ->
                        if (c.moveToFirst()) return@runCatching true
                    }
                }
                false
            }
        }.getOrDefault(true)
    }
}
