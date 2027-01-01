package com.prism.music.data

import com.prism.music.R
import com.prism.music.tr
import android.content.Context
import android.net.Uri
import com.prism.music.AppContainer
import com.prism.music.BuildConfig
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.db.CanvasClipEntity
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.db.VideoSongEntity
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.decodeFromStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import com.prism.music.AppLanguage

/** The parts a backup can hold (1.7.8, #149: settings can be shared without your listening or your sign-in). */
enum class BackupPart(val label: String, val detail: String) {
    SETTINGS(tr(R.string.settings_looks), tr(R.string.everything_you_ve_set_your_looks)),
    LIBRARY(tr(R.string.library), tr(R.string.prism_playlists_folders_and_pins_starred)),
    HISTORY(tr(R.string.listening_history_replay), tr(R.string.what_you_ve_played_likes_replay)),
    /** What the scans found ([BackupScans]): its own part since 1.4.2, in History before (read so in those backups). */
    SCANS(tr(R.string.backup_scan_results), tr(R.string.backup_scan_results_detail)),
    ACCOUNTS(tr(R.string.accounts), tr(R.string.your_youtube_music_sign_in_and)),
    DOWNLOADS(tr(R.string.downloaded_songs), tr(R.string.the_audio_itself_otherwise_they_re)),
    /** Full-quality separated Sing vocal stems (files/stems): large PCM audio, opt-in as its own category. */
    VOCAL_STEMS(tr(R.string.backup_vocal_stems), tr(R.string.backup_vocal_stems_detail)),
}

/** What's written first in every backup. */
@Serializable
private data class BackupManifest(
    val format: Int = 1,
    val app: String = "",
    val versionCode: Int = 0,
    val versionName: String = "",
    val createdAt: Long = 0,
    val withDownloads: Boolean = false,
    /** Downloaded songs, so they can be fetched again when the audio itself isn't in the backup. */
    val downloads: List<Song> = emptyList(),
    /** The parts it holds ([BackupPart] names); null in backups made before 1.7.8, which hold everything. */
    val parts: List<String>? = null,
    /** "Bring your Prism" (1.8.0): a phone's listening for a TV, merged in there, never restored as a backup. */
    val bring: Boolean = false,
    /**
     * 1 when [INTEGRITY] lists a SHA-256 for every entry (and the manifest). 0 in backups made before it, which
     * restore without it. Only tells corruption and a cut-short file apart from a whole one: a backup is not signed,
     * so it can't prove where it came from.
     */
    val integrity: Int = 0,
    /**
     * The separate data downloads this phone had ready (the kanji readings dictionaries, Sing's and the enhancement's
     * models), by id ([DataDownloads]): never their files, which can always be downloaded again, but so a restore can
     * offer to fetch them. In every backup, whatever its parts.
     */
    val dataDownloads: List<String> = emptyList(),
    /**
     * [BackupScans.VERSION] when Scan results is a part of its own ([BackupPart.SCANS]); 0 in backups made before,
     * whose scan results went with History (and a few preferences with Settings and Downloads): those are read that way.
     */
    val scans: Int = 0,
)

/** The trailing entry that says every other entry is whole: [entries] by name, and the manifest's own hash. */
@Serializable
private data class BackupIntegrity(
    val version: Int = 1,
    val entries: Map<String, String> = emptyMap(),
    val manifest: String = "",
)

/** What an apply is moving, written before the first move so an interrupted one can be put back. */
@Serializable
private data class RestoreJournal(
    /** Paths (under the app's data folder) the backup replaces, each kept in [RESTORE_OLD] until it's all in. */
    val old: List<String> = emptyList(),
    /** Paths the backup puts there; a failed apply takes these out again. */
    val new: List<String> = emptyList(),
    /**
     * Paths the backup holds byte for byte as this phone already had them ([Backup.stage] keeps no second copy): put
     * back in place from [old]'s moved-aside copy, and moved back there again if the apply is rolled back.
     */
    val reused: List<String> = emptyList(),
)

/**
 * Backs Prism up to one file the listener keeps (a zip: the library and Replay database, settings
 * and sign-in, saved preferences, custom covers and backgrounds; optionally the downloaded audio),
 * and restores one. A restore is staged and put in place on the next launch, before anything has
 * opened those files, then Prism restarts. Nothing leaves the phone except to where the listener saves it.
 * Since 1.7.8 the listener picks the [BackupPart]s; a restore replaces only those and leaves the rest.
 */
class Backup(private val c: AppContainer) {
    private val ctx: Context get() = c.app
    private val data: File get() = ctx.filesDir.parentFile!!

    /**
     * A backup any Prism made, whatever its app id: the test copy's, a copy renamed to show in a phone's own media
     * island (#204), the real one. Its manifest says it's Prism's, and a restore only ever takes Prism's own folders.
     */
    private fun fromPrism(m: BackupManifest) = m.app.isNotBlank()

    /**
     * Writes a backup of [parts] to [uri]; [password] seals the whole file, names included. [progress] hears the bytes
     * written so far of about how many there will be ([estimate]); cancelling the coroutine stops it within a block.
     */
    suspend fun export(
        uri: Uri, parts: Set<BackupPart>, password: CharArray? = null, progress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        val out = ctx.contentResolver.openOutputStream(uri, "wt") ?: error(tr(R.string.couldn_t_open_that_file))
        try {
            exportTo(out, parts, password, progress)
        } catch (t: Throwable) {
            runCatching { out.close() }
            throw t
        }
    }

    /**
     * Writes the phone's compatible data for the desktop over USB ([TRANSFER_PARTS], never Accounts, models or the
     * phone's own media index) as an uncompressed framed stream ([TransferWire]): the backup manifest first, then
     * only [names] (null: every entry). [offset] skips that many leading bytes of the one requested entry, so an
     * interrupted transfer resumes where it stopped instead of sending it again. Raw bytes through the pipe avoid
     * compressing downloads and stems, writing a zip on the computer, and unpacking it again.
     */
    internal suspend fun exportTransfer(out: OutputStream, names: Set<String>?, offset: Long = 0L) = withContext(Dispatchers.IO) {
        val parts = TRANSFER_PARTS
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        runCatching { c.db.query(androidx.sqlite.db.SimpleSQLiteQuery("PRAGMA wal_checkpoint(FULL)")).close() }
        c.checkpointDedup()
        if (BackupPart.DOWNLOADS in parts) c.checkpointExoDb()
        val withDownloads = BackupPart.DOWNLOADS in parts
        val manifest = BackupManifest(
            format = FORMAT, app = ctx.packageName, versionCode = BuildConfig.VERSION_CODE, versionName = BuildConfig.VERSION_NAME,
            createdAt = System.currentTimeMillis(), withDownloads = withDownloads,
            downloads = if (BackupPart.LIBRARY in parts || withDownloads) c.downloads.completedSongs() else emptyList(),
            parts = parts.map { it.name },
            integrity = 0,
            dataDownloads = emptyList(),
            scans = BackupScans.VERSION,
        )
        val settings = c.settings.forBackup(settings = BackupPart.SETTINGS in parts, accounts = false)
        val manifestBytes = InnerTube.json.encodeToString(BackupManifest.serializer(), manifest).toByteArray()
        val dst = java.io.DataOutputStream(java.io.BufferedOutputStream(out, 256 * 1024))
        dst.write(TransferWire.MAGIC.toByteArray(Charsets.UTF_8))
        fun want(name: String) = names == null || name in names
        fun startFor(name: String): Long =
            if (names != null && names.size == 1 && name == names.first()) offset else 0L
        fun frame(name: String, total: Long, start: Long, write: (OutputStream) -> Unit) {
            job?.ensureActive()
            require(total >= 0 && start in 0..total) { "bad transfer frame $name: $start of $total" }
            val nb = name.toByteArray(Charsets.UTF_8)
            dst.writeInt(nb.size)
            dst.write(nb)
            dst.writeLong(total)
            dst.writeLong(start)
            val sink = CountingSink(dst)
            write(sink)
            check(sink.count == total - start) { "transfer frame $name wrote ${sink.count} of ${total - start}" }
            dst.flush()
        }
        frame(TransferWire.MANIFEST_ENTRY, manifestBytes.size.toLong(), 0L) { it.write(manifestBytes) }
        if (settings.isNotEmpty() && want(SETTINGS_ENTRY)) {
            val bytes = InnerTube.json.encodeToString(SETTINGS_MAP, settings).toByteArray()
            val start = startFor(SETTINGS_ENTRY)
            frame(SETTINGS_ENTRY, bytes.size.toLong(), start) { it.write(bytes, start.toInt(), (bytes.size - start).toInt()) }
        }
        if (BackupPart.LIBRARY in parts) {
            if (want(TAGS_ENTRY)) {
                val bytes = c.tags.exportJson(c.tags.export()).toByteArray()
                val start = startFor(TAGS_ENTRY)
                frame(TAGS_ENTRY, bytes.size.toLong(), start) { it.write(bytes, start.toInt(), (bytes.size - start).toInt()) }
            }
            if (want(TRANSITIONS_ENTRY)) {
                val bytes = TransitionStore.exportJson(c.transitions.export()).toByteArray()
                val start = startFor(TRANSITIONS_ENTRY)
                frame(TRANSITIONS_ENTRY, bytes.size.toLong(), start) { it.write(bytes, start.toInt(), (bytes.size - start).toInt()) }
            }
            if (want(BLENDS_ENTRY)) {
                val bytes = com.prism.music.data.blend.Blends.exportJson(c.blends.export()).toByteArray()
                val start = startFor(BLENDS_ENTRY)
                frame(BLENDS_ENTRY, bytes.size.toLong(), start) { it.write(bytes, start.toInt(), (bytes.size - start).toInt()) }
            }
            if (want(VIDEO_SONGS_ENTRY)) {
                val tmp = File(ctx.cacheDir, "transfer_video.json")
                try {
                    tmp.outputStream().buffered().use { writeVideoSongs(it) }
                    val start = startFor(VIDEO_SONGS_ENTRY)
                    frame(VIDEO_SONGS_ENTRY, tmp.length(), start) { writeFileFrom(tmp, start, it) }
                } finally {
                    tmp.delete()
                }
            }
            if (want(VOCAB_BOOKMARKS_ENTRY)) {
                val bytes = InnerTube.json.encodeToString(VOCAB_LIST, c.db.vocabBookmarks().all()).toByteArray()
                val start = startFor(VOCAB_BOOKMARKS_ENTRY)
                frame(VOCAB_BOOKMARKS_ENTRY, bytes.size.toLong(), start) { it.write(bytes, start.toInt(), (bytes.size - start).toInt()) }
            }
            if (want(CANVAS_CLIPS_ENTRY)) {
                val bytes = InnerTube.json.encodeToString(CANVAS_LIST, c.db.canvasClips().all()).toByteArray()
                val start = startFor(CANVAS_CLIPS_ENTRY)
                frame(CANVAS_CLIPS_ENTRY, bytes.size.toLong(), start) { it.write(bytes, start.toInt(), (bytes.size - start).toInt()) }
            }
        }
        filesToBackUp(parts).forEach { f ->
            if (!f.isFile) return@forEach
            val name = f.relativeTo(data).invariantSeparatorsPath
            if (!want(name)) return@forEach
            val total = f.length()
            val start = startFor(name)
            frame(name, total, start) { writeFileFrom(f, start, it) }
        }
        val dbsToSnapshot = buildList {
            if ((BackupPart.HISTORY in parts || BackupPart.SCANS in parts) && want("databases/$DB")) add(DB)
            if ((BackupPart.HISTORY in parts || BackupPart.SCANS in parts) && want("databases/$DEDUP_DB")) add(DEDUP_DB)
            if (BackupPart.DOWNLOADS in parts && want("databases/$EXO_DB")) add(EXO_DB)
        }
        if (dbsToSnapshot.isNotEmpty()) {
            val scratch = File(ctx.cacheDir, "transfer_db").apply { deleteRecursively(); mkdirs() }
            try {
                for (db in dbsToSnapshot) {
                    val copy = BackupScans.copyOf(File(data, "databases"), db, scratch) ?: continue
                    if ((db == DB || db == DEDUP_DB) && onlyOneOf(parts)) {
                        BackupScans.strip(copy, BackupScans.tablesOf(db), keepScans = BackupPart.SCANS in parts)
                    }
                    val name = "databases/$db"
                    val total = copy.length()
                    val start = startFor(name)
                    frame(name, total, start) { writeFileFrom(copy, start, it) }
                }
            } finally {
                scratch.deleteRecursively()
            }
        }
        dst.flush()
    }

    private fun writeFileFrom(f: File, offset: Long, out: OutputStream) {
        java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(offset)
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = raf.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
    }

