package desktop.sync

import com.prism.music.sync.link.SyncIds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit

/** One line of `adb devices -l`: the serial, its state (`device`, `unauthorized`, `offline`, …) and device metadata. */
data class AdbDevice(
    val serial: String,
    val state: String,
    val model: String? = null,
    val product: String? = null,
    val transportId: String? = null,
) {
    val ready: Boolean get() = state == "device"
    val unauthorized: Boolean get() = state == "unauthorized"

    /** The model with spaces ("Pixel_9_Pro" → "Pixel 9 Pro"), or the serial. */
    val name: String get() = if (model.isNullOrEmpty()) serial else model.replace('_', ' ')

    /** Uniquely identifies one physical attach: a reconnect gets a new transport id and needs its reverse again. */
    val attachKey: String get() = "$serial#${transportId.orEmpty()}"
}

/** Result of a single adb CLI invocation. */
data class AdbResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false,
    val error: String? = null,
) {
    val ok: Boolean get() = !timedOut && error == null && exitCode == 0

    fun describe(): String = when {
        timedOut -> "timed out"
        error != null -> error
        exitCode == 0 -> "ok"
        else -> "exit $exitCode: ${output.trim()}"
    }
}

/** Runs `adb` with arguments (tests pass a fake). */
fun interface AdbRunner {
    fun run(adb: String, args: List<String>, timeoutMs: Long): AdbResult
}

/** Runs `adb` as a child process with no console window, killing only itself on timeout. */
object ProcessAdbRunner : AdbRunner {
    override fun run(adb: String, args: List<String>, timeoutMs: Long): AdbResult {
        val process = try {
            ProcessBuilder(listOf(adb) + args).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return AdbResult(-1, "", error = e.message ?: "adb didn't start")
        }
        return try {
            val out = StringBuilder()
            val reader = Thread({
                runCatching {
                    process.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(2048)
                        var n: Int
                        while (r.read(buf).also { n = it } >= 0) out.append(buf, 0, n)
                    }
                }
            }, "prism-adb-io").apply { isDaemon = true; start() }
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                runCatching { process.destroyForcibly() }
                return AdbResult(-1, out.toString(), timedOut = true)
            }
            reader.join(500)
            AdbResult(process.exitValue(), out.toString())
        } catch (e: InterruptedException) {
            runCatching { process.destroyForcibly() }
            Thread.currentThread().interrupt()
            AdbResult(-1, "", timedOut = true)
        }
    }
}

/** Parsing `adb` output and locating the `adb` binary on this computer. */
object Adb {
    fun parseDevices(output: String): List<AdbDevice> {
        val devices = mutableListOf<AdbDevice>()
        for (raw in output.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('*') || line.startsWith("List of devices")) continue
            val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.size < 2) continue
            fun field(key: String): String? =
                parts.drop(2).firstOrNull { it.startsWith("$key:") }?.substring(key.length + 1)
            val state = if (parts[1] == "no") "no permissions" else parts[1]
            devices += AdbDevice(parts[0], state, field("model"), field("product"), field("transport_id"))
        }
        return devices
    }

    /** Whether `adb reverse --list` or `adb forward --list` contains a mapping from [first] to [second]. */
    fun hasMapping(output: String, first: String, second: String): Boolean {
        for (raw in output.lineSequence()) {
            val parts = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.size >= 2 && parts[parts.size - 2] == first && parts[parts.size - 1] == second) return true
        }
        return false
    }

    fun candidates(
        pathEnv: String? = System.getenv("PATH"),
        localAppData: String? = System.getenv("LOCALAPPDATA"),
        androidHome: String? = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT"),
        userHome: String? = System.getProperty("user.home"),
        isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows"),
    ): List<String> {
        val exe = if (isWindows) "adb.exe" else "adb"
        val list = LinkedHashSet<String>()
        if (!pathEnv.isNullOrBlank()) {
            for (dir in pathEnv.split(File.pathSeparatorChar)) {
                val d = dir.trim().trim('"')
                if (d.isNotEmpty()) list += File(d, exe).path
            }
        }
        if (!androidHome.isNullOrBlank()) {
            list += File(File(androidHome, "platform-tools"), exe).path
        }
        if (isWindows && !localAppData.isNullOrBlank()) {
            list += File(localAppData, "Android\\Sdk\\platform-tools\\adb.exe").path
            list += File(localAppData, "PrismaticaBridge\\platform-tools\\adb.exe").path
        } else if (!userHome.isNullOrBlank()) {
            list += File(userHome, "Android/Sdk/platform-tools/adb").path
            list += File(userHome, "Library/Android/sdk/platform-tools/adb").path
        }
        return list.toList()
    }

    fun findOnThisPc(): String? = candidates().firstOrNull { File(it).isFile }
}

