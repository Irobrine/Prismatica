package desktop.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A copy of the duplicate-songs database isn't Prism's, is torn, or has lost required tables. */
class InvalidDedupDatabaseException(val why: String, cause: Throwable? = null) :
    IOException("not a Prism duplicate-songs database: $why", cause)

/** The duplicate-songs database is from a newer Prism than this one. */
class DedupDatabaseTooNewException(val version: Int) :
    IOException("the duplicate-songs database is version $version (this Prism reads up to ${DedupBackup.SCHEMA_VERSION})")

/**
 * Looking after the duplicate songs database (`prism_dedup.db`, schema version 1) while backing up, restoring or bringing
 * a phone's library over: a consistent snapshot of the live file, folding its write-ahead log, checking it really is a
 * complete duplicate-songs database, and putting a checked copy in place without ever losing the live one on failure.
 */
object DedupBackup {
    const val SCHEMA_VERSION = 1
    val REQUIRED_TABLES: Set<String> = setOf(
        "dedup_fingerprints", "dedup_relations", "dedup_exclusions", "dedup_pins", "dedup_meta",
    )
    private val SIDECARS = listOf("-wal", "-shm", "-journal")
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private const val SNAPSHOT_TRIES = 50
    private const val SNAPSHOT_BUSY_MS = 50L

    /**
     * Takes a consistent snapshot of the live [live] database into [target] using SQLite's `VACUUM INTO`, so writes in a
     * live write-ahead log are included and a concurrent writer is either all in the copy or not at all. Blocking.
     */
    fun snapshot(live: File, target: File) {
        require(live.isFile) { "no duplicate-songs database at $live" }
        if (target.exists()) target.deleteRecursively()
        target.parentFile?.mkdirs()
        var last: Exception? = null
        for (attempt in 0 until SNAPSHOT_TRIES) {
            if (target.exists()) target.deleteRecursively()
            try {
                val c = BundledSQLiteDriver().open(live.absolutePath)
                try {
                    c.prepare("PRAGMA busy_timeout = 10000").use { it.step() }
                    c.prepare("VACUUM INTO ?").use { st ->
                        st.bindText(1, target.absolutePath)
                        st.step()
                    }
                } finally {
                    c.close()
                }
                return
            } catch (e: Exception) {
                last = e
                if (!isBusy(e) || attempt == SNAPSHOT_TRIES - 1) {
                    if (isBusy(e)) throw IOException("the duplicate-songs database is busy; couldn't take a snapshot", e)
                    if (e is IOException) throw e
                    throw IOException("couldn't read the duplicate-songs database: ${e.message}", e)
                }
                Thread.sleep(SNAPSHOT_BUSY_MS)
            }
        }
        throw last ?: IOException("couldn't snapshot the duplicate-songs database")
    }

    /**
     * Copies [srcDb] (and its optional write-ahead or rollback journal) to [target], folds the log in and validates the
     * result.
     */
    fun prepareFrom(srcDb: File, srcWal: File?, target: File, srcJournal: File? = null) {
        if (target.exists()) target.deleteRecursively()
        target.parentFile?.mkdirs()
        srcDb.copyTo(target, overwrite = true)
        if (srcWal != null && srcWal.isFile && srcWal.length() > 0L) {
            srcWal.copyTo(sidecar(target, "-wal"), overwrite = true)
        }
        if (srcJournal != null && srcJournal.isFile && srcJournal.length() > 0L) {
            srcJournal.copyTo(sidecar(target, "-journal"), overwrite = true)
        }
        foldAndValidate(target)
    }

    /** Folds [file]'s write-ahead log into the main file, removes its sidecars and checks it is a valid dedup database. */
    fun foldAndValidate(file: File) {
        checkHeader(file)
        try {
            val c = BundledSQLiteDriver().open(file.absolutePath)
            try {
                val busy = c.prepare("PRAGMA wal_checkpoint(TRUNCATE)").use { st ->
                    if (st.step() && st.getColumnCount() >= 1) st.getLong(0) else 0L
                }
                if (busy != 0L) throw InvalidDedupDatabaseException("the write-ahead log couldn't be folded (busy)")
                val mode = c.prepare("PRAGMA journal_mode=DELETE").use { st -> if (st.step()) st.getText(0) else "" }
                if (!mode.equals("delete", ignoreCase = true)) {
                    throw InvalidDedupDatabaseException("couldn't leave it as one self-contained file (mode: $mode)")
                }
            } finally {
                c.close()
            }
        } catch (e: InvalidDedupDatabaseException) {
            throw e
        } catch (e: DedupDatabaseTooNewException) {
            throw e
        } catch (e: Exception) {
            throw InvalidDedupDatabaseException("couldn't fold its write-ahead log: ${e.message}", e)
        }
        for (s in SIDECARS) File(file.path + s).delete()
        validate(file)
    }

