package desktop.data.backup

import com.prism.music.R
import com.prism.music.data.TransferManifest
import com.prism.music.tr
import desktop.sync.Adb
import desktop.sync.AdbDevice
import desktop.sync.AdbResult
import desktop.sync.ProcessAdbRunner
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/** What a phone transfer did. */
sealed interface PhoneTransferOutcome {
    /** Nothing on the phone changed since the last transfer. */
    data object UpToDate : PhoneTransferOutcome

    /** The changed entries were synced and staged; the caller restarts Prism to put them in place. */
    data class Staged(val updated: Int, val removed: Int, val bytes: Long) : PhoneTransferOutcome
}

/** A phone transfer that couldn't run, in words for the listener. */
class PhoneTransferException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Runs the `adb` commands a USB transfer needs (tests pass a fake). */
interface PhoneTransferAdb {
    fun listDevices(adb: String): AdbResult
    fun capture(adb: String, args: List<String>): AdbResult
    /** Runs adb and writes its stdout bytes to [to] (binary safe); returns the exit code and stderr as output. */
    fun stream(adb: String, args: List<String>, to: File, timeoutMs: Long): AdbResult
}

/** The real `adb` process: text commands through [ProcessAdbRunner], binary reads through `exec-out`. */
object ProcessPhoneTransferAdb : PhoneTransferAdb {
    override fun listDevices(adb: String): AdbResult = ProcessAdbRunner.run(adb, listOf("devices", "-l"), 10_000)

    override fun capture(adb: String, args: List<String>): AdbResult = ProcessAdbRunner.run(adb, args, 10_000)

    override fun stream(adb: String, args: List<String>, to: File, timeoutMs: Long): AdbResult {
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
            process.inputStream.use { input ->
                to.outputStream().buffered().use { out -> input.copyTo(out, 64 * 1024) }
            }
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                runCatching { process.destroyForcibly() }
                AdbResult(-1, err.toString(), timedOut = true)
            } else {
                errThread.join(500)
                AdbResult(process.exitValue(), err.toString())
            }
        } catch (e: Exception) {
            runCatching { process.destroyForcibly() }
            AdbResult(-1, err.toString(), error = e.message)
        } finally {
            watchdog.interrupt()
            runCatching { process.destroy() }
        }
    }
}

/**
 * Transfers a phone's compatible data to this computer over USB debugging (`adb`), in the phone backup format:
 * Settings & Looks, Library, History, Scan results, Downloads and Sing vocal stems. Sign-ins (Accounts) and the
 * phone's own models never travel.
 *
 * The phone's [TransferProvider] exposes a [TransferManifest] and streams a backup zip with only the entries the
 * computer asks for. This class keeps the entries it already has under `<data>/phone-transfer/entries`, compares
 * fingerprints, asks only for entries that changed (or appeared), removes entries the phone no longer has, and stages
 * the resulting backup with [BackupRestore.stageTransfer]. A second transfer is therefore a sync, not a second copy
 * of every download and stem.
 */
