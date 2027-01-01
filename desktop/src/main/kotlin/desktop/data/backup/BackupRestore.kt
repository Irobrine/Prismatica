package desktop.data.backup

import androidx.datastore.preferences.SecretKeys
import androidx.datastore.preferences.core.PreferencesSerializer
import com.prism.music.R
import com.prism.music.data.BackupCrypto
import com.prism.music.data.TransferEntry
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.prefs.BackupValue
import com.prism.music.tr
import desktop.data.DesktopDatabase
import desktop.data.NotADatabaseException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * Restoring a backup (the phone's or the desktop's own, [DesktopBackup]) on this computer, the phone's way: the backup
 * is checked and unpacked first, then put in place at the next start ([PendingRestore]), before anything opens the
 * files it replaces. Only the parts it holds are replaced; the rest stay as they are.
 *
 * [stage] never touches the live data: it reads every entry it takes in full (so a damaged or cut-short zip is refused
 * before anything is written), unpacks into a folder of its own, gets the database ready (migrated and checked on a
 * copy), and only once all of that worked renames the folder to [PENDING], which is what the next start looks for.
 * Password-sealed phone backups ([BackupCrypto]) are opened with the listener's password; a backup from a newer Prism
 * is refused.
 */
object BackupRestore {
    /** A restore checked and ready, put in place at the next start. */
    const val PENDING = "restore_pending"
    private const val INCOMING = "restore_pending.incoming"
    const val STAGED_MANIFEST = "restore.json"
    private const val INTEGRITY = "prism-integrity.json"

    /** How much may be taken out of a backup. */
    data class Limits(
        val manifest: Long = 32L shl 20,
        val settings: Long = 16L shl 20,
        val database: Long = 4L shl 30,
        val wal: Long = 1L shl 30,
        val file: Long = 512L shl 20,
        // A backup with the phone's downloaded audio can be tens of gigabytes.
        val total: Long = 64L shl 30,
    )

    /** What a staged restore holds ([PendingRestore] reads it). */
    @Serializable
    data class Staged(
        val parts: List<String>,
        /** Made on this computer (the desktop's own copies are in it), not a phone. */
        val desktopMade: Boolean,
        /** The backup holds a database (Listening history and/or Scan results): it is `db/prism.db`, ready. */
        val database: Boolean,
        /** The backup holds the sign-in's part: `settings.json`'s account values put the sign-in in place (or none: signed out). */
        val accounts: Boolean,
        val createdAt: Long = 0,
        val versionName: String = "",
        /** The backup's manifest says Scan results is a part of its own (so History and Scan results databases merge). */
        val splitScans: Boolean = false,
    ) {
        val partSet: Set<BackupPart> get() = parts.mapNotNull { n -> BackupPart.entries.firstOrNull { it.name == n } }.toSet()
    }

    @Serializable
    private data class Integrity(
        val version: Int = 1,
        val entries: Map<String, String> = emptyMap(),
        val manifest: String = "",
    )

    private data class ReadManifest(val manifest: PhoneBackup.Manifest, val parts: Set<BackupPart>, val hash: String)

    /** Whether [zip] is a password-protected phone backup (its first bytes say so). */
    fun isEncrypted(zip: File): Boolean = PhoneBackup.isEncrypted(zip)

    /** The parts the backup at [zip] holds that this computer restores; throws when it isn't one. */
    fun partsOf(zip: File, password: CharArray? = null): Set<BackupPart> {
        val temp = if (isEncrypted(zip)) Files.createTempFile("prism-backup-", ".zip").toFile() else null
        try {
            val plain = temp?.let { PhoneBackup.decrypt(zip, it, password) } ?: zip
            val z = try {
                ZipFile(plain)
            } catch (e: IOException) {
                throw refused(e)
            }
            return z.use { readManifest(it, Limits()).parts }
        } finally {
            temp?.delete()
        }
    }

    /** Stages [zip] with a password (the phone's sealed backups). */
    fun stage(zip: File, dataDir: File, password: CharArray?): Staged = stage(zip, dataDir, Limits(), password)

    /**
     * Checks [zip] and stages it in [dataDir] for the next start. Throws [PhoneBackupException] in the listener's words
     * when it isn't a backup Prism can restore (not one, from a newer Prism, damaged, wrong password); nothing of the
     * live data is changed either way. A restore staged before and not yet put in place is replaced.
     */
    fun stage(zip: File, dataDir: File, limits: Limits = Limits(), password: CharArray? = null): Staged {
        val incoming = File(dataDir, INCOMING)
        incoming.deleteRecursively()
        try {
            val plain = if (isEncrypted(zip)) {
                val temp = File(dataDir, "restore_decrypt.tmp")
                try {
                    PhoneBackup.decrypt(zip, temp, password)
                } catch (e: Throwable) {
                    temp.delete()
                    throw e
                }
            } else zip
            try {
                val staged = unpack(plain, incoming, limits)
                val pending = File(dataDir, PENDING)
                pending.deleteRecursively()
                if (pending.exists()) throw IOException("couldn't clear the restore waiting before")
                Files.move(incoming.toPath(), pending.toPath(), StandardCopyOption.ATOMIC_MOVE)
                return staged
            } finally {
                if (plain !== zip) plain.delete()
            }
        } catch (e: Throwable) {
            incoming.deleteRecursively()
            throw e
        }
    }

