package desktop.data.backup

import com.prism.music.data.prefs.SettingsRepository
import desktop.data.DesktopDatabase
import desktop.data.DesktopPaths
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Backs Prism on this computer up to one file, in the phone's backup format (data/Backup.kt): a zip with
 * `prism-backup.json` first, `settings.json` (settings and the sign-in as tagged values, each with its part),
 * `databases/prism.db` (Listening history / Scan results), the library's tags, transitions, Blends and video matches
 * (`files/library/`), the desktop's own compatible files as the phone's (`files/...`) and its preference files
 * (`shared_prefs/<name>.xml`). So a backup made here restores on the phone, and one made on the phone restores here
 * ([BackupRestore]).
 *
 * The phone skips what it doesn't know; the desktop's own copies go under `desktop/` (its preference files exactly as
 * they are, its own files such as screen-background photos), so a backup made here restores here exactly. What a phone
 * backup brought that the desktop doesn't use yet ([DesktopParts.PHONE_DIR]) goes out again with its part.
 *
 * Never in it: the sealed sign-in file itself (its values go in Accounts, as on the phone), paired phones, caches,
 * window places, copies kept from earlier swaps, and the phone-only model download prompts (the manifest's dataDownloads
 * aren't offered here).
 */
class DesktopBackup(
    private val dataDir: File,
    private val database: DesktopDatabase?,
    private val settings: SettingsRepository,
    private val workRoot: File = DesktopPaths.workDir,
    private val versionName: String = "",
) {
    /** Writes a backup of [parts] to [out], whole or not at all (written beside it, then put in place). Blocking. */
    fun export(out: File, parts: Set<BackupPart>) {
        require(parts.isNotEmpty()) { "nothing to back up" }
        workRoot.mkdirs()
        val work = Files.createTempDirectory(workRoot.toPath(), "backup-out").toFile()
        val part = File(out.absoluteFile.parentFile, out.name + ".part")
        try {
            val snapshot = if (database != null && (BackupPart.HISTORY in parts || BackupPart.SCANS in parts || BackupPart.LIBRARY in parts)) {
                File(work, "prism.db").also { database.snapshotTo(it) }
            } else null
            if (snapshot != null && (BackupPart.HISTORY in parts || BackupPart.SCANS in parts) &&
                (BackupPart.HISTORY in parts) != (BackupPart.SCANS in parts)
            ) {
                BackupDb.strip(snapshot, keepScans = BackupPart.SCANS in parts)
            }
            // The duplicate songs database (prism_dedup.db), split like prism.db when only one of History/Scan results
            // is backed up (Scans keeps fingerprints; History keeps the listener's relations, pins and exclusions).
            // Its snapshot is SQLite's own `VACUUM INTO` (consistent while Prism may be writing), then folded and
            // checked; a failure fails the backup rather than leaving a torn or unstripped database in it.
            val dedupLive = File(dataDir, "prism_dedup.db")
            val dedupSnapshot: File? = if ((BackupPart.HISTORY in parts || BackupPart.SCANS in parts) &&
                dedupLive.isFile && dedupLive.length() > 0L
            ) {
                File(work, "prism_dedup.db").also { dest ->
                    DedupBackup.snapshot(dedupLive, dest)
                    DedupBackup.foldAndValidate(dest)
                    if ((BackupPart.HISTORY in parts) != (BackupPart.SCANS in parts)) {
                        BackupDb.stripDedup(dest, keepScans = BackupPart.SCANS in parts)
                        DedupBackup.validate(dest)
                    }
                }
            } else null
            val values = if (BackupPart.SETTINGS in parts || BackupPart.ACCOUNTS in parts) {
                runBlocking { settings.forBackup(settings = BackupPart.SETTINGS in parts, accounts = BackupPart.ACCOUNTS in parts) }
            } else emptyMap()
            val liveEntries = LinkedHashSet<String>()
            val desktopPrefs = prefsFiles(dataDir)
            ZipOutputStream(part.outputStream().buffered()).use { zip ->
                fun put(name: String, bytes: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
                fun putFile(name: String, f: File) { zip.putNextEntry(ZipEntry(name)); f.inputStream().use { it.copyTo(zip) }; zip.closeEntry() }
                fun putIfFile(name: String, f: File) { if (f.isFile) { putFile(name, f); liveEntries += name } }
                fun putTree(prefix: String, root: File, markLive: Boolean = true, skip: (String) -> Boolean = { false }) {
                    for ((rel, f) in filesUnder(root)) {
                        val path = rel.removePrefix("/")
                        if (skip(path)) continue
                        val name = prefix + if (path.isEmpty()) "" else "/$path"
                        putFile(name, f)
                        if (markLive) liveEntries += name
                    }
                }

                put(PhoneBackup.MANIFEST, MANIFEST_JSON.encodeToString(PhoneBackup.Manifest.serializer(), manifest(parts)).toByteArray())
                if (values.isNotEmpty()) put(PhoneBackup.SETTINGS_ENTRY, MANIFEST_JSON.encodeToString(VALUES, values).toByteArray())
                if (snapshot != null && (BackupPart.HISTORY in parts || BackupPart.SCANS in parts)) putFile(PhoneBackup.DB_ENTRY, snapshot)
                if (dedupSnapshot != null && (BackupPart.HISTORY in parts || BackupPart.SCANS in parts)) putFile(PhoneBackup.DEDUP_DB_ENTRY, dedupSnapshot)
                if (BackupPart.LIBRARY in parts) {
                    val data = snapshot?.let { BackupLibrary.readAll(it) } ?: LibraryData(TagsFile(), TransitionsFile())
                    put(BackupLibrary.TAGS_ENTRY, BackupLibrary.tagsJson(data.tags).toByteArray())
                    put(BackupLibrary.TRANSITIONS_ENTRY, BackupLibrary.transitionsJson(data.transitions).toByteArray())
                    put(BackupLibrary.BLENDS_ENTRY, BackupLibrary.blendsJson(data.blends).toByteArray())
                    put(BackupLibrary.VIDEO_SONGS_ENTRY, BackupLibrary.videoSongsJson(data.videoSongs).toByteArray())
                    put(BackupLibrary.VOCAB_BOOKMARKS_ENTRY, BackupLibrary.vocabBookmarksJson(data.vocabBookmarks).toByteArray())
                    put(BackupLibrary.CANVAS_CLIPS_ENTRY, BackupLibrary.canvasClipsJson(data.canvasClips).toByteArray())
                }
                for ((dir, name, file) in desktopPrefs) {
                    if (PhoneParts.prefsPart(name) !in parts) continue
                    putFile("$DESKTOP/$dir/$name.json", file)
                    val kinds = DesktopParts.PHONE_KINDS[name]
                    val phoneValues = when {
                        name in DesktopParts.MIXED_PHONE_PREFS -> AndroidPrefs.fromDesktopAuto(readPrefs(file).orEmpty())
                        kinds != null -> readPrefs(file)?.let { AndroidPrefs.fromDesktop(it, kinds) }
                        else -> null
                    } ?: continue
                    put("${PhoneParts.SHARED_PREFS}$name.xml", AndroidPrefs.write(phoneValues).toByteArray())
                }
                for ((name, p) in DesktopParts.OWN) {
                    if (p !in parts) continue
                    filesUnder(File(dataDir, name)).forEach { (rel, f) -> putFile("$DESKTOP/$name$rel", f) }
                }
                // The desktop's own files the phone keeps under files/, written as the phone has them.
                if (BackupPart.LIBRARY in parts) {
                    putIfFile("files/library/prism.json", File(dataDir, "library/prism.json"))
                    putIfFile("files/library/rss-shows.json", File(dataDir, "library/rss-shows.json"))
                    putIfFile("files/library/playlist-mirrors.json", File(dataDir, "library/playlist-mirrors.json"))
                    putTree("files/offline", File(dataDir, "offline"))
                    exportCovers(parts, zip, liveEntries)
                }
                if (BackupPart.HISTORY in parts) {
                    putTree("files/waves", File(dataDir, "waves"))
                    putTree("files/user_lyrics", File(dataDir, "user_lyrics"))
                    putTree("files/rewind", File(dataDir, "rewind"))
                    putIfFile("files/imports/library.json", File(dataDir, "imports/library.json"))
                }
                if (BackupPart.VOCAL_STEMS in parts) putTree("files/stems", File(dataDir, "sing/stems"))
                if (BackupPart.SETTINGS in parts) {
                    putTree("files/looks", File(dataDir, "looks")) { it == "looks.json" || it == "icon_style.json" }
                    putTree("files/fonts", File(dataDir, "fonts"))
                    putTree("files/backdrops", File(dataDir, "backdrops"))
                    putTree("files/soundproof", File(dataDir, "soundproof"))
                }
                // The Prism Account is restored on the phone from files/account (its own desktop copy travels in own/).
                if (BackupPart.ACCOUNTS in parts) putTree("files/account", File(dataDir, "account"), markLive = false)
                for ((rel, f) in filesUnder(File(dataDir, DesktopParts.PHONE_DIR))) {
                    val name = rel.removePrefix("/")
                    // The Prism Account goes out from the live account folder (files/account above), never a kept copy.
                    if (name == "files/account" || name.startsWith("files/account/")) continue
                    val p = PhoneParts.partOf(name) ?: continue
                    if (p !in parts) continue
                    if (mappedToLive(name) && name in liveEntries) continue
                    // A kept phone preference the desktop now maps live is written from prefs/ above; never add it twice.
                    if (name.startsWith(PhoneParts.SHARED_PREFS) && name.endsWith(".xml") && name.count { it == '/' } == 1) {
                        val pref = name.removePrefix(PhoneParts.SHARED_PREFS).removeSuffix(".xml")
                        if (pref in DesktopParts.PHONE_KINDS || pref in DesktopParts.MIXED_PHONE_PREFS) {
                            if (desktopPrefs.any { it.second == pref }) continue
                        }
                    }
                    putFile(name, f)
                }
                // Which entries were written from the desktop's own live files (so a restore here puts them back there).
                put("$DESKTOP/live.json", MANIFEST_JSON.encodeToString(ListSerializer(String.serializer()), liveEntries.toList()).toByteArray())
            }
            Files.move(part.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            part.delete()
            work.deleteRecursively()
        }
    }

    /** The phone's playlist_covers.xml and files/covers from the desktop's OwnCovers folder. */
    private fun exportCovers(parts: Set<BackupPart>, zip: ZipOutputStream, liveEntries: MutableSet<String>) {
        val dir = File(dataDir, "covers")
        val index = File(dir, "covers.json").takeIf { it.isFile }?.let { readPrefs(it) }.orEmpty()
        val values = LinkedHashMap<String, AndroidPrefs.Value>()
        fun put(name: String, bytes: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        for ((key, value) in index) {
            if (value.startsWith("own:")) {
                val file = value.removePrefix("own:")
                if (file.isBlank() || file.contains('/') || file.contains('\\')) continue
                val src = File(dir, file)
                if (!src.isFile) continue
                put("files/covers/$file", src.readBytes())
                liveEntries += "files/covers/$file"
                values[key] = AndroidPrefs.Value(AndroidPrefs.Kind.STRING, "file:///data/user/0/com.prismatica.music/files/covers/$file")
            } else if (value.startsWith("http://") || value.startsWith("https://")) {
                values[key] = AndroidPrefs.Value(AndroidPrefs.Kind.STRING, value)
            }
        }
        if (values.isNotEmpty()) put("${PhoneParts.SHARED_PREFS}playlist_covers.xml", AndroidPrefs.write(values).toByteArray())
    }

    /** Phone entries that are exported from the desktop's live copies instead of the kept `phone/` ones. */
    private fun mappedToLive(rel: String): Boolean {
        if (rel == "files/library/prism.json" || rel == "files/library/blends.json" || rel == "files/library/video_songs.json") return true
        if (rel == "files/library/rss-shows.json" || rel == "files/library/playlist-mirrors.json") return true
        if (rel == "files/imports/library.json") return true
        if (rel == "shared_prefs/playlist_covers.xml") return true
        return listOf("files/waves/", "files/user_lyrics/", "files/rewind/", "files/stems/", "files/looks/", "files/fonts/",
            "files/backdrops/", "files/offline/", "files/covers/", "files/account/", "files/imports/", "files/soundproof/")
            .any { rel.startsWith(it) }
    }

    /** About how big a backup of [parts] would be, in bytes (the files it takes; the settings are small). */
    fun estimate(parts: Set<BackupPart>): Long {
        var n = 0L
        if (BackupPart.HISTORY in parts || BackupPart.SCANS in parts) {
            n += listOf("", "-wal").sumOf { File(dataDir, "prism.db$it").length() }
            n += listOf("", "-wal").sumOf { File(dataDir, "prism_dedup.db$it").length() }
        }
        prefsFiles(dataDir).forEach { (_, name, f) -> if (PhoneParts.prefsPart(name) in parts) n += f.length() }
        DesktopParts.OWN.forEach { (name, p) -> if (p in parts) n += filesUnder(File(dataDir, name)).sumOf { it.second.length() } }
        filesUnder(File(dataDir, DesktopParts.PHONE_DIR)).forEach { (rel, f) -> if (PhoneParts.partOf(rel.removePrefix("/")) in parts) n += f.length() }
        if (BackupPart.LIBRARY in parts) {
            n += listOf("library/prism.json", "library/rss-shows.json", "library/playlist-mirrors.json")
                .sumOf { File(dataDir, it).length() } + filesUnder(File(dataDir, "offline")).sumOf { it.second.length() }
        }
        if (BackupPart.HISTORY in parts) {
            n += listOf("waves", "user_lyrics", "rewind").sumOf { filesUnder(File(dataDir, it)).sumOf { p -> p.second.length() } }
            n += File(dataDir, "imports/library.json").length()
        }
        if (BackupPart.VOCAL_STEMS in parts) n += filesUnder(File(dataDir, "sing/stems")).sumOf { it.second.length() }
        if (BackupPart.SETTINGS in parts) {
            n += listOf("looks", "fonts", "backdrops", "soundproof").sumOf { filesUnder(File(dataDir, it)).sumOf { p -> p.second.length() } }
        }
        return n
    }

    private fun manifest(parts: Set<BackupPart>) = PhoneBackup.Manifest(
        format = PhoneBackup.FORMAT, app = APP, versionCode = 0, versionName = versionName, createdAt = System.currentTimeMillis(),
        withDownloads = false, parts = BackupPart.entries.filter { it in parts }.map { it.name }, bring = false,
        scans = SCANS_VERSION,
    )

    companion object {
        /** What the desktop's backups name as their app (the phone only asks that it names one). */
        const val APP = "com.prism.music.desktop"
        /** The desktop's own entries: the phone skips them. */
        const val DESKTOP = "desktop"
        /** The phone's BackupScans.VERSION: Scan results is a part of its own. */
        const val SCANS_VERSION = 1
        private val MANIFEST_JSON = Json { encodeDefaults = true }
        private val VALUES = MapSerializer(String.serializer(), String.serializer())

        /**
         * Whether [name] in [dir] is a preference file the desktop keeps as `<name>.json`: the canvas folder holds
         * saved data and caches beside its two prefs, and the looks folder holds the listener's own Looks, day/night
         * schedule and history beside looks/icon_style; those other files travel through `files/looks` and must never be
         * read as preference maps.
         */
        internal fun isPrefFile(dir: String, name: String): Boolean = when (dir) {
            "canvas" -> name in DesktopParts.CANVAS_PREFS
            "looks" -> DesktopParts.PREFS_HOME[name] == "looks"
            else -> true
        }

        /** The desktop's preference files: (folder, name, file) for each `<name>.json` in [DesktopParts.PREFS_DIRS]. */
        internal fun prefsFiles(dataDir: File): List<Triple<String, String, File>> = DesktopParts.PREFS_DIRS.flatMap { dir ->
            File(dataDir, dir).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".json") }
                .filter { isPrefFile(dir, it.name.removeSuffix(".json")) }
                .sortedBy { it.name }.map { Triple(dir, it.name.removeSuffix(".json"), it) }
        }

        /** A desktop preference file's values, or null when it doesn't read. */
        internal fun readPrefs(f: File): Map<String, String>? = runCatching { Json.decodeFromString(VALUES, f.readText()) }.getOrNull()

        /** Every file under [root] (or [root] itself, a file) with its path below it ("" for [root], "/a/b" below). */
        internal fun filesUnder(root: File): List<Pair<String, File>> = when {
            root.isFile -> listOf("" to root)
            root.isDirectory -> root.walkTopDown().filter { it.isFile }.sortedBy { it.path }
                .map { "/" + it.relativeTo(root).invariantSeparatorsPath to it }.toList()
            else -> emptyList()
        }
    }
}
