package desktop.data.backup

import com.prism.music.R
import com.prism.music.data.TransferEntry
import com.prism.music.data.TransferManifest
import com.prism.music.data.TransferWire
import com.prism.music.tr
import desktop.sync.Adb
import desktop.sync.AdbDevice
import desktop.sync.AdbResult
import desktop.sync.ProcessAdbRunner
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What a phone transfer is doing right now, for the progress display. */
data class PhoneTransferProgress(
    val bytesDone: Long,
    val bytesTotal: Long,
    val entriesDone: Int,
    val entriesTotal: Int,
    val currentName: String? = null,
    /** True when a partly transferred entry is being continued where it stopped. */
    val resumed: Boolean = false,
)

/** What a phone transfer did. */
sealed interface PhoneTransferOutcome {
    /** Nothing on the phone changed since the last transfer. */
    data object UpToDate : PhoneTransferOutcome

    /** The changed entries were synced and staged; the caller restarts Prism to put them in place. */
    data class Staged(val updated: Int, val removed: Int, val bytes: Long) : PhoneTransferOutcome
}

/** A phone transfer that couldn't run, in words for the listener. */
class PhoneTransferException(
    message: String,
    cause: Throwable? = null,
    val retryable: Boolean = false,
    /** A setup failure (phone unplugged) is only waited out when there is already saved progress. */
    val needsProgress: Boolean = false,
) : IOException(message, cause)

/** Runs the `adb` commands a USB transfer needs (tests pass a fake). */
interface PhoneTransferAdb {
    fun listDevices(adb: String): AdbResult
    fun capture(adb: String, args: List<String>): AdbResult
    /** Runs adb and lets [read] consume its stdout as it arrives; returns the exit code and stderr as output. */
    fun stream(adb: String, args: List<String>, timeoutMs: Long, read: (InputStream) -> Unit): AdbResult
}

/** The real `adb` process: text commands through [ProcessAdbRunner], binary reads through `exec-out`. */
object ProcessPhoneTransferAdb : PhoneTransferAdb {
    override fun listDevices(adb: String): AdbResult = ProcessAdbRunner.run(adb, listOf("devices", "-l"), 10_000)

    override fun capture(adb: String, args: List<String>): AdbResult = ProcessAdbRunner.run(adb, args, 10_000)

    override fun stream(adb: String, args: List<String>, timeoutMs: Long, read: (InputStream) -> Unit): AdbResult {
        val process = try {
            ProcessBuilder(listOf(adb) + args).start()
        } catch (e: Exception) {
            return AdbResult(-1, "", error = e.message ?: "adb didn't start")
        }
        val err = StringBuilder()
        val errThread = thread(name = "prism-adb-err", isDaemon = true) {
            runCatching {
                process.errorStream.bufferedReader().use { r ->
                    val buf = CharArray(2048)
                    var n: Int
                    while (r.read(buf).also { n = it } >= 0) {
                        if (err.length < 16_384) err.append(buf, 0, n)
                    }
                }
            }
        }
        val watchdog = thread(name = "prism-adb-watchdog", isDaemon = true) {
            try {
                Thread.sleep(timeoutMs)
                if (process.isAlive) process.destroyForcibly()
            } catch (_: InterruptedException) {
            }
        }
        return try {
            process.inputStream.use { input -> read(input) }
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                runCatching { process.destroyForcibly() }
                AdbResult(-1, err.toString(), timedOut = true)
            } else {
                errThread.join(500)
                AdbResult(process.exitValue(), err.toString())
            }
        } catch (e: PhoneTransferException) {
            runCatching { process.destroyForcibly() }
            throw e
        } catch (e: Exception) {
            runCatching { process.destroyForcibly() }
            AdbResult(-1, err.toString(), error = e.message)
        } finally {
            watchdog.interrupt()
            runCatching { process.destroy() }
        }
    }
}

@Serializable
private data class CompletedLine(val name: String, val sig: String)

@Serializable
private data class PartialMeta(val sig: String)

private data class FrameHeader(val name: String, val total: Long, val start: Long)

