package desktop.data.backup

import androidx.datastore.preferences.DesktopDataStores
import androidx.datastore.preferences.SecretKeys
import com.prism.music.data.prefs.BackupValue
import desktop.data.DesktopDatabase
import desktop.data.DesktopSettings
import desktop.offline.DownloadImport
import desktop.offline.PendingDownload
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Puts a staged restore ([BackupRestore.stage]) in place. Runs first thing at start, before the database, the settings
 * or any preference file is opened, so nothing holds the files it replaces (the phone's Backup.applyPending).
 *
 * Every file it replaces is first moved aside into [PREVIOUS], each move written down in a journal before it's made;
 * the new files are moved in; the new database is opened once to be sure; the settings are written last, in one write.
 * If any step fails, or the computer stops half way (the next start finds the journal), every move is undone in
 * reverse and the data is exactly as it was. Once it all worked, the replaced database is kept in `kept/` (as bringing
 * a phone's library keeps it) and the rest of the old files go.
 */
object PendingRestore {
    const val PREVIOUS = "restore_previous"
    /** Sync's folder in the data folder (desktop.sync.DesktopSync.DIR): emptied by a restore. */
    const val SYNC_DIR = "sync"
    private const val JOURNAL = "journal.txt"
    private const val DONE = "DONE"
    private const val LIVE_DB = "prism.db"
    private val DB_FILES = listOf(LIVE_DB, "prism.db-wal", "prism.db-shm", "prism.db-journal")
    private const val LIVE_DEDUP_DB = "prism_dedup.db"
    private val DEDUP_FILES = listOf(LIVE_DEDUP_DB, "prism_dedup.db-wal", "prism_dedup.db-shm", "prism_dedup.db-journal")

    sealed interface Result {
        /** No restore was waiting. */
        data object Nothing : Result

        /**
         * It's in place. [accounts]: when the backup held the sign-in's part, its values (tagged, the phone's way) for
         * the sign-in to take (an empty map: the backup was made signed out); null when that part wasn't restored.
         */
        data class Done(val staged: BackupRestore.Staged, val accounts: Map<String, String>?) : Result

        /** It couldn't be put in place: everything is as it was before. */
        data class Failed(val why: String) : Result
    }

    /** Tests: called with each step's name; a step that throws stops the restore there. */
    internal var onStep: (String) -> Unit = {}

    /** Tests: a step that throws leaves its moves as they are, as when the computer stops there; the next start undoes them. */
    internal var cutOff = false

    fun apply(dataDir: File, keepIn: File = File(dataDir, "kept")): Result {
        val previous = File(dataDir, PREVIOUS)
        val pending = File(dataDir, BackupRestore.PENDING)
        // A restore cut short (the computer stopped half way): finished if it got to the end, else undone.
        if (File(previous, JOURNAL).isFile) {
            // Never an exception out of here: Prism would then not start at all.
            val finished = runCatching { recover(dataDir, previous, keepIn) }
                .onFailure { System.err.println("restore: couldn't undo the one cut short: $it") }.getOrDefault(false)
            pending.deleteRecursively()
            return if (finished) Result.Nothing else Result.Failed("a restore was cut short and undone")
        }
        previous.deleteRecursively()
        val manifest = File(pending, BackupRestore.STAGED_MANIFEST)
        if (!manifest.isFile) {
            pending.deleteRecursively()
            return Result.Nothing
        }
        val staged = runCatching { JSON.decodeFromString(BackupRestore.Staged.serializer(), manifest.readText()) }.getOrElse {
            pending.deleteRecursively()
            return Result.Failed("the waiting restore didn't read")
        }
        val values = runCatching {
            File(pending, PhoneBackup.SETTINGS_ENTRY).takeIf { it.isFile }?.let { JSON.decodeFromString(VALUES, it.readText()) }.orEmpty()
        }.getOrElse {
            pending.deleteRecursively()
            return Result.Failed("the waiting restore's settings didn't read")
        }
        val journal = Journal(previous)
        try {
            put(dataDir, pending, staged, journal, values)
            journal.write(DONE)
        } catch (e: Throwable) {
            if (cutOff) throw e
            // What couldn't be put back stays in [PREVIOUS] with its journal, for the next start.
            val undone = runCatching { undo(dataDir, previous) }.onFailure { e.addSuppressed(it) }.getOrDefault(false)
            if (undone) previous.deleteRecursively()
            pending.deleteRecursively()
            System.err.println("restore not put in place, ${if (undone) "nothing changed" else "not all undone yet"}: $e")
            return Result.Failed(e.message ?: e.toString())
        }
        finish(previous, keepIn)
        pending.deleteRecursively()
        // Sync starts afresh, as a new device (desktop.sync.DesktopSync): it never reuses its old change numbers, and its
        // first exchange with each other device only adds.
        runCatching { File(dataDir, SYNC_DIR).deleteRecursively() }
        val accounts = if (staged.accounts) values.filterKeys { it in SecretKeys.NAMES } else null
        return Result.Done(staged, accounts)
    }

    private fun put(dataDir: File, pending: File, staged: BackupRestore.Staged, journal: Journal, values: Map<String, String>) {
        val parts = staged.partSet
        val live = File(dataDir, "prism.db")
        val tags = File(pending, "library/tags.json").takeIf { it.isFile }?.let { BackupLibrary.tags(it.readText()) }
        val transitions = File(pending, "library/transitions.json").takeIf { it.isFile }?.let { BackupLibrary.transitions(it.readText()) }
        val blends = File(pending, "library/blends.json").takeIf { it.isFile }?.let { BackupLibrary.blends(it.readText()) }
        val videoSongs = File(pending, "library/video_songs.json").takeIf { it.isFile }?.let { BackupLibrary.videoSongs(it.readText()) }
        val vocabBookmarks = File(pending, "library/vocab_bookmarks.json").takeIf { it.isFile }?.let { BackupLibrary.vocabBookmarks(it.readText()) }
        val canvasClips = File(pending, "library/canvas_clips.json").takeIf { it.isFile }?.let { BackupLibrary.canvasClips(it.readText()) }

        // The staged dedup database is checked before anything live is touched (and again after a split merge).
        val stagedDedup = File(pending, "db/prism_dedup.db").takeIf { it.isFile }
        stagedDedup?.let { DedupBackup.foldAndValidate(it) }

        // The database: the backup's (Listening history and/or Scan results), and the library's parts in whichever one stays.
        var newDb: File? = File(pending, "db/prism.db").takeIf { staged.database && it.isFile }
        onStep("database")
        if (newDb != null && staged.splitScans && (BackupPart.HISTORY in parts) != (BackupPart.SCANS in parts)) {
            // Only one of History and Scan results came: the other part's rows stay this computer's.
            val mine = if (hasDatabase(live)) copyOf(live, File(pending, "mine")) else null
            if (mine != null) {
                if (BackupPart.HISTORY in parts) BackupDb.copyRows(into = newDb, from = mine, tables = BackupDb.SCAN_TABLES)
                else {
                    BackupDb.copyRows(into = mine, from = newDb, tables = BackupDb.SCAN_TABLES)
                    newDb = mine
                }
            }
        }
        if (newDb != null && BackupPart.LIBRARY !in parts && hasDatabase(live)) {
            // Only the history (or scans) is replaced: this computer's library rows stay with it.
            val mineData = BackupLibrary.readAll(copyOf(live, File(pending, "mine-library")))
            BackupLibrary.replace(
                newDb, mineData.tags, mineData.transitions, mineData.blends, mineData.videoSongs,
                mineData.vocabBookmarks, mineData.canvasClips,
            )
        }
        if (BackupPart.LIBRARY in parts && (tags != null || transitions != null || blends != null || videoSongs != null ||
                vocabBookmarks != null || canvasClips != null)) {
            // Only the library is replaced: into a copy of this computer's database (or a new one, when the history
            // is replaced by none or there was none).
            val target = newDb ?: if (BackupPart.HISTORY !in parts && BackupPart.SCANS !in parts && hasDatabase(live)) copyOf(live, File(pending, "db")) else emptyDatabase(File(pending, "db"))
            BackupLibrary.replace(target, tags, transitions, blends, videoSongs, vocabBookmarks, canvasClips)
            newDb = target
        }
        val replaceDb = newDb != null && (BackupPart.HISTORY in parts || BackupPart.SCANS in parts || BackupPart.LIBRARY in parts || staged.database)
        if (replaceDb) {
            DB_FILES.forEach { journal.moveOut(dataDir, it) }
            newDb?.let { journal.putIn(it, dataDir, "prism.db") }
        }

        // The duplicate songs database: split like prism.db (Scan results keeps fingerprints, History keeps the rest).
        var newDedup: File? = stagedDedup
        if (newDedup != null && staged.splitScans && (BackupPart.HISTORY in parts) != (BackupPart.SCANS in parts)) {
            val liveDedup = File(dataDir, LIVE_DEDUP_DB)
            if (hasDatabase(liveDedup)) {
                val mine = copyOfNamed(liveDedup, File(pending, "mine-dedup"), LIVE_DEDUP_DB)
                if (BackupPart.SCANS in parts) {
                    BackupDb.copyRows(into = mine, from = newDedup!!, tables = BackupDb.DEDUP_TABLES, strict = true)
                } else {
                    val tables = BackupDb.tablesOf(newDedup!!) - BackupDb.DEDUP_TABLES.toSet()
                    if (tables.isNotEmpty()) BackupDb.copyRows(into = mine, from = newDedup!!, tables = tables, strict = true)
                }
                newDedup = mine
            }
        }
        // Check the copy (or the split merge) again right before it replaces the live one.
        newDedup?.let { DedupBackup.foldAndValidate(it) }
        val replaceDedup = newDedup != null && (BackupPart.HISTORY in parts || BackupPart.SCANS in parts)
        if (replaceDedup) {
            DEDUP_FILES.forEach { journal.moveOut(dataDir, it) }
            newDedup?.let { journal.putIn(it, dataDir, LIVE_DEDUP_DB) }
        }

        // The desktop's preference files of the parts: out with this computer's, in with the backup's.
        onStep("prefs")
        // (A phone's backup never holds the desktop's own ones, such as the music folders: those stay.)
        val stagedPrefs = File(pending, "prefs")
        val stagedPrefPaths = DesktopBackup.filesUnder(stagedPrefs).map { it.first.removePrefix("/") }.toSet()
        for ((dir, name, _) in DesktopBackup.prefsFiles(dataDir)) {
            if (PhoneParts.prefsPart(name, staged.splitScans) !in parts) continue
            val rel = "$dir/$name.json"
            if (staged.desktopMade) {
                journal.moveOut(dataDir, rel)
            } else if (name in DesktopParts.PREFS_HOME && rel in stagedPrefPaths) {
                // A phone backup replaces only the desktop pref files it actually carries: missing ones stay.
                journal.moveOut(dataDir, rel)
            }
        }
        DesktopBackup.filesUnder(stagedPrefs).forEach { (rel, f) -> journal.putIn(f, dataDir, rel.removePrefix("/")) }

        // The desktop's own files: only a backup made on a computer has them.
        onStep("own")
        if (staged.desktopMade) for ((name, p) in DesktopParts.OWN) {
            if (p !in parts) continue
            journal.moveOut(dataDir, name)
            File(pending, "own/$name").takeIf { it.exists() }?.let { journal.putIn(it, dataDir, name) }
        }

        // The phone's finished downloads: their audio files go into the desktop's default downloads folder and a small
        // hand-over file lets DesktopDownloads put them in its own list at the next start (after its own recovery).
        onStep("downloads")
        importDownloads(dataDir, pending, journal)

        // Phone files the desktop keeps itself (its playlists, waves, lyrics, Rewinds, Sing's stems, looks, fonts,
        // backdrops, offline pages, covers, loudness): a whole folder for the folders that replace theirs, file by file
        // for looks/covers/library so this computer's own prefs and caches there stay.
        onStep("live")
        val liveRoot = File(pending, "live")
        if (liveRoot.isDirectory) {
            val entries = liveRoot.walkTopDown().filter { it.isFile }.map { it.relativeTo(liveRoot).invariantSeparatorsPath to it }.toList()
            val replaceDirs = DesktopParts.LIVE_REPLACE_DIRS.filter { dir -> entries.any { (rel, _) -> rel == dir || rel.startsWith("$dir/") } }
            for (dir in replaceDirs) journal.moveOut(dataDir, dir)
            val replaced = replaceDirs.toSet()
            for ((rel, f) in entries) {
                if (replaced.any { rel == it || rel.startsWith("$it/") }) continue
                journal.moveOut(dataDir, rel)
            }
            for ((rel, f) in entries) journal.putIn(f, dataDir, rel)
        }

        // What's kept for the phone, by part.
        onStep("phone")
        DesktopBackup.filesUnder(File(dataDir, DesktopParts.PHONE_DIR)).forEach { (rel, _) ->
            if (PhoneParts.partOf(rel.removePrefix("/"), staged.splitScans) in parts) journal.moveOut(dataDir, DesktopParts.PHONE_DIR + rel)
        }
        DesktopBackup.filesUnder(File(pending, DesktopParts.PHONE_DIR)).forEach { (rel, f) -> journal.putIn(f, dataDir, DesktopParts.PHONE_DIR + rel) }

        // The new database opens (a migrated, checked copy, so it should): if not, all of the above is undone.
        onStep("open")
        if (replaceDb && live.exists()) DesktopDatabase.open(live).close()

        // The settings, last, in one write: every setting but the sign-in replaced by the backup's (the phone's fromBackup).
        // This computer's own are written into the journal first, so an undo (now, or at the next start after the computer
        // stopped before the restore was marked done) puts them back.
        onStep("settings")
        if (BackupPart.SETTINGS in parts) {
            val store = DesktopDataStores.forFile(DesktopSettings.file(dataDir))
            val mine = runBlocking { store.data.first() }.asMap()
                .mapNotNull { (k, v) -> if (k.name in SecretKeys.NAMES) null else BackupValue.tag(v)?.let { k.name to it } }.toMap()
            journal.settings(mine)
            // A phone's backup never holds this computer's own desktop_* choices: keep them. A phone backup also keeps
            // any setting it doesn't mention (platform-only state). A desktop-made backup replaces the desktop_* keys
            // it holds, and keeps any key it doesn't know (an older backup, a newer setting).
            runBlocking { replaceSettings(store, values, restoreDesktop = staged.desktopMade, keepMissing = true) }
        }
        onStep("done")
    }

    /**
     * Moves the staged phone downloads ([DownloadImport.STAGED]) into `<data>/downloads` and merges their entries into
     * the hand-over file [DownloadImport.FILE] for [desktop.offline.DesktopDownloads]. Existing files are never
     * overwritten: a name already taken gets a `-phone` suffix. Every move is journaled, so a failed restore puts the
     * folder and hand-over file back as they were.
     */
    private fun importDownloads(dataDir: File, pending: File, journal: Journal) {
        val stagedManifest = File(pending, DownloadImport.STAGED)
        if (!stagedManifest.isFile) return
        val fresh = runCatching { DownloadImport.decode(stagedManifest.readText()) }.getOrElse {
            System.err.println("restore: the staged downloads list didn't read: $it")
            return
        }
        if (fresh.isEmpty()) return
        val handOver = File(dataDir, DownloadImport.FILE)
        val existing = handOver.takeIf { it.isFile }?.let { f ->
            runCatching { DownloadImport.decode(f.readText()) }.getOrNull()
        }.orEmpty()
        val merged = LinkedHashMap<String, PendingDownload>()
        existing.forEach { merged[it.id] = it }
        val downloadsDir = File(dataDir, "downloads")
        val stagedDir = File(pending, DownloadImport.STAGED_DIR)
        var moved = 0
        for (p in fresh) {
            if (p.file.isEmpty() || p.file.contains('/') || p.file.contains('\\') || p.file == "." || p.file == "..") continue
            val src = File(stagedDir, p.file)
            if (!src.isFile) continue
            val finalName = uniqueDownloadName(downloadsDir, p.file)
            val entry = p.copy(file = finalName)
            journal.putIn(src, dataDir, "downloads/$finalName")
            merged[entry.id] = entry
            moved++
        }
        if (moved == 0) return
        val out = File(pending, "downloads_import.merged.json")
        out.writeText(DownloadImport.encode(merged.values.toList()))
        journal.moveOut(dataDir, DownloadImport.FILE)
        journal.putIn(out, dataDir, DownloadImport.FILE)
    }

    private fun uniqueDownloadName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        for (n in 1..100_000) {
            val candidate = "$base-phone" + (if (n == 1) "" else "-$n") + if (ext.isEmpty()) "" else ".$ext"
            if (!File(dir, candidate).exists()) return candidate
        }
        error("too many downloads with the same name")
    }

    /** Whether there's a database at [file] with anything in it. */
    private fun hasDatabase(file: File) = file.isFile && file.length() > 0

    /** A self-contained copy of the database [file] (and its log) in [dir]. */
    private fun copyOf(file: File, dir: File): File = copyOfNamed(file, dir, "prism.db")

    /** A self-contained copy of the SQLite database [file] (and its log) as [name] in [dir]. */
    private fun copyOfNamed(file: File, dir: File, name: String): File {
        dir.mkdirs()
        val copy = File(dir, name)
        file.copyTo(copy, overwrite = true)
        DesktopDatabase.sidecar(file, "-wal").takeIf { it.isFile }?.copyTo(DesktopDatabase.sidecar(copy, "-wal"), overwrite = true)
        DesktopDatabase.sidecar(file, "-journal").takeIf { it.isFile }?.copyTo(DesktopDatabase.sidecar(copy, "-journal"), overwrite = true)
        DesktopDatabase.foldLog(copy)
        DesktopDatabase.sidecar(copy, "-shm").delete()
        DesktopDatabase.sidecar(copy, "-journal").delete()
        return copy
    }

    /** A new, empty database in [dir] (this computer had none yet). */
    private fun emptyDatabase(dir: File): File {
        dir.mkdirs()
        val f = File(dir, "prism.db")
        val room = DesktopDatabase.build(f)
        try { DesktopDatabase.forceOpen(room) } finally { room.close() }
        DesktopDatabase.foldLog(f)
        DesktopDatabase.sidecar(f, "-shm").delete()
        DesktopDatabase.sidecar(f, "-journal").delete()
        return f
    }

    /** At start, after a cut-short restore: finished (true) when its journal got to the end, else every move undone. */
    private fun recover(dataDir: File, previous: File, keepIn: File): Boolean {
        val lines = File(previous, JOURNAL).readLines()
        return if (lines.lastOrNull() == DONE) {
            finish(previous, keepIn)
            true
        } else {
            if (undo(dataDir, previous)) previous.deleteRecursively()
            false
        }
    }

    /**
     * Every move in [previous]'s journal undone, last first: what came in goes, what went out comes back. A file that is
     * held by another program doesn't stop the rest: true when all of it is undone, else the journal is left with only
     * the lines still to undo, so the next start doesn't touch what is already back (or made since).
     */
    private fun undo(dataDir: File, previous: File): Boolean {
        val journal = File(previous, JOURNAL)
        if (!journal.isFile) return true
        // A last line cut short was written for a move that wasn't made.
        val lines = journal.readText().substringBeforeLast('\n', "").lines()
        val files = File(previous, "files")
        fun relOf(line: String) = line.substringAfter(' ', "")
        val dbLines = lines.filter { relOf(it) in DB_FILES }
        val dedupLines = lines.filter { relOf(it) in DEDUP_FILES }
        val others = lines.filter { relOf(it) !in DB_FILES && relOf(it) !in DEDUP_FILES }
        val left = HashSet<String>()
        for (line in others.asReversed()) {
            val rel = line.substringAfter(' ', "")
            if (rel.isEmpty() && line != "SETTINGS") continue
            val liveFile = File(dataDir, rel)
            val kept = File(files, rel)
            runCatching {
                when (line.substringBefore(' ')) {
                    "SETTINGS" -> {
                        val before = File(previous, SETTINGS_BEFORE).takeIf { it.isFile }?.let { JSON.decodeFromString(VALUES, it.readText()) }
                        // The undo puts back exactly what was there, desktop_* keys included (restoreDesktop = true).
                        if (before != null) runBlocking { replaceSettings(DesktopDataStores.forFile(DesktopSettings.file(dataDir)), before, restoreDesktop = true) }
                    }
                    // Its old file no longer kept: an undo cut short put that one back already, and it stays.
                    "IN" -> if (kept.exists() || "OUT $rel" !in lines) takeOut(liveFile, rel)
                    "OUT" -> if (kept.exists()) { putBack(kept, liveFile); left -= "IN $rel" }
                }
            }.onFailure { System.err.println("restore: couldn't undo \"$line\" yet: $it"); left += line }
        }
        runCatching { undoDatabase(dataDir, files, dbLines, LIVE_DB, DB_FILES) }
            .onFailure { System.err.println("restore: couldn't put the database back yet: $it"); left += dbLines; left += "IN $LIVE_DB" }
        runCatching { undoDatabase(dataDir, files, dedupLines, LIVE_DEDUP_DB, DEDUP_FILES) }
            .onFailure { System.err.println("restore: couldn't put the duplicate-songs database back yet: $it"); left += dedupLines; left += "IN $LIVE_DEDUP_DB" }
        if (left.isEmpty()) return true
        // (IN after its OUT: they are undone from the last line up.)
        val still = lines.filter { it in left } + (left - lines.toSet())
        runCatching { desktop.data.writeWhole(journal, still.joinToString("") { it + "\n" }) }
            .onFailure { System.err.println("restore: couldn't shorten the journal: $it") }
        return false
    }

    /**
     * One database's part of [undo] ([liveName] with its [allFiles]), all of it or none: its log belongs to it alone, so
     * a log never comes back beside another database. The old database comes back last; once it's no longer in [files],
     * this part is done.
     */
    private fun undoDatabase(dataDir: File, files: File, lines: List<String>, liveName: String, allFiles: List<String>) {
        val out = allFiles.filter { "OUT $it" in lines }
        if (liveName in out && !File(files, liveName).exists()) return
        // The restored database and the log it may have made; not one of the old ones that is back already.
        if ("IN $liveName" in lines) allFiles.filter { it !in out || File(files, it).exists() }.forEach { takeOut(File(dataDir, it), it) }
        val back = ArrayList<String>()
        try {
            for (rel in out.asReversed()) {
                if (!File(files, rel).exists()) continue
                putBack(File(files, rel), File(dataDir, rel))
                back += rel
            }
        } catch (e: Exception) {
            back.forEach { rel -> runCatching { putBack(File(dataDir, rel), File(files, rel)) } }
            throw e
        }
    }

    private fun takeOut(liveFile: File, rel: String) {
        if (liveFile.exists() && !liveFile.deleteRecursively()) error("couldn't take $rel back out")
    }

    private fun putBack(kept: File, liveFile: File) {
        liveFile.parentFile?.mkdirs()
        // A folder isn't replaced by a move, as a file is.
        if (liveFile.isDirectory) takeOut(liveFile, liveFile.name)
        Files.move(kept.toPath(), liveFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * After a restore that worked: the databases it replaced (prism.db and prism_dedup.db, with their logs) are kept
     * in [keepIn]; the rest of [previous] goes.
     */
    private fun finish(previous: File, keepIn: File) {
        val oldDb = File(previous, "files/$LIVE_DB")
        val oldDedup = File(previous, "files/$LIVE_DEDUP_DB")
        val hasMain = oldDb.isFile && oldDb.length() > 0
        val hasDedup = oldDedup.isFile && oldDedup.length() > 0
        if (hasMain || hasDedup) runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dir = generateSequence(0) { it + 1 }.map { n -> File(keepIn, "before-restore-$stamp${if (n == 0) "" else "-$n"}") }.first { !it.exists() }
            dir.mkdirs()
            if (hasMain) {
                DB_FILES.take(2).forEach { name -> File(previous, "files/$name").takeIf { it.isFile }?.let { Files.move(it.toPath(), File(dir, name).toPath()) } }
            }
            if (hasDedup) {
                DEDUP_FILES.take(2).forEach { name -> File(previous, "files/$name").takeIf { it.isFile }?.let { Files.move(it.toPath(), File(dir, name).toPath()) } }
            }
        }.onFailure { System.err.println("restore: couldn't keep the old databases: $it") }
        previous.deleteRecursively()
    }

    /**
     * The journal in [previous]: each move written (and on the disk) before it's made, so a restore cut short at any
     * point can be undone. A file moved out goes to `files/<its path>` inside [previous].
     */
    private class Journal(private val previous: File) {
        private val file = File(previous, JOURNAL)

        fun write(line: String) {
            previous.mkdirs()
            FileOutputStream(file, true).use { out ->
                out.write((line + "\n").toByteArray())
                out.fd.sync()
            }
        }

        /** This computer's settings ([values], tagged), kept before the backup's are written, so an undo can put them back. */
        fun settings(values: Map<String, String>) {
            previous.mkdirs()
            val f = File(previous, SETTINGS_BEFORE)
            FileOutputStream(f).use { out -> out.write(JSON.encodeToString(VALUES, values).toByteArray()); out.fd.sync() }
            write("SETTINGS")
        }

        /** [rel] (a file or a folder) moved out of [dataDir] into the journal's folder, if it's there. */
        fun moveOut(dataDir: File, rel: String) {
            val from = File(dataDir, rel)
            if (!from.exists()) return
            val to = File(File(previous, "files"), rel)
            write("OUT $rel")
            to.parentFile.mkdirs()
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }

        /** [from] (a staged file or folder) moved into [dataDir] at [rel]. */
        fun putIn(from: File, dataDir: File, rel: String) {
            val to = File(dataDir, rel)
            write("IN $rel")
            to.parentFile?.mkdirs()
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
    }

    /**
     * Every setting but the sign-in replaced by [values] (tagged, the phone's way), in one write.
     *
     * [restoreDesktop] false (a phone's backup): this computer's own `desktop_*` settings stay as they are, and any
     * `desktop_*` value in the backup is ignored. True (a desktop-made backup, or an undo): `desktop_*` keys are
     * replaced too. [keepMissing] true keeps this computer's settings that [values] doesn't mention (a phone backup's
     * platform-only settings, an older desktop backup, a setting added since); false replaces the whole set (the exact
     * undo).
     */
    private suspend fun replaceSettings(
        store: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
        values: Map<String, String>,
        restoreDesktop: Boolean = true,
        keepMissing: Boolean = false,
    ) {
        store.updateData { p ->
            val m = p.toMutablePreferences()
            val remove = m.asMap().keys.filter { k ->
                val name = k.name
                when {
                    name in SecretKeys.NAMES -> false
                    !restoreDesktop && isDesktopSetting(name) -> false
                    keepMissing && name !in values -> false
                    else -> true
                }
            }
            remove.forEach {
                @Suppress("UNCHECKED_CAST") m.remove(it as androidx.datastore.preferences.core.Preferences.Key<Any>)
            }
            values.forEach { (name, tagged) ->
                if (name in SecretKeys.NAMES) return@forEach
                if (!restoreDesktop && isDesktopSetting(name)) return@forEach
                BackupValue.put(m, name, tagged)
            }
            m.toPreferences()
        }
    }

    /** The desktop's own settings live beside the phone's under `desktop_` names (the phone ignores them). */
    private fun isDesktopSetting(name: String): Boolean = name.startsWith("desktop_")

    private const val SETTINGS_BEFORE = "settings-before.json"
    private val JSON = Json { ignoreUnknownKeys = true; isLenient = true }
    private val VALUES = MapSerializer(String.serializer(), String.serializer())
}
