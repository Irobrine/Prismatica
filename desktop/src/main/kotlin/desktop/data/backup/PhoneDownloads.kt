package desktop.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import desktop.offline.DownloadImport
import desktop.offline.FileFetcher
import desktop.offline.PendingDownload
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale

/**
 * The audio of a phone backup's Downloads part, copied into the desktop's own download store (desktop/offline):
 * the phone's Media3 download index and SimpleCache spans are read here, and each completed song's spans are joined in
 * order into one ordinary audio file under the staged restore's `downloads/` folder. Nothing of the phone's cache is
 * kept as such: the phone's `vpic:`/`vaud:` video parts, incomplete or failed downloads, and its cache index are skipped.
 *
 * The staged audio is handed to [desktop.offline.DesktopDownloads] through `downloads_import.json`, put in place by
 * [PendingRestore] and taken into the download list at the next start (after its own recovery). No phone code changes:
 * the backup already has the audio bytes and enough metadata to name every song.
 */
internal object PhoneDownloads {
    const val EXO_DB = "databases/exoplayer_internal.db"
    const val EXO_DB_WAL = "$EXO_DB-wal"
    const val EXO_DB_JOURNAL = "$EXO_DB-journal"
    const val PREFIX = "files/downloads/"
    const val PREFS = "shared_prefs/"
    val PREF_NAMES = setOf("download_formats", "download_added_times")

    private const val DOWNLOAD_TABLE = "ExoPlayerDownloads"
    private const val CACHE_INDEX_PREFIX = "ExoPlayerCacheIndex"
    private const val STATE_COMPLETED = 3
    private val SPAN = Regex("""^(\d+)\.(\d+)\.(\d+)\.v3\.exo$""")
    private val UID = Regex("""^([0-9a-fA-F]+)\.uid$""")

    /** Whether [name] (under `files/downloads/`) is a SimpleCache span or its uid file the importer needs. */
    fun isCacheEntry(name: String): Boolean {
        if (name.isEmpty()) return false
        val parts = name.split('/')
        if (parts.size > 2) return false
        if (parts.size == 2 && (parts[0].length != 1 || parts[0][0] !in '0'..'9')) return false
        val base = parts.last()
        return SPAN.matches(base) || UID.matches(base)
    }

    private data class ExoRow(
        val id: String,
        val uri: String,
        val customKey: String?,
        val data: ByteArray?,
        val contentLength: Long,
        val startTimeMs: Long,
    )

    private data class CacheIndex(
        val idToKey: Map<Int, String>,
        val lengthByKey: Map<String, Long>,
    )

    private data class Span(val position: Long, val length: Long, val file: File)
    private class Incomplete : Exception()

    /**
     * Reads the phone's completed downloads from [zipDir] (the unpacked backup) and stages their audio and metadata in
     * [into]. [manifestSongs] are the phone manifest's `downloads` list, used for a song whose download row has no
     * readable copy. Missing or unreadable download metadata leaves the restore's other parts untouched.
     */
    fun stage(zipDir: File, into: File, manifestSongs: List<Song>) {
        val db = File(zipDir, EXO_DB)
        val cacheDir = File(zipDir, "files/downloads")
        if (!db.isFile || !cacheDir.isDirectory) return

        val rows = runCatching { readRows(db) }.onFailure {
            System.err.println("restore: couldn't read the phone's download index: $it")
        }.getOrNull().orEmpty().filter { !isVideoPart(it.id) }
        if (rows.isEmpty()) return

        val index = runCatching { readCacheIndex(db, cacheDir) }.onFailure {
            System.err.println("restore: couldn't read the phone's download cache index: $it")
        }.getOrNull() ?: return
        val spans = readSpans(cacheDir, index.idToKey)
        if (spans.isEmpty()) return

        val formats = readFormats(File(zipDir, "${PREFS}download_formats.xml"))
        val added = readAddedTimes(File(zipDir, "${PREFS}download_added_times.xml"))
        val byId = manifestSongs.associateBy { it.id }
        val stagedDir = File(into, DownloadImport.STAGED_DIR).apply { mkdirs() }
        val out = ArrayList<PendingDownload>()
        val usedNames = HashSet<String>()

        for (row in rows) {
            val song = decodeSong(row, byId[row.id]) ?: continue
            if (song.isLocal || song.isRss || song.isLive) continue
            val keys = listOfNotNull(row.customKey?.takeIf { it.isNotEmpty() }, row.id, row.uri.takeIf { it.isNotEmpty() })
            val key = keys.firstOrNull { spans.containsKey(it) } ?: continue
            val list = spans[key].orEmpty()
            if (list.isEmpty()) continue

            val format = formats[row.id]
            val expected = row.contentLength.takeIf { it > 0 }
                ?: index.lengthByKey[key]?.takeIf { it > 0 }
                ?: format?.second?.takeIf { it > 0 }
            val temp = File.createTempFile("phone-", ".pending", stagedDir)
            val bytes = try {
                reconstruct(list, expected, temp)
            } catch (_: Incomplete) {
                temp.delete()
                continue
            } catch (e: java.io.IOException) {
                temp.delete()
                throw e
            }
            val mime = detectAudio(temp, format?.first) ?: run {
                temp.delete()
                continue
            }
            val name = uniqueName(FileFetcher.fileName(row.id, mime), usedNames)
            val finalStaged = File(stagedDir, name)
            if (!temp.renameTo(finalStaged)) {
                temp.copyTo(finalStaged, overwrite = true)
                temp.delete()
            }
            out += PendingDownload(
                id = row.id,
                song = song,
                file = name,
                mime = mime,
                itag = format?.first ?: 0,
                bytes = bytes,
                addedAt = added[row.id] ?: row.startTimeMs.takeIf { it > 0 } ?: finalStaged.lastModified(),
            )
        }

        if (out.isNotEmpty()) File(into, DownloadImport.STAGED).writeText(DownloadImport.encode(out))
    }