/**
 * Transfers a phone's compatible data to this computer over USB debugging (`adb`): Settings & Looks, Library,
 * History, Scan results, Downloads and Sing vocal stems. Sign-ins (Accounts) and the phone's own models never travel.
 *
 * The phone's [TransferProvider] exposes a [TransferManifest] and streams a [TransferWire] bundle with only the
 * entries the computer asks for, raw and uncompressed. This class keeps complete entries under
 * `<data>/phone-transfer/entries`, compares fingerprints, asks only for entries that changed (or appeared), and stages
 * the cache with [BackupRestore.stageTransfer]. A second transfer is therefore a sync, not a second copy of every
 * download and stem.
 *
 * An interrupted transfer leaves complete entries in the cache and the current entry in `partials/`; the next run
 * resumes that entry from its byte offset and skips the entries already saved, even if the phone was unplugged.
 */
class PhoneUsbTransfer(
    private val dataDir: File,
    private val findAdb: () -> String? = Adb::findOnThisPc,
    private val adb: PhoneTransferAdb = ProcessPhoneTransferAdb,
    private val authorities: List<String> = DEFAULT_AUTHORITIES,
    /** A dropped cable or a restarted phone process is retried this many times, continuing where it stopped. */
    private val retryAttempts: Int = 4,
    private val retryDelayMs: Long = 1500L,
) {
    private val cacheDir = File(dataDir, "phone-transfer")
    private val entriesDir = File(cacheDir, "entries")
    private val partialDir = File(cacheDir, "partials")
    private val partialMetaDir = File(cacheDir, "partial-meta")
    private val cachedManifestFile = File(cacheDir, "manifest.json")
    private val completedLogFile = File(cacheDir, "completed.log")
    private val backupManifestFile = File(cacheDir, "prism-backup.json")
    private val authorityFile = File(cacheDir, "authority.txt")

    /** Runs a transfer (blocking; call off the UI thread). Throws [PhoneTransferException] in the listener's words. */
    fun sync(progress: (PhoneTransferProgress) -> Unit = {}): PhoneTransferOutcome {
        var last: PhoneTransferException? = null
        for (attempt in 0 until retryAttempts.coerceAtLeast(1)) {
            try {
                return syncOnce(progress)
            } catch (e: PhoneTransferException) {
                last = e
                val wait = e.retryable && (!e.needsProgress || attempt > 0 || hasSavedProgress())
                if (!wait || attempt == retryAttempts - 1) throw e
                runCatching { Thread.sleep(retryDelayMs * (attempt + 1)) }
            }
        }
        throw last ?: PhoneTransferException(tr(R.string.d_transfer_failed_generic))
    }

    private fun hasSavedProgress(): Boolean =
        (completedLogFile.isFile && completedLogFile.length() > 0L) ||
            (partialDir.isDirectory && partialDir.walkTopDown().any { it.isFile })

    private fun syncOnce(progress: (PhoneTransferProgress) -> Unit): PhoneTransferOutcome {
        cacheDir.mkdirs()
        val adbPath = findAdb() ?: throw PhoneTransferException(tr(R.string.d_transfer_no_adb))
        val device = pickDevice(adbPath)
        val (remote, authority) = readManifest(adbPath, device.serial)
        validateManifest(remote)
        val remoteByName = remote.entries.associateBy { it.name }
        val cached = loadCachedManifest()
        val logLines = readCompletedLog()
        val hadLog = logLines.isNotEmpty()
        val stored = LinkedHashMap<String, String>()
        cached?.entries?.forEach { stored[it.name] = it.sig }
        logLines.forEach { stored[it.name] = it.sig }
        fun isComplete(e: TransferEntry): Boolean {
            if (stored[e.name] != e.sig) return false
            val f = cacheFile(e.name)
            return f.isFile && (e.size < 0 || f.length() == e.size)
        }
        val changed = remote.entries.filterNot(::isComplete)
        val deleted = stored.keys.filter { it !in remoteByName }
        val needsStage = changed.isNotEmpty() || deleted.isNotEmpty() || cached == null || !backupManifestFile.isFile || hadLog
        if (!needsStage) return PhoneTransferOutcome.UpToDate

        // Entries that have a matching partial are continued from its length; anything stale starts over.
        data class FetchPlan(val entry: TransferEntry, val resumeOffset: Long)
        val plans = ArrayList<FetchPlan>()
        for (e in changed) {
            val partial = partialFile(e.name)
            val meta = readPartialMeta(e.name)
            val length = if (partial.isFile) partial.length() else 0L
            val canResume = meta?.sig == e.sig && length > 0 && (e.size < 0 || length <= e.size)
            if (canResume) {
                plans += FetchPlan(e, length)
            } else {
                deletePartial(e.name)
                plans += FetchPlan(e, 0L)
            }
        }
        val resumed = plans.any { it.resumeOffset > 0 }
        val needed = changed.filter { it.size > 0 }.sumOf { it.size }
        val free = runCatching { dataDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        if (needed > 0 && free < needed + SPACE_RESERVE_BYTES) throw PhoneTransferException(tr(R.string.d_transfer_no_space))
        var totalBytes = plans.filter { it.entry.size >= 0 }.sumOf { it.entry.size }
        val unknownTotals = HashMap<String, Long>()
        var doneBytes = plans.sumOf { it.resumeOffset }
        var transferred = 0L
        var entriesDone = 0
        val entriesTotal = plans.size
        var currentName: String? = null
        var lastReport = 0L
        fun report(force: Boolean = false) {
            val now = System.nanoTime()
            if (!force && now - lastReport < 100_000_000L) return
            lastReport = now
            progress(
                PhoneTransferProgress(
                    bytesDone = doneBytes,
                    bytesTotal = maxOf(totalBytes, doneBytes),
                    entriesDone = entriesDone,
                    entriesTotal = entriesTotal,
                    currentName = currentName,
                    resumed = resumed,
                ),
            )
        }
        report(true)
        val onManifest: (String) -> Unit = { text ->
            val temp = File(cacheDir, "prism-backup.json.tmp")
            temp.writeText(text)
            moveReplacing(temp, backupManifestFile)
        }
        val onEntryStart: (TransferEntry, Long, Long) -> Unit = { e, total, _ ->
            if (e.size < 0 && unknownTotals.put(e.name, total) == null) totalBytes += total
            currentName = e.name
            report(true)
        }
        val onBytes: (Long) -> Unit = { n ->
            doneBytes += n
            transferred += n
            report(false)
        }
        val logWriter = if (plans.isNotEmpty()) {
            completedLogFile.parentFile?.mkdirs()
            FileOutputStream(completedLogFile, true).bufferedWriter(Charsets.UTF_8)
        } else null
        val onEntryDone: (TransferEntry) -> Unit = { e ->
            entriesDone++
            currentName = null
            logWriter?.let { w ->
                w.write(JSON.encodeToString(CompletedLine.serializer(), CompletedLine(e.name, e.sig)))
                w.newLine()
                w.flush()
            }
            report(true)
        }
        try {
            val allEntriesNeeded = plans.isNotEmpty() && plans.size == remote.entries.size && plans.all { it.resumeOffset == 0L }
            if (allEntriesNeeded) {
                // The first transfer (or every entry changed): one request for everything, as before.
                fetchBundle(adbPath, device.serial, authority, null, 0L, remoteByName, onManifest, onEntryStart, onBytes, onEntryDone)
            } else {
                val fresh = plans.filter { it.resumeOffset == 0L }.map { it.entry.name }
                for (names in batch(fresh)) {
                    fetchBundle(adbPath, device.serial, authority, names, 0L, remoteByName, onManifest, onEntryStart, onBytes, onEntryDone)
                }
                for (plan in plans) {
                    if (plan.resumeOffset <= 0L) continue
                    fetchBundle(
                        adbPath, device.serial, authority, listOf(plan.entry.name), plan.resumeOffset,
                        remoteByName, onManifest, onEntryStart, onBytes, onEntryDone,
                    )
                }
            }
            if (plans.isEmpty()) {
                // Deletions or changed manifest metadata only: fetch the fresh manifest and stage the current cache.
                fetchBundle(adbPath, device.serial, authority, emptyList(), 0L, remoteByName, onManifest, onEntryStart, onBytes, onEntryDone)
            }
        } finally {
            runCatching { logWriter?.close() }
        }
        for (e in remote.entries) {
            val f = cacheFile(e.name)
            if (!f.isFile || (e.size >= 0 && f.length() != e.size)) throw PhoneTransferException(tr(R.string.d_transfer_incomplete), retryable = true)
        }
        try {
            BackupRestore.stageTransfer(entriesDir, backupManifestFile, remote.entries, dataDir)
        } catch (e: PhoneBackupException) {
            throw PhoneTransferException(e.message ?: tr(R.string.d_transfer_bad_data), e)
        }
        // The restore is staged: drop entries the phone no longer has and remember what this computer now holds.
        if (entriesDir.isDirectory) entriesDir.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(entriesDir).invariantSeparatorsPath
            if (rel !in remoteByName) runCatching { f.delete() }
        }
        runCatching { partialDir.deleteRecursively() }
        runCatching { partialMetaDir.deleteRecursively() }
        runCatching { completedLogFile.delete() }
        writeCachedManifest(remote)
        return PhoneTransferOutcome.Staged(updated = changed.size, removed = deleted.size, bytes = transferred)
    }

    private fun pickDevice(adbPath: String): AdbDevice {
        val listed = adb.listDevices(adbPath)
        if (!listed.ok) throw PhoneTransferException(tr(R.string.d_transfer_adb_failed), retryable = true, needsProgress = true)
        val devices = Adb.parseDevices(listed.output)
        devices.firstOrNull { it.ready }?.let { return it }
        if (devices.any { it.unauthorized }) throw PhoneTransferException(tr(R.string.d_transfer_unauthorized), retryable = true, needsProgress = true)
        throw PhoneTransferException(tr(R.string.d_transfer_no_phone), retryable = true, needsProgress = true)
    }

    private fun candidateAuthorities(adbPath: String, serial: String): List<String> {
        val cached = runCatching { authorityFile.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()?.takeIf { it.isNotBlank() }
        val packages = adb.capture(adbPath, listOf("-s", serial, "shell", "pm", "list", "packages"))
        val discovered = if (packages.ok) packages.output.lineSequence()
            .map { it.trim().removePrefix("package:") }
            .filter { it.contains("prism", ignoreCase = true) }
            .map { "$it.transfer" }
            .toList() else emptyList()
        return (listOfNotNull(cached) + authorities + discovered).distinct()
    }

    private fun readManifest(adbPath: String, serial: String): Pair<TransferManifest, String> {
        for (authority in candidateAuthorities(adbPath, serial)) {
            val uri = "content://$authority/manifest"
            val out = java.io.ByteArrayOutputStream()
            val r = adb.stream(adbPath, listOf("-s", serial, "exec-out", "content", "read", "--uri", uri), 60_000) { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MANIFEST_MAX) throw PhoneTransferException(tr(R.string.d_transfer_bad_data))
                    out.write(buf, 0, n)
                }
            }
            if (r.timedOut) throw PhoneTransferException(tr(R.string.d_transfer_failed_generic), retryable = true)
            val text = out.toString(Charsets.UTF_8.name())
            val parsed = if (r.ok && text.isNotBlank()) {
                runCatching { JSON.decodeFromString(TransferManifest.serializer(), text) }.getOrNull()
            } else null
            if (parsed != null) {
                if (parsed.version > TransferManifest.VERSION) throw PhoneTransferException(tr(R.string.d_transfer_phone_newer))
                if (parsed.version < TransferManifest.VERSION) throw PhoneTransferException(tr(R.string.d_transfer_update_phone))
                runCatching { authorityFile.writeText(authority) }
                return parsed to authority
            }
        }
        throw PhoneTransferException(tr(R.string.d_transfer_no_app))
    }

    private fun validateManifest(m: TransferManifest) {
        if (m.version > TransferManifest.VERSION) throw PhoneTransferException(tr(R.string.d_transfer_phone_newer))
        if (m.version < TransferManifest.VERSION) throw PhoneTransferException(tr(R.string.d_transfer_update_phone))
        val names = m.entries.map { it.name }
        if (names.size != names.toSet().size || names.any { !BackupRestore.safeName(it) }) {
            throw PhoneTransferException(tr(R.string.d_transfer_bad_data), retryable = true)
        }
    }

    private fun fetchBundle(
        adbPath: String,
        serial: String,
        authority: String,
        names: List<String>?,
        offset: Long,
        remoteByName: Map<String, TransferEntry>,
        onManifest: (String) -> Unit,
        onEntryStart: (TransferEntry, Long, Long) -> Unit,
        onBytes: (Long) -> Unit,
        onEntryDone: (TransferEntry) -> Unit,
    ) {
        val query = if (names == null) "all=1" else {
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(names.joinToString("\n").toByteArray(Charsets.UTF_8))
            "names=$encoded" + if (offset > 0) "&offset=$offset" else ""
        }
        val uri = "content://$authority/bundle?$query"
        val requested = names?.toSet()
        val expectedStarts = names?.associateWith { if (names.size == 1) offset else 0L }.orEmpty()
        val seen = HashSet<String>()
        val r = adb.stream(adbPath, listOf("-s", serial, "exec-out", "content", "read", "--uri", uri), TRANSFER_TIMEOUT_MS) { raw ->
            val input = DataInputStream(raw.buffered(256 * 1024))
            val magic = ByteArray(TransferWire.MAGIC.length)
            readExactly(input, magic, 0, magic.size)
            if (!magic.contentEquals(TransferWire.MAGIC.toByteArray(Charsets.UTF_8))) throw badData()
            var sawManifest = false
            while (true) {
                val header = readFrameHeader(input) ?: break
                if (header.name == TransferWire.MANIFEST_ENTRY) {
                    if (header.start != 0L || header.total < 0 || header.total > MANIFEST_MAX) throw badData()
                    val bytes = ByteArray(header.total.toInt())
                    readExactly(input, bytes, 0, bytes.size)
                    val text = bytes.toString(Charsets.UTF_8)
                    validateBackupManifest(text)
                    onManifest(text)
                    sawManifest = true
                    continue
                }
                val e = remoteByName[header.name] ?: throw badData()
                if (!BackupRestore.safeName(header.name)) throw badData()
                if (requested != null && header.name !in requested) throw badData()
                if (!seen.add(header.name)) throw badData()
                val expectedStart = expectedStarts[header.name] ?: 0L
                if (header.start != expectedStart || header.total < 0 || header.total > MAX_ENTRY || header.start > header.total) throw badData()
                if (e.size >= 0 && header.total != e.size) throw badData()
                onEntryStart(e, header.total, header.start)
                val partial = partialFile(header.name)
                partial.parentFile.mkdirs()
                if (header.start == 0L) writePartialMeta(header.name, e.sig)
                else if (!partial.isFile || partial.length() != header.start) throw badData()
                FileOutputStream(partial, header.start > 0L).buffered(256 * 1024).use { out ->
                    copyFramePayload(input, out, header.total - header.start, onBytes)
                }
                if (partial.length() != header.total) throw badData()
                moveReplacing(partial, cacheFile(header.name))
                deletePartialMeta(header.name)
                onEntryDone(e)
            }
            if (!sawManifest) throw PhoneTransferException(tr(R.string.d_transfer_incomplete), retryable = true)
        }
        if (r.timedOut) throw PhoneTransferException(tr(R.string.d_transfer_failed_generic), retryable = true)
        if (!r.ok) throw PhoneTransferException(tr(R.string.d_transfer_incomplete), retryable = true)
        if (names != null) for (name in names) if (name !in seen) throw PhoneTransferException(tr(R.string.d_transfer_incomplete), retryable = true)
    }

    private fun readFrameHeader(input: DataInputStream): FrameHeader? {
        val first = input.read()
        if (first < 0) return null
        val rest = ByteArray(3)
        readExactly(input, rest, 0, 3)
        val nameLen = (first shl 24) or
            ((rest[0].toInt() and 0xff) shl 16) or
            ((rest[1].toInt() and 0xff) shl 8) or
            (rest[2].toInt() and 0xff)
        if (nameLen < 0 || nameLen > MAX_NAME_BYTES) throw badData()
        val nameBytes = ByteArray(nameLen)
        readExactly(input, nameBytes, 0, nameLen)
        val total = readLongExact(input)
        val start = readLongExact(input)
        return FrameHeader(String(nameBytes, Charsets.UTF_8), total, start)
    }

    private fun readLongExact(input: DataInputStream): Long {
        val b = ByteArray(8)
        readExactly(input, b, 0, 8)
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[i].toLong() and 0xff)
        return v
    }

    private fun readExactly(input: InputStream, buf: ByteArray, off: Int, len: Int) {
        var pos = off
        val end = off + len
        while (pos < end) {
            val n = input.read(buf, pos, end - pos)
            if (n < 0) throw PhoneTransferException(tr(R.string.d_transfer_incomplete), retryable = true)
            pos += n
        }
    }

    private fun copyFramePayload(input: InputStream, out: OutputStream, length: Long, onBytes: (Long) -> Unit) {
        val buf = ByteArray(256 * 1024)
        var remaining = length
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) throw PhoneTransferException(tr(R.string.d_transfer_incomplete), retryable = true)
            try {
                out.write(buf, 0, n)
            } catch (e: IOException) {
                throw PhoneTransferException(tr(R.string.d_transfer_disk_failed), e)
            }
            remaining -= n
            onBytes(n.toLong())
        }
    }

    private fun validateBackupManifest(text: String) {
        val manifest = runCatching { JSON.decodeFromString(PhoneBackup.Manifest.serializer(), text) }.getOrElse {
            throw PhoneTransferException(tr(R.string.d_transfer_bad_data), it, retryable = true)
        }
        if (manifest.app.isBlank() || manifest.bring || manifest.format > PhoneBackup.FORMAT || manifest.integrity != 0) {
            throw badData()
        }
    }

    private fun badData() = PhoneTransferException(tr(R.string.d_transfer_bad_data), retryable = true)

    private fun batch(names: List<String>): List<List<String>> {
        val out = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        var bytes = 0
        for (name in names) {
            val add = ((name.toByteArray(Charsets.UTF_8).size + 1) * 4 / 3) + 1
            if (cur.isNotEmpty() && (cur.size >= 200 || bytes + add > 6000)) {
                out += cur
                cur = ArrayList()
                bytes = 0
            }
            cur += name
            bytes += add
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    private fun cacheFile(name: String): File = File(entriesDir, name)

    private fun partialFile(name: String): File = File(partialDir, name)

    private fun partialMetaFile(name: String): File = File(partialMetaDir, name)

    private fun readPartialMeta(name: String): PartialMeta? = runCatching {
        val f = partialMetaFile(name)
        if (!f.isFile) null else JSON.decodeFromString(PartialMeta.serializer(), f.readText())
    }.getOrNull()

    private fun writePartialMeta(name: String, sig: String) {
        val f = partialMetaFile(name)
        f.parentFile?.mkdirs()
        runCatching { f.writeText(JSON.encodeToString(PartialMeta.serializer(), PartialMeta(sig))) }
    }

    private fun deletePartialMeta(name: String) {
        runCatching { partialMetaFile(name).delete() }
    }

    private fun deletePartial(name: String) {
        runCatching { partialFile(name).delete() }
        deletePartialMeta(name)
    }

    private fun readCompletedLog(): List<CompletedLine> {
        if (!completedLogFile.isFile) return emptyList()
        return runCatching {
            completedLogFile.readLines().mapNotNull { line ->
                line.takeIf { it.isNotBlank() }?.let {
                    runCatching { JSON.decodeFromString(CompletedLine.serializer(), it) }.getOrNull()
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun moveReplacing(from: File, to: File) {
        to.parentFile?.mkdirs()
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
    }

    private fun loadCachedManifest(): TransferManifest? = runCatching {
        cachedManifestFile.takeIf { it.isFile }?.let { JSON.decodeFromString(TransferManifest.serializer(), it.readText()) }
    }.getOrNull()

    private fun writeCachedManifest(m: TransferManifest) {
        val temp = File(cacheDir, "manifest.json.tmp")
        temp.writeText(JSON.encodeToString(TransferManifest.serializer(), m))
        moveReplacing(temp, cachedManifestFile)
    }

    companion object {
        val DEFAULT_AUTHORITIES = listOf("com.prismatica.music.transfer", "com.prism.music.transfer", "com.prismatica.music.dev.transfer")
        private const val MANIFEST_MAX = 128L * 1024 * 1024
        private const val MAX_ENTRY = 4L * 1024 * 1024 * 1024
        private const val MAX_NAME_BYTES = 4096
        private const val SPACE_RESERVE_BYTES = 128L * 1024 * 1024
        private const val TRANSFER_TIMEOUT_MS = 60 * 60_000L
        private val JSON = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}