    /**
     * Stages a USB transfer from the desktop's synced cache ([entriesDir] and [manifestFile]): the entries [entries]
     * are the phone's current ones (already unpacked from its transfer bundles), and the cache's `prism-backup.json` is
     * the backup manifest. Same validation and staging as [stage], without building a zip of the whole cache again.
     * The sign-in part is never restored from a USB transfer, even if a manifest named it.
     */
    fun stageTransfer(
        entriesDir: File,
        manifestFile: File,
        entries: List<TransferEntry>,
        dataDir: File,
        limits: Limits = Limits(),
    ): Staged {
        val incoming = File(dataDir, INCOMING)
        incoming.deleteRecursively()
        try {
            if (!manifestFile.isFile || manifestFile.length() > limits.manifest) throw refused()
            val read = readManifestText(manifestFile.readText(), limits)
            val manifest = read.manifest
            if (manifest.integrity != 0) throw refused()
            val split = manifest.scans >= 1
            // Logins are never part of a computer transfer: drop Accounts even if an older or odd manifest names it.
            val parts = read.parts - BackupPart.ACCOUNTS
            // The synced cache is already unpacked: build reads it in place, so the whole library and its
            // downloads are not copied a second time just to be checked and staged.
            val sourceDir = entriesDir
            var total = 0L
            val names = HashSet<String>()
            for (e in entries) {
                if (!safeName(e.name) || !takes(e.name, parts, split)) continue
                if (!names.add(e.name)) throw refused()
                val src = File(sourceDir, e.name)
                if (!src.isFile) throw refused()
                val max = when (e.name) {
                    PhoneBackup.SETTINGS_ENTRY -> limits.settings
                    PhoneBackup.DB_ENTRY, PhoneBackup.DEDUP_DB_ENTRY -> limits.database
                    PhoneBackup.WAL_ENTRY, PhoneBackup.DEDUP_WAL_ENTRY,
                    PhoneBackup.JOURNAL_ENTRY, PhoneBackup.DEDUP_JOURNAL_ENTRY -> limits.wal
                    PhoneDownloads.EXO_DB -> limits.database
                    PhoneDownloads.EXO_DB_WAL, PhoneDownloads.EXO_DB_JOURNAL -> limits.wal
                    else -> limits.file
                }
                if (src.length() > max) throw refused()
                if (e.size >= 0 && src.length() != e.size) throw refused()
                total += src.length()
                if (total > limits.total) throw refused()
            }
            val staged = Staged(
                parts = BackupPart.entries.filter { it in parts }.map { it.name },
                desktopMade = false,
                database = (BackupPart.HISTORY in parts || BackupPart.SCANS in parts) && File(sourceDir, PhoneBackup.DB_ENTRY).isFile,
                accounts = false,
                createdAt = manifest.createdAt, versionName = manifest.versionName.take(40),
                splitScans = split,
            )
            build(sourceDir, incoming, staged, manifest.downloads)
            File(incoming, STAGED_MANIFEST).writeText(JSON.encodeToString(Staged.serializer(), staged))
            val pending = File(dataDir, PENDING)
            pending.deleteRecursively()
            if (pending.exists()) throw IOException("couldn't clear the restore waiting before")
            Files.move(incoming.toPath(), pending.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return staged
        } catch (e: Throwable) {
            incoming.deleteRecursively()
            throw e
        }
    }

    /** Whether a restore is waiting for the next start. */
    fun isPending(dataDir: File): Boolean = File(File(dataDir, PENDING), STAGED_MANIFEST).isFile

    private fun unpack(zip: File, into: File, limits: Limits): Staged {
        val zf = try {
            ZipFile(zip)
        } catch (e: ZipException) {
            throw PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), e)
        } catch (e: IOException) {
            throw PhoneBackupException(tr(R.string.couldn_t_open_that_file), e)
        }
        zf.use { z ->
            val read = readManifest(z, limits)
            val manifest = read.manifest
            val holds = read.parts
            val parts = holds
            val split = manifest.scans >= 1
            val desktopMade = manifest.app == DesktopBackup.APP
            if (manifest.integrity > 1) throw refused()
            // What's taken, by name; anything else in the zip is passed over unread (the phone does the same).
            val taken = z.entries().asSequence().filter { !it.isDirectory && takes(it.name, parts, split, manifest.parts == null) }.toList()
            val names = taken.map { it.name }
            if (names.size != names.toSet().size) throw refused()
            val zipDir = File(into, "zip").apply { mkdirs() }
            var total = 0L
            for (e in taken) {
                val max = when (e.name) {
                    PhoneBackup.SETTINGS_ENTRY -> limits.settings
                    PhoneBackup.DB_ENTRY, PhoneBackup.DEDUP_DB_ENTRY -> limits.database
                    PhoneBackup.WAL_ENTRY, PhoneBackup.DEDUP_WAL_ENTRY,
                    PhoneBackup.JOURNAL_ENTRY, PhoneBackup.DEDUP_JOURNAL_ENTRY -> limits.wal
                    PhoneDownloads.EXO_DB -> limits.database
                    PhoneDownloads.EXO_DB_WAL, PhoneDownloads.EXO_DB_JOURNAL -> limits.wal
                    else -> limits.file
                }
                val target = safeFile(zipDir, e.name) ?: continue
                target.parentFile.mkdirs()
                total += z.unpack(e, target, max, limits.total - total)
            }
            // The trailing integrity list (1.9.x phone backups): the manifest and every entry taken must match it.
            if (manifest.integrity == 1) {
                val entry = z.getEntry(INTEGRITY)?.takeIf { !it.isDirectory && it.name == INTEGRITY }
                    ?: throw refused()
                val text = java.io.ByteArrayOutputStream().also { out -> z.entryStream(entry).use { copyLimited(it, out, limits.manifest) } }
                    .toString(Charsets.UTF_8)
                val integrity = runCatching { JSON.decodeFromString(Integrity.serializer(), text) }.getOrElse { throw refused(it) }
                if (integrity.version > 1 || !integrity.manifest.equals(read.hash, true)) throw refused()
                for ((name, hash) in integrity.entries) {
                    val f = safeFile(zipDir, name)
                    if (f != null && f.isFile) {
                        if (!hash.equals(sha256(f), true)) throw refused()
                    } else if (name in names) {
                        throw refused()
                    }
                }
                for (n in names) if (n !in integrity.entries) throw refused()
            }
            val staged = Staged(
                parts = BackupPart.entries.filter { it in parts }.map { it.name },
                desktopMade = desktopMade,
                database = (BackupPart.HISTORY in parts || BackupPart.SCANS in parts) && File(zipDir, PhoneBackup.DB_ENTRY).isFile,
                // A whole pre-1.7.8 backup carrying only the settings store has no sign-in values to take: keep this
                // computer's sign-in rather than reading it as "signed out".
                accounts = BackupPart.ACCOUNTS in parts && File(zipDir, PhoneBackup.SETTINGS_ENTRY).isFile,
                createdAt = manifest.createdAt, versionName = manifest.versionName.take(40),
                splitScans = split,
            )
            build(zipDir, into, staged, manifest.downloads)
            zipDir.deleteRecursively()
            File(into, STAGED_MANIFEST).writeText(JSON.encodeToString(Staged.serializer(), staged))
            return staged
        }
    }

    /**
     * The staged restore, from the unpacked [zipDir], in [into]: `settings.json` (checked), `db/prism.db` (migrated to
     * this version and checked), `library/` (tags, transitions, Blends, video matches), `prefs/<folder>/<name>.json`
     * (the desktop's preference files of the parts), `live/` (phone files the desktop keeps itself: its playlists,
     * waves, lyrics, Rewinds, Sing's stems, looks, fonts, backdrops, offline pages, covers and loudness), `downloads/`
     * and `downloads_import.json` (the phone's finished downloads copied out of its Media3 cache for the desktop's
     * download store), `own/` (the desktop's own files) and `phone/` (what the desktop keeps for the phone).
     */
    private fun build(zipDir: File, into: File, staged: Staged, manifestDownloads: List<com.prism.music.data.model.Song>) {
        val parts = staged.partSet
        val split = staged.splitScans
        val settingsEntry = File(zipDir, PhoneBackup.SETTINGS_ENTRY).takeIf { it.isFile }
        if (settingsEntry != null) {
            runCatching { JSON.decodeFromString(VALUES, settingsEntry.readText()) }.getOrElse { throw refused(it) }
            settingsEntry.copyTo(File(into, PhoneBackup.SETTINGS_ENTRY))
        } else if (BackupPart.SETTINGS in parts) {
            // A whole backup from before 1.7.8 may carry only the settings store's protobuf. Read its non-secret
            // values as the phone's settings.json so a legacy backup restores its settings on the computer too.
            stageLegacySettings(zipDir, into)
        }
        if (staged.database) {
            val dir = File(into, "db").apply { mkdirs() }
            val db = File(dir, "prism.db")
            File(zipDir, PhoneBackup.DB_ENTRY).copyTo(db)
            File(zipDir, PhoneBackup.WAL_ENTRY).takeIf { it.isFile }?.copyTo(DesktopDatabase.sidecar(db, "-wal"))
            File(zipDir, PhoneBackup.JOURNAL_ENTRY).takeIf { it.isFile }?.copyTo(DesktopDatabase.sidecar(db, "-journal"))
            prepareDatabase(db, dir)
        }
        // The duplicate songs database (the phone's phone part split its tables like ours); kept beside prism.db,
        // folded and checked here so a torn, damaged or newer one refuses the restore before anything live changes.
        File(zipDir, PhoneBackup.DEDUP_DB_ENTRY).takeIf { it.isFile }?.let { src ->
            val dir = File(into, "db").apply { mkdirs() }
            val dst = File(dir, "prism_dedup.db")
            val wal = File(zipDir, PhoneBackup.DEDUP_WAL_ENTRY).takeIf { it.isFile }
            val journal = File(zipDir, PhoneBackup.DEDUP_JOURNAL_ENTRY).takeIf { it.isFile }
            try {
                DedupBackup.prepareFrom(src, wal, dst, journal)
            } catch (e: DedupDatabaseTooNewException) {
                throw PhoneBackupException(tr(R.string.that_backup_is_from_a_newer), e)
            } catch (e: InvalidDedupDatabaseException) {
                throw refused(e)
            } catch (e: IOException) {
                throw refused(e)
            }
        }
        if (BackupPart.LIBRARY in parts) {
            val lib = File(into, "library").apply { mkdirs() }
            File(zipDir, BackupLibrary.TAGS_ENTRY).takeIf { it.isFile }?.let { f ->
                runCatching { BackupLibrary.tags(f.readText()) }.getOrElse { throw refused(it) }
                f.copyTo(File(lib, "tags.json"))
            }
            File(zipDir, BackupLibrary.TRANSITIONS_ENTRY).takeIf { it.isFile }?.let { f ->
                runCatching { BackupLibrary.transitions(f.readText()) }.getOrElse { throw refused(it) }
                f.copyTo(File(lib, "transitions.json"))
            }
            File(zipDir, BackupLibrary.BLENDS_ENTRY).takeIf { it.isFile }?.let { f ->
                runCatching { BackupLibrary.blends(f.readText()) }.getOrElse { throw refused(it) }
                f.copyTo(File(lib, "blends.json"))
            }
            File(zipDir, BackupLibrary.VIDEO_SONGS_ENTRY).takeIf { it.isFile }?.let { f ->
                runCatching { BackupLibrary.videoSongs(f.readText()) }.getOrElse { throw refused(it) }
                f.copyTo(File(lib, "video_songs.json"))
            }
            File(zipDir, BackupLibrary.VOCAB_BOOKMARKS_ENTRY).takeIf { it.isFile }?.let { f ->
                runCatching { BackupLibrary.vocabBookmarks(f.readText()) }.getOrElse { throw refused(it) }
                f.copyTo(File(lib, "vocab_bookmarks.json"))
            }
            File(zipDir, BackupLibrary.CANVAS_CLIPS_ENTRY).takeIf { it.isFile }?.let { f ->
                runCatching { BackupLibrary.canvasClips(f.readText()) }.getOrElse { throw refused(it) }
                f.copyTo(File(lib, "canvas_clips.json"))
            }
        }
        // The desktop's preference files: its own copies when the backup was made here, else read from the phone's.
        val prefs = File(into, "prefs")
        val fromDesktop = HashSet<String>()
        File(zipDir, DesktopBackup.DESKTOP).takeIf { it.isDirectory }?.let { d ->
            for (dir in DesktopParts.PREFS_DIRS) File(d, dir).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".json") }.forEach { f ->
                val name = f.name.removeSuffix(".json")
                if (!DesktopBackup.isPrefFile(dir, name)) return@forEach
                if (PhoneParts.prefsPart(name, split) !in parts) return@forEach
                runCatching { JSON.decodeFromString(VALUES, f.readText()) }.getOrElse { throw refused(it) }
                File(prefs, "$dir/${f.name}").also { it.parentFile.mkdirs(); f.copyTo(it) }
                fromDesktop += name
            }
        }
        val liveMarker: Set<String> = if (staged.desktopMade) {
            File(zipDir, "${DesktopBackup.DESKTOP}/live.json").takeIf { it.isFile }?.let { f ->
                runCatching { JSON.decodeFromString(ListSerializer(String.serializer()), f.readText()) }.getOrNull()
            }.orEmpty().toSet()
        } else emptySet()
        val sharedPrefs = File(zipDir, PhoneParts.SHARED_PREFS.removeSuffix("/"))
        sharedPrefs.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".xml") }.forEach { f ->
            val name = f.name.removeSuffix(".xml")
            val part = PhoneParts.partOf("shared_prefs/${f.name}", split)
            if (part !in parts) return@forEach
            if (name == "playlist_covers") {
                // A desktop-made backup's covers come from its own desktop/covers folder (restored above as own/).
                if (!staged.desktopMade) stageCovers(zipDir, into, f)
                return@forEach
            }
            val values = runCatching { f.inputStream().use { AndroidPrefs.read(it) } }.getOrElse { throw refused(it) }
            val home = DesktopParts.PREFS_HOME[name]
            if (home == null) {
                // Not one the desktop keeps itself: kept as it came, for the phone.
                File(into, "phone/${PhoneParts.SHARED_PREFS}${f.name}").also { it.parentFile.mkdirs(); f.copyTo(it) }
            } else if (name !in fromDesktop) {
                File(prefs, "$home/$name.json").also { it.parentFile.mkdirs(); it.writeText(JSON.encodeToString(VALUES, AndroidPrefs.toDesktop(values))) }
            }
        }
        // The phone's loudness figures, as the desktop's own loudness file (YouTube's and the measured ones).
        if (!staged.desktopMade) stageLoudness(zipDir, into, split)
        // The phone's finished downloads: their audio is copied out of Media3's cache for the desktop's own download
        // store; partial/failed downloads and the phone's video side parts are left out.
        if (BackupPart.DOWNLOADS in parts && !staged.desktopMade) PhoneDownloads.stage(zipDir, into, manifestDownloads)
        // The phone's files: compatible ones go to where the desktop keeps them (live/) as well as being kept for the
        // phone; the library's tags/transitions/Blends/video matches went into the database above.
        val files = File(zipDir, PhoneParts.FILES_DIR.removeSuffix("/"))
        if (files.isDirectory) files.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = PhoneParts.FILES_DIR + f.relativeTo(files).invariantSeparatorsPath
            if (rel == BackupLibrary.TAGS_ENTRY || rel == BackupLibrary.TRANSITIONS_ENTRY ||
                rel == BackupLibrary.BLENDS_ENTRY || rel == BackupLibrary.VIDEO_SONGS_ENTRY ||
                rel == BackupLibrary.VOCAB_BOOKMARKS_ENTRY || rel == BackupLibrary.CANVAS_CLIPS_ENTRY
            ) return@forEach
            if (rel == "files/datastore/prism_settings.preferences_pb" || rel == "files/datastore") return@forEach
            val live = liveTarget(rel)
            val putLive = live != null && (!staged.desktopMade || rel in liveMarker)
            val ownHandled = rel.startsWith("files/backdrops/") || rel.startsWith("files/covers/") ||
                rel == "files/backdrops" || rel == "files/covers"
            if (staged.desktopMade && ownHandled) return@forEach // the desktop's own folder (own/) restores these
            // A desktop-made backup's imports/ and soundproof/ also live in own/; its kept phone copies (not marked
            // live) still stay under phone/ for the phone.
            val ownAlsoLive = rel == "files/imports" || rel.startsWith("files/imports/") ||
                rel == "files/soundproof" || rel.startsWith("files/soundproof/")
            if (staged.desktopMade && ownAlsoLive && putLive) return@forEach
            if (putLive) stageLiveFile(into, live!!, f)
            if (rel.startsWith("files/stems/")) return@forEach // the stems live in sing/stems; no second copy
            // The Prism Account travels in the live account folder; never a second phone copy. (A desktop-made
            // backup restores its own copy from own/account, so its files/account is only for the phone.)
            if (rel == "files/account" || rel.startsWith("files/account/")) return@forEach
            // A desktop-made backup restores the live copies into live/, not into a kept phone copy (unless the live
            // marker says this entry wasn't one of them, as in older backups that kept it only under phone/).
            if (staged.desktopMade && putLive) return@forEach
            // Downloads files (raw phone cache, saved canvas, enhanced audio) and scan_files.json have no desktop live
            // target: they stay under phone/ for a phone round trip (Downloads audio is also imported separately).
            File(into, "phone/$rel").also { it.parentFile.mkdirs(); f.copyTo(it) }
        }
        // The desktop's own files (screen-background photos, its equalizer's headphone list, songs' loudness).
        if (staged.desktopMade) for ((name, p) in DesktopParts.OWN) {
            if (p !in parts) continue
            val from = File(zipDir, "${DesktopBackup.DESKTOP}/$name")
            if (from.exists()) {
                val dest = File(into, "own/$name")
                dest.parentFile?.mkdirs()
                from.copyRecursively(dest)
            }
        }
    }

    /**
     * A pre-1.7.8 whole backup carried the settings store's own protobuf (never its sign-in here): its non-secret
     * preferences become a staged `settings.json`, tagged as the phone does; false when the backup has no such file.
     */
    private fun stageLegacySettings(zipDir: File, into: File): Boolean {
        val source = listOf(
            File(zipDir, "files/datastore/prism_settings.preferences_pb"),
            File(zipDir, "datastore/prism_settings.preferences_pb"),
        ).firstOrNull { it.isFile } ?: return false
        val prefs = try {
            source.inputStream().source().buffer().use { buffered ->
                runBlocking { PreferencesSerializer.readFrom(buffered) }
            }
        } catch (e: Throwable) {
            throw refused(e)
        }
        val values = LinkedHashMap<String, String>()
        for ((key, value) in prefs.asMap()) {
            if (key.name in SecretKeys.NAMES) continue
            BackupValue.tag(value)?.let { values[key.name] = it }
        }
        File(into, PhoneBackup.SETTINGS_ENTRY).writeText(JSON.encodeToString(VALUES, values))
        return true
    }

    /** Where a phone backup's `files/...` entry lands in the desktop's data folder, or null when it stays phone-only. */
    private fun liveTarget(rel: String): String? {
        if (rel == "files/library/prism.json") return "library/prism.json"
        if (rel.startsWith("files/covers/")) return "covers/" + rel.removePrefix("files/covers/")
        for ((prefix, dest) in DesktopParts.PHONE_LIVE) {
            if (rel == prefix) return dest
            if (rel.startsWith("$prefix/")) return "$dest/" + rel.removePrefix("$prefix/")
        }
        return null
    }

    private fun stageLive(into: File, rel: String, bytes: ByteArray) {
        if (!BackupRestore.safeName(rel)) return
        val target = File(File(into, "live"), rel)
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
    }

    /** Copies a phone file into the staged live folder without loading a whole stem or download into memory. */
    private fun stageLiveFile(into: File, rel: String, src: File) {
        if (!BackupRestore.safeName(rel)) return
        val target = File(File(into, "live"), rel)
        target.parentFile?.mkdirs()
        Files.copy(src.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** The phone's picked covers (playlist_covers.xml + files/covers) as the desktop's OwnCovers folder. */
    private fun stageCovers(zipDir: File, into: File, xml: File) {
        val values = runCatching { xml.inputStream().use { AndroidPrefs.read(it) } }.getOrElse { throw refused(it) }
        val covers = LinkedHashMap<String, String>()
        val srcDir = File(zipDir, "files/covers")
        for ((key, v) in values) {
            if (v.kind != AndroidPrefs.Kind.STRING) continue
            val value = v.text
            when {
                value.startsWith("http://") || value.startsWith("https://") -> covers[key] = value
                else -> {
                    val name = runCatching { java.net.URI(value).path }.getOrNull()?.substringAfterLast('/')
                        ?: value.substringAfterLast('/')
                    if (name.isBlank() || name.contains('/') || name.contains('\\') || name == ".." || name == ".") continue
                    val src = File(srcDir, name)
                    if (!src.isFile) continue
                    stageLive(into, "covers/$name", src.readBytes())
                    covers[key] = "own:$name"
                }
            }
        }
        stageLive(into, "covers/covers.json", JSON.encodeToString(VALUES, covers).toByteArray())
    }

    /** The phone's loudness prefs (loudness, song_loudness, song_peak) as the desktop's loudness.properties. */
    private fun stageLoudness(zipDir: File, into: File, split: Boolean) {
        val dir = File(zipDir, PhoneParts.SHARED_PREFS.removeSuffix("/"))
        fun read(name: String): Map<String, AndroidPrefs.Value> {
            val part = PhoneParts.prefsPart(name, split) ?: return emptyMap()
            val f = File(dir, "$name.xml")
            if (!f.isFile) return emptyMap()
            return runCatching { f.inputStream().use { AndroidPrefs.read(it) } }.getOrElse { emptyMap() }
        }
        val out = LinkedHashMap<String, String>()
        val versions = read("song_loudness_version")
        fun current(id: String): Boolean =
            (versions[id]?.takeIf { it.kind == AndroidPrefs.Kind.INT }?.text?.toIntOrNull() ?: 0) >=
                com.prism.music.playback.MixTempo.LUFS_VERSION
        read("loudness").forEach { (k, v) ->
            if (v.kind != AndroidPrefs.Kind.FLOAT) return@forEach
            val db = v.text.toFloatOrNull()?.takeIf { it.isFinite() } ?: return@forEach
            out["y.$k"] = db.toString()
        }
        val lufs = read("song_loudness")
        val peaks = read("song_peak")
        for ((id, v) in lufs) {
            if (v.kind != AndroidPrefs.Kind.FLOAT || !current(id)) continue
            val l = v.text.toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
            val p = peaks[id]?.takeIf { it.kind == AndroidPrefs.Kind.FLOAT }?.text?.toFloatOrNull()?.takeIf { it.isFinite() }
            out["m.$id"] = if (p != null) "$l,$p" else "$l,"
        }
        if (out.isEmpty()) return
        val text = buildString {
            append("Prism: songs' loudness for volume leveling\n")
            for ((k, v) in out) append(k).append('=').append(v.replace("\\", "\\\\").replace(":", "\\:")).append('\n')
        }
        stageLive(into, "loudness.properties", text.toByteArray(Charsets.ISO_8859_1))
    }

    /**
     * Gets the backup's database ready in place: its version checked (a newer Prism's or another program's is refused),
     * migrated to this version and opened by Room once (so it will open at the next start), then made one self-contained file.
     */
    private fun prepareDatabase(db: File, work: File) {
        try {
            val version = try {
                DesktopDatabase.versionOf(db, work) ?: throw refused()
            } catch (e: NotADatabaseException) {
                throw refused(e)
            }
            if (version > PrismDatabase.VERSION) throw PhoneBackupException(tr(R.string.that_backup_is_from_a_newer))
            if (version < 1) throw refused()
            val room = DesktopDatabase.build(db)
            try {
                DesktopDatabase.forceOpen(room)
            } finally {
                room.close()
            }
            DesktopDatabase.foldLog(db)
            DesktopDatabase.sidecar(db, "-shm").delete()
            DesktopDatabase.sidecar(db, "-journal").delete()
        } catch (e: PhoneBackupException) {
            throw e
        } catch (e: Exception) {
            // SQLite or Room on the backup's file: the backup's trouble, not the desktop's.
            throw refused(e)
        }
    }

    /** The manifest and the parts it says the backup holds; refused when it isn't a backup Prism can restore. */
    private fun readManifest(z: ZipFile, limits: Limits): ReadManifest {
        val manifests = z.entries().asSequence().filter { it.name == PhoneBackup.MANIFEST }.toList()
        if (manifests.size != 1 || manifests[0].isDirectory) throw refused()
        val text = java.io.ByteArrayOutputStream().also { out -> z.entryStream(manifests[0]).use { copyLimited(it, out, limits.manifest) } }.toString(Charsets.UTF_8)
        return readManifestText(text, limits)
    }

    private fun readManifestText(text: String, @Suppress("UNUSED_PARAMETER") limits: Limits): ReadManifest {
        val hash = sha256(text.toByteArray(Charsets.UTF_8))
        val m = runCatching { JSON.decodeFromString(PhoneBackup.Manifest.serializer(), text) }.getOrElse { throw refused(it) }
        if (m.app.isBlank() || m.bring) throw refused()
        if (m.format > PhoneBackup.FORMAT) throw PhoneBackupException(tr(R.string.that_backup_is_from_a_newer))
        val parts = m.parts?.mapNotNull { n -> BackupPart.entries.firstOrNull { it.name == n } }?.toSet()
            ?: (BackupPart.entries.toSet() - setOf(BackupPart.VOCAL_STEMS) - if (m.withDownloads) emptySet() else setOf(BackupPart.DOWNLOADS))
        return ReadManifest(m, parts, hash)
    }

    /** Whether the entry [name] is one the restore of [parts] takes. */
    internal fun takes(name: String, parts: Set<BackupPart>, split: Boolean = true, wholeLegacy: Boolean = false): Boolean {
        if (!safeName(name)) return false
        if (wholeLegacy && (name == "files/datastore/prism_settings.preferences_pb" || name == "datastore/prism_settings.preferences_pb")) {
            return true
        }
        return when {
            name == PhoneBackup.MANIFEST || name == INTEGRITY -> false
            name == PhoneBackup.SETTINGS_ENTRY -> BackupPart.SETTINGS in parts || BackupPart.ACCOUNTS in parts
            name == PhoneBackup.DB_ENTRY || name == PhoneBackup.WAL_ENTRY || name == PhoneBackup.JOURNAL_ENTRY ->
                BackupPart.HISTORY in parts || BackupPart.SCANS in parts
            name == PhoneBackup.DEDUP_DB_ENTRY || name == PhoneBackup.DEDUP_WAL_ENTRY || name == PhoneBackup.DEDUP_JOURNAL_ENTRY ->
                BackupPart.HISTORY in parts || BackupPart.SCANS in parts
            name == PhoneDownloads.EXO_DB || name == PhoneDownloads.EXO_DB_WAL || name == PhoneDownloads.EXO_DB_JOURNAL ->
                BackupPart.DOWNLOADS in parts
            // The phone's own media index names its local files: kept for the phone, never restored into desktop live data.
            name == "files/scan_files.json" -> BackupPart.SCANS in parts
            // The phone's Media3 download cache and finished files travel with Downloads (the importer reads the cache;
            // the raw files stay kept for the phone).
            name.startsWith(PhoneDownloads.PREFIX) -> BackupPart.DOWNLOADS in parts
            name.startsWith("${DesktopBackup.DESKTOP}/") -> {
                val rest = name.removePrefix("${DesktopBackup.DESKTOP}/")
                val top = rest.substringBefore('/')
                when {
                    rest == "live.json" -> true
                    DesktopParts.OWN.entries.any { (own, part) ->
                        part in parts && (rest == own || rest.startsWith("$own/"))
                    } -> true
                    top in DesktopParts.PREFS_DIRS -> {
                        val pref = rest.substringAfter('/').removeSuffix(".json")
                        rest.count { it == '/' } == 1 && rest.endsWith(".json") &&
                            DesktopBackup.isPrefFile(top, pref) &&
                            PhoneParts.prefsPart(pref, split) in parts
                    }
                    else -> false
                }
            }
            name.startsWith(PhoneParts.SHARED_PREFS) -> {
                if (name.count { it == '/' } != 1 || !name.endsWith(".xml")) return false
                keeps(PhoneParts.partOf(name, split), parts)
            }
            name.startsWith(PhoneParts.FILES_DIR) ->
                keeps(PhoneParts.partOf(name, split), parts) || keepsAccountFile(name, parts)
            else -> false
        }
    }

    /**
     * The Prism Account's own files (`files/account/profile.json`, `picture.jpg`) are restored even though the rest of
     * the Accounts part (Last.fm, Spotify, the account connections' keys) stays refused by [keeps]. A USB transfer
     * removes the Accounts part before this, so it never takes them either.
     */
    private fun keepsAccountFile(rel: String, parts: Set<BackupPart>): Boolean =
        BackupPart.ACCOUNTS in parts && (rel == "files/account" || rel.startsWith("files/account/"))

    /**
     * Whether a phone file of [part] is taken as a plain phone file (Downloads too, now kept for the phone as well as
     * read by [PhoneDownloads]). The Accounts part's files are never taken: those are the Last.fm, Spotify and Prism
     * Account connections, keys to those accounts, which the computer would have to keep in plain files. Only the
     * YouTube Music sign-in comes over (sealed, from `settings.json`); the others are connected again on the computer.
     */
    private fun keeps(part: BackupPart?, parts: Set<BackupPart>) =
        part != null && part != BackupPart.ACCOUNTS && part in parts

    /** A plain relative path: no climbing out, no drive or root, no empty or odd segments. */
    internal fun safeName(name: String): Boolean {
        if (name.isEmpty() || name.length > 512 || name.startsWith("/") || name.contains('\\') || name.contains(':') || ".." in name) return false
        return name.split('/').all { s -> s.isNotEmpty() && s != "." && s != ".." && s.none { it.isISOControl() } && !s.endsWith(".") && !s.endsWith(" ") }
    }

    /** [name] under [root], or null when it would land anywhere else. */
    private fun safeFile(root: File, name: String): File? {
        val f = File(root, name)
        return f.takeIf { it.canonicalPath.startsWith(root.canonicalPath + File.separator) }
    }

    /** Unpacks [e] to [to], at most [max] bytes and at most [room] more in all; returns its size. */
    private fun ZipFile.unpack(e: ZipEntry, to: File, max: Long, room: Long): Long =
        to.outputStream().buffered().use { out -> entryStream(e).use { copyLimited(it, out, minOf(max, room), e) } }

    private fun ZipFile.entryStream(e: ZipEntry): InputStream = try {
        getInputStream(e)
    } catch (x: IOException) {
        throw refused(x)
    }

    /**
     * Copies at most [max] bytes, whatever the entry claims; more and the backup is refused. Data that doesn't unpack or
     * doesn't match its checksum (a damaged or cut-short zip) is refused too.
     */
    private fun copyLimited(input: InputStream, out: java.io.OutputStream, max: Long, entry: ZipEntry? = null): Long {
        val buf = ByteArray(64 * 1024)
        val crc = java.util.zip.CRC32()
        var total = 0L
        while (true) {
            val n = try {
                input.read(buf)
            } catch (x: IOException) {
                throw refused(x)
            }
            if (n < 0) break
            total += n
            if (total > max) throw refused(IOException("an entry is over $max bytes"))
            crc.update(buf, 0, n)
            out.write(buf, 0, n)
        }
        // ZipFile doesn't check an entry's data against its checksum: a damaged stored entry would read as good.
        if (entry != null) {
            if (entry.size >= 0 && entry.size != total) throw refused(IOException("${entry.name} is cut short"))
            if (entry.crc >= 0 && entry.crc != crc.value) throw refused(IOException("${entry.name} is damaged"))
        }
        return total
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun refused(cause: Throwable? = null) = PhoneBackupException(tr(R.string.that_file_isn_t_a_prism_2), cause)

    private val JSON = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
    private val VALUES = MapSerializer(String.serializer(), String.serializer())
}