    private fun isVideoPart(id: String) = id.startsWith("vpic:") || id.startsWith("vaud:")

    private fun uniqueName(name: String, used: MutableSet<String>): String {
        if (used.add(name)) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        for (n in 2..100_000) {
            val candidate = if (ext.isEmpty()) "$base-$n" else "$base-$n.$ext"
            if (used.add(candidate)) return candidate
        }
        error("too many downloads with the same name")
    }

    private fun readRows(db: File): List<ExoRow> {
        val c = BundledSQLiteDriver().open(db.absolutePath)
        try {
            val exists = c.prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?").use { st ->
                st.bindText(1, DOWNLOAD_TABLE)
                st.step()
            }
            if (!exists) return emptyList()
            return c.prepare(
                "SELECT id, uri, custom_cache_key, data, content_length, start_time_ms FROM `$DOWNLOAD_TABLE` WHERE state = $STATE_COMPLETED",
            ).use { st ->
                buildList {
                    while (st.step()) {
                        val id = st.getText(0)
                        val uri = if (st.isNull(1)) "" else st.getText(1)
                        val custom = if (st.isNull(2)) null else st.getText(2)
                        val data = if (st.isNull(3)) null else st.getBlob(3)
                        val length = if (st.isNull(4)) -1L else st.getLong(4)
                        val start = if (st.isNull(5)) 0L else st.getLong(5)
                        add(ExoRow(id, uri, custom, data, length, start))
                    }
                }
            }
        } finally {
            c.close()
        }
    }

    private fun readCacheIndex(db: File, cacheDir: File): CacheIndex? {
        val c = BundledSQLiteDriver().open(db.absolutePath)
        try {
            val tables = c.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name LIKE ?").use { st ->
                st.bindText(1, "$CACHE_INDEX_PREFIX%")
                buildList { while (st.step()) add(st.getText(0)) }
            }
            if (tables.isEmpty()) return null
            val uidTables = cacheDir.walkTopDown().filter { it.isFile }.mapNotNull { f ->
                val prefix = UID.matchEntire(f.name)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return@mapNotNull null
                "$CACHE_INDEX_PREFIX$prefix"
            }.toSet()
            val table = tables.firstOrNull { it in uidTables }
                ?: tables.firstOrNull { t -> c.prepare("SELECT 1 FROM `${t.replace("`", "``")}` LIMIT 1").use { it.step() } }
                ?: return null
            val idToKey = LinkedHashMap<Int, String>()
            val lengthByKey = HashMap<String, Long>()
            c.prepare("SELECT id, key, metadata FROM `${table.replace("`", "``")}`").use { st ->
                while (st.step()) {
                    val id = st.getLong(0).toInt()
                    val key = st.getText(1)
                    val metadata = if (st.isNull(2)) null else st.getBlob(2)
                    idToKey[id] = key
                    runCatching { metadataLength(metadata) }.getOrNull()?.takeIf { it > 0 }?.let { lengthByKey[key] = it }
                }
            }
            return if (idToKey.isEmpty()) null else CacheIndex(idToKey, lengthByKey)
        } finally {
            c.close()
        }
    }

    /** Media3's DefaultContentMetadata blob: count, then key (DataInput UTF) and byte value pairs. */
    private fun metadataLength(blob: ByteArray?): Long? {
        if (blob == null || blob.isEmpty()) return null
        val input = DataInputStream(ByteArrayInputStream(blob))
        val count = input.readInt()
        if (count < 0 || count > 10_000) return null
        var length: Long? = null
        repeat(count) {
            val key = input.readUTF()
            val size = input.readInt()
            if (size < 0 || size > 16 * 1024 * 1024) return null
            val value = ByteArray(size)
            input.readFully(value)
            if (key == "exo_len" && value.size == 8) length = ByteBuffer.wrap(value).getLong()
        }
        return length
    }

    private fun readSpans(cacheDir: File, idToKey: Map<Int, String>): Map<String, List<Span>> {
        val out = HashMap<String, ArrayList<Span>>()
        cacheDir.walkTopDown().filter { it.isFile }.forEach { f ->
            val m = SPAN.matchEntire(f.name) ?: return@forEach
            val id = m.groupValues[1].toIntOrNull() ?: return@forEach
            val key = idToKey[id] ?: return@forEach
            val position = m.groupValues[2].toLongOrNull() ?: return@forEach
            val length = f.length()
            if (length <= 0 || position < 0 || position > Long.MAX_VALUE - length) return@forEach
            out.getOrPut(key) { ArrayList() } += Span(position, length, f)
        }
        return out
    }

    private fun reconstruct(spans: List<Span>, expected: Long?, target: File): Long {
        val sorted = spans.sortedWith(compareBy({ it.position }, { it.file.name }))
        if (sorted.isEmpty()) throw Incomplete()
        target.parentFile?.mkdirs()
        var end = 0L
        FileOutputStream(target).use { out ->
            val buf = ByteArray(64 * 1024)
            for (s in sorted) {
                if (s.position > end) throw Incomplete()
                val spanEnd = s.position + s.length
                if (spanEnd <= end) continue
                val skip = (end - s.position).coerceAtLeast(0)
                var left = s.length - skip
                s.file.inputStream().use { input ->
                    var toSkip = skip
                    while (toSkip > 0) {
                        val n = input.skip(toSkip)
                        if (n <= 0) throw Incomplete()
                        toSkip -= n
                    }
                    while (left > 0) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) throw Incomplete()
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
                end = spanEnd
            }
            out.flush()
        }
        if (end <= 0) throw Incomplete()
        if (expected != null && expected > 0 && end != expected) throw Incomplete()
        return end
    }

    /** The phone's recorded stream format (`download_formats.xml`): itag and the byte length it named. */
    private fun readFormats(f: File): Map<String, Pair<Int, Long?>> {
        if (!f.isFile) return emptyMap()
        val values = runCatching { f.inputStream().use { AndroidPrefs.read(it) } }.getOrNull() ?: return emptyMap()
        val out = HashMap<String, Pair<Int, Long?>>()
        for ((id, v) in values) {
            when (v.kind) {
                AndroidPrefs.Kind.INT -> v.text.toIntOrNull()?.takeIf { it != 0 }?.let { out[id] = it to null }
                AndroidPrefs.Kind.STRING -> {
                    val p = v.text.split('|')
                    val itag = p.getOrNull(0)?.toIntOrNull()?.takeIf { it != 0 }
                    if (itag != null) out[id] = itag to p.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0 }
                }
                else -> Unit
            }
        }
        return out
    }

    private fun readAddedTimes(f: File): Map<String, Long> {
        if (!f.isFile) return emptyMap()
        val values = runCatching { f.inputStream().use { AndroidPrefs.read(it) } }.getOrNull() ?: return emptyMap()
        return values.mapNotNull { (id, v) ->
            if (v.kind == AndroidPrefs.Kind.LONG || v.kind == AndroidPrefs.Kind.STRING) {
                v.text.toLongOrNull()?.takeIf { it > 0 }?.let { id to it }
            } else null
        }.toMap()
    }

    private fun decodeSong(row: ExoRow, fromManifest: Song?): Song? {
        val fromData = row.data?.takeIf { it.isNotEmpty() }?.let { bytes ->
            runCatching { InnerTube.json.decodeFromString(Song.serializer(), String(bytes, Charsets.UTF_8)) }.getOrNull()
        }
        val song = fromData ?: fromManifest ?: return null
        return if (song.id == row.id) song else song.copy(id = row.id)
    }

    /** The file's container from its first bytes, with the phone's recorded itag as a fallback. */
    private fun detectAudio(f: File, itag: Int?): String? {
        val head = ByteArray(16)
        val n = runCatching { f.inputStream().use { it.read(head) } }.getOrDefault(-1)
        if (n >= 4) {
            val b = head
            if (b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() && b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()) return "audio/webm"
            if (n >= 8 && b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() && b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()) return "audio/mp4"
            if (b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) return "audio/mpeg"
            if (b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0) return "audio/mpeg"
            if (b[0] == 'f'.code.toByte() && b[1] == 'L'.code.toByte() && b[2] == 'a'.code.toByte() && b[3] == 'C'.code.toByte()) return "audio/flac"
            if (b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() && b[2] == 'g'.code.toByte() && b[3] == 'S'.code.toByte()) return "audio/ogg"
            if (b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
                n >= 12 && b[8] == 'W'.code.toByte() && b[9] == 'A'.code.toByte() && b[10] == 'V'.code.toByte() && b[11] == 'E'.code.toByte()
            ) return "audio/wav"
        }
        return when (itag) {
            249, 250, 251, 774 -> "audio/webm"
            139, 140, 141 -> "audio/mp4"
            else -> null
        }
    }
}
