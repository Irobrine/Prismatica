package desktop.ui.theme

import com.prism.music.ui.theme.AppFonts
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.abs

/**
 * The fonts installed on this Windows computer, for Settings → Text & icons and Lyrics & Sing's "installed fonts"
 * picker (#318 on the phone, where Android lists them from Android 10). Unlike the phone's `AppFonts.installed()`,
 * which reads Android's SystemFonts, Windows has no list an app may ask for: the fonts live in `%WINDIR%\Fonts` and
 * the per-user `%LOCALAPPDATA%\Microsoft\Windows\Fonts`, with the machine and user font registry keys pointing at
 * their files. Only single-face TrueType / OpenType files (.ttf, .otf) are offered, since Prism imports one face;
 * collections (.ttc, .otc) are skipped. Every file is checked by its sfnt table directory and family name table (the
 * same fields Android's SystemFonts and the shared AppFonts read) so a renamed or damaged file isn't listed.
 *
 * Reading files is slow: call [installed] off the main thread. The parameters make the scan testable with temporary
 * directories and a fake registry.
 */
object WindowsFonts {
    /** One face found on disk: its file, family name, weight (OS/2 usWeightClass, 400 when absent) and slant. */
    data class Face(val file: File, val family: String, val weight: Int, val italic: Boolean)

    private const val FONTS_KEY = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\\Fonts"

    /**
     * Every installed font family that has a readable .ttf / .otf face, one per family (its regular upright face where
     * one exists), sorted by name. [directories] and [registryFiles] default to this computer's Windows fonts;
     * [readFace] is the file parser (injectable for tests).
     */
    fun installed(
        directories: List<File> = defaultDirectories(),
        registryFiles: () -> List<File> = { registryFontFiles(directories) },
        readFace: (File) -> Face? = ::readFontFace,
    ): List<AppFonts.InstalledFont> {
        val files = collectFiles(directories, registryFiles())
        val faces = files.mapNotNull { f -> runCatching { readFace(f) }.getOrNull()?.takeIf { it.family.isNotBlank() } }
        return faces
            .groupBy { it.family.trim().lowercase(Locale.ROOT) }
            .map { (_, faces) ->
                // Closest to regular upright: a bold upright beats a regular italic, as on the phone (AppFonts.installed).
                val best = faces.minWithOrNull(
                    compareBy<Face> { abs(it.weight - 400) + if (it.italic) 1000 else 0 }
                        .thenBy { it.file.absolutePath.lowercase(Locale.ROOT) },
                )!!
                AppFonts.InstalledFont(best.family.trim(), best.file)
            }
            .sortedWith(compareBy<AppFonts.InstalledFont> { it.name.lowercase(Locale.ROOT) }.thenBy { it.name })
    }

