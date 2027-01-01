package desktop.data.backup

import com.prism.music.R
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.data.DesktopDatabase
import desktop.data.DesktopPaths
import desktop.data.NotADatabaseException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** The parts a phone backup can hold (the phone's data/Backup.kt BackupPart, by name). */
enum class BackupPart { SETTINGS, LIBRARY, HISTORY, SCANS, ACCOUNTS, DOWNLOADS, VOCAL_STEMS }

/** A backup that can't be read, in words for the listener (the phone's own messages where it has them). */
class PhoneBackupException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** One integrity list: the manifest's own hash and every other entry's, as the phone writes it. */
@Serializable
private data class BackupIntegrityFile(
    val version: Int = 1,
    val entries: Map<String, String> = emptyMap(),
    val manifest: String = "",
)

/**
 * A phone's backup file (data/Backup.kt: a zip with `prism-backup.json` first, `settings.json`, and the app's own
 * folders, the database as `databases/prism.db` with its -wal/-shm). [read] checks it and unpacks only what the desktop
 * uses into a folder of its own; [close] deletes that folder.
 *
 * The zip is never trusted: only the few entries named here are read, each by its exact name and never as a path, each
 * held to a size limit however big it says it is ([Limits]). A zip with two copies of one of them is refused (the
 * phone's reader would take the last, this one another), and so is one whose data doesn't unpack.
 */
class PhoneBackup private constructor(
    val manifest: Manifest,
    /** The parts it holds (every part but Downloads, unless it has them, for a backup from before 1.7.8). */
    val parts: Set<BackupPart>,
    /**
     * Its settings as plain values (Boolean, Int, Long, Float, Double, String, Set<String>), by the phone's key names.
     * Holds the sign-in keys only when the backup has [BackupPart.ACCOUNTS].
     */
    val settings: Map<String, Any>,
    /** The database files unpacked, or null when it has none (no listening history in it). */
    val database: DatabaseFiles?,
    private val workDir: File,
) : AutoCloseable {

    /** What's written first in every backup (the phone's BackupManifest). */
    @Serializable
    data class Manifest(
        val format: Int = 1,
        val app: String = "",
        val versionCode: Int = 0,
        val versionName: String = "",
        val createdAt: Long = 0,
        val withDownloads: Boolean = false,
        /** The phone's finished downloads (their song metadata), used when a download row's own data doesn't read. */
        val downloads: List<Song> = emptyList(),
        val parts: List<String>? = null,
        val bring: Boolean = false,
        /** 1 when the backup carries the trailing integrity list. */
        val integrity: Int = 0,
        /**
         * Data downloads the backed-up phone had (its dictionaries, Sing's and the enhancement's models), by id. The
         * desktop doesn't offer them: the phone-only ones are excluded, and its own downloads are made on demand.
         */
        val dataDownloads: List<String> = emptyList(),
        /** [BackupScans.VERSION] when Scan results is a part of its own. */
        val scans: Int = 0,
    )

    /**
     * The phone's `prism.db` and, when it was in the backup, its write-ahead or rollback journal (its shared-memory
     * index isn't needed: SQLite builds it again).
     */
    class DatabaseFiles(
        val db: File,
        val wal: File?,
        val dedupDb: File? = null,
        val dedupWal: File? = null,
        val journal: File? = null,
        val dedupJournal: File? = null,
    )

    /** How big each entry may be once unpacked. */
    data class Limits(
        val manifest: Long = 32L shl 20,
        val settings: Long = 16L shl 20,
        val database: Long = 4L shl 30,
        val wal: Long = 1L shl 30,
    )

    override fun close() {
        workDir.deleteRecursively()
    }

    companion object {
        /** The newest backup format this reads (the phone's Backup.FORMAT). */
        const val FORMAT = 2
        const val MANIFEST = "prism-backup.json"
        const val SETTINGS_ENTRY = "settings.json"
        const val DB_ENTRY = "databases/prism.db"
        const val WAL_ENTRY = "$DB_ENTRY-wal"
        const val JOURNAL_ENTRY = "$DB_ENTRY-journal"
        const val DEDUP_DB_ENTRY = "databases/prism_dedup.db"
        const val DEDUP_WAL_ENTRY = "$DEDUP_DB_ENTRY-wal"
        const val DEDUP_JOURNAL_ENTRY = "$DEDUP_DB_ENTRY-journal"
        const val INTEGRITY_ENTRY = "prism-integrity.json"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * Reads the backup at [zip], unpacking into a new folder inside [workRoot]. Throws [PhoneBackupException] when
         * it isn't one of Prism's, is from a newer Prism, or holds an entry too big to be real. [withDatabase] false leaves
         * the database packed (a sign-in reads only the settings).
         */
        fun read(
            zip: File,
            workRoot: File = DesktopPaths.workDir,
            limits: Limits = Limits(),
            withDatabase: Boolean = true,
            password: CharArray? = null,
        ): PhoneBackup {
            val work = try {
                workRoot.mkdirs()
                Files.createTempDirectory(workRoot.toPath(), "backup").toFile()
            } catch (e: Throwable) {
                throw e
            }
            try {
                val plain = if (isEncrypted(zip)) decrypt(zip, File(work, "plain.zip"), password) else zip
                val zf = try {
                    ZipFile(plain)
                } catch (e: ZipException) {
                    throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), e)
                } catch (e: IOException) {
                    throw PhoneBackupException(tr(R.string.couldn_t_open_that_file), e)
                }
                zf.use { z ->
                    // A file with any entry repeated twice is refused: the phone's reader would take the last, this
                    // one another, so neither could be trusted.
                    val allNames = z.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
                    if (allNames.size != allNames.toSet().size) throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                    val manifestEntry = z.entry(MANIFEST) ?: throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                    val manifestBytes = z.readBytes(manifestEntry, limits.manifest)
                    val manifestText = String(manifestBytes, Charsets.UTF_8)
                    val m = runCatching { json.decodeFromString(Manifest.serializer(), manifestText) }
                        .getOrElse { throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), it) }
                    // Prism's when its manifest names an app (any of Prism's ids); a "Bring your Prism" bundle isn't a backup.
                    if (m.app.isBlank() || m.bring) throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                    if (m.format > FORMAT) throw PhoneBackupException(tr(R.string.that_backup_is_from_a_newer))
                    if (m.integrity > 1) throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                    val parts = m.parts?.mapNotNull { n -> BackupPart.entries.firstOrNull { it.name == n } }?.toSet()
                        ?: (BackupPart.entries.toSet() - setOf(BackupPart.VOCAL_STEMS) - if (m.withDownloads) emptySet() else setOf(BackupPart.DOWNLOADS))
                    if (m.integrity == 1) {
                        val integrityEntry = z.entry(INTEGRITY_ENTRY) ?: throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                        val integrityText = String(z.readBytes(integrityEntry, limits.manifest), Charsets.UTF_8)
                        val integrity = runCatching { json.decodeFromString(BackupIntegrityFile.serializer(), integrityText) }
                            .getOrElse { throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), it) }
                        if (integrity.version > 1 || !integrity.manifest.equals(sha256(manifestBytes), true)) {
                            throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                        }
                        val listed = allNames.filter { it != MANIFEST && it != INTEGRITY_ENTRY }.toSet()
                        if (integrity.entries.keys != listed) throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                        for (name in listed) {
                            val e = z.entry(name) ?: throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                            val hash = z.sha256(e)
                            if (!integrity.entries.getValue(name).equals(hash, true)) {
                                throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
                            }
                        }
                    }
                    val settings = if (BackupPart.SETTINGS in parts || BackupPart.ACCOUNTS in parts) {
                        z.entry(SETTINGS_ENTRY)?.let { e ->
                            val text = z.readText(e, limits.settings)
                            val raw = runCatching { json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), text) }
                                .getOrElse { throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), it) }
                            raw.mapNotNull { (k, v) -> decodeValue(v)?.let { k to it } }.toMap()
                        }.orEmpty()
                    } else emptyMap<String, Any>()
                    val wantDb = withDatabase && (BackupPart.HISTORY in parts || BackupPart.SCANS in parts)
                    val database = if (wantDb) z.entry(DB_ENTRY)?.let { e ->
                        val dbDir = File(work, "databases").apply { mkdirs() }
                        val db = File(dbDir, "prism.db").also { z.unpack(e, it, limits.database) }
                        val wal = z.entry(WAL_ENTRY)?.let { z.unpack(it, File(dbDir, "prism.db-wal"), limits.wal) }
                        val journal = z.entry(JOURNAL_ENTRY)?.let { z.unpack(it, File(dbDir, "prism.db-journal"), limits.wal) }
                        val dedup = z.entry(DEDUP_DB_ENTRY)?.let { d ->
                            File(dbDir, "prism_dedup.db").also { z.unpack(d, it, limits.database) }
                        }
                        val dedupWal = z.entry(DEDUP_WAL_ENTRY)?.let { z.unpack(it, File(dbDir, "prism_dedup.db-wal"), limits.wal) }
                        val dedupJournal = z.entry(DEDUP_JOURNAL_ENTRY)?.let { z.unpack(it, File(dbDir, "prism_dedup.db-journal"), limits.wal) }
                        DatabaseFiles(db, wal, dedup, dedupWal, journal, dedupJournal)
                    } else null
                    return PhoneBackup(m, parts, settings, database, work)
                }
            } catch (e: Throwable) {
                work.deleteRecursively()
                throw e
            }
        }

        /** Whether [zip] is a password-sealed backup (the phone's BackupCrypto header). */
        fun isEncrypted(zip: File): Boolean = runCatching {
            zip.inputStream().use { input ->
                val head = ByteArray(com.prism.music.data.BackupCrypto.MAGIC.length)
                var got = 0
                while (got < head.size) {
                    val n = input.read(head, got, head.size - got)
                    if (n < 0) break
                    got += n
                }
                com.prism.music.data.BackupCrypto.isEncrypted(head.copyOf(got))
            }
        }.getOrDefault(false)

        /** Opens [zip] with [password] and writes its clear zip to [out]; wrong password or changed bytes are refused. */
        internal fun decrypt(zip: File, out: File, password: CharArray?): File {
            try {
                val opened = com.prism.music.data.BackupCrypto.open(zip.inputStream().buffered(), password)
                if (!opened.encrypted) { opened.stream.close(); return zip }
                opened.stream.use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                    // A whole-file seal checks its tag only at the end: read on before closing.
                    opened.drain()
                }
                return out
            } catch (e: com.prism.music.data.BackupCrypto.NeedsPassword) {
                throw PhoneBackupException(tr(R.string.backup_password_wrong), e)
            } catch (e: java.security.GeneralSecurityException) {
                throw PhoneBackupException(tr(R.string.backup_password_wrong), e)
            } catch (e: IOException) {
                throw PhoneBackupException(tr(R.string.backup_password_wrong), e)
            }
        }

        /**
         * A setting as the phone's BackupValue tags it ("b:true", "i:3", "l:…", "f:0.5", "d:…", "s:…", "S:[…]") turned
         * into its plain value; null for a kind it doesn't know or text that doesn't read as its kind.
         */
        fun decodeValue(tagged: String): Any? {
            val kind = tagged.substringBefore(':', "")
            val text = tagged.substringAfter(':', "")
            return runCatching {
                when (kind) {
                    "b" -> text.toBooleanStrict()
                    "i" -> text.toInt()
                    "l" -> text.toLong()
                    "f" -> text.toFloat()
                    "d" -> text.toDouble()
                    "s" -> text
                    "S" -> Json.decodeFromString(ListSerializer(String.serializer()), text).toSet()
                    else -> null
                }
            }.getOrNull()
        }

        /** An entry by its exact name, a file (not a folder). */
        private fun ZipFile.entry(name: String): ZipEntry? = getEntry(name)?.takeIf { !it.isDirectory && it.name == name }

        private fun ZipFile.readBytes(e: ZipEntry, max: Long): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            entryStream(e).use { copyLimited(it, out, max, e.name) }
            return out.toByteArray()
        }

        private fun ZipFile.readText(e: ZipEntry, max: Long): String = String(readBytes(e, max), Charsets.UTF_8)

        private fun ZipFile.sha256(e: ZipEntry): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            entryStream(e).use { input ->
                while (true) {
                    val n = try {
                        input.read(buf)
                    } catch (x: IOException) {
                        throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), x)
                    }
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun ZipFile.unpack(e: ZipEntry, to: File, max: Long): File {
            to.outputStream().buffered().use { out -> entryStream(e).use { copyLimited(it, out, max, e.name) } }
            return to
        }

        /** An entry's data; a zip that can't give it (an unknown method, a broken header) isn't a backup to read. */
        private fun ZipFile.entryStream(e: ZipEntry): InputStream = try {
            getInputStream(e)
        } catch (x: IOException) {
            throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), x)
        }

        /**
         * Copies at most [max] bytes, whatever the entry claims; more than that and the backup is refused. Data that
         * doesn't unpack (broken compression) is refused in the same words; trouble writing is the desktop's and is left as it is.
         */
        private fun copyLimited(input: InputStream, out: java.io.OutputStream, max: Long, name: String) {
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = try {
                    input.read(buf)
                } catch (x: IOException) {
                    throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), x)
                }
                if (n < 0) break
                total += n
                if (total > max) throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), IOException("$name is over $max bytes"))
                out.write(buf, 0, n)
            }
        }
    }
}