    private class CountingSink(private val out: OutputStream) : OutputStream() {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            out.write(b, off, len)
            count += len
        }
        override fun flush() { out.flush() }
        override fun close() {}
    }

    private suspend fun exportTo(
        out: OutputStream,
        parts: Set<BackupPart>,
        password: CharArray?,
        progress: (done: Long, total: Long) -> Unit,
        only: Set<String>? = null,
        integrity: Boolean = true,
    ) {
        // A backup that carries the sign-in is never left in the clear, whatever the caller passed.
        if (BackupPart.ACCOUNTS in parts && (password == null || password.isEmpty())) error(tr(R.string.backup_accounts_need_password))
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        val total = estimateNow(parts)
        var done = 0L
        val count: (Int) -> Unit = { n ->
            job?.ensureActive()
            done += n
            progress(done, maxOf(total, done))
        }
        fun want(name: String) = only == null || name in only
        progress(0, total)
        // Fold Room's write-ahead log into the main file so the copy is complete.
        runCatching { c.db.query(androidx.sqlite.db.SimpleSQLiteQuery("PRAGMA wal_checkpoint(FULL)")).close() }
        c.checkpointDedup()
        if (BackupPart.DOWNLOADS in parts) c.checkpointExoDb()
        val withDownloads = BackupPart.DOWNLOADS in parts
        val manifest = BackupManifest(
            format = FORMAT, app = ctx.packageName, versionCode = BuildConfig.VERSION_CODE, versionName = BuildConfig.VERSION_NAME,
            createdAt = System.currentTimeMillis(), withDownloads = withDownloads,
            downloads = if (BackupPart.LIBRARY in parts || withDownloads) c.downloads.completedSongs() else emptyList(),
            parts = parts.map { it.name },
            integrity = if (integrity) 1 else 0,
            dataDownloads = runCatching { DataDownloads.readyIds(c) }.getOrDefault(emptyList()),
            scans = BackupScans.VERSION,
        )
        val settings = c.settings.forBackup(settings = BackupPart.SETTINGS in parts, accounts = BackupPart.ACCOUNTS in parts)
        val manifestBytes = InnerTube.json.encodeToString(BackupManifest.serializer(), manifest).toByteArray()
        // Every entry written after the manifest, so a restore can tell a whole file from a cut-short or altered one.
        val sums = LinkedHashMap<String, String>()
        // Buffered underneath either way: a sealed backup goes through the cipher a block at a time.
        val file = out.buffered()
        val chunkBytes = DevicePower.backupChunkBytes(ctx)
        val bufBytes = DevicePower.backupBufferBytes(ctx)
        val sink = if (password != null && password.isNotEmpty()) BackupCrypto.seal(file, password, chunkBytes) else file
        // The key is made; the password itself isn't needed any more.
        password?.fill('\u0000')
        ZipOutputStream(sink).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifestBytes)
            zip.closeEntry()
            // Settings as values, not the store's own file: it also holds the sign-in, which only "Accounts" brings.
            if (settings.isNotEmpty() && want(SETTINGS_ENTRY)) {
                val bytes = InnerTube.json.encodeToString(SETTINGS_MAP, settings).toByteArray()
                putEntry(zip, SETTINGS_ENTRY, bytes)
                sums[SETTINGS_ENTRY] = sha256(bytes)
            }
            // Tags (1.8.3) live in the database (History) but belong to the library: they go as a file of their own.
            if (BackupPart.LIBRARY in parts) {
                if (want(TAGS_ENTRY)) {
                    // Read once: export() walks every tag and song; doing it again for the JSON was a second library's worth.
                    val tags = c.tags.export()
                    val bytes = c.tags.exportJson(tags).toByteArray()
                    putEntry(zip, TAGS_ENTRY, bytes)
                    sums[TAGS_ENTRY] = sha256(bytes)
                }
                if (want(TRANSITIONS_ENTRY)) {
                    // So do the playlists' own transitions (1.8.8, Mix it yourself).
                    val transBytes = TransitionStore.exportJson(c.transitions.export()).toByteArray()
                    putEntry(zip, TRANSITIONS_ENTRY, transBytes)
                    sums[TRANSITIONS_ENTRY] = sha256(transBytes)
                }
                if (want(BLENDS_ENTRY)) {
                    // So do Blends (their covers and identity live in Library, while the rows live in the database).
                    val blendsBytes = com.prism.music.data.blend.Blends.exportJson(c.blends.export()).toByteArray()
                    putEntry(zip, BLENDS_ENTRY, blendsBytes)
                    sums[BLENDS_ENTRY] = sha256(blendsBytes)
                }
                if (want(VIDEO_SONGS_ENTRY)) {
                    // Which song each music video is of (1.8.5): the library's too, so a restore without the history keeps
                    // the matches (and a video's own sound, for one of none) rather than looking them all up again. Written
                    // a row at a time: a library's worth built as one string is a single huge allocation, and a backup then
                    // failed on a phone with the storage but not the memory for it.
                    sums[VIDEO_SONGS_ENTRY] = putStreamedEntry(zip, VIDEO_SONGS_ENTRY) { dst -> writeVideoSongs(dst) }
                }
                if (want(VOCAB_BOOKMARKS_ENTRY)) {
                    // Vocabulary bookmarks and Canvas picks live in the library's database but belong to it: they go as
                    // JSON arrays of their rows (the same format desktop writes) and are read back at the next start.
                    val bytes = InnerTube.json.encodeToString(VOCAB_LIST, c.db.vocabBookmarks().all()).toByteArray()
                    putEntry(zip, VOCAB_BOOKMARKS_ENTRY, bytes)
                    sums[VOCAB_BOOKMARKS_ENTRY] = sha256(bytes)
                }
                if (want(CANVAS_CLIPS_ENTRY)) {
                    val bytes = InnerTube.json.encodeToString(CANVAS_LIST, c.db.canvasClips().all()).toByteArray()
                    putEntry(zip, CANVAS_CLIPS_ENTRY, bytes)
                    sums[CANVAS_CLIPS_ENTRY] = sha256(bytes)
                }
            }
            filesToBackUp(parts).forEach { f ->
                if (!f.isFile) return@forEach
                val name = f.relativeTo(data).invariantSeparatorsPath
                if (!want(name)) return@forEach
                val digest = MessageDigest.getInstance("SHA-256")
                zip.putNextEntry(ZipEntry(name))
                f.inputStream().use { input ->
                    val buf = ByteArray(bufBytes)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                        zip.write(buf, 0, n)
                        count(n)
                    }
                }
                zip.closeEntry()
                sums[name] = hex(digest.digest())
            }
            // Snapshot databases cleanly (main + -wal folded into one DELETE-mode file, no -shm).
            val dbsToSnapshot = buildList {
                if (BackupPart.HISTORY in parts || BackupPart.SCANS in parts) {
                    if (want("databases/$DB")) add(DB)
                    if (want("databases/$DEDUP_DB")) add(DEDUP_DB)
                }
                if (BackupPart.DOWNLOADS in parts && want("databases/$EXO_DB")) add(EXO_DB)
            }
            if (dbsToSnapshot.isNotEmpty()) {
                val scratch = File(ctx.cacheDir, "backup_db").apply { deleteRecursively(); mkdirs() }
                try {
                    for (db in dbsToSnapshot) {
                        val copy = BackupScans.copyOf(File(data, "databases"), db, scratch) ?: continue
                        if ((db == DB || db == DEDUP_DB) && onlyOneOf(parts)) {
                            BackupScans.strip(copy, BackupScans.tablesOf(db), keepScans = BackupPart.SCANS in parts)
                        }
                        val name = "databases/$db"
                        sums[name] = putStreamedEntry(zip, name) { dst ->
                            copy.inputStream().use { src ->
                                val buf = ByteArray(bufBytes)
                                while (true) {
                                    val n = src.read(buf)
                                    if (n < 0) break
                                    dst.write(buf, 0, n)
                                    count(n)
                                }
                            }
                        }
                    }
                } finally {
                    scratch.deleteRecursively()
                }
            }
            // Which of the phone's own music files the scan results are of, so a restore keeps them only where the
            // same files are ([ScanFilesCheck]): their ids are this phone's media index's, another phone's differ.
            if (BackupPart.SCANS in parts && want(SCAN_FILES_ENTRY)) {
                val bytes = InnerTube.json.encodeToString(ScanFiles.serializer(), ScanFilesCheck.current(ctx)).toByteArray()
                putEntry(zip, SCAN_FILES_ENTRY, bytes)
                sums[SCAN_FILES_ENTRY] = sha256(bytes)
            }
            if (integrity) {
                val list = BackupIntegrity(entries = sums, manifest = sha256(manifestBytes))
                putEntry(zip, INTEGRITY, InnerTube.json.encodeToString(BackupIntegrity.serializer(), list).toByteArray())
            }
        }
    }

    private fun putEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    /**
     * Writes an entry from [write] in pieces and answers its SHA-256, so an entry that can be a library's worth (the
     * videos' matches) is never built whole: it was one string and one array of everything at once, and that failed a
     * backup on a phone with the storage but not the memory.
     */
    private suspend fun putStreamedEntry(zip: ZipOutputStream, name: String, write: suspend (OutputStream) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        zip.putNextEntry(ZipEntry(name))
        val out = DigestOutputStream(zip, digest)
        write(out)
        out.flush()
        zip.closeEntry()
        return hex(digest.digest())
    }

    /**
     * The videos' matches as a JSON array, a page of rows at a time ([VIDEO_PAGE] each): one row's text in memory, never
     * the table's.
     */
    internal suspend fun writeVideoSongs(out: OutputStream) =
        writeVideoSongsJson(out) { offset, limit -> c.db.videoSongs().page(limit, offset) }

    /** About how big a backup of [parts] would be, in bytes (a database copy of one part counted whole). */
    suspend fun estimate(parts: Set<BackupPart>): Long = withContext(Dispatchers.IO) { estimateNow(parts) }

    private fun estimateNow(parts: Set<BackupPart>): Long {
        val hasHistoryOrScans = BackupPart.HISTORY in parts || BackupPart.SCANS in parts
        val hasDownloads = BackupPart.DOWNLOADS in parts
        val copies = if (hasHistoryOrScans || hasDownloads) {
            File(data, "databases").listFiles().orEmpty().filter {
                (hasHistoryOrScans && (it.name.startsWith(DB) || it.name.startsWith(DEDUP_DB))) ||
                    (hasDownloads && it.name.startsWith(EXO_DB))
            }.sumOf { it.length() }
        } else 0L
        return filesToBackUp(parts).sumOf { it.length() } + copies
    }

    /**
     * The list of entries [exportTransfer] can send, with a fingerprint for each: the desktop compares it with what
     * it already has and asks only for the entries that changed. Settings are fingerprinted by their actual values;
     * generated entries by their source files; plain files by size and modification time.
     */
    suspend fun transferManifest(): TransferManifest = withContext(Dispatchers.IO) {
        val parts = TRANSFER_PARTS
        // The same checkpoints export does, so the fingerprints describe the snapshots that will be sent and an
        // unchanged phone reads as unchanged on the next transfer.
        runCatching { c.db.query(androidx.sqlite.db.SimpleSQLiteQuery("PRAGMA wal_checkpoint(FULL)")).close() }
        c.checkpointDedup()
        if (BackupPart.DOWNLOADS in parts) c.checkpointExoDb()
        val entries = ArrayList<TransferEntry>()
        fun sigOf(files: List<File>) = files.filter { it.exists() }
            .joinToString("|") { "${it.name}:${it.length()}:${it.lastModified()}" }
        val dbFiles = listOf(DB, "$DB-wal", "$DB-journal").map { File(data, "databases/$it") }
        val dbSig = sigOf(dbFiles)
        val dedupFiles = listOf(DEDUP_DB, "$DEDUP_DB-wal", "$DEDUP_DB-journal").map { File(data, "databases/$it") }
        val dedupSig = sigOf(dedupFiles)
        val pendingSig = listOf(TAGS_ENTRY, TRANSITIONS_ENTRY, BLENDS_ENTRY, VOCAB_BOOKMARKS_ENTRY, CANVAS_CLIPS_ENTRY).joinToString("|") { rel ->
            val f = File(data, rel)
            "${f.length()}:${f.lastModified()}"
        }
        val librarySig = "lib:$dbSig|$dedupSig|$pendingSig"
        if (BackupPart.SETTINGS in parts) {
            val settings = c.settings.forBackup(settings = true, accounts = false)
            if (settings.isNotEmpty()) {
                val bytes = InnerTube.json.encodeToString(SETTINGS_MAP, settings).toByteArray()
                entries += TransferEntry(SETTINGS_ENTRY, bytes.size.toLong(), sha256(bytes))
            }
        }
        if (BackupPart.LIBRARY in parts) {
            entries += TransferEntry(TAGS_ENTRY, -1, librarySig)
            entries += TransferEntry(TRANSITIONS_ENTRY, -1, librarySig)
            entries += TransferEntry(BLENDS_ENTRY, -1, librarySig)
            entries += TransferEntry(VIDEO_SONGS_ENTRY, -1, librarySig)
            entries += TransferEntry(VOCAB_BOOKMARKS_ENTRY, -1, librarySig)
            entries += TransferEntry(CANVAS_CLIPS_ENTRY, -1, librarySig)
        }
        filesToBackUp(parts).forEach { f ->
            if (!f.isFile) return@forEach
            val name = f.relativeTo(data).invariantSeparatorsPath
            entries += TransferEntry(name, f.length(), "f:${f.length()}:${f.lastModified()}")
        }
        if ((BackupPart.HISTORY in parts || BackupPart.SCANS in parts) && File(data, "databases/$DB").isFile) {
            entries += TransferEntry("databases/$DB", -1, "db:$dbSig")
        }
        if ((BackupPart.HISTORY in parts || BackupPart.SCANS in parts) && File(data, "databases/$DEDUP_DB").isFile) {
            entries += TransferEntry("databases/$DEDUP_DB", -1, "db:$dedupSig")
        }
        if (BackupPart.DOWNLOADS in parts && File(data, "databases/$EXO_DB").isFile) {
            val exo = listOf(EXO_DB, "$EXO_DB-wal", "$EXO_DB-journal").map { File(data, "databases/$it") }
            entries += TransferEntry("databases/$EXO_DB", -1, "db:${sigOf(exo)}")
        }
        TransferManifest(parts = parts.map { it.name }, entries = entries)
    }

    private fun filesToBackUp(parts: Set<BackupPart>): List<File> {
        val keep = mutableListOf<File>()
        File(data, "shared_prefs").listFiles()?.forEach { f ->
            if (!f.name.endsWith(".xml")) return@forEach
            if (prefsPart(f.name.removeSuffix(".xml")) in parts) keep += f
        }
        ctx.filesDir.walkTopDown()
            .onEnter { dir -> dir == ctx.filesDir || filePart(dir.relativeTo(ctx.filesDir).invariantSeparatorsPath.substringBefore('/')) in parts }
            .filter { it.isFile && (it.parentFile != ctx.filesDir || filePart(it.name) in parts) }
            // Restored library/scan files not read in yet: the database's/current list are written above instead.
            .filter {
                ("files/" + it.relativeTo(ctx.filesDir).invariantSeparatorsPath).let { p ->
                    p != TAGS_ENTRY && p != TRANSITIONS_ENTRY && p != BLENDS_ENTRY && p != VIDEO_SONGS_ENTRY &&
                        p != SCAN_FILES_ENTRY && p != VOCAB_BOOKMARKS_ENTRY && p != CANVAS_CLIPS_ENTRY && p !in ENHANCE_JOBS
                }
            }
            .forEach { keep += it }
        return keep
    }

    /** The parts the backup at [uri] holds (every one for a backup made before 1.7.8), or null when it isn't one. */
    suspend fun partsOf(uri: Uri, password: CharArray? = null): Set<BackupPart>? = withContext(Dispatchers.IO) {
        runCatching {
            val raw = ctx.contentResolver.openInputStream(uri) ?: return@runCatching null
            val opened = BackupCrypto.open(raw, password)
            ZipInputStream(opened.stream).use { zip ->
                var seen = 0
                while (true) {
                    val e = zip.nextEntry ?: break
                    // Prism writes the manifest first: a file with it deep inside isn't one worth unpacking to find.
                    if (++seen > MAX_ENTRIES_BEFORE_MANIFEST) return@runCatching null
                    if (e.name != MANIFEST || e.isDirectory) continue
                    if (e.size > MAX_MANIFEST) return@runCatching null
                    // A manifest larger than this isn't one: never read an unbounded entry into memory.
                    val bytes = zip.readLimited(MAX_MANIFEST) ?: return@runCatching null
                    val m = InnerTube.json.decodeFromString(BackupManifest.serializer(), bytes.decodeToString())
                    if (!fromPrism(m)) return@runCatching null
                    return@runCatching m.partSet()
                }
                null
            }
        }.getOrNull()
    }

    /** Whether the file at [uri] is one of Prism's password-protected backups (its first bytes say so). */
    suspend fun isEncrypted(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val input = ctx.contentResolver.openInputStream(uri) ?: return@runCatching false
            input.use {
                val head = ByteArray(BackupCrypto.MAGIC.length)
                var got = 0
                while (got < head.size) {
                    val n = it.read(head, got, head.size - got)
                    if (n < 0) break
                    got += n
                }
                BackupCrypto.isEncrypted(head.copyOf(got))
            }
        }.getOrDefault(false)
    }

    /**
     * Checks the backup at [uri] and unpacks it to be put in place at the next launch, without restarting: [BackupJob]
     * restarts Prism ([restartNow]) once this has succeeded and Prism is in sight. Throws with a readable message if it
     * isn't a Prism backup, is cut short, or an entry doesn't match the hash the backup recorded for it. Nothing outside
     * this app's own folders is ever unpacked, and only the parts the manifest names (never a sign-in's or a pairing's
     * own files). [progress] hears how much of the file has been read, of its size (0 when the file doesn't say);
     * cancelling the coroutine stops it within a block, and nothing is left staged.
     */
    suspend fun stage(
        uri: Uri, password: CharArray? = null, progress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        val job = coroutineContext[kotlinx.coroutines.Job]
        val fileSize = runCatching {
            ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()?.takeIf { it > 0 } ?: 0L
        val staging = File(ctx.filesDir, STAGING)
        staging.deleteRecursively()
        staging.mkdirs()
        // Nothing left by an earlier restore is applied to this one's result.
        File(ctx.filesDir, RESTORED_SETTINGS).delete()
        File(ctx.filesDir, REDOWNLOAD).delete()
        var manifest: BackupManifest? = null
        var manifestHash = ""
        var integrity: BackupIntegrity? = null
        var opened: BackupCrypto.Opened? = null
        val hashes = LinkedHashMap<String, String>()
        val reused = LinkedHashMap<String, Long>()
        val seen = HashSet<String>()
        // A hard ceiling on what a file may unpack to (a zip bomb), and on what it may write: the space there is, less a
        // reserve. A file this phone already holds as it is isn't written again ([unpackEntry]), so it takes none.
        val room = runCatching { data.usableSpace }.getOrDefault(Long.MAX_VALUE)
        val space = if (room > RESERVE) room - RESERVE else room
        var total = 0L
        var written = 0L
        try {
            val raw = ctx.contentResolver.openInputStream(uri) ?: error(tr(R.string.couldn_t_open_that_file))
            // How far through the file the restore is: the bytes read from it, sealed or not, of its size.
            val input = CountingInput(raw) { read ->
                job?.ensureActive()
                progress(read, if (fileSize > 0) maxOf(fileSize, read) else 0L)
            }
            progress(0, fileSize)
            opened = try {
                BackupCrypto.open(input, password)
            } catch (e: BackupCrypto.NeedsPassword) {
                error(tr(R.string.backup_password_wrong))
            }
            password?.fill('\u0000')
            val zip = ZipInputStream(opened.stream)
            var entries = 0
            var beforeManifest = 0
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.isDirectory) continue
                if (manifest == null && ++beforeManifest > MAX_ENTRIES_BEFORE_MANIFEST) error(tr(R.string.that_file_isn_t_a_prism_2))
                if (++entries > MAX_ENTRIES) error(tr(R.string.that_file_isn_t_a_prism_2))
                val name = e.name
                if (!safeEntryName(name) || !seen.add(name)) error(tr(R.string.that_file_isn_t_a_prism_2))
                when (name) {
                    MANIFEST, INTEGRITY -> {
                        val bytes = zip.readLimited(MAX_MANIFEST) ?: error(tr(R.string.that_file_isn_t_a_prism_2))
                        if (name == MANIFEST) {
                            manifestHash = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
                            manifest = runCatching { InnerTube.json.decodeFromString(BackupManifest.serializer(), bytes.decodeToString()) }.getOrNull()
                        } else {
                            integrity = runCatching { InnerTube.json.decodeFromString(BackupIntegrity.serializer(), bytes.decodeToString()) }.getOrNull()
                        }
                    }
                    else -> {
                        // Only Prism's own folders, settings and tags; anything else is never read.
                        if (!entryCouldBeRestored(name)) continue
                        val target = File(staging, name)
                        if (!inside(staging, target)) continue
                        val limit = entryLimit(name)
                        if (e.size > limit) error(tr(R.string.that_file_isn_t_a_prism_2))
                        val digest = MessageDigest.getInstance("SHA-256")
                        val mine = File(data, name).takeIf { reusable(name) && it.isFile && inside(data, it) }
                        val same = unpackEntry(
                            zip, target, mine, digest,
                            read = { n ->
                                total += n
                                if (total > MAX_TOTAL) error(tr(R.string.that_file_isn_t_a_prism_2))
                            },
                            wrote = { n ->
                                written += n
                                if (written > space) error(tr(R.string.restore_needs_space))
                            },
                            limit = limit,
                        )
                        if (same != null) reused[name] = same
                        hashes[name] = hex(digest.digest())
                    }
                }
            }
            // A protected file's tag is at its end: reading on is what tells a right password from a changed file.
            opened.drain()
            val m = manifest ?: error(tr(R.string.that_file_isn_t_a_prism_2))
            if (!fromPrism(m) || m.bring) error(tr(R.string.that_file_isn_t_a_prism_2))
            if (m.format > FORMAT) error(tr(R.string.that_backup_is_from_a_newer))
            // Only what this backup says it holds: a file of another part (or one that never travels) isn't taken.
            val whole = m.parts == null
            val parts = m.partSet()
            // Room empties a database newer than the one it knows: the history/scan results here would go, and the
            // backup's with it. The duplicate songs database is checked the same way.
            if (BackupPart.HISTORY in parts || BackupPart.SCANS in parts) {
                val theirs = databaseVersion(File(staging, "databases/$DB"))
                if (theirs != null && theirs > c.db.openHelper.readableDatabase.version) error(tr(R.string.that_backup_is_from_a_newer))
                val dedupTheirs = databaseVersion(File(staging, "databases/$DEDUP_DB"))
                if (dedupTheirs != null && dedupTheirs > DEDUP_DB_VERSION) error(tr(R.string.that_backup_is_from_a_newer))
            }
            // A backup from before Scan results was a part of its own is read with the parts it was written with.
            val split = m.scans >= BackupScans.VERSION
            if (m.integrity > 1) error(tr(R.string.that_file_isn_t_a_prism_2))
            if (m.integrity == 1) {
                // The whole list, and every hash, has to match: a cut-short or altered backup is refused here.
                val i = integrity ?: error(tr(R.string.that_file_isn_t_a_prism_2))
                if (i.version > 1 || !i.manifest.equals(manifestHash, true) || i.entries.keys != hashes.keys) {
                    error(tr(R.string.that_file_isn_t_a_prism_2))
                }
                for ((name, hash) in i.entries) if (!hash.equals(hashes[name], true)) error(tr(R.string.that_file_isn_t_a_prism_2))
            }
            hashes.keys.toList().forEach { name ->
                // The settings store's own file (which also holds the sign-in) only from a whole backup before 1.7.8.
                if (!entryAllowed(name, whole, parts, split)) {
                    File(staging, name).delete()
                    hashes.remove(name)
                    reused.remove(name)
                }
            }
            if (m.integrity == 1) {
                val i = integrity!!
                val kept = i.copy(entries = i.entries.filterKeys { it in hashes })
                File(staging, INTEGRITY).writeText(InnerTube.json.encodeToString(BackupIntegrity.serializer(), kept))
            }
            File(staging, MANIFEST).writeText(InnerTube.json.encodeToString(BackupManifest.serializer(), m))
            if (reused.isNotEmpty()) File(staging, REUSED).writeText(InnerTube.json.encodeToString(REUSED_MAP, reused))
            // Only a restore unpacked and checked all the way through is applied at the next start.
            File(staging, COMPLETE).writeText(m.integrity.toString())
        } catch (e: Throwable) {
            staging.deleteRecursively()
            // A full phone is a full phone, protected file or not: not "the wrong password", nor "not a Prism backup".
            if (e is java.io.IOException && isOutOfSpace(e)) error(tr(R.string.restore_needs_space))
            // A protected file that won't open is either the wrong password or one that was changed/cut short. A
            // chunked seal's bad tag is a GeneralSecurityException, the whole-file seal's came as an IOException.
            if (opened?.encrypted == true && (e is BackupCrypto.NeedsPassword || e is java.io.IOException || e is java.security.GeneralSecurityException)) {
                error(tr(R.string.backup_password_wrong))
            }
            throw e
        } finally {
            runCatching { opened?.stream?.close() }
        }
    }

    /** Starts Prism again, so a staged restore is put in place before anything opens its files ([applyPending]). */
    fun restartNow() {
        AppLanguage.restart(ctx)
    }

    /** After a restore: puts the backup's settings in place (a backup since 1.7.8 holds them as values; see [export]). */
    suspend fun applyRestoredSettings() {
        val s = File(ctx.filesDir, RESTORED_SETTINGS)
        if (!s.exists()) return
        runCatching {
            val r = InnerTube.json.decodeFromString(RestoredSettings.serializer(), s.readText())
            c.settings.fromBackup(
                r.values,
                settings = BackupPart.SETTINGS.name in r.parts,
                accounts = BackupPart.ACCOUNTS.name in r.parts,
                keepMissing = r.desktopMade,
            )
        }
        s.delete()
    }

    /** After a restore: fetches the downloads again when their audio wasn't in the backup. */
    fun resumeDownloads() {
        val f = File(ctx.filesDir, REDOWNLOAD)
        if (!f.exists()) return
        val songs = runCatching { InnerTube.json.decodeFromString(BackupManifest.serializer(), f.readText()).downloads }
            .getOrDefault(emptyList()).take(MAX_REDOWNLOAD)
        f.delete()
        c.downloads.downloadAll(songs)
    }

    private val _dataOffer = kotlinx.coroutines.flow.MutableStateFlow<List<DataDownloads.Item>?>(null)

    /**
     * After a restore: the data downloads the backed-up phone had and this one hasn't (null when there's nothing to
     * offer). Read by [loadDataDownloadsOffer]; it stays offered, across launches, until [answerDataDownloads].
     */
    val dataDownloadsOffered: kotlinx.coroutines.flow.StateFlow<List<DataDownloads.Item>?> = _dataOffer

    /** Reads what a restore left to offer; one whose downloads are all here already is forgotten at once. */
    suspend fun loadDataDownloadsOffer() = withContext(Dispatchers.IO) {
        val f = File(ctx.filesDir, RESTORE_DATA_DOWNLOADS)
        if (!f.isFile) return@withContext
        val ids = runCatching { InnerTube.json.decodeFromString(STRING_LIST, f.readText()) }.getOrDefault(emptyList())
        val missing = DataDownloads.items(ids).filterNot { DataDownloads.ready(c, it) }
        if (missing.isEmpty()) f.delete() else _dataOffer.value = missing
    }

    /** The listener answered the offer: [download] fetches what was offered, one after another, in the background. */
    fun answerDataDownloads(download: Boolean): kotlinx.coroutines.Job? {
        val offered = _dataOffer.value ?: return null
        _dataOffer.value = null
        return c.scope.launch(Dispatchers.IO) {
            File(ctx.filesDir, RESTORE_DATA_DOWNLOADS).delete()
            if (download) offered.forEach {
                runCatching { DataDownloads.download(c, it) }
                    .exceptionOrNull()?.let { e -> if (e is kotlinx.coroutines.CancellationException) throw e }
            }
        }
    }

    // ------------------------------------------------------------ Bring your Prism (1.8.0)

    private fun prefsOf(name: String) = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)

    /**
     * What makes this Prism the listener's, for their TV, written to [out] in the backup's format (a zip with
     * prism-backup.json): listening history and likes, Prism playlists, folders and saved albums, starred artists, song
     * versions, lyric timings, best parts and exclusions ([BringOver]); [look]: their Look's code, when they chose it.
     * Never the sign-in, downloads' audio or the phone's settings.
     */
    suspend fun bringBundle(out: File, look: String?) = withContext(Dispatchers.IO) {
        runCatching { c.db.query(androidx.sqlite.db.SimpleSQLiteQuery("PRAGMA wal_checkpoint(FULL)")).close() }
        val content = BringOver.collect(c.db, ::prefsOf, c.prismLibrary.forBringing(), look)
        out.outputStream().buffered().use { writeBring(it, content, ctx.packageName) }
    }

    /**
     * A phone's bundle ([bringBundle]) merged into this Prism (a TV's): added to what's here, nothing here wiped
     * ([BringOver.merge]); then what keeps those choices in memory reads them again. Throws when it isn't one.
     */
    suspend fun mergeBrought(file: File): BringMerged = withContext(Dispatchers.IO) {
        val content = file.inputStream().buffered().use { readBring(it) } ?: error(tr(R.string.bring_didn_t_check_out))
        val merged = BringOver.merge(content, c.db, ::prefsOf, c.prismLibrary)
        c.artistPrefs.reload()
        c.versions.reload()
        c.exclusions.reload()
        c.library.dislikedIds.value = prefsOf("dislikes").getStringSet("ids", emptySet()).orEmpty().toSet()
        content.look?.let { code -> c.looks.decode(code)?.let { c.looks.apply(it) } }
        merged
    }

    @Serializable
    private data class RestoredSettings(val parts: List<String>, val values: Map<String, String>, val desktopMade: Boolean = false)

    companion object {
        /** 2 (1.7.8): settings as values and a list of parts; Prism before 1.7.8 says "update first" to these. */
        private const val FORMAT = 2
        private const val MANIFEST = "prism-backup.json"
        private const val SETTINGS_ENTRY = "settings.json"
        private const val STAGING = "restore_pending"
        /** In the staging folder once what the backup replaces is gone: a restore cut short after that only goes on. */
        private const val CLEARED = "cleared"
        private const val REDOWNLOAD = "restore_downloads.json"
        /** A restored backup's settings, waiting for the settings store to open after the restart. */
        private const val RESTORED_SETTINGS = "restore_settings.json"
        /** A restored backup's data downloads (ids), waiting to be offered once Prism is up ([dataDownloadsOffered]). */
        internal const val RESTORE_DATA_DOWNLOADS = "restore_data_downloads.json"
        /** A backup names at most this many data downloads (there are a handful; anything more isn't one Prism wrote). */
        private const val MAX_DATA_DOWNLOADS = 64
        private val STRING_LIST = ListSerializer(String.serializer())
        private const val DB = "prism.db"
        /** The duplicate-fingerprint cache and pairwise decisions; they travel with the library's history. */
        private const val DEDUP_DB = "prism_dedup.db"
        /** prism_dedup.db's Room schema version (DedupDatabase; this file runs before Room has opened it). */
        private const val DEDUP_DB_VERSION = 1
        private const val EXO_DB = "exoplayer_internal.db"
        private const val DESKTOP_APP = "com.prism.music.desktop"
        private val PHONE_APPS = setOf("com.prism.music", "com.prismatica.music", "com.prism.music.dev", "com.prismatica.music.dev")
        private val ALLOWED = listOf("databases/", "shared_prefs/", "datastore/", "files/")
        /** The settings store's own folder under files/: it holds the YouTube Music sign-in beside the settings (#498). */
        private const val STORE_DIR = "datastore"

        /**
         * The files a backup of [parts] takes from the app's [data] folder ([filesDir] inside it). Never the settings
         * store's own file, whatever the parts: settings and the sign-in travel as values ([export]), each with its part.
         */
        internal fun filesToBackUp(data: File, filesDir: File, parts: Set<BackupPart>): List<File> {
            val keep = mutableListOf<File>()
            val historyOrScans = BackupPart.HISTORY in parts || BackupPart.SCANS in parts
            File(data, "databases").listFiles()?.forEach { f ->
                if (!f.name.endsWith("-shm") && (
                        (historyOrScans && (f.name.startsWith(DB) || f.name.startsWith(DEDUP_DB))) ||
                            (BackupPart.DOWNLOADS in parts && f.name.startsWith(EXO_DB))
                        )) keep += f
            }
            File(data, "shared_prefs").listFiles()?.forEach { f -> if (prefsPart(prefsName(f)) in parts) keep += f }
            filesDir.walkTopDown()
                .onEnter { dir -> dir == filesDir || filePart(dir.relativeTo(filesDir).invariantSeparatorsPath.substringBefore('/')) in parts }
                .filter { it.isFile && (it.parentFile != filesDir || filePart(it.name) in parts) }
                // Restored library/scan files not read in yet: the database's/current list are written above instead.
                .filter {
                    ("files/" + it.relativeTo(filesDir).invariantSeparatorsPath).let { p ->
                        p != TAGS_ENTRY && p != TRANSITIONS_ENTRY && p != BLENDS_ENTRY && p != VIDEO_SONGS_ENTRY &&
                            p != SCAN_FILES_ENTRY && p != VOCAB_BOOKMARKS_ENTRY && p != CANVAS_CLIPS_ENTRY && p !in ENHANCE_JOBS
                    }
                }
                // Files half written, and a damaged library kept aside ([PrismLibrary]): nothing to restore.
                .filterNot { it.name.endsWith(".tmp") || it.name.endsWith(".part") || it.name == PrismLibrary.DAMAGED }
                .forEach { keep += it }
            return keep
        }

        /** A preferences file's name. "x.xml.bak" is Android's good copy of "x.xml" while that one is being written. */
        private fun prefsName(f: File) = f.name.removeSuffix(".bak").removeSuffix(".xml")

        /** Writes [f] into the backup as [name]; one that went away since the files were listed is left out. */
        internal fun addFile(zip: ZipOutputStream, name: String, f: File) {
            val input = try { f.inputStream() } catch (e: java.io.FileNotFoundException) { if (f.exists()) throw e else return }
            input.use {
                zip.putNextEntry(ZipEntry(name))
                it.copyTo(zip)
                zip.closeEntry()
            }
        }

        /** A backup made on a computer: its manifest names the desktop app, or any app id that isn't a phone Prism's. */
        private fun isDesktopMade(app: String, currentPackage: String): Boolean =
            app == DESKTOP_APP || (app != currentPackage && app !in PHONE_APPS)

        /** The version Room gave the database in [f] (SQLite's user_version, in the file's header); null when it isn't one. */
        internal fun databaseVersion(f: File): Int? = runCatching {
            java.io.DataInputStream(f.inputStream()).use { s ->
                val header = ByteArray(64).also { s.readFully(it) }
                if (header.decodeToString(0, 15) != "SQLite format 3") null else java.nio.ByteBuffer.wrap(header).getInt(60)
            }
        }.getOrNull()

        private val SETTINGS_MAP = MapSerializer(String.serializer(), String.serializer())
        private val VIDEO_SONG_LIST = ListSerializer(VideoSongEntity.serializer())
        private val VOCAB_LIST = ListSerializer(VocabBookmarkEntity.serializer())
        private val CANVAS_LIST = ListSerializer(CanvasClipEntity.serializer())

        /** The trailing list of hashes that tells a whole backup from a cut-short or altered one ([BackupManifest.integrity]). */
        private const val INTEGRITY = "prism-integrity.json"
        /** Written only once every entry of a restore has been unpacked and checked: an unfinished one is never applied. */
        private const val COMPLETE = ".complete"
        /** Written at the start of [applyPending] so a process kill mid-apply never crash-loops on next launch. */
        private const val APPLYING = ".applying"
        /**
         * The staged restore's files that are this phone's own, unchanged (name to size): not unpacked a second time,
         * put back from where the apply moves them aside. A restore of a backup with the downloads onto the phone that
         * made it needed the downloads' size free a second time, and failed on a full phone (2026-11-30).
         */
        private const val REUSED = ".reused.json"
        private val REUSED_MAP = MapSerializer(String.serializer(), Long.serializer())
        /** What an apply moves, and where the replaced files wait until it's through (both under the app's data folder). */
        private const val JOURNAL = "restore_journal.json"
        private const val OLD = "restore_old"
        private const val APPLIED = "restore_applied"
        /** Never more than this from one backup, whatever it says: a zip that unpacks to more isn't one. */
        private const val MAX_MANIFEST = 32L * 1024 * 1024
        private const val MAX_ENTRIES = 100_000
        /** A manifest after this many other entries isn't one Prism wrote; don't unpack the rest looking for it. */
        private const val MAX_ENTRIES_BEFORE_MANIFEST = 64
        private const val MAX_ENTRY = 4L * 1024 * 1024 * 1024
        private const val MAX_TOTAL = 128L * 1024 * 1024 * 1024
        /** Settings are values (a small JSON): never read a whole gigabyte of them, or tags, into memory. */
        private const val MAX_SETTINGS = 16L * 1024 * 1024
        private const val MAX_TAGS = 64L * 1024 * 1024
        /**
         * Video matches: a library's worth of song text, uncompressed in the zip. Room for a very large library (the
         * generic [MAX_ENTRY] is 4 GB, which for one entry of the listener's own text is no bound at all); a restore is
         * still held to the space there is by [cap].
         */
        private const val MAX_VIDEO_MATCHES = 256L * 1024 * 1024
        /** Video matches written to a backup a page at a time ([writeVideoSongsJson]). */
        internal const val VIDEO_PAGE = 500
        /**
         * The staged files checked again at start-up: the small state Prism reads right after the restart, which a
         * restore may not get to. Everything else was hashed when the backup was unpacked, and it is the app's own
         * folder besides. Hashing every file under an old 16 MB per-file rule read a library's covers again
         * (thousands of them): the launch went past Android's start-up deadline, the phone ANR'd with a black screen,
         * nothing was applied, and the next launch hashed it all again (2026-11-18).
         */
        private val VERIFY_AT_START = setOf(SETTINGS_ENTRY, TAGS_ENTRY, LIBRARY_ENTRY, TRANSITIONS_ENTRY, BLENDS_ENTRY, VOCAB_BOOKMARKS_ENTRY, CANVAS_CLIPS_ENTRY)
        /** What the old rule read, kept for those three: a library's own files stay checked up to this size. */
        private const val VERIFY_AT_START_MAX = 16L * 1024 * 1024
        /** A restored phone re-fetches at most this many downloads at once (a backup can't ask for endless ones). */
        private const val MAX_REDOWNLOAD = 20_000
        /** Kept free while a restore unpacks beside the files it will replace. */
        private const val RESERVE = 512L * 1024 * 1024
        private const val MAX_NAME = 1024

        private const val BRING_HISTORY = "bring/history.json"
        private const val BRING_PREFS = "bring/prefs.json"
        /** The library's own file (its playlists): where a backup brings it, and where a "Bring your Prism" bundle carries it. */
        private const val LIBRARY_ENTRY = "files/library/prism.json"
        /** Prism's playlists in the library file's own format, at the library file's own place in a backup. */
        private const val BRING_LIBRARY = LIBRARY_ENTRY
        private const val BRING_LOOK = "bring/look.txt"
        /** The library's tags (1.8.3), read in at the next start ([TagStore.readPending]). */
        private const val TAGS_ENTRY = "files/library/" + TagStore.PENDING
        /** The playlists' transitions (1.8.8), read in at the next start ([TransitionStore.readPending]). */
        private const val TRANSITIONS_ENTRY = "files/library/" + TransitionStore.PENDING
        /** The library's Blends, read in at the next start ([com.prism.music.data.blend.Blends.readPending]). */
        private const val BLENDS_ENTRY = "files/library/" + com.prism.music.data.blend.Blends.PENDING
        /** In-progress enhancement job queue (never travels; completed word timings in lyrics-enhance/ do). */
        private val ENHANCE_JOBS = setOf("files/lyrics-enhance/jobs.json", "files/lyrics-enhance/jobs.json.tmp")
        /**
         * The songs music videos were found to be of (1.8.5), a library entry read into the database at the next start
         * ([readPendingVideoSongs]): so a restore that brings the library without the history keeps the matches.
         */
        internal const val VIDEO_SONGS_ENTRY = "files/library/video_songs.json"
        /** Vocabulary bookmarks (`files/library/vocab_bookmarks.json`, a JSON array), read in at the next start. */
        internal const val VOCAB_BOOKMARKS_ENTRY = "files/library/vocab_bookmarks.json"
        /** The listener's Canvas picks (`files/library/canvas_clips.json`, a JSON array), read in at the next start. */
        internal const val CANVAS_CLIPS_ENTRY = "files/library/canvas_clips.json"
        /**
         * The phone's own music files a Scan results backup knew (1.4.2, [ScanFiles]): restored to this name, where
         * [ScanFilesCheck] reads it once the files can be looked at, and drops the results of any that aren't the same.
         */
        internal const val SCAN_FILES_ENTRY = "files/" + ScanFilesCheck.FILE
        /** All a bundle may unpack to (its own size is held to [com.prism.music.connect.BringTransfer.MAX_BYTES]). */
        private const val BRING_UNPACKED_MAX = 128L * 1024 * 1024

        /** A "Bring your Prism" bundle ([bringBundle]): the backup's manifest, marked as one, and its entries. */
        fun writeBring(out: java.io.OutputStream, content: BringContent, app: String) {
            val manifest = BackupManifest(
                format = FORMAT, app = app, versionCode = BuildConfig.VERSION_CODE, versionName = BuildConfig.VERSION_NAME,
                createdAt = System.currentTimeMillis(), parts = listOf(BackupPart.HISTORY.name, BackupPart.LIBRARY.name), bring = true,
            )
            ZipOutputStream(out).use { zip ->
                fun put(name: String, text: String) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() }
                put(MANIFEST, InnerTube.json.encodeToString(BackupManifest.serializer(), manifest))
                put(BRING_HISTORY, BringOver.historyJson(content.history))
                put(BRING_PREFS, BringOver.prefsJson(content.prefs))
                content.library?.let { put(BRING_LIBRARY, it) }
                content.look?.let { put(BRING_LOOK, it) }
            }
        }

        /**
         * A bundle read back, or null when it isn't one: no manifest of Prism's marked as a bundle, a newer format, an
         * entry that won't read, or more than [BRING_UNPACKED_MAX] unpacked. Entries it doesn't know are skipped.
         */
        fun readBring(input: java.io.InputStream): BringContent? = runCatching {
            var manifest: BackupManifest? = null
            var history: BringHistory? = null
            var prefs: Map<String, Map<String, String>>? = null
            var library: String? = null
            var look: String? = null
            var total = 0L
            ZipInputStream(input).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.isDirectory || e.name !in setOf(MANIFEST, BRING_HISTORY, BRING_PREFS, BRING_LIBRARY, BRING_LOOK)) continue
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(64 * 1024)
                    while (true) {
                        val n = zip.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > BRING_UNPACKED_MAX) return@runCatching null
                        buf.write(chunk, 0, n)
                    }
                    val text = buf.toString(Charsets.UTF_8.name())
                    when (e.name) {
                        MANIFEST -> manifest = InnerTube.json.decodeFromString(BackupManifest.serializer(), text)
                        BRING_HISTORY -> history = BringOver.history(text) ?: return@runCatching null
                        BRING_PREFS -> prefs = BringOver.prefs(text) ?: return@runCatching null
                        BRING_LIBRARY -> library = text
                        BRING_LOOK -> look = text.take(64_000)
                    }
                }
            }
            val m = manifest ?: return@runCatching null
            if (m.app.isBlank() || !m.bring || m.format > FORMAT) return@runCatching null
            BringContent(history ?: BringHistory(), prefs.orEmpty(), library, look)
        }.getOrNull()

        /**
         * A restore's video matches, read in once at the next start: the rows the backup held (null when there are none
         * waiting), and the file goes whether or not it reads. Read as a stream: a library's worth is tens of MB of
         * text, and holding all of it (and its twin, a decoded string) at a start is more than a phone may have spare.
         */
        @OptIn(ExperimentalSerializationApi::class)
        internal fun readPendingVideoSongs(files: File): List<VideoSongEntity>? {
            val f = File(files, VIDEO_SONGS_ENTRY.removePrefix("files/"))
            if (!f.isFile) return null
            val rows = runCatching { f.inputStream().buffered().use { InnerTube.json.decodeFromStream(VIDEO_SONG_LIST, it) } }.getOrNull()
            f.delete()
            return rows
        }

        /** After a restore: the backup's vocabulary bookmarks put in place of these, once. Nothing to do otherwise. */
        internal suspend fun readPendingVocabBookmarks(db: PrismDatabase, files: File) = withContext(Dispatchers.IO) {
            val f = File(files, VOCAB_BOOKMARKS_ENTRY.removePrefix("files/"))
            if (!f.isFile) return@withContext
            val rows = runCatching { InnerTube.json.decodeFromString(VOCAB_LIST, f.readText()) }
                .onFailure { android.util.Log.w("PrismVocab", "the restored vocabulary bookmarks didn't read", it) }.getOrNull()
            // Not written (a full phone): kept, and tried again at the next start.
            val done = rows == null || runCatching { db.vocabBookmarks().replaceAll(rows) }
                .onFailure { android.util.Log.w("PrismVocab", "the restored vocabulary bookmarks weren't written", it) }.isSuccess
            if (done) f.delete()
        }

        /** After a restore: the backup's Canvas picks put in place of these, once. Nothing to do otherwise. */
        internal suspend fun readPendingCanvasClips(db: PrismDatabase, files: File) = withContext(Dispatchers.IO) {
            val f = File(files, CANVAS_CLIPS_ENTRY.removePrefix("files/"))
            if (!f.isFile) return@withContext
            val rows = runCatching { InnerTube.json.decodeFromString(CANVAS_LIST, f.readText()) }
                .onFailure { android.util.Log.w("PrismCanvas", "the restored canvas picks didn't read", it) }.getOrNull()
            // Not written (a full phone): kept, and tried again at the next start.
            val done = rows == null || runCatching { db.canvasClips().replaceAll(rows) }
                .onFailure { android.util.Log.w("PrismCanvas", "the restored canvas picks weren't written", it) }.isSuccess
            if (done) f.delete()
        }

        /**
         * The vocabulary bookmarks in a database file Room hasn't opened (a restore, before the app starts), read straight
         * from it; null when it has none to read (older than the table, or not a database).
         */
        internal fun readFromVocabBookmarks(dbFile: File): List<VocabBookmarkEntity>? = runCatching {
            if (!dbFile.isFile) return@runCatching null
            android.database.sqlite.SQLiteDatabase.openDatabase(dbFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { sql ->
                sql.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'vocab_bookmarks'", null).use { if (!it.moveToFirst()) return@runCatching null }
                val rows = mutableListOf<VocabBookmarkEntity>()
                sql.rawQuery(
                    "SELECT id, lemma, surface, reading, meaning, partOfSpeech, jlpt, pitchAccent, contextLine, songId, songTitle, songArtist, mastery, reviewCount, nextReviewAt, createdAt FROM vocab_bookmarks",
                    null,
                ).use { c ->
                    while (c.moveToNext()) rows += VocabBookmarkEntity(
                        id = c.getString(0), lemma = c.getString(1), surface = c.getString(2), reading = c.getString(3),
                        meaning = c.getString(4), partOfSpeech = c.getString(5), jlpt = c.getString(6), pitchAccent = c.getString(7),
                        contextLine = c.getString(8), songId = c.getString(9), songTitle = c.getString(10), songArtist = c.getString(11),
                        mastery = c.getInt(12), reviewCount = c.getInt(13), nextReviewAt = c.getLong(14), createdAt = c.getLong(15),
                    )
                }
                rows
            }
        }.getOrNull()

        /**
         * The Canvas picks in a database file Room hasn't opened (a restore, before the app starts), read straight from
         * it; null when it has none to read (older than the table, or not a database).
         */
        internal fun readFromCanvasClips(dbFile: File): List<CanvasClipEntity>? = runCatching {
            if (!dbFile.isFile) return@runCatching null
            android.database.sqlite.SQLiteDatabase.openDatabase(dbFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { sql ->
                sql.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'canvas_clips'", null).use { if (!it.moveToFirst()) return@runCatching null }
                val rows = mutableListOf<CanvasClipEntity>()
                sql.rawQuery(
                    "SELECT songId, videoId, why, videoType, height, itag, startMs, endMs, cropX, barLeft, barTop, barRight, barBottom, windows, refined, picked, rejectedVideos, prefer, checkedAt, crops FROM canvas_clips",
                    null,
                ).use { c ->
                    while (c.moveToNext()) rows += CanvasClipEntity(
                        songId = c.getString(0), videoId = c.getString(1), why = c.getString(2), videoType = c.getString(3),
                        height = c.getInt(4), itag = c.getInt(5), startMs = c.getLong(6), endMs = c.getLong(7),
                        cropX = c.getFloat(8), barLeft = c.getFloat(9), barTop = c.getFloat(10), barRight = c.getFloat(11),
                        barBottom = c.getFloat(12), windows = c.getString(13), refined = c.getInt(14) != 0, picked = c.getInt(15) != 0,
                        rejectedVideos = c.getString(16), prefer = c.getString(17), checkedAt = c.getLong(18), crops = c.getString(19),
                    )
                }
                rows
            }
        }.getOrNull()

        /** Saved preferences by part; anything not named here counts as Settings. Some never go in a backup (null). */
        private val PREFS_PARTS: Map<String, BackupPart?> = buildMap {
            // The look shared with other Prism apps: a restored one would be older than theirs.
            put(com.prism.music.family.FamilyLooks.PREFS, null)
            // playlist_covers (with files/covers below) holds songs' and albums' own covers too (#305, 1.8.1).
            listOf(
                "artist_prefs", "artist_thumbs", "playlist_covers", "library_order", "blend", "liked_playlist", "recent_collections",
                "song_versions", "song_metadata", "playlist_added",
            ).forEach { put(it, BackupPart.LIBRARY) }
            listOf(
                "dislikes", "exclusions", "for_you", "for_you_feedback", com.prism.music.data.foryou.Discover.PREFS, "release_radar", "search", "episode_progress", "episode_played", "best_part_mine",
                "dj_quick", "loudness", "lyric_offsets", "lyrics_choice", "lyrics_search_as",
                "romanize_songs", "video_sync", "local_album_tags", "local_lengths", "local_no_art", "lyrics_word_shift",
                // 1.8.1: Bring your history's choices (what Replay counts, what shapes the mixes).
                "imports",
                // 1.8.1: YouTube Music (live): its switch, its kill switch and the History page as last read.
                com.prism.music.data.imports.YouTubeLive.PREFS,
                // Snoozed tracks and their play counts (auto-snooze settings live in snooze_settings under Settings).
                "snoozed_tracks", "snooze_play_counts",
                // Replay milestones, monthly recap / yearly Rewind notices, and dismissed recap home cards.
                "milestones", "recap", "rewind", "home_cards",
            ).forEach { put(it, BackupPart.HISTORY) }
            listOf(
                "canvas_saved", "download_failures", "download_auto_retry", "download_formats", "smart_downloads", "download_standins",
                "lossless_links", "lossless_misses", "lossless_hidden", "lossless_alac",
                // 1.8.2: songs skipped in lists' downloads (#221), when kept playlists were last read (#298).
                "download_skips", "kept_playlists",
                // Downloads the listener deleted, which "Also download each music video's song" leaves deleted.
                "download_removed_by_you",
                // When finished downloads completed (for Library → Songs' Date added); backing them up keeps that order.
                "download_added_times",
                // 1.9: which instrumental each song's Sing plays (the original backing, made here, or the listener's).
                "sing_instrumental",
                // 1.8.7 (#408): downloads coming down as their music video's sound.
                com.prism.music.AppContainer.DOWNLOAD_SOUNDS,
            ).forEach { put(it, BackupPart.DOWNLOADS) }
            // 1.8.9 (I122): Downloads' lyric counts, worked out again from the saved lyrics.
            put("lyrics_level", null)
            // 1.8.7 (#408): which way gets links on each of this phone's networks, by an id only this phone knows.
            put(com.prism.music.data.stream.WayMemory.PREFS, null)
            // 1.4.2: what the scans found, a part of its own (before, these went with History, Settings and Downloads:
            // [BackupScans.PREFS_LEGACY] reads older backups that way).
            listOf(
                "mix_tempo", "song_loudness", "song_loudness_version", "song_peak", "song_key", "mix_skipped",
                "video_list_songs", "download_lyrics",
            ).forEach { put(it, BackupPart.SCANS) }
            // Which sets Scan a set of songs left with nothing to scan, and their songs then ([KeptScans]): newer than
            // the part, so no older backup files it elsewhere.
            put(KeptScans.PREFS, BackupPart.SCANS)
            // The Last.fm session key is sealed to this phone (a key only it has): a restored phone reconnects instead.
            put("lastfm", null)
            // 1.8.1: the Spotify connection's Client ID and switches go with the accounts (a Client ID is public in
            // PKCE); its tokens never travel, as Discord's sign-in doesn't (sealed by a key only this phone has anyway).
            put(com.prism.music.data.spotify.SpotifyStore.PREFS, BackupPart.ACCOUNTS)
            put(com.prism.music.data.spotify.SpotifyStore.AUTH_PREFS, null)
            // The Discord sign-in is a key to the whole Discord account; Prism Connect's pairings belong to this phone.
            listOf("discord", "connect_remote", "connect_handoff").forEach { put(it, null) }
            // 1.9.0: sync's computers' last addresses on this phone's home network.
            put(com.prism.music.AppContainer.SYNC_ADDRESSES, null)
            // Likes not on the account yet, and the ones sync brought: songs, not settings. Restored by someone else (or
            // much later), they'd be sent to that account.
            listOf("like_waiting", "sync_received_likes").forEach { put(it, null) }
            // The song cache's formats describe this phone's cache, which a backup doesn't carry.
            put("cache_formats", null)
            // What this sitting's mixes have played (1.8.2): over within hours, nothing a restored phone would want.
            put("session_heard", null)
            // When the library's music videos were last got ready (1.8.5): a restored phone does its own run.
            put("video_prepare", null)
            // Replay's own notes (which recap and milestones were told, Rewind's state) go with the listening.
            listOf("recap", "milestones", "rewind").forEach { put(it, BackupPart.HISTORY) }
            // Which install this is (RestoredInstall): restoring one's own backup elsewhere mustn't look like Android's.
            put(RestoredInstall.PREFS, null)
            // ...and the crash log keeps its last details in a prefs file too (1.8.5): this phone's, never a backup's.
            put("crashlog", null)
            // One-time database/app migrations done on this install: another phone's database hasn't had them.
            put("migrations", null)
            // Device/session/cache prefs: transient playback/Bluetooth state, update checks, Sing runtime/speed,
            // lock-screen gate, Android widget IDs/state, Home shelf ID cache, and cached account flags.
            listOf(
                "playback_service", "updates", "sing_engine", "sing_pace", "lock_screen_gate",
                "widget_state", "widget_options", "replay_widget", "home_shelf_ids", "premium_quality", "uploads",
            ).forEach { put(it, null) }
        }

        /** Folders (and files) right under files/ by part; anything else counts as Settings. */
        private val FILE_PARTS: Map<String, BackupPart?> = buildMap {
            listOf("library", "blends", "covers", "offline", "artwork").forEach { put(it, BackupPart.LIBRARY) }
            // 1.9: generated word timings and the metadata that ties them to a song and lyrics version.
            put("lyrics-enhance", BackupPart.LIBRARY)
            // 1.8.1: imports/ holds the library a data download is still bringing over (its plays are in the database).
            listOf("rewind", "waves", "queue.json", "queue-place.json", "imports", com.prism.music.data.lyrics.UserLyricsStore.DIR).forEach { put(it, BackupPart.HISTORY) }
            put("account", BackupPart.ACCOUNTS)
            // What the Spotify connection read (which Prism playlists show which Spotify ones, the likes' sync state).
            put(com.prism.music.data.spotify.Spotify.DIR, BackupPart.ACCOUNTS)
            listOf("downloads", "canvas_saved").forEach { put(it, BackupPart.DOWNLOADS) }
            // Which of the phone's own files the scan results are of ([ScanFilesCheck]): a restore's, until checked.
            put(SCAN_FILES_ENTRY.removePrefix("files/"), BackupPart.SCANS)
            // Generated vocals and instrumentals (and an external instrumental's decoded copy) travel with Downloads:
            // they are audio made from the song, and the metadata beside them names the song, lyrics and model.
            listOf("enhance-vocals", "enhance-instrumentals", "enhance-external").forEach { put(it, BackupPart.DOWNLOADS) }
            // Full-quality separated Sing vocal stems travel only when the separate Sing full vocals part is picked.
            put("stems", BackupPart.VOCAL_STEMS)
            // Downloaded data files (models/) can always be downloaded again; quick-pass stems are temporary previews; staging is a restore's.
            listOf(STAGING, "models", "stems-quick", "enhance-models", REDOWNLOAD, RESTORED_SETTINGS, RESTORE_DATA_DOWNLOADS).forEach { put(it, null) }
            // The settings store's own file holds the sign-in too: settings travel as values (settings.json), never as
            // this file, or a "Looks only" backup would carry the YouTube session. Android's backup may bring it, and
            // RestoredInstall signs a restored copy out.
            put("datastore", null)
            // Diagnostics and crash logs are this phone's, and have no place in a file shared with anyone;
            // Canvas clips and their index are a cache of videos, fetched again.
            listOf("crashes", "diagnostics", "lyrics-tags", "canvas_clips", "canvas_index.json").forEach { put(it, null) }
            // Which one-time moves into the database this install has done: another phone's database hasn't had them.
            put("migrations", null)
            // Lyric translations (1.7.8) are a cache of Google's answers, asked for again when missing.
            put("translations", null)
            // Songs' "From" whole playlists (1.8.4, #473): read again from YouTube when missing, nothing to carry over.
            put("songs_from", null)
            // 1.8.7 §3.2: the music videos' songs as YouTube and Prism's matches paired them, learned again when missing.
            // (The listener's picks go with the Library, download stand-ins with the Downloads, in their own files.)
            put(com.prism.music.data.meta.PlaysAs.DIR, null)
            // Sync's own data (plan-sync.md): never in a backup. A restore starts it afresh ([applyPending]).
            put(SYNC_DIR, null)
            // Scratch/checkpoint/pairing/cache folders and files that belong to this device or are re-fetched on demand (I341 #831).
            listOf("dedup", "scan_checkpoints", "pc-library", "home", "lyrics-tags", "seasonal", "autoeq", "karaoke", "spotify_canvas.json", "prism".replaceFirstChar { it.uppercase() }).forEach { put(it, null) }
            // What the listener chose is a setting: their own Looks (and the photos and fonts those use), the font picked
            // in Settings, and the photos picked as backgrounds.
            listOf("looks", "fonts", "backdrops").forEach { put(it, BackupPart.SETTINGS) }
        }

        /** Sync's folder under files/ (com.prism.music.sync.PhoneSync). */
        const val SYNC_DIR = "sync"

        /**
         * What a USB transfer to the desktop carries: everything compatible with a computer. Accounts stays out (the
         * sign-in is the phone's, and the desktop signs in its own way); phone-only models never travel in any backup.
         */
        val TRANSFER_PARTS: Set<BackupPart> = BackupPart.entries.toSet() - BackupPart.ACCOUNTS

        /**
         * The part saved preferences [name] belong to; [split] false reads a backup made before Scan results was a part
         * of its own, where the scans' preferences went with History, Settings or Downloads ([BackupScans.PREFS_LEGACY]).
         */
        internal fun prefsPart(name: String, split: Boolean = true): BackupPart? {
            if (!split) BackupScans.PREFS_LEGACY[name]?.let { return it }
            return if (name in PREFS_PARTS) PREFS_PARTS[name] else BackupPart.SETTINGS
        }
        internal fun filePart(top: String): BackupPart? = if (top in FILE_PARTS) FILE_PARTS[top] else BackupPart.SETTINGS

        /** History or Scan results, but not both: the databases then go (and come back) as one part's rows. */
        private fun onlyOneOf(parts: Set<BackupPart>) = (BackupPart.HISTORY in parts) != (BackupPart.SCANS in parts)

        /** How large a particular entry may be: settings and tags are read whole, so they have a tighter cap. */
        private fun entryLimit(name: String): Long = when (name) {
            SETTINGS_ENTRY -> MAX_SETTINGS
            TAGS_ENTRY -> MAX_TAGS
            TRANSITIONS_ENTRY -> MAX_TAGS
            BLENDS_ENTRY -> MAX_TAGS
            VOCAB_BOOKMARKS_ENTRY -> MAX_TAGS
            CANVAS_CLIPS_ENTRY -> MAX_TAGS
            VIDEO_SONGS_ENTRY -> MAX_VIDEO_MATCHES
            else -> MAX_ENTRY
        }

        /**
         * Whether a restore may keep this phone's own copy of [name] when the backup's is the same, byte for byte: a
         * file under files/ (downloads, covers, artwork), not the databases or preferences (merged or replaced whole),
         * nor the small state checked again and read right after the restart.
         */
        private fun reusable(name: String): Boolean =
            name.startsWith("files/") && name !in VERIFY_AT_START && name != VIDEO_SONGS_ENTRY && name != SCAN_FILES_ENTRY &&
                name != VOCAB_BOOKMARKS_ENTRY && name != CANVAS_CLIPS_ENTRY && !name.startsWith("files/$STAGING/")

        /**
         * Unpacks the entry [zip] is at into [target], hashing it into [digest] and holding it to [limit]. [mine] is this
         * phone's own file of that name: while the entry matches it byte for byte nothing is written, and once it
         * differs, what matched is copied from [mine] and the rest from the entry. Answers the size when the entry is
         * [mine] exactly (nothing staged: the apply puts [mine] back), null when it was written to [target].
         * [read] and [wrote] count what goes through, so the caller can hold a restore to its ceilings.
         */
        private fun unpackEntry(
            zip: InputStream, target: File, mine: File?, digest: MessageDigest,
            read: (Int) -> Unit, wrote: (Long) -> Unit, limit: Long,
        ): Long? {
            val buf = ByteArray(64 * 1024)
            val theirs = ByteArray(64 * 1024)
            var size = 0L
            var compare: InputStream? = mine?.inputStream()
            var out: OutputStream? = null
            fun startWriting(matched: Long) {
                compare?.close()
                compare = null
                target.parentFile?.mkdirs()
                val o = target.outputStream()
                out = o
                if (matched > 0) mine!!.inputStream().use { src -> copyPrefix(src, o, matched, wrote) }
            }
            try {
                if (compare == null) startWriting(0)
                while (true) {
                    val n = zip.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > limit) error(tr(R.string.that_file_isn_t_a_prism_2))
                    read(n)
                    digest.update(buf, 0, n)
                    val c = compare
                    if (c != null) {
                        if (readUpTo(c, theirs, n) == n && sameBytes(buf, theirs, n)) continue
                        startWriting(size - n)
                    }
                    out!!.write(buf, 0, n)
                    wrote(n.toLong())
                }
                val c = compare
                if (c != null) {
                    // The entry is all of this phone's file, and the file has nothing more: the same file.
                    if (c.read() < 0) return size
                    startWriting(size)
                }
                return null
            } finally {
                runCatching { compare?.close() }
                out?.close()
            }
        }

        private fun copyPrefix(src: InputStream, dst: OutputStream, count: Long, wrote: (Long) -> Unit) {
            val buf = ByteArray(64 * 1024)
            var left = count
            while (left > 0) {
                val n = src.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                // The phone's file got shorter while it was being read: nothing to stand on.
                if (n < 0) error(tr(R.string.that_file_isn_t_a_prism_2))
                dst.write(buf, 0, n)
                wrote(n.toLong())
                left -= n
            }
        }

        private fun readUpTo(input: InputStream, buf: ByteArray, count: Int): Int {
            var got = 0
            while (got < count) {
                val n = input.read(buf, got, count - got)
                if (n < 0) break
                got += n
            }
            return got
        }

        private fun sameBytes(a: ByteArray, b: ByteArray, count: Int): Boolean {
            for (i in 0 until count) if (a[i] != b[i]) return false
            return true
        }

        /** An IOException that's a full disk (ENOSPC), anywhere in its causes. */
        private fun isOutOfSpace(e: Throwable): Boolean =
            generateSequence(e) { it.cause }.take(8).any { t ->
                t is android.system.ErrnoException && t.errno == android.system.OsConstants.ENOSPC ||
                    t.message?.let { "ENOSPC" in it || "No space left" in it } == true
            }

        /** The part an entry belongs to, or null for one that never travels or isn't Prism's at all. */
        private fun entryPart(name: String, split: Boolean = true): BackupPart? = when {
            name == SETTINGS_ENTRY -> BackupPart.SETTINGS
            name == TAGS_ENTRY -> BackupPart.LIBRARY
            name == TRANSITIONS_ENTRY -> BackupPart.LIBRARY
            name == BLENDS_ENTRY -> BackupPart.LIBRARY
            name == VIDEO_SONGS_ENTRY -> BackupPart.LIBRARY
            name == VOCAB_BOOKMARKS_ENTRY -> BackupPart.LIBRARY
            name == CANVAS_CLIPS_ENTRY -> BackupPart.LIBRARY
            name.startsWith("databases/") -> {
                val f = name.removePrefix("databases/")
                when {
                    f.contains('/') -> null
                    f.startsWith(DB) || f.startsWith(DEDUP_DB) -> BackupPart.HISTORY
                    f.startsWith(EXO_DB) -> BackupPart.DOWNLOADS
                    else -> null
                }
            }
            name.startsWith("shared_prefs/") -> {
                val f = name.removePrefix("shared_prefs/")
                if (f.contains('/') || !f.endsWith(".xml")) null else prefsPart(f.removeSuffix(".xml"), split)
            }
            name.startsWith("datastore/") -> BackupPart.SETTINGS
            name.startsWith("files/") -> {
                val top = name.removePrefix("files/").substringBefore('/')
                if (top.isBlank()) null else filePart(top)
            }
            else -> null
        }

        /** An entry this version deliberately never restores: this phone's logs, caches, store or install marks. */
        private fun entryNeverTravels(name: String): Boolean = when {
            name in ENHANCE_JOBS -> true
            name == "datastore" || name.startsWith("datastore/") -> true
            name.startsWith("files/") -> {
                val top = name.removePrefix("files/").substringBefore('/')
                top.isNotBlank() && top in FILE_PARTS && FILE_PARTS[top] == null
            }
            name.startsWith("shared_prefs/") -> {
                val f = name.removePrefix("shared_prefs/")
                !f.contains('/') && f.endsWith(".xml") && f.removeSuffix(".xml") in PREFS_PARTS &&
                    PREFS_PARTS[f.removeSuffix(".xml")] == null
            }
            else -> false
        }

        /** Whether [name] is a file this backup's [parts] may bring (and not one that never travels). */
        private fun entryAllowed(name: String, whole: Boolean, parts: Set<BackupPart>, split: Boolean): Boolean {
            if (name == SETTINGS_ENTRY) return whole || BackupPart.SETTINGS in parts || BackupPart.ACCOUNTS in parts
            if (name == TAGS_ENTRY) return whole || BackupPart.LIBRARY in parts
            if (name == TRANSITIONS_ENTRY) return whole || BackupPart.LIBRARY in parts
            if (name == BLENDS_ENTRY) return whole || BackupPart.LIBRARY in parts
            if (name == VIDEO_SONGS_ENTRY) return whole || BackupPart.LIBRARY in parts
            if (name == VOCAB_BOOKMARKS_ENTRY) return whole || BackupPart.LIBRARY in parts
            if (name == CANVAS_CLIPS_ENTRY) return whole || BackupPart.LIBRARY in parts
            if (name in ENHANCE_JOBS) return false
            // A store's own file (an old backup) also holds the sign-in: only a whole old backup may bring it.
            if (name.startsWith("datastore/") || name == "files/datastore" || name.startsWith("files/datastore/")) return whole
            // The databases hold both History and Scan results: a backup of either brings them (one part's rows).
            if (split && isPartDb(name)) return BackupPart.HISTORY in parts || BackupPart.SCANS in parts
            val part = entryPart(name, split) ?: return false
            return part in parts
        }

        /** prism.db or prism_dedup.db (or their log files), as an entry's name: the two that History and Scan results share. */
        private fun isPartDb(name: String): Boolean {
            if (!name.startsWith("databases/")) return false
            val f = name.removePrefix("databases/")
            return !f.contains('/') && (f.startsWith(DB) || f.startsWith(DEDUP_DB))
        }

        /** An entry whose name is one a restore might take (its part is checked once the manifest is read). */
        private fun entryCouldBeRestored(name: String): Boolean =
            name == SETTINGS_ENTRY || name == TAGS_ENTRY || name == TRANSITIONS_ENTRY || name == BLENDS_ENTRY || name == VIDEO_SONGS_ENTRY ||
                name == VOCAB_BOOKMARKS_ENTRY || name == CANVAS_CLIPS_ENTRY || ALLOWED.any { name.startsWith(it) }

        /** No climbing out, no absolute paths, no odd separators or control characters, and no ".." anywhere. */
        private fun safeEntryName(name: String): Boolean =
            name.isNotEmpty() && name.length <= MAX_NAME &&
                !name.startsWith("/") && !name.startsWith("\\") && !name.contains('\\') && !name.contains("..") &&
                name.none { it.code < 0x20 } &&
                name.split('/').all { it.isNotEmpty() && it != "." }

        private fun inside(root: File, target: File): Boolean =
            runCatching { target.canonicalPath.startsWith(root.canonicalPath + File.separator) }.getOrDefault(false)

        private fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun sha256(file: File): String = file.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
            hex(digest.digest())
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

        /** The entry's bytes, or null when it's longer than [max]: never read an unbounded entry into memory. */
        private fun InputStream.readLimited(max: Long): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = read(buf)
                if (n < 0) return out.toByteArray()
                total += n
                if (total > max) return null
                out.write(buf, 0, n)
            }
        }

        private fun BackupManifest.partSet(): Set<BackupPart> =
            parts?.mapNotNull { n -> BackupPart.entries.firstOrNull { it.name == n } }?.toSet()
                ?: (BackupPart.entries.toSet() - setOf(BackupPart.VOCAL_STEMS) - if (withDownloads) emptySet() else setOf(BackupPart.DOWNLOADS))

        /**
         * Puts a staged restore in place. Runs first thing at launch, before Room, DataStore or any
         * preferences are opened, so nothing holds the old files. Only the parts the backup holds are replaced.
         *
         * The files it replaces are moved aside first and a journal is written before the first move: an apply cut
         * short (or one whose files don't check out) puts this phone's own data back instead of leaving half of each.
         */
        fun applyPending(context: Context) {
            val files = context.filesDir
            val data = files.parentFile!!
            val staging = File(files, STAGING)
            // An apply that stopped partway (or one Android killed) is settled before anything else is read.
            settleInterrupted(data, files)
            val manifestFile = File(staging, MANIFEST)
            if (!manifestFile.exists()) { staging.deleteRecursively(); return }
            val applying = File(staging, APPLYING)
            if (applying.exists()) {
                android.util.Log.w("PrismBackup", "Previous restore apply was interrupted before commit; dropping staging to avoid crash loop")
                staging.deleteRecursively()
                return
            }
            runCatching { applying.createNewFile() }
            runCatching {
                val m = InnerTube.json.decodeFromString(BackupManifest.serializer(), manifestFile.readText())
                if (m.app.isBlank() || m.bring || m.format > FORMAT) error(tr(R.string.that_file_isn_t_a_prism_2))
                if (m.integrity == 1 && !File(staging, COMPLETE).exists()) error(tr(R.string.that_file_isn_t_a_prism_2))
                val whole = m.parts == null
                val parts = m.partSet()
                val desktopMade = isDesktopMade(m.app, context.packageName)
                // A backup by parts never brings the settings store's own file. One made by 1.7.8 to 1.8.6 with
                // "Settings" ticked did (#498): restored, it would sign this phone in as whoever made the backup.
                // (A whole backup from before 1.7.8 may still bring the store, its settings' only form then.)
                if (!whole) {
                    File(staging, "files/datastore").deleteRecursively()
                    File(staging, "datastore").deleteRecursively()
                }
                // A backup from before Scan results was a part of its own is read with the parts it was written with.
                val split = m.scans >= BackupScans.VERSION
                // This phone's own files the backup holds as they are: each must be one a restore may keep, of this backup's parts.
                val reused = File(staging, REUSED).takeIf { it.isFile }?.let { f ->
                    runCatching { InnerTube.json.decodeFromString(REUSED_MAP, f.readText()) }.getOrNull() ?: error(tr(R.string.that_file_isn_t_a_prism_2))
                }.orEmpty()
                if (reused.keys.any { !safeEntryName(it) || !reusable(it) || !entryAllowed(it, whole, parts, split) || File(staging, it).exists() }) {
                    error(tr(R.string.that_file_isn_t_a_prism_2))
                }
                // Every staged file is checked again against the backup's hashes before a single thing is replaced.
                val staged = (stagedFiles(staging, m, whole, parts, split, reused.keys) ?: error(tr(R.string.that_file_isn_t_a_prism_2))).toMutableList()
                // Strip process-local -shm files and settle any WAL/journal sidecars from older backups after hash verification.
                staged.filter { it.startsWith("databases/") && it.endsWith("-shm") }.forEach { rel ->
                    File(staging, rel).delete()
                }
                staged.removeAll { it.startsWith("databases/") && it.endsWith("-shm") }
                // Every source database is settled and checked before any single-part merge: a damaged source must not
                // be merged with this phone's rows and installed.
                for (db in listOf(DB, DEDUP_DB, EXO_DB)) {
                    val dbFile = File(staging, "databases/$db")
                    if (dbFile.isFile && BackupScans.isSqliteFile(dbFile)) {
                        if (File(dbFile.path + "-wal").isFile || File(dbFile.path + "-journal").isFile) {
                            runCatching { BackupScans.settle(dbFile) }
                            listOf("-wal", "-shm", "-journal").forEach { suffix ->
                                File(dbFile.path + suffix).delete()
                                staged.remove("databases/$db$suffix")
                            }
                        }
                        if ((db == DB || db == DEDUP_DB) && !BackupScans.isHealthy(dbFile)) {
                            error(tr(R.string.that_file_isn_t_a_prism_2))
                        }
                    }
                }
                var exoDropped = false
                val exoFile = File(staging, "databases/$EXO_DB")
                if (exoFile.isFile && BackupScans.isSqliteFile(exoFile) && !BackupScans.isHealthy(exoFile)) {
                    listOf("", "-wal", "-shm", "-journal").forEach { File(exoFile.path + it).delete() }
                    staged.removeAll { it.startsWith("databases/$EXO_DB") }
                    exoDropped = true
                }
                // History or Scan results alone: each database is the backup's part with this phone's other part, put
                // together here (in the staging) so the moves below replace it as one file, journal and all.
                if (split && onlyOneOf(parts)) {
                    for (db in listOf(DB, DEDUP_DB)) mergeDb(data, staging, db, historyFromBackup = BackupPart.HISTORY in parts, staged)
                }
                // Tags are the library's, kept in the database: a restore of the history alone keeps this phone's.
                if (BackupPart.HISTORY in parts && BackupPart.LIBRARY !in parts) TagStore.readFrom(File(data, "databases/$DB"))?.let { mine ->
                    File(files, "library").mkdirs()
                    File(files, "library/" + TagStore.PENDING).writeText(InnerTube.json.encodeToString(TagsFile.serializer(), mine))
                }
                // So are the playlists' transitions (1.8.8): the same, so this phone's stay with its playlists.
                if (BackupPart.HISTORY in parts && BackupPart.LIBRARY !in parts) TransitionStore.readFrom(File(data, "databases/$DB"))?.let { mine ->
                    File(files, "library").mkdirs()
                    File(files, "library/" + TransitionStore.PENDING).writeText(TransitionStore.exportJson(mine))
                }
                // So are Blends: their covers and identity are in Library, so this phone's rows stay with them.
                if (BackupPart.HISTORY in parts && BackupPart.LIBRARY !in parts) com.prism.music.data.blend.Blends.readFrom(File(data, "databases/$DB"))?.let { mine ->
                    File(files, "library").mkdirs()
                    File(files, "library/" + com.prism.music.data.blend.Blends.PENDING).writeText(com.prism.music.data.blend.Blends.exportJson(mine))
                }
                // Vocabulary bookmarks and Canvas picks live in prism.db but belong to Library: a restore of the
                // history alone keeps this phone's rows (read before the database is replaced and read back in at start).
                if (BackupPart.HISTORY in parts && BackupPart.LIBRARY !in parts) {
                    val liveDb = File(data, "databases/$DB")
                    readFromVocabBookmarks(liveDb)?.let { mine ->
                        File(files, "library").mkdirs()
                        File(files, "library/" + VOCAB_BOOKMARKS_ENTRY.removePrefix("files/library/"))
                            .writeText(InnerTube.json.encodeToString(VOCAB_LIST, mine))
                    }
                    readFromCanvasClips(liveDb)?.let { mine ->
                        File(files, "library").mkdirs()
                        File(files, "library/" + CANVAS_CLIPS_ENTRY.removePrefix("files/library/"))
                            .writeText(InnerTube.json.encodeToString(CANVAS_LIST, mine))
                    }
                }
                // A backup by parts never brings the settings store's own file. One made by 1.7.8 to 1.8.6 with
                // "Settings" ticked did (#498): restored, it would sign this phone in as whoever made the backup.
                if (!whole) File(staging, "files/datastore").deleteRecursively()
                // Nor the likes waiting in one made up to 1.9.0: they'd go to the account signed in here.
                if (!whole) listOf("like_waiting", "sync_received_likes").forEach { File(staging, "shared_prefs/$it.xml").delete() }
                // The settings wait for the store to open ([applyRestoredSettings]); "Settings" or "Accounts" without
                // any values still clears what they replace.
                val settingsFile = File(staging, SETTINGS_ENTRY)
                val settingsText = if (!whole && (BackupPart.SETTINGS in parts || BackupPart.ACCOUNTS in parts)) {
                    if (settingsFile.length() > MAX_SETTINGS) error(tr(R.string.that_file_isn_t_a_prism_2))
                    val values = if (settingsFile.exists()) InnerTube.json.decodeFromString(SETTINGS_MAP, settingsFile.readText()) else emptyMap()
                    InnerTube.json.encodeToString(RestoredSettings.serializer(), RestoredSettings(m.parts.orEmpty(), values, desktopMade))
                } else null
                val redownload = (!m.withDownloads || exoDropped) && m.downloads.isNotEmpty()
                // The data downloads the backed-up phone had: offered once Prism is up ([dataDownloadsOffered]).
                val dataOffer = m.dataDownloads.distinct().take(MAX_DATA_DOWNLOADS).filter { it.length <= MAX_NAME }
                // A pending offer from an earlier restore is this one's to replace.
                File(files, RESTORE_DATA_DOWNLOADS).delete()

                val old = if (File(staging, "cleared").exists()) emptyList() else oldPaths(data, files, m, whole, parts, staged, split, desktopMade)
                val new = staged.toMutableList().apply {
                    if (settingsText != null) add("files/$RESTORED_SETTINGS")
                    if (redownload) add("files/$REDOWNLOAD")
                    if (dataOffer.isNotEmpty()) add("files/$RESTORE_DATA_DOWNLOADS")
                }
                val journal = File(data, JOURNAL)
                writeAtomically(journal, InnerTube.json.encodeToString(RestoreJournal.serializer(), RestoreJournal(old, new, reused.keys.toList())))
                try {
                    moveOldAside(data, old)
                    moveIn(data, staging, staged)
                    putReusedBack(data, reused)
                    settingsText?.let { File(files, RESTORED_SETTINGS).writeText(it) }
                    if (redownload) manifestFile.copyTo(File(files, REDOWNLOAD), overwrite = true)
                    if (dataOffer.isNotEmpty()) File(files, RESTORE_DATA_DOWNLOADS).writeText(InnerTube.json.encodeToString(STRING_LIST, dataOffer))
                    // Sync starts afresh, as a new device: it never reuses its old change numbers, and its first exchange with
                    // each other device only adds (the restored copy deletes nothing there).
                    File(files, SYNC_DIR).deleteRecursively()
                    // Everything is in place: from here a restart keeps it rather than rolling it back.
                    File(data, APPLIED).createNewFile()
                } catch (e: Throwable) {
                    rollBack(data)
                    throw e
                }
                journal.delete()
                File(data, OLD).deleteRecursively()
                File(data, APPLIED).delete()
                staging.deleteRecursively()
            }.onFailure {
                // Nothing is half-applied: whatever was, is put back; the staged restore is dropped.
                runCatching { if (File(data, JOURNAL).exists()) rollBack(data) }
                staging.deleteRecursively()
            }
        }

        /** Every whole file in [staging], as paths under the app's data folder; null if one isn't the backup's own, or a small one's hash doesn't match. */
        private fun stagedFiles(
            staging: File, m: BackupManifest, whole: Boolean, parts: Set<BackupPart>, split: Boolean, reused: Set<String> = emptySet(),
        ): List<String>? {
            val integrity = if (m.integrity == 1) {
                runCatching { InnerTube.json.decodeFromString(BackupIntegrity.serializer(), File(staging, INTEGRITY).readText()) }.getOrNull()
                    ?: return null
            } else null
            val names = LinkedHashSet<String>()
            val rels = mutableListOf<String>()
            staging.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(staging).invariantSeparatorsPath
                if (rel == MANIFEST || rel == INTEGRITY || rel == COMPLETE || rel == REUSED || rel == APPLYING || rel == "cleared") return@forEach
                names += rel
                // A backup made before this version's part map may carry files it now keeps off a phone (the settings
                // store, crash and diagnostic logs, migration marks): those are skipped, not a reason to refuse the
                // whole restore (1.1.1: a 1.8.5-archaic backup holds files/datastore). Anything else is refused.
                if (!entryAllowed(rel, whole, parts, split)) {
                    if (entryNeverTravels(rel)) return@forEach
                    return null
                }
                if (f.length() > entryLimit(rel)) return null
                // Settings are values read above, not a file put among this phone's own (it's a transfer file).
                if (rel != SETTINGS_ENTRY) rels += rel
            }
            // Files kept as this phone had them are the backup's too: its list must still name every one.
            names += reused
            if (integrity != null) {
                if (integrity.version > 1 || integrity.entries.keys != names) return null
                // The whole list is checked here; a file's own bytes were hashed when the backup was unpacked. Only
                // the small state read right after the restart is read again: hashing a library's covers at launch is
                // what ANR'd starts (see [VERIFY_AT_START]).
                for ((name, hash) in integrity.entries) {
                    if (name !in VERIFY_AT_START) continue
                    val file = File(staging, name)
                    if (file.length() > VERIFY_AT_START_MAX) continue
                    if (!hash.equals(sha256(file), true)) return null
                }
            }
            return rels
        }

        /** What the backup replaces: this phone's own copies, kept in [OLD] until everything is in. */
        private fun oldPaths(
            data: File, files: File, m: BackupManifest, whole: Boolean, parts: Set<BackupPart>, staged: List<String>, split: Boolean,
            desktopMade: Boolean = false,
        ): List<String> {
            val old = mutableListOf<String>()
            // Since Scan results went apart, only a database the backup brings replaces this phone's (before, History did).
            // A desktop-made backup never brings phone-only database files unless it staged them: keep this phone's then.
            val mainDb = if (desktopMade) staged.any { it.startsWith("databases/$DB") }
                else if (split) staged.any { it.startsWith("databases/$DB") } else BackupPart.HISTORY in parts
            // The duplicates' database is replaced only when the backup brings one, and then with its log files too: a
            // log of this phone's left beside another database's file isn't that file's.
            val dedupDb = staged.any { it.startsWith("databases/$DEDUP_DB") }
            val exoDb = if (desktopMade) staged.any { it.startsWith("databases/$EXO_DB") } else BackupPart.DOWNLOADS in parts
            File(data, "databases").listFiles()?.forEach {
                if ((mainDb && it.name.startsWith(DB)) || (dedupDb && it.name.startsWith(DEDUP_DB)) ||
                    (exoDb && it.name.startsWith(EXO_DB))
                ) old += "databases/${it.name}"
            }
            if (desktopMade) {
                // A desktop backup carries none of the phone's own downloads, Canvas, enhancement, queue, Blends,
                // artwork, lyrics-enhance or scan_files files (nor the phone-only prefs absent from it): replace only the
                // exact entries the backup actually staged, leaving every other phone-only file and preference in place.
                staged.forEach { rel ->
                    if ((rel.startsWith("shared_prefs/") || rel.startsWith("files/")) && File(data, rel).exists()) old += rel
                }
            } else {
                File(data, "shared_prefs").listFiles()?.forEach {
                    val part = prefsPart(prefsName(it), split)
                    // A prefs file this version never restores stays this phone's (1.1.1: 1.8.5's lastfm and crashlog).
                    if (part != null && (whole || part in parts)) old += "shared_prefs/${it.name}"
                }
            }
            // A backup from before 1.7.8 brings the settings store's own file; a newer one, its values. Only move it
            // when the backup actually holds one: a whole backup that doesn't mustn't leave this phone without its store.
            if (whole && staged.any { it == "datastore" || it.startsWith("datastore/") } && File(data, "datastore").exists()) old += "datastore"
            if (whole && staged.any { it == "files/datastore" || it.startsWith("files/datastore/") }) old += "files/datastore"
            if (!desktopMade) {
                files.listFiles()?.forEach { f ->
                    if (f.name == STAGING) return@forEach
                    val part = filePart(f.name)
                    // Never-travel files (logs, caches, the settings store) are not the backup's to replace.
                    if (part == null) return@forEach
                    if (whole) { if (part != BackupPart.VOCAL_STEMS && (m.withDownloads || part != BackupPart.DOWNLOADS)) old += "files/${f.name}" }
                    else if (part in parts) old += "files/${f.name}"
                }
            }
            return old
        }

        /**
         * Database [db] for a restore of History or Scan results alone ([historyFromBackup] says which): the backup's copy
         * holds only that part's rows, so the other part's are this phone's, put together in the staging before anything
         * is moved. History: the backup's database with this phone's scan results in it. Scan results: this phone's
         * database with the backup's scan results in place of its own. [staged] then names the one file that replaces it.
         * A phone without the database simply takes the backup's (there's nothing of its own to keep).
         */
        private fun mergeDb(data: File, staging: File, db: String, historyFromBackup: Boolean, staged: MutableList<String>) {
            val backup = File(staging, "databases/$db")
            if (!backup.isFile) return
            // The backup's copy as one file (a log beside it, from an older writer, is folded in).
            if (File(backup.path + "-wal").isFile || File(backup.path + "-journal").isFile) {
                BackupScans.settle(backup)
            }
            val phoneMain = File(data, "databases/$db")
            val skipPhoneMerge = historyFromBackup && (!phoneMain.isFile || (!File(phoneMain.path + "-wal").isFile && !BackupScans.hasAnyRows(phoneMain, BackupScans.tablesOf(db))))
            if (!skipPhoneMerge) {
                val scratch = File(staging, ".merge")
                try {
                    val phone = BackupScans.copyOf(File(data, "databases"), db, scratch)
                    if (phone != null) {
                        val tables = BackupScans.tablesOf(db)
                        if (historyFromBackup) {
                            BackupScans.copyRows(into = backup, from = phone, tables = tables, strict = true)
                        } else {
                            BackupScans.copyRows(into = phone, from = backup, tables = tables, strict = true)
                            backup.delete()
                            if (!phone.renameTo(backup)) { phone.copyTo(backup, overwrite = true); phone.delete() }
                        }
                    }
                } finally {
                    scratch.deleteRecursively()
                }
            }
            // The merged file is checked too before anything is moved in.
            if (!BackupScans.isHealthy(backup)) error(tr(R.string.that_file_isn_t_a_prism_2))
            // One file now: no log of the backup's goes in beside it.
            staged.removeAll { it.startsWith("databases/$db") && it != "databases/$db" }
            if ("databases/$db" !in staged) staged += "databases/$db"
        }

        private fun moveOldAside(data: File, old: List<String>) {
            for (rel in old) {
                val src = File(data, rel)
                if (!src.exists()) continue
                val dst = File(data, "$OLD/$rel")
                dst.parentFile?.mkdirs()
                dst.deleteRecursively()
                // Same filesystem, so this is a rename; a copy would leave half a file if it were cut short, and the
                // rollback would then put that half in place of the whole.
                if (!src.renameTo(dst)) error(tr(R.string.that_file_isn_t_a_prism_2))
            }
        }

        private fun moveIn(data: File, staging: File, staged: List<String>) {
            for (rel in staged) {
                val src = File(staging, rel)
                if (!src.isFile) continue
                val dst = File(data, rel)
                dst.parentFile?.mkdirs()
                if (dst.exists()) dst.deleteRecursively()
                if (!src.renameTo(dst)) { src.copyTo(dst, overwrite = true); src.delete() }
            }
        }

        /**
         * This phone's own files the backup holds unchanged ([REUSED]), from where [moveOldAside] put them back into
         * place (a rename: no second copy). One still in place was never moved aside, and is the same file already.
         */
        private fun putReusedBack(data: File, reused: Map<String, Long>) {
            for ((rel, size) in reused) {
                val saved = File(data, "$OLD/$rel")
                val dst = File(data, rel)
                if (!saved.exists()) {
                    if (dst.isFile && dst.length() == size) continue
                    error(tr(R.string.that_file_isn_t_a_prism_2))
                }
                if (!saved.isFile || saved.length() != size || dst.exists()) error(tr(R.string.that_file_isn_t_a_prism_2))
                dst.parentFile?.mkdirs()
                if (!saved.renameTo(dst)) error(tr(R.string.that_file_isn_t_a_prism_2))
            }
        }

        /** Puts back what [JOURNAL] says was moved, then forgets it. Safe to run again after being cut short itself. */
        private fun rollBack(data: File) {
            val journal = runCatching { InnerTube.json.decodeFromString(RestoreJournal.serializer(), File(data, JOURNAL).readText()) }.getOrNull()
            if (journal != null) {
                // This phone's own files that went back in place from the moved-aside copy go back there first, so
                // putting the copy back below brings them along rather than losing them with the backup's files.
                for (rel in journal.reused.asReversed()) {
                    if (journal.old.none { rel == it || rel.startsWith("$it/") }) continue
                    val here = File(data, rel)
                    val saved = File(data, "$OLD/$rel")
                    if (!here.isFile || saved.exists()) continue
                    saved.parentFile?.mkdirs()
                    if (!here.renameTo(saved)) runCatching { here.copyTo(saved); here.delete() }
                }
                // Out with anything the backup put in, then this phone's own back. A file that was never moved aside
                // (the rename failed) is still this phone's, so it isn't taken away.
                for (rel in journal.new.asReversed()) {
                    if (rel in journal.old && !File(data, "$OLD/$rel").exists()) continue
                    File(data, rel).deleteRecursively()
                }
                for (rel in journal.old.asReversed()) restoreSaved(data, rel)
            } else {
                // The journal itself is unreadable: put every saved file back, without taking anything away.
                File(data, OLD).walkTopDown().filter { it.isFile }.forEach { f ->
                    restoreSaved(data, f.relativeTo(File(data, OLD)).invariantSeparatorsPath)
                }
            }
            File(data, OLD).deleteRecursively()
            File(data, JOURNAL).delete()
            File(data, APPLIED).delete()
        }

        private fun restoreSaved(data: File, rel: String) {
            val saved = File(data, "$OLD/$rel")
            if (!saved.exists()) return
            val target = File(data, rel)
            if (saved.renameTo(target)) return
            // A copy is made beside the target first: the old file is only taken away once the whole copy is there.
            val temp = File(target.parentFile, ".${target.name}.restoring")
            temp.deleteRecursively()
            saved.copyRecursively(temp, overwrite = true)
            target.deleteRecursively()
            if (!temp.renameTo(target)) { temp.copyTo(target, overwrite = true); temp.deleteRecursively() }
            saved.deleteRecursively()
        }

        /** After a restart: finishes an apply that committed but was cut short, or puts back one that wasn't. */
        private fun settleInterrupted(data: File, files: File) {
            val journal = File(data, JOURNAL)
            if (!journal.exists()) {
                File(data, OLD).deleteRecursively()
                File(data, APPLIED).delete()
                return
            }
            if (!File(data, APPLIED).exists()) rollBack(data) else {
                File(data, OLD).deleteRecursively()
                journal.delete()
                File(data, APPLIED).delete()
            }
            File(files, STAGING).deleteRecursively()
        }

        private fun writeAtomically(target: File, text: String) {
            val temp = File(target.parentFile, "${target.name}.tmp")
            temp.writeText(text)
            // A journal that made it to disk before the first move is what makes the moves safe.
            runCatching { java.io.FileOutputStream(temp, true).use { it.fd.sync() } }
            if (!temp.renameTo(target)) { temp.copyTo(target, overwrite = true); temp.delete() }
        }
    }
}