    /** `%WINDIR%\Fonts` and the per-user font folder, when they exist as paths. */
    fun defaultDirectories(): List<File> {
        val windir = System.getenv("WINDIR")?.takeIf { it.isNotBlank() }
            ?: System.getenv("SystemRoot")?.takeIf { it.isNotBlank() }
            ?: "C:\\Windows"
        val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), "AppData${File.separator}Local").path
        return listOf(
            File(windir, "Fonts"),
            File(local, "Microsoft${File.separator}Windows${File.separator}Fonts"),
        ).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
    }

    /**
     * Font files named by Windows' machine and current-user font registry keys (`...\CurrentVersion\Fonts`), resolved
     * against [directories]. Read-only and fully guarded: a missing key, a non-Windows system or a registry error gives
     * an empty list, never an exception.
     */
    fun registryFontFiles(directories: List<File> = defaultDirectories()): List<File> {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return emptyList()
        fun read(root: com.sun.jna.platform.win32.WinReg.HKEY): List<File> = runCatching {
            com.sun.jna.platform.win32.Advapi32Util.registryGetValues(root, FONTS_KEY).values.mapNotNull { value ->
                val raw = (value as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                resolveRegistryPath(raw, directories)
            }
        }.getOrDefault(emptyList())
        return read(com.sun.jna.platform.win32.WinReg.HKEY_LOCAL_MACHINE) +
            read(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER)
    }

    private fun resolveRegistryPath(raw: String, directories: List<File>): File? {
        val cleaned = raw.trim().trim('"')
        if (cleaned.isEmpty()) return null
        val direct = runCatching { File(cleaned) }.getOrNull()
        if (direct != null && direct.isAbsolute) return direct
        val relative = cleaned.replace('\\', File.separatorChar).replace('/', File.separatorChar)
        return directories.asSequence().map { File(it, relative) }.firstOrNull { it.isFile }
            ?: directories.firstOrNull()?.let { File(it, relative) }
    }

    /** The candidate font files from [directories] and [extra], only .ttf / .otf, de-duplicated by real path. */
    internal fun collectFiles(directories: List<File>, extra: List<File>): List<File> {
        val seen = LinkedHashMap<String, File>()
        fun add(f: File) {
            val ext = f.extension.lowercase(Locale.ROOT)
            if (ext != "ttf" && ext != "otf") return
            if (!f.isFile || !f.canRead()) return
            val key = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
            seen.putIfAbsent(key, f)
        }
        for (dir in directories) {
            val listed = runCatching { dir.listFiles() }.getOrNull().orEmpty()
            listed.sortedBy { it.name.lowercase(Locale.ROOT) }.forEach(::add)
        }
        extra.forEach(::add)
        return seen.values.toList()
    }

    /**
     * Reads a .ttf / .otf file's family, weight and slant, validating the sfnt header, its table directory and the
     * `name` table. Null for anything that isn't a readable single-face font (collections and junk included).
     */
    internal fun readFontFace(file: File): Face? {
        if (!file.isFile || !file.canRead() || file.length() < 1024) return null
        val ext = file.extension.lowercase(Locale.ROOT)
        if (ext != "ttf" && ext != "otf") return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                val magic = raf.readInt()
                // TrueType (0x00010000 / 'true' / 'typ1') and OpenType with CFF outlines ('OTTO'); not 'ttcf' collections.
                if (magic != 0x00010000 && magic != 0x4F54544F && magic != 0x74727565 && magic != 0x74797031) return null
                raf.seek(4)
                val tables = raf.readUnsignedShort()
                if (tables !in 1..512) return null
                if (12L + tables * 16L > len) return null
                var nameAt = -1L
                var nameLen = 0L
                var os2At = -1L
                var headAt = -1L
                var hasCmap = false
                val tag = ByteArray(4)
                for (i in 0 until tables) {
                    raf.seek(12L + i * 16L)
                    raf.readFully(tag)
                    raf.skipBytes(4)
                    val offset = raf.readInt().toLong() and 0xFFFFFFFFL
                    val length = raf.readInt().toLong() and 0xFFFFFFFFL
                    if (offset < 0 || length < 0 || offset + length > len) return null
                    when (String(tag, Charsets.US_ASCII)) {
                        "name" -> { nameAt = offset; nameLen = length }
                        "OS/2" -> os2At = offset
                        "head" -> headAt = offset
                        "cmap" -> hasCmap = true
                    }
                }
                if (nameAt < 0 || nameLen <= 0 || headAt < 0 || !hasCmap) return null
                var weight = 400
                var italic = false
                if (os2At >= 0 && os2At + 6 <= len) {
                    raf.seek(os2At + 4)
                    val w = raf.readUnsignedShort()
                    if (w in 1..1000) weight = w
                }
                if (headAt >= 0 && headAt + 46 <= len) {
                    raf.seek(headAt + 44)
                    if (raf.readUnsignedShort() and 0x2 != 0) italic = true
                }
                if (os2At >= 0 && os2At + 64 <= len) {
                    raf.seek(os2At + 62)
                    if (raf.readUnsignedShort() and 0x1 != 0) italic = true
                }
                val family = readFamilyName(raf, nameAt, nameLen, len) ?: AppFonts.familyFromFileName(file.name)
                val clean = family.trim().trim('\u0000')
                if (clean.isBlank()) return null
                Face(file, clean, weight, italic)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** The family a font names itself (typographic family 16 over family 1; Windows English over the rest). */
    private fun readFamilyName(raf: RandomAccessFile, nameAt: Long, nameLen: Long, fileLen: Long): String? {
        val end = minOf(fileLen, nameAt + nameLen)
        if (nameAt + 6 > end) return null
        raf.seek(nameAt)
        val format = raf.readUnsignedShort()
        if (format != 0 && format != 1) return null
        val count = raf.readUnsignedShort()
        val strings = nameAt + raf.readUnsignedShort()
        var best: Pair<Int, String>? = null
        for (i in 0 until count.coerceAtMost(4096)) {
            val recordAt = nameAt + 6 + i * 12L
            if (recordAt + 12 > end) break
            raf.seek(recordAt)
            val platform = raf.readUnsignedShort()
            val encoding = raf.readUnsignedShort()
            val language = raf.readUnsignedShort()
            val id = raf.readUnsignedShort()
            val length = raf.readUnsignedShort()
            val offset = raf.readUnsignedShort()
            if (id != 1 && id != 16) continue
            val start = strings + offset
            if (start < 0 || length <= 0 || start + length > fileLen) continue
            val bytes = ByteArray(length)
            raf.seek(start)
            raf.readFully(bytes)
            val text = when {
                platform == 3 || platform == 0 -> bytes.toString(Charsets.UTF_16BE)
                platform == 1 && encoding == 0 -> bytes.toString(Charsets.ISO_8859_1)
                else -> continue
            }.trim().trim('\u0000')
            if (text.isEmpty()) continue
            val rank = (if (id == 16) 0 else 10) + (if (platform == 3 && language == 0x409) 0 else if (platform == 3) 1 else 2)
            if (best == null || rank < best.first) best = rank to text
        }
        return best?.second
    }
}