/** A USB-connected phone reachable on `127.0.0.1:[localForwardPort]` (via `adb forward`). */
data class UsbForwardedPeer(
    val device: AdbDevice,
    val localForwardPort: Int,
)

/** Overall state of the USB-ADB link. */
enum class UsbAdbState { Off, Starting, NeedsTools, NoPhone, Unauthorized, Ready, Failed }

data class UsbAdbStatus(
    val state: UsbAdbState,
    val device: String? = null,
    val error: String? = null,
)

/**
 * USB-ADB transport helper for [DesktopSyncLink]: finds `adb`, ensures its server runs (`start-server`, never
 * `kill-server`), and polls connected USB phones. For each authorized phone (`state == "device"`):
 * - sets up `adb -s <serial> reverse tcp:<remotePort> tcp:<localPort>` so the phone can reach this computer's sync
 *   server at `127.0.0.1:<remotePort>`;
 * - sets up `adb -s <serial> forward tcp:0 tcp:<peerPort>` so this computer can reach the phone's sync server at
 *   `127.0.0.1:<assignedPort>` (published in [forwardedPeers] for loopback peer discovery).
 *
 * All ADB failures (missing binary, timeout, unauthorized phone) are reflected in [status] and never throw. On [close],
 * only the reverses and forwards created by this instance are removed.
 */