/** [inner], telling [read] how many bytes have come through it in all after each read. */
private class CountingInput(inner: InputStream, private val read: (Long) -> Unit) : java.io.FilterInputStream(inner) {
    private var count = 0L

    override fun read(): Int = super.read().also { if (it >= 0) { count++; read(count) } }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) { count += it; read(count) } }

    override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) { count += it; read(count) } }
}

/**
 * The videos' matches as a JSON array, written a page at a time from [page] (given an offset and [Backup.VIDEO_PAGE]):
 * one row's text is in memory as it goes, never the table's. It reads exactly as the whole-table encoding did, so older
 * and newer backups are the same format.
 */
internal suspend fun writeVideoSongsJson(out: OutputStream, page: suspend (offset: Int, limit: Int) -> List<VideoSongEntity>) {
    out.write('['.code)
    var first = true
    var offset = 0
    while (true) {
        val rows = page(offset, Backup.VIDEO_PAGE)
        if (rows.isEmpty()) break
        for (row in rows) {
            if (!first) out.write(','.code)
            first = false
            out.write(InnerTube.json.encodeToString(VideoSongEntity.serializer(), row).toByteArray())
        }
        offset += rows.size
        if (rows.size < Backup.VIDEO_PAGE) break
    }
    out.write(']'.code)
}