class PhoneUsbTransfer(
    private val dataDir: File,
    private val findAdb: () -> String? = Adb::findOnThisPc,
    private val adb: PhoneTransferAdb = ProcessPhoneTransferAdb,
    private val authorities: List<String> = DEFAULT_AUTHORITIES,
) {
    private val cacheDir = File(dataDir, "phone-transfer")
    private val entriesDir = File(cacheDir, "entries")
    private val cachedManifestFile = File(cacheDir, "manifest.json")
    private val backupManifestFile = File(cacheDir, "prism-backup.json")
    private val authorityFile = File(cacheDir, "authority.txt")

    /** Runs a transfer (blocking; call off the UI thread). Throws [PhoneTransferException] in the listener's words. */
    fun sync(): PhoneTransferOutcome {
        cacheDir.mkdirs()
        val adbPath = findAdb() ?: throw PhoneTransferException(tr(R.string.d_transfer_no_adb))
        val device = pickDevice(adbPath)
        val (remote, authority) = readManifest(adbPath, device.serial)
        validateManifest(remote)
        val remoteByName = remote.entries.associateBy { it.name }
        val cached = loadCachedManifest()
        val cachedByName = cached?.entries?.associateBy { it.name }.orEmpty()
        val changed = remote.entries.filter { e ->
            val old = cachedByName[e.name]
            val file = cacheFile(e.name)
            old == null || old.sig != e.sig || !file.isFile || (e.size >= 0 && file.length() != e.size)
        }
        val deleted = cached?.entries?.map { it.name }?.filter { it !in remoteByName }.orEmpty()
        val first = cached == null || !backupManifestFile.isFile
        val tempZip = File(cacheDir, "transfer.tmp.zip")
        var transferred = 0L
        try {
            if (first) {
                entriesDir.deleteRecursively()
                entriesDir.mkdirs()
                fetchBundle(adbPath, device.serial, authority, null, tempZip)
                transferred += tempZip.length()
                extractBundle(tempZip, remote.entries.map { it.name }.toSet())
            } else if (changed.isNotEmpty() || deleted.isNotEmpty()) {
                val batches = if (changed.isEmpty()) listOf(emptyList()) else batch(changed.map { it.name })
                for (names in batches) {
                    fetchBundle(adbPath, device.serial, authority, names, tempZip)
                    transferred += tempZip.length()
                    extractBundle(tempZip, names.toSet())
                }
            }
        } finally {
            tempZip.delete()
        }
        for (e in remote.entries) {
            val f = cacheFile(e.name)
            if (!f.isFile || (e.size >= 0 && f.length() != e.size)) throw PhoneTransferException(tr(R.string.d_transfer_incomplete))
        }
        if (!first && changed.isEmpty() && deleted.isEmpty()) return PhoneTransferOutcome.UpToDate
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
        writeCachedManifest(remote)
        return PhoneTransferOutcome.Staged(updated = changed.size, removed = deleted.size, bytes = transferred)
    }

    private fun pickDevice(adbPath: String): AdbDevice {
        val listed = adb.listDevices(adbPath)
        if (!listed.ok) throw PhoneTransferException(tr(R.string.d_transfer_adb_failed))
        val devices = Adb.parseDevices(listed.output)
        devices.firstOrNull { it.ready }?.let { return it }
        if (devices.any { it.unauthorized }) throw PhoneTransferException(tr(R.string.d_transfer_unauthorized))
        throw PhoneTransferException(tr(R.string.d_transfer_no_phone))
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
        val tmp = File(cacheDir, "manifest.tmp")
        try {
            for (authority in candidateAuthorities(adbPath, serial)) {
                tmp.delete()
                val uri = "content://$authority/manifest"
                val r = adb.stream(adbPath, listOf("-s", serial, "exec-out", "content", "read", "--uri", uri), tmp, 60_000)
                if (r.timedOut) throw PhoneTransferException(tr(R.string.d_transfer_failed_generic))
                val text = runCatching { tmp.takeIf { it.isFile }?.readText() }.getOrNull().orEmpty()
                val parsed = if (r.ok && text.isNotBlank()) {
                    runCatching { JSON.decodeFromString(TransferManifest.serializer(), text) }.getOrNull()
                } else null
                if (parsed != null) {
                    if (parsed.version > TransferManifest.VERSION) throw PhoneTransferException(tr(R.string.d_transfer_phone_newer))
                    runCatching { authorityFile.writeText(authority) }
                    return parsed to authority
                }
            }
        } finally {
            tmp.delete()
        }
        throw PhoneTransferException(tr(R.string.d_transfer_no_app))
    }

    private fun validateManifest(m: TransferManifest) {
        if (m.version > TransferManifest.VERSION) throw PhoneTransferException(tr(R.string.d_transfer_phone_newer))
        val names = m.entries.map { it.name }
        if (names.size != names.toSet().size || names.any { !BackupRestore.safeName(it) }) {
            throw PhoneTransferException(tr(R.string.d_transfer_bad_data))
        }
    }

    private fun fetchBundle(adbPath: String, serial: String, authority: String, names: List<String>?, to: File) {
        val query = if (names == null) "all=1" else {
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(names.joinToString("\n").toByteArray(Charsets.UTF_8))
            "names=$encoded"
        }
        val uri = "content://$authority/bundle?$query"
        val r = adb.stream(adbPath, listOf("-s", serial, "exec-out", "content", "read", "--uri", uri), to, TRANSFER_TIMEOUT_MS)
        if (r.timedOut) throw PhoneTransferException(tr(R.string.d_transfer_failed_generic))
        if (!r.ok) throw PhoneTransferException(tr(R.string.d_transfer_failed_generic))
    }

    /** Unpacks the manifest and [allowed] entries from a transfer bundle into the cache. */
    private fun extractBundle(zip: File, allowed: Set<String>) {
        val zf = try {
            ZipFile(zip)
        } catch (e: ZipException) {
            throw PhoneTransferException(tr(R.string.d_transfer_bad_data), e)
        } catch (e: IOException) {
            throw PhoneTransferException(tr(R.string.d_transfer_bad_data), e)
        }
        zf.use { z ->
            val seen = HashSet<String>()
            var manifestBytes: ByteArray? = null
            for (e in z.entries().asSequence().filter { !it.isDirectory }) {
                if (!seen.add(e.name)) throw PhoneTransferException(tr(R.string.d_transfer_bad_data))
                if (e.name == PhoneBackup.MANIFEST) {
                    manifestBytes = readEntry(z, e, MANIFEST_MAX)
                    continue
                }
                if (e.name !in allowed || !BackupRestore.safeName(e.name)) continue
                val target = cacheFile(e.name)
                val temp = File(target.parentFile, target.name + ".tmp")
                temp.parentFile.mkdirs()
                try {
                    copyChecked(z, e, temp, MAX_ENTRY)
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                } finally {
                    temp.delete()
                }
            }
            val bytes = manifestBytes ?: throw PhoneTransferException(tr(R.string.d_transfer_incomplete))
            val text = bytes.toString(Charsets.UTF_8)
            val manifest = runCatching { JSON.decodeFromString(PhoneBackup.Manifest.serializer(), text) }.getOrElse {
                throw PhoneTransferException(tr(R.string.d_transfer_bad_data), it)
            }
            if (manifest.app.isBlank() || manifest.bring || manifest.format > PhoneBackup.FORMAT) {
                throw PhoneTransferException(tr(R.string.d_transfer_bad_data))
            }
            val temp = File(backupManifestFile.parentFile, backupManifestFile.name + ".tmp")
            temp.writeText(text)
            if (!temp.renameTo(backupManifestFile)) {
                temp.copyTo(backupManifestFile, overwrite = true)
                temp.delete()
            }
        }
    }

    private fun readEntry(z: ZipFile, e: java.util.zip.ZipEntry, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        copyChecked(z, e, out, max)
        return out.toByteArray()
    }

    private fun copyChecked(z: ZipFile, e: java.util.zip.ZipEntry, to: File, max: Long) {
        to.outputStream().buffered().use { out -> copyChecked(z, e, out, max) }
    }

    private fun copyChecked(z: ZipFile, e: java.util.zip.ZipEntry, out: java.io.OutputStream, max: Long) {
        val input = try {
            z.getInputStream(e)
        } catch (x: IOException) {
            throw PhoneTransferException(tr(R.string.d_transfer_bad_data), x)
        }
        input.use { src ->
            val crc = CRC32()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                total += n
                if (total > max) throw PhoneTransferException(tr(R.string.d_transfer_bad_data))
                crc.update(buf, 0, n)
                out.write(buf, 0, n)
            }
            if (e.size >= 0 && e.size != total) throw PhoneTransferException(tr(R.string.d_transfer_bad_data))
            if (e.crc >= 0 && e.crc != crc.value) throw PhoneTransferException(tr(R.string.d_transfer_bad_data))
        }
    }

    private fun batch(names: List<String>): List<List<String>> {
        val out = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        var bytes = 0
        for (name in names) {
            val add = name.toByteArray(Charsets.UTF_8).size + 1
            if (cur.isNotEmpty() && (cur.size >= 25 || bytes + add > 1500)) {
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

    private fun loadCachedManifest(): TransferManifest? = runCatching {
        cachedManifestFile.takeIf { it.isFile }?.let { JSON.decodeFromString(TransferManifest.serializer(), it.readText()) }
    }.getOrNull()

    private fun writeCachedManifest(m: TransferManifest) {
        val temp = File(cacheDir, "manifest.json.tmp")
        temp.writeText(JSON.encodeToString(TransferManifest.serializer(), m))
        if (!temp.renameTo(cachedManifestFile)) {
            temp.copyTo(cachedManifestFile, overwrite = true)
            temp.delete()
        }
    }

    companion object {
        val DEFAULT_AUTHORITIES = listOf("com.prismatica.music.transfer", "com.prism.music.transfer", "com.prismatica.music.dev.transfer")
        private const val MANIFEST_MAX = 32L * 1024 * 1024
        private const val MAX_ENTRY = 4L * 1024 * 1024 * 1024
        private const val TRANSFER_TIMEOUT_MS = 60 * 60_000L
        private val JSON = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}