/** What bringing a phone's library in did. */
sealed interface LibraryImport {
    /** The phone's database is the desktop's now. [keptCopy]: where the desktop's own file was put first. */
    data class Imported(val fromVersion: Int, val songs: Int, val plays: Int, val keptCopy: File) : LibraryImport

    /** The desktop already has a library of its own: nothing was changed (ask, then call again with replace = true). */
    data object DesktopHasLibrary : LibraryImport

    /** The backup holds no database (it was made without "Listening history"). */
    data object NoLibraryInBackup : LibraryImport
}

/**
 * Puts [backup]'s database in place of [into]'s: an older one is migrated to this version first, on a copy, and only a
 * copy that opened and checked out replaces anything. Refused, with nothing changed, when the desktop already has a
 * library and [replace] is false (checked again inside the swap, so plays written during the migration count). The
 * desktop's file is kept in [keepIn] before it's replaced. Blocking (file work and a migration): call it off the UI
 * thread. Throws [PhoneBackupException] when the backup's database is from a newer Prism or isn't Prism's (SQLite's own
 * errors about it included).
 */
fun importLibrary(backup: PhoneBackup, into: DesktopDatabase, replace: Boolean = false, keepIn: File = DesktopPaths.keptDir): LibraryImport {
    if (BackupPart.HISTORY !in backup.parts) return LibraryImport.NoLibraryInBackup
    val files = backup.database ?: return LibraryImport.NoLibraryInBackup
    if (!replace && runBlocking { into.hasLibrary() }) return LibraryImport.DesktopHasLibrary
    val dir = Files.createTempDirectory(files.db.parentFile.toPath(), "prepare").toFile()
    try {
        // A copy of the phone's file and its log (not its shared-memory index, which SQLite builds again).
        val copy = File(dir, "prism.db")
        files.db.copyTo(copy)
        files.wal?.copyTo(DesktopDatabase.sidecar(copy, "-wal"))
        files.journal?.copyTo(DesktopDatabase.sidecar(copy, "-journal"))
        val (version, counts) = try {
            prepare(copy, dir)
        } catch (e: PhoneBackupException) {
            throw e
        } catch (e: Exception) {
            // SQLite or Room on the backup's file (broken pages, a log that won't fold): the phone's file, not the desktop.
            throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), e)
        }
        // The duplicate songs database travels with the phone's library too: fold and check its copy before the main
        // database is swapped, so a torn or newer one refuses the whole import with nothing changed.
        val dedupPrepared: File? = files.dedupDb?.takeIf { it.isFile && it.length() > 0L }?.let { src ->
            val dst = File(dir, "prism_dedup.db")
            try {
                DedupBackup.prepareFrom(src, files.dedupWal, dst, files.dedupJournal)
            } catch (e: DedupDatabaseTooNewException) {
                throw PhoneBackupException(tr(R.string.that_backup_is_from_a_newer), e)
            } catch (e: InvalidDedupDatabaseException) {
                throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), e)
            } catch (e: java.io.IOException) {
                throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), e)
            }
            dst
        }
        val kept = into.replaceWith(copy, keepIn, keepIfLibrary = !replace) ?: return LibraryImport.DesktopHasLibrary
        if (dedupPrepared != null) {
            val dataDir = into.file.absoluteFile.parentFile
            try {
                DedupBackup.install(File(dataDir, "prism_dedup.db"), dedupPrepared)
            } catch (e: Throwable) {
                // Put the old library back so bringing the phone's in changed nothing.
                runCatching { into.replaceWith(kept, keepIn, keepIfLibrary = false) }.onFailure { e.addSuppressed(it) }
                throw e
            }
        }
        return LibraryImport.Imported(version, counts.first, counts.second, kept)
    } finally {
        dir.deleteRecursively()
    }
}

/**
 * Gets [copy] of the phone's database ready: its version checked, migrated (and checked by Room against this schema),
 * then made one self-contained file. Returns the version it was and its (songs, plays).
 */
private fun prepare(copy: File, work: File): Pair<Int, Pair<Int, Int>> {
    val version = try {
        DesktopDatabase.versionOf(copy, work) ?: throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
    } catch (e: NotADatabaseException) {
        throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), e)
    }
    if (version > PrismDatabase.VERSION) throw PhoneBackupException(tr(R.string.that_backup_is_from_a_newer))
    // Version 0 is nobody's Prism database: Room never gets to open it (it would make one of it).
    if (version < 1) throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2))
    val counts = DesktopDatabase.build(copy).let { room ->
        try {
            DesktopDatabase.forceOpen(room)
            runBlocking { room.desktopLibrary().songCount() to room.desktopLibrary().playCount() }
        } finally {
            room.close()
        }
    }
    DesktopDatabase.foldLog(copy)
    DesktopDatabase.sidecar(copy, "-shm").delete()
    DesktopDatabase.sidecar(copy, "-journal").delete()
    return version to counts
}
