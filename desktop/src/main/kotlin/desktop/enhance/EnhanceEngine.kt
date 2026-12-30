package desktop.enhance

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Where the GPU lyrics & vocal enhancement engine lives on disk (`<data>/enhance`). */
class EnhancePaths(val root: File) {
    private val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    val venv: File get() = File(root, "venv")
    val python: File get() = if (isWindows) File(venv, "Scripts/python.exe") else File(venv, "bin/python")
    val script: File get() = File(root, "prism_enhance.py")
    val models: File get() = File(root, "models")
    val work: File get() = File(root, "work")
    /** Written by a setup whose GPU check passed: the models' versions and the GPU name. */
    val ready: File get() = File(root, "ready.json")
    val setupLog: File get() = File(root, "setup.log")
    val helperLog: File get() = File(root, "helper.log")

    companion object {
        fun forDataDir(dataDir: File): EnhancePaths = EnhancePaths(File(dataDir, "enhance"))

        fun default(): EnhancePaths {
            val localAppData = System.getenv("LOCALAPPDATA")
            val base = if (!localAppData.isNullOrBlank()) {
                File(localAppData, "Prism")
            } else {
                File(System.getProperty("user.home"), ".local/share/Prism")
            }
            return EnhancePaths(File(base, "enhance"))
        }
    }
}

/** What a finished setup recorded in `ready.json`. */
data class EnhanceInstall(
    val separator: String,
    val aligner: String,
    val device: String,
    val backend: String = "",
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun read(paths: EnhancePaths): EnhanceInstall? {
            if (!paths.ready.isFile || !paths.python.isFile || !paths.script.isFile) return null
            return runCatching {
                val obj = json.parseToJsonElement(paths.ready.readText(StandardCharsets.UTF_8)).jsonObject
                val sep = obj["separator"]?.jsonPrimitive?.content.orEmpty()
                val ali = obj["aligner"]?.jsonPrimitive?.content.orEmpty()
                if (sep.isEmpty() || ali.isEmpty()) return null
                EnhanceInstall(
                    separator = sep,
                    aligner = ali,
                    device = obj["device"]?.jsonPrimitive?.content.orEmpty(),
                    backend = obj["backend"]?.jsonPrimitive?.content.orEmpty(),
                )
            }.getOrNull()
        }
    }
}

enum class EngineState {
    NotSetUp,
    SettingUp,
    Starting,
    Ready,
    Failed,
}

/** The GPU enhancement engine's current status, for settings UI and phone offload status queries. */
data class EngineStatus(
    val state: EngineState,
    val separatorVersion: String = "",
    val alignerVersion: String = "",
    val detail: String = "",
    val progress: Double? = null,
) {
    val ready: Boolean get() = state == EngineState.Ready
    val canSeparate: Boolean get() = ready
    val canAlign: Boolean get() = ready

    fun describe(): String = when (state) {
        EngineState.NotSetUp -> if (detail.isNotEmpty()) {
            "Setting up failed ($detail)"
        } else {
            "Not set up. Times lyrics word by word and separates vocals on this PC's GPU (AMD ROCm or NVIDIA CUDA; ~8 GB download)"
        }
        EngineState.SettingUp -> {
            val pct = progress?.let { " (${(it * 100).toInt()}%)" }.orEmpty()
            "Setting up: $detail$pct"
        }
        EngineState.Starting -> "Starting GPU engine…"
        EngineState.Ready -> if (detail.isNotEmpty()) "Ready on $detail" else "Ready"
        EngineState.Failed -> detail.ifEmpty { "Failed" }
    }

    companion object {
        val NotSetUp = EngineStatus(EngineState.NotSetUp)
    }
}

/** Separate a song (16-bit LE interleaved PCM file) into its vocals and instrumental stems. */
data class SeparateRequest(
    val input: File,
    val sampleRate: Int,
    val channels: Int,
    val vocals: File,
    val instrumental: File,
)