    /**
     * Checks [file] is a complete duplicate-songs database SQLite reads without complaint: SQLite's header, `PRAGMA
     * quick_check` ok, schema version 1 (a newer one is refused by its own exception) and every dedup table present.
     */
    fun validate(file: File) {
        checkHeader(file)
        try {
            val c = BundledSQLiteDriver().open(file.absolutePath)
            try {
                c.prepare("PRAGMA busy_timeout = 5000").use { it.step() }
                val check = c.prepare("PRAGMA quick_check").use { st ->
                    buildList { while (st.step()) add(st.getText(0)) }
                }
                if (check != listOf("ok")) {
                    throw InvalidDedupDatabaseException("it is damaged: ${check.take(3).joinToString("; ").take(240)}")
                }
                val version = c.prepare("PRAGMA user_version").use { st ->
                    if (st.step()) st.getLong(0).toInt() else 0
                }
                if (version > SCHEMA_VERSION) throw DedupDatabaseTooNewException(version)
                if (version != SCHEMA_VERSION) throw InvalidDedupDatabaseException("schema version $version")
                val tables = c.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").use { st ->
                    buildList { while (st.step()) add(st.getText(0)) }
                }
                val missing = REQUIRED_TABLES - tables.toSet()
                if (missing.isNotEmpty()) {
                    throw InvalidDedupDatabaseException("missing tables: ${missing.sorted().joinToString()}")
                }
            } finally {
                c.close()
            }
        } catch (e: InvalidDedupDatabaseException) {
            throw e
        } catch (e: DedupDatabaseTooNewException) {
            throw e
        } catch (e: Exception) {
            throw InvalidDedupDatabaseException("it couldn't be read: ${e.message}", e)
        }
    }

    /**
     * Puts [prepared] (a folded, validated dedup database) in [live]'s place, with no sidecars. The old live database and
     * its log are moved aside together first and put back together if anything fails, so the live folder always holds
     * either the old database whole (with its own log) or the new one whole.
     */
    fun install(live: File, prepared: File) {
        validate(prepared)
        val dir = live.absoluteFile.parentFile ?: throw IOException("no folder for $live")
        dir.mkdirs()
        val names = listOf(live.name) + SIDECARS.map { live.name + it }
        val staged = File(dir, live.name + ".incoming")
        val previous = File(dir, live.name + ".replacing")
        staged.delete()
        previous.deleteRecursively()
        var keepPrevious = false
        try {
            copySynced(prepared, staged)
            validate(staged)
            val movedOut = ArrayList<String>()
            var movedIn = false
            try {
                previous.mkdirs()
                for (name in names) {
                    val f = File(dir, name)
                    if (f.exists()) {
                        Files.move(f.toPath(), File(previous, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
                        movedOut += name
                    }
                }
                Files.move(staged.toPath(), live.toPath(), StandardCopyOption.ATOMIC_MOVE)
                movedIn = true
                validate(live)
            } catch (e: Throwable) {
                if (movedIn) {
                    for (name in names) runCatching { File(dir, name).deleteRecursively() }
                }
                var restoreFailure: Throwable? = null
                for (name in movedOut.asReversed()) {
                    runCatching {
                        val old = File(previous, name)
                        if (old.exists()) {
                            val target = File(dir, name)
                            if (target.exists()) target.deleteRecursively()
                            Files.move(old.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        }
                    }.onFailure {
                        restoreFailure = restoreFailure ?: it
                        keepPrevious = true
                    }
                }
                val failure = restoreFailure
                if (failure != null) e.addSuppressed(failure)
                throw e
            }
        } finally {
            staged.delete()
            if (!keepPrevious) previous.deleteRecursively()
        }
    }

    private fun checkHeader(file: File) {
        if (!file.isFile || file.length() == 0L) throw InvalidDedupDatabaseException("the file is missing or empty")
        if (file.length() < 100) throw InvalidDedupDatabaseException("it is too short")
        val header = ByteArray(100)
        try {
            RandomAccessFile(file, "r").use { it.readFully(header) }
        } catch (e: IOException) {
            throw InvalidDedupDatabaseException("couldn't read it: ${e.message}", e)
        }
        if (!header.copyOfRange(0, 16).contentEquals(SQLITE_MAGIC)) {
            throw InvalidDedupDatabaseException("it isn't an SQLite database")
        }
    }

    private fun sidecar(file: File, suffix: String) = File(file.path + suffix)

    private fun copySynced(from: File, to: File) {
        to.parentFile?.mkdirs()
        from.inputStream().use { input ->
            FileOutputStream(to).use { out ->
                input.copyTo(out, 1 shl 16)
                out.fd.sync()
            }
        }
    }

    private fun isBusy(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            val m = t.message.orEmpty().lowercase()
            if ("locked" in m || "busy" in m) return true
            t = t.cause
        }
        return false
    }
}