class UsbAdbLink(
    private val scope: CoroutineScope,
    /** The port the phone connects to on its own loopback (`adb reverse tcp:<remoteSyncPort> ...`). */
    private val remoteSyncPort: Int = SyncIds.PORT,
    /** The port the phone's sync server listens on (`adb forward tcp:0 tcp:<peerPort>`). */
    private val peerPort: Int = SyncIds.PORT,
    private val runner: AdbRunner = ProcessAdbRunner,
    private val findAdb: () -> String? = Adb::findOnThisPc,
    private val pollMs: Long = POLL_MS,
    private val callTimeoutMs: Long = CALL_TIMEOUT_MS,
) : Closeable {

    private val lock = Any()
    private val reversed = LinkedHashMap<String, ActiveTunnel>() // attachKey -> tunnel
    @Volatile private var localSyncPort: Int = remoteSyncPort
    @Volatile private var serverStarted: Boolean = false
    @Volatile private var lastAdb: String? = null
    @Volatile private var closed: Boolean = false
    private var polls: Int = 0
    private var watchJob: Job? = null

    private data class ActiveTunnel(
        val device: AdbDevice,
        val localSyncPort: Int,
        val localForwardPort: Int?,
    )

    private val _status = MutableStateFlow(UsbAdbStatus(UsbAdbState.Starting))
    val status: StateFlow<UsbAdbStatus> = _status.asStateFlow()

    private val _readyDevices = MutableStateFlow<List<AdbDevice>>(emptyList())
    val readyDevices: StateFlow<List<AdbDevice>> = _readyDevices.asStateFlow()

    private val _forwardedPeers = MutableStateFlow<List<UsbForwardedPeer>>(emptyList())
    val forwardedPeers: StateFlow<List<UsbForwardedPeer>> = _forwardedPeers.asStateFlow()

    /** Updates the local port this computer's [com.prism.music.sync.link.SyncNode] actually bound to. */
    fun setLocalSyncPort(port: Int) {
        if (port !in 1_024..65_535) return
        val changed = synchronized(lock) {
            if (localSyncPort == port) false else { localSyncPort = port; true }
        }
        if (changed && !closed) {
            scope.launch(Dispatchers.IO) { runCatching { pollOnce() } }
        }
    }

    /** Starts polling for USB-connected phones (idempotent). */
    fun start() {
        synchronized(lock) {
            if (closed || watchJob != null) return
            watchJob = scope.launch(Dispatchers.IO) {
                while (isActive && !closed) {
                    runCatching { pollOnce() }.onFailure { e ->
                        _status.value = UsbAdbStatus(UsbAdbState.Failed, error = e.message)
                    }
                    delay(pollMs)
                }
            }
        }
    }

    /** Runs one poll cycle (public for tests). */
    fun pollOnce() {
        if (closed) return
        val adb = findAdb()
        if (adb == null) {
            serverStarted = false
            clearTracked()
            _status.value = UsbAdbStatus(UsbAdbState.NeedsTools)
            return
        }
        if (adb != lastAdb) {
            lastAdb = adb
            serverStarted = false
        }
        if (!serverStarted) {
            val started = runner.run(adb, listOf("start-server"), callTimeoutMs)
            if (!started.ok) {
                _status.value = UsbAdbStatus(UsbAdbState.Failed, error = if (started.timedOut) "adb didn't answer" else "adb didn't start")
                return
            }
            serverStarted = true
        }

        val listed = runner.run(adb, listOf("devices", "-l"), callTimeoutMs)
        if (!listed.ok) {
            serverStarted = false
            _status.value = UsbAdbStatus(UsbAdbState.Failed, error = if (listed.timedOut) "adb didn't answer" else "adb devices failed")
            return
        }

        val devices = Adb.parseDevices(listed.output)
        val verify = (++polls % VERIFY_EVERY_POLLS) == 0
        val currentLocalPort = localSyncPort
        val remoteSpec = "tcp:$remoteSyncPort"
        val localSpec = "tcp:$currentLocalPort"
        val peerSpec = "tcp:$peerPort"

        // Drop tunnels for unplugged or reconnected devices.
        synchronized(lock) {
            val activeKeys = devices.filter { it.ready }.map { it.attachKey }.toSet()
            reversed.keys.retainAll(activeKeys)
        }

        var readyDevice: AdbDevice? = null
        var failure: String? = null

        for (d in devices.filter { it.ready }) {
            var existing = synchronized(lock) { reversed[d.attachKey] }
            var needsReverse = existing == null || existing.localSyncPort != currentLocalPort
            if (!needsReverse && verify) {
                val revList = runner.run(adb, listOf("-s", d.serial, "reverse", "--list"), callTimeoutMs)
                if (revList.ok && !Adb.hasMapping(revList.output, remoteSpec, localSpec)) {
                    needsReverse = true
                }
            }
            if (needsReverse) {
                val r = runner.run(adb, listOf("-s", d.serial, "reverse", remoteSpec, localSpec), callTimeoutMs)
                if (!r.ok) {
                    failure = "reverse on ${d.name}: ${r.describe()}"
                    continue
                }
            }

            var forwardPort = existing?.localForwardPort
            var needsForward = forwardPort == null
            if (!needsForward && verify) {
                val fwdList = runner.run(adb, listOf("-s", d.serial, "forward", "--list"), callTimeoutMs)
                if (fwdList.ok && !Adb.hasMapping(fwdList.output, "tcp:$forwardPort", peerSpec)) {
                    needsForward = true
                }
            }
            if (needsForward) {
                val f = runner.run(adb, listOf("-s", d.serial, "forward", "tcp:0", peerSpec), callTimeoutMs)
                if (f.ok) {
                    forwardPort = f.output.trim().lineSequence().firstOrNull()?.trim()?.toIntOrNull()
                        ?.takeIf { it in 1_024..65_535 }
                }
            }

            synchronized(lock) {
                reversed[d.attachKey] = ActiveTunnel(d, currentLocalPort, forwardPort)
            }
            if (readyDevice == null) readyDevice = d
        }

        publishSnapshot()

        val unauth = devices.firstOrNull { it.unauthorized }
        _status.value = when {
            readyDevice != null -> UsbAdbStatus(UsbAdbState.Ready, device = readyDevice.name)
            unauth != null -> UsbAdbStatus(UsbAdbState.Unauthorized, device = unauth.name)
            failure != null -> UsbAdbStatus(UsbAdbState.Failed, error = failure)
            else -> UsbAdbStatus(UsbAdbState.NoPhone)
        }
    }

    private fun clearTracked() {
        synchronized(lock) { reversed.clear() }
        publishSnapshot()
    }

    private fun publishSnapshot() {
        val tunnels = synchronized(lock) { reversed.values.toList() }
        _readyDevices.value = tunnels.map { it.device }
        _forwardedPeers.value = tunnels.mapNotNull { t ->
            t.localForwardPort?.let { p -> UsbForwardedPeer(t.device, p) }
        }
    }

    override fun close() {
        val tunnels: List<ActiveTunnel>
        val job: Job?
        synchronized(lock) {
            if (closed) return
            closed = true
            job = watchJob
            watchJob = null
            tunnels = reversed.values.toList()
            reversed.clear()
        }
        job?.cancel()
        publishSnapshot()
        _status.value = UsbAdbStatus(UsbAdbState.Off)
        val adb = if (tunnels.isNotEmpty()) findAdb() else null
        if (adb != null) {
            val remoteSpec = "tcp:$remoteSyncPort"
            for (t in tunnels) {
                runCatching { runner.run(adb, listOf("-s", t.device.serial, "reverse", "--remove", remoteSpec), callTimeoutMs) }
                t.localForwardPort?.let { fp ->
                    runCatching { runner.run(adb, listOf("-s", t.device.serial, "forward", "--remove", "tcp:$fp"), callTimeoutMs) }
                }
            }
        }
    }

    companion object {
        const val POLL_MS = 3_000L
        const val CALL_TIMEOUT_MS = 10_000L
        const val VERIFY_EVERY_POLLS = 5
    }
}