data class SeparateResult(
    val frames: Long,
    val seconds: Double,
)

/** One piece of a song (song ms) and its units to align. */
data class AlignPiece(
    val fromMs: Long,
    val toMs: Long,
    val units: List<String>,
)

/** Time the units of each piece in a song (16-bit LE PCM file). */
data class AlignRequest(
    val input: File,
    val sampleRate: Int,
    val channels: Int,
    val pieces: List<AlignPiece>,
)

/** Aligned timestamps for one [AlignPiece]. */
class AlignedPieceResult(
    val confidence: Float,
    val starts: LongArray,
    val ends: LongArray,
    val certainty: FloatArray? = null,
)

/**
 * The GPU lyrics alignment & vocal separation engine as a persistent Python helper process
 * (`resources/enhance/prism_enhance.py`): started on the first job, kept warm while jobs arrive,
 * and stopped after [IDLE_STOP_MS] without activity (its models hold ~3 GB of GPU memory).
 *
 * Talks UTF-8 JSON lines over stdin/stdout; stderr is captured to `helper.log`.
 */
class EnhanceEngine(
    val paths: EnhancePaths,
    private val log: (String) -> Unit = { System.err.println(it) },
) : Closeable {
    companion object {
        const val IDLE_STOP_MS = 10 * 60_000L
        private const val START_TIMEOUT_MS = 3 * 60_000L
        private const val MAX_HELPER_LOG_BYTES = 4L * 1024 * 1024
        private val LOG_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val stateLock = Any()
    private val startMutex = Mutex()
    private val jobMutex = Mutex()
    private val stdinLock = Any()

    private val _status = MutableStateFlow(EngineStatus.NotSetUp)
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private data class Pending(
        val answer: CompletableDeferred<JsonObject>,
        val onProgress: (Float) -> Unit,
    )

    private val pending = ConcurrentHashMap<Long, Pending>()
    private val lastErrors = ArrayDeque<String>()
    private val nextId = AtomicLong(0)

    @Volatile private var process: Process? = null
    @Volatile private var processIn: BufferedWriter? = null
    @Volatile private var readySignal: CompletableDeferred<JsonObject>? = null
    @Volatile private var settingUp = false
    @Volatile private var stopping = false
    private var idleTimer: Timer? = null

    init {
        refresh()
    }

    private fun setStatus(next: EngineStatus) {
        _status.value = next
    }

    /** Re-reads `ready.json` from disk (after setup, removal, or recovery). */
    fun refresh(failure: String? = null) {
        if (settingUp) return
        val install = EnhanceInstall.read(paths)
        when {
            install == null -> setStatus(EngineStatus.NotSetUp)
            failure != null -> setStatus(EngineStatus(EngineState.Failed, install.separator, install.aligner, failure))
            else -> setStatus(EngineStatus(EngineState.Ready, install.separator, install.aligner, install.device))
        }
    }

    /** Marks setup in progress and stops any running helper so files can be replaced. */
    fun beginSetup() {
        settingUp = true
        stopProcess("setting up")
        setStatus(EngineStatus(EngineState.SettingUp, detail = "starting"))
    }

    fun showSetup(detail: String, progress: Double? = null) {
        setStatus(EngineStatus(EngineState.SettingUp, detail = detail, progress = progress))
    }

    fun endSetup(failure: String?) {
        settingUp = false
        when {
            failure == null -> refresh()
            EnhanceInstall.read(paths) == null -> setStatus(EngineStatus(EngineState.NotSetUp, detail = failure))
            else -> refresh(failure)
        }
    }

    /** Starts the Python helper process if not already running and ready. */
    suspend fun ensureStarted() {
        startMutex.withLock {
            val current = process
            val ready = readySignal
            if (current != null && current.isAlive && ready != null && ready.isCompleted && !ready.isCancelled) {
                return
            }
            val install = EnhanceInstall.read(paths)
                ?: throw IllegalStateException("the GPU lyrics engine isn't set up on this PC")
            stopProcess(null)
            runCatching { updateHelper() }.onFailure {
                log("enhance: couldn't update helper script: ${it.message}")
            }
            log("enhance: starting GPU engine")
            val startedAt = System.nanoTime()
            val signal = CompletableDeferred<JsonObject>()
            readySignal = signal

            val pb = ProcessBuilder(paths.python.absolutePath, "-I", paths.script.absolutePath, "--models", paths.models.absolutePath)
                .directory(paths.root)
            val proc = withContext(Dispatchers.IO) { pb.start() }
            val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8))
            synchronized(stateLock) {
                process = proc
                processIn = writer
            }
            startReaders(proc, signal)

            val hello = try {
                withTimeout(START_TIMEOUT_MS) { signal.await() }
            } catch (e: CancellationException) {
                if (!proc.isAlive) stopProcess(null)
                throw e
            } catch (_: Exception) {
                stopProcess("it took too long to start")
                refresh("it took too long to start")
                throw IllegalStateException("the GPU lyrics engine took too long to start")
            }

            val fatal = hello["fatal"]?.jsonPrimitive?.content
            if (fatal != null) {
                stopProcess(null)
                refresh(fatal)
                throw IllegalStateException(fatal)
            }
            val device = hello["device"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: install.device
            val elapsed = (System.nanoTime() - startedAt) / 1e9
            val torchVer = hello["torch"]?.jsonPrimitive?.content.orEmpty()
            val sepVer = hello["separator"]?.jsonPrimitive?.content.orEmpty().ifBlank { install.separator }
            val aliVer = hello["aligner"]?.jsonPrimitive?.content.orEmpty().ifBlank { install.aligner }
            log("enhance: engine ready on $device in ${"%.1f".format(elapsed)} s (torch $torchVer, $sepVer, $aliVer)")
            setStatus(EngineStatus(EngineState.Ready, sepVer, aliVer, device))
            touchIdle()
        }
    }

    /** Separates [request.input] into [request.vocals] and [request.instrumental] on the GPU. */
    suspend fun separate(request: SeparateRequest, onProgress: (Float) -> Unit = {}): SeparateResult {
        ensureStarted()
        val payload = buildJsonObject {
            put("op", "separate")
            put("input", request.input.absolutePath)
            put("rate", request.sampleRate)
            put("channels", request.channels)
            put("vocals", request.vocals.absolutePath)
            put("instrumental", request.instrumental.absolutePath)
        }
        val answer = sendRequest(payload, onProgress)
        val frames = answer["frames"]?.jsonPrimitive?.longOrNull ?: 0L
        val seconds = answer["seconds"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        return SeparateResult(frames, seconds)
    }

    /** Aligns [request.pieces] against [request.input] on the GPU. */
    suspend fun align(request: AlignRequest, onProgress: (Float) -> Unit = {}): List<AlignedPieceResult> {
        ensureStarted()
        val payload = buildJsonObject {
            put("op", "align")
            put("input", request.input.absolutePath)
            put("rate", request.sampleRate)
            put("channels", request.channels)
            put("pieces", buildJsonArray {
                for (p in request.pieces) {
                    add(buildJsonObject {
                        put("from", p.fromMs)
                        put("to", p.toMs)
                        put("units", buildJsonArray {
                            for (u in p.units) add(JsonPrimitive(u))
                        })
                    })
                }
            })
        }
        val answer = sendRequest(payload, onProgress)
        val piecesArr = answer["pieces"]?.jsonArray ?: JsonArray(emptyList())
        return piecesArr.map { elem ->
            val obj = elem.jsonObject
            val confidence = obj["confidence"]?.jsonPrimitive?.floatOrNull ?: 0f
            val timesArr = obj["times"]?.jsonArray ?: JsonArray(emptyList())
            val starts = LongArray(timesArr.size)
            val ends = LongArray(timesArr.size)
            for (i in timesArr.indices) {
                val pair = timesArr[i].jsonArray
                val s = (pair.getOrNull(0)?.jsonPrimitive?.longOrNull ?: 0L).coerceAtLeast(0L)
                val e = (pair.getOrNull(1)?.jsonPrimitive?.longOrNull ?: s).coerceAtLeast(s)
                starts[i] = s
                ends[i] = e
            }
            val certArr = obj["certainty"]?.jsonArray
            val certainty = if (certArr != null && certArr.size == timesArr.size) {
                FloatArray(certArr.size) { idx -> (certArr[idx].jsonPrimitive.floatOrNull ?: 0f).coerceIn(0f, 1f) }
            } else {
                null
            }
            AlignedPieceResult(confidence, starts, ends, certainty)
        }
    }

    private suspend fun sendRequest(base: JsonObject, onProgress: (Float) -> Unit): JsonObject = jobMutex.withLock {
        val id = nextId.incrementAndGet()
        val withId = JsonObject(base + ("id" to JsonPrimitive(id)))
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = Pending(deferred, onProgress)
        touchIdle()
        try {
            writeLine(withId.toString())
            val answer = try {
                deferred.await()
            } catch (e: CancellationException) {
                runCatching { writeLine("""{"op":"cancel","id":$id}""") }
                pending.remove(id)
                throw e
            }
            touchIdle()
            if (answer["ok"]?.jsonPrimitive?.booleanOrNull == true) return answer
            if (answer["cancelled"]?.jsonPrimitive?.booleanOrNull == true) throw CancellationException("cancelled")
            val err = answer["error"]?.jsonPrimitive?.content ?: "the GPU lyrics engine failed"
            throw IOException(err)
        } finally {
            pending.remove(id)
        }
    }

    private fun writeLine(line: String) {
        synchronized(stdinLock) {
            val w = processIn ?: throw IllegalStateException("the GPU lyrics engine isn't running")
            w.write(line)
            w.newLine()
            w.flush()
        }
    }

    private fun updateHelper() {
        val stream = EnhanceEngine::class.java.classLoader.getResourceAsStream("enhance/prism_enhance.py") ?: return
        val ours = stream.use { it.readBytes() }
        if (paths.script.isFile && paths.script.readBytes().contentEquals(ours)) return
        paths.script.parentFile?.mkdirs()
        val tmp = File(paths.script.parentFile, paths.script.name + ".part")
        tmp.writeBytes(ours)
        Files.move(tmp.toPath(), paths.script.toPath(), StandardCopyOption.REPLACE_EXISTING)
        log("enhance: helper script updated")
    }

    private fun startReaders(proc: Process, signal: CompletableDeferred<JsonObject>) {
        Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
                        if (obj == null) {
                            log("enhance: non-JSON stdout: ${line.take(300)}")
                            continue
                        }
                        if ("ready" in obj || "fatal" in obj) {
                            signal.complete(obj)
                            continue
                        }
                        val id = obj["id"]?.jsonPrimitive?.longOrNull ?: continue
                        val entry = pending[id] ?: continue
                        val prog = obj["progress"]?.jsonPrimitive?.floatOrNull
                        if (prog != null) {
                            runCatching { entry.onProgress(prog) }
                            continue
                        }
                        pending.remove(id)
                        entry.answer.complete(obj)
                    }
                }
            } catch (_: IOException) {
            } finally {
                onProcessExited(proc, signal)
            }
        }, "prism-enhance-stdout").apply { isDaemon = true; start() }

        Thread({
            val helperLog = openHelperLog()
            try {
                BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        helperLog?.apply { write(line); newLine(); flush() }
                        if ("Error" in line || line.startsWith("[prism-enhance]")) {
                            synchronized(lastErrors) {
                                lastErrors.addLast(line.take(300))
                                while (lastErrors.size > 6) lastErrors.removeFirst()
                            }
                        }
                    }
                }
            } catch (_: IOException) {
            } finally {
                runCatching { helperLog?.close() }
            }
        }, "prism-enhance-stderr").apply { isDaemon = true; start() }
    }

    private fun openHelperLog(): BufferedWriter? = runCatching {
        paths.root.mkdirs()
        if (paths.helperLog.isFile && paths.helperLog.length() > MAX_HELPER_LOG_BYTES) {
            val rotated = File(paths.helperLog.parentFile, paths.helperLog.name + ".1")
            Files.move(paths.helperLog.toPath(), rotated.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        BufferedWriter(OutputStreamWriter(FileOutputStream(paths.helperLog, true), StandardCharsets.UTF_8)).also {
            it.write("---- ${LocalDateTime.now().format(LOG_TIME_FMT)} engine started")
            it.newLine()
            it.flush()
        }
    }.getOrNull()

    private fun onProcessExited(proc: Process, signal: CompletableDeferred<JsonObject>) {
        val code = runCatching { proc.waitFor() }.getOrDefault(-1)
        val expected: Boolean
        synchronized(stateLock) {
            expected = process !== proc || stopping
            if (process === proc) {
                process = null
                processIn = null
            }
        }
        if (!signal.isCompleted) {
            signal.complete(buildJsonObject { put("fatal", "the GPU lyrics engine stopped while starting (exit $code)") })
        }
        val lastErr = synchronized(lastErrors) { lastErrors.lastOrNull().orEmpty() }
        val suffix = if (lastErr.isNotEmpty()) ": $lastErr" else ""
        val keys = pending.keys.toList()
        for (id in keys) {
            pending.remove(id)?.answer?.completeExceptionally(
                IOException("the GPU lyrics engine stopped (exit $code)$suffix"),
            )
        }
        if (!expected) {
            log("enhance: GPU engine exited unexpectedly (code $code)$suffix")
            refresh()
        }
    }

    private fun stopProcess(why: String?) {
        val proc: Process?
        val writer: BufferedWriter?
        synchronized(stateLock) {
            proc = process
            writer = processIn
            process = null
            processIn = null
            idleTimer?.cancel()
            idleTimer = null
        }
        if (proc == null) return
        stopping = true
        try {
            if (proc.isAlive) {
                if (why != null) log("enhance: stopping GPU engine ($why)")
                runCatching {
                    synchronized(stdinLock) {
                        writer?.write("""{"op":"quit"}""")
                        writer?.newLine()
                        writer?.flush()
                    }
                }
                if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        } finally {
            stopping = false
            runCatching { writer?.close() }
        }
    }

    private fun touchIdle() {
        synchronized(stateLock) {
            idleTimer?.cancel()
            val timer = Timer("prism-enhance-idle", true)
            timer.schedule(object : TimerTask() {
                override fun run() {
                    if (pending.isNotEmpty()) {
                        touchIdle()
                        return
                    }
                    stopProcess("idle for ${IDLE_STOP_MS / 60_000} minutes")
                    refresh()
                }
            }, IDLE_STOP_MS)
            idleTimer = timer
        }
    }

    override fun close() {
        stopProcess("app closing")
    }
}

/** Bundled GPU enhancement engine + setup helper for UI screens and background wiring. */
class EnhanceParts(
    val engine: EnhanceEngine,
    val setup: EnhanceSetup,
) : Closeable {
    val separator: GpuSeparator = GpuSeparator(engine)
    val aligner: GpuAligner = GpuAligner(engine)

    override fun close() {
        engine.close()
    }

    companion object {
        /** Optional shared instance set by desktop startup so Settings can reach it even without CompositionLocal. */
        @Volatile var shared: EnhanceParts? = null

        fun create(dataDir: File, http: okhttp3.OkHttpClient = okhttp3.OkHttpClient()): EnhanceParts {
            val paths = EnhancePaths.forDataDir(dataDir)
            val engine = EnhanceEngine(paths)
            val setup = EnhanceSetup(paths, http)
            return EnhanceParts(engine, setup)
        }
    }
}

val LocalEnhance = compositionLocalOf<EnhanceParts?> { null }
