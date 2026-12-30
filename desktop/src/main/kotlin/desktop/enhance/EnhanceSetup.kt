package desktop.enhance

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

/** Which PyTorch GPU backend the engine runs on: AMD ROCm or NVIDIA CUDA. */
enum class GpuBackend {
    Rocm,
    Cuda,
}

/** Detects and selects the GPU backend from this PC's display adapters: NVIDIA (CUDA) first, then AMD (ROCm). */
object GpuBackends {
    fun pick(adapters: Iterable<String>): GpuBackend? {
        val names = adapters.map { it.trim() }.filter { it.isNotEmpty() }
        if (names.any { it.contains("NVIDIA", ignoreCase = true) || it.contains("GeForce", ignoreCase = true) }) {
            return GpuBackend.Cuda
        }
        if (names.any { it.contains("Radeon", ignoreCase = true) || it.startsWith("AMD", ignoreCase = true) }) {
            return GpuBackend.Rocm
        }
        return null
    }

    fun describe(backend: GpuBackend): String = when (backend) {
        GpuBackend.Cuda -> "NVIDIA, CUDA"
        GpuBackend.Rocm -> "AMD, ROCm"
    }

    /** Lists GPU display adapter names on this machine (Windows CIM / WMIC, or Linux nvidia-smi / rocminfo). */
    fun detectAdapters(): List<String> {
        val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
        if (isWindows) {
            val ps = runCatching {
                runQuick("powershell", "-NoProfile", "-Command", "(Get-CimInstance Win32_VideoController).Name")
            }.getOrDefault(emptyList())
            if (ps.isNotEmpty()) return ps
            return runCatching {
                runQuick("wmic", "path", "win32_VideoController", "get", "name")
                    .filterNot { it.equals("Name", ignoreCase = true) }
            }.getOrDefault(emptyList())
        }
        val out = mutableListOf<String>()
        runCatching {
            val nv = runQuick("nvidia-smi", "--query-gpu=name", "--format=csv,noheader")
            out.addAll(nv)
        }
        if (out.isEmpty()) {
            runCatching {
                val rocm = runQuick("rocminfo").filter { it.contains("Marketing Name", ignoreCase = true) }
                if (rocm.isNotEmpty()) out.add("AMD Radeon")
            }
        }
        return out
    }

    fun detect(): GpuBackend? = pick(detectAdapters())

    private fun runQuick(vararg cmd: String): List<String> {
        val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val lines = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readLines()
        proc.waitFor(8, TimeUnit.SECONDS)
        if (proc.isAlive) proc.destroyForcibly()
        return lines.map { it.trim() }.filter { it.isNotEmpty() }
    }
}

/**
 * Sets up the GPU lyrics & vocal separation engine inside [EnhancePaths.root]:
 * - `uv` (pinned release, SHA-256 verified)
 * - managed Python 3.12 virtual environment
 * - PyTorch for the PC's GPU (AMD ROCm 7.2.1 or NVIDIA CUDA 12.8 wheels)
 * - `pymss`, `qwen-asr`, `soundfile`, `hf_xet` constrained by `resources/enhance/constraints.txt`
 * - `prism_enhance.py` helper script
 * - BS-PolarFormer and Qwen3-ForcedAligner-0.6B models (SHA-256 verified)
 * - Short GPU self-check (`--check`); writes `ready.json` only after it passes.
 */
class EnhanceSetup(
    val paths: EnhancePaths,
    http: OkHttpClient,
    private val log: (String) -> Unit = { System.err.println(it) },
) {
    private val http: OkHttpClient = http.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    data class Download(val url: String, val file: File, val sha256: String? = null)

    companion object {
        const val UV_VERSION = "0.13.9"
        private const val UV_URL = "https://github.com/astral-sh/uv/releases/download/$UV_VERSION/uv-x86_64-pc-windows-msvc.zip"
        private const val UV_SHA256 = "edd61f7f5728a56cc62455386661860bdfc7bab65872f39b0c25bdcc1d8e1beb"

        private const val AMD_BASE = "https://repo.radeon.com/rocm/windows/rocm-rel-7.2.1/"
        val AMD_WHEELS: List<String> = listOf(
            "${AMD_BASE}rocm_sdk_core-7.2.1-py3-none-win_amd64.whl",
            "${AMD_BASE}rocm_sdk_devel-7.2.1-py3-none-win_amd64.whl",
            "${AMD_BASE}rocm_sdk_libraries_custom-7.2.1-py3-none-win_amd64.whl",
            "${AMD_BASE}rocm-7.2.1.tar.gz",
            "${AMD_BASE}torch-2.9.1%2Brocm7.2.1-cp312-cp312-win_amd64.whl",
            "${AMD_BASE}torchaudio-2.9.1%2Brocm7.2.1-cp312-cp312-win_amd64.whl",
        )

        private const val CU128_BASE = "https://download.pytorch.org/whl/cu128/"
        val CUDA_WHEELS: List<String> = listOf(
            "${CU128_BASE}torch-2.9.1%2Bcu128-cp312-cp312-win_amd64.whl",
            "${CU128_BASE}torchaudio-2.9.1%2Bcu128-cp312-cp312-win_amd64.whl",
        )

        val PACKAGES: List<String> = listOf("pymss==2.4.2", "qwen-asr==0.0.6", "soundfile", "hf_xet")

        private const val ALIGNER_BASE = "https://huggingface.co/Qwen/Qwen3-ForcedAligner-0.6B/resolve/c7cbfc2048c462b0d63a45797104fc9db3ad62b7/"
        private const val SEPARATOR_BASE = "https://github.com/ZFTurbo/Music-Source-Separation-Training/releases/download/v1.0.20/"
        private val TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        fun wheelsFor(backend: GpuBackend): List<String> = when (backend) {
            GpuBackend.Cuda -> CUDA_WHEELS
            GpuBackend.Rocm -> AMD_WHEELS
        }

        /** Human-readable download progress: `"1.2 of 3.4 GB"` or `"350 of 900 MB"`. */
        fun amount(done: Long, total: Long): String = if (total >= 1_000_000_000L) {
            "%.1f of %.1f GB".format(done / 1e9, total / 1e9)
        } else {
            "%.0f of %.0f MB".format(done / 1e6, total / 1e6)
        }

        internal fun writeResource(resourcePath: String, target: File): File {
            val stream = EnhanceSetup::class.java.classLoader.getResourceAsStream(resourcePath)
                ?: throw IllegalStateException("application is missing bundled resource $resourcePath")
            target.parentFile?.mkdirs()
            val part = File(target.parentFile, target.name + ".part")
            stream.use { input ->
                FileOutputStream(part).use { output -> input.copyTo(output) }
            }
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return target
        }

        internal fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 20)
            FileInputStream(file).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val uvDir: File get() = File(paths.root, "uv")
    private val uvExe: File get() = File(uvDir, "uv.exe")

    fun modelFiles(): List<Download> {
        val sep = File(paths.models, "separator")
        val ali = File(paths.models, "qwen3-forcedaligner-0.6b")
        val list = mutableListOf(
            Download(
                "${SEPARATOR_BASE}model_bs_polarformer_float16.ckpt",
                File(sep, "model_bs_polarformer_float16.ckpt"),
                "fc8b72c3beb92caad4e14f180979c02ddf18a330182176cf6c7bb0eb6c685e87",
            ),
            Download(
                "${SEPARATOR_BASE}model_bs_polarformer_float16.yaml",
                File(sep, "model_bs_polarformer_float16.yaml"),
                "0348205cb562a58e9724870a4cf43e5d2c49ae87258159b2827c4e42ed51b00d",
            ),
            Download(
                "${ALIGNER_BASE}model.safetensors",
                File(ali, "model.safetensors"),
                "47831d0e82f96b20e9034dba01a075ee06436654719f6a68289e49f1b65ce0e7",
            ),
        )
        val extra = listOf(
            "config.json", "generation_config.json", "preprocessor_config.json",
            "chat_template.json", "tokenizer_config.json", "vocab.json", "merges.txt",
        )
        for (name in extra) {
            list += Download("$ALIGNER_BASE$name", File(ali, name))
        }
        return list
    }

    fun wheelFiles(backend: GpuBackend): List<Download> {
        val dir = File(paths.root, "downloads")
        return wheelsFor(backend).map { url ->
            val fileName = URLDecoder.decode(url.substringAfterLast('/'), StandardCharsets.UTF_8.name())
            Download(url, File(dir, fileName))
        }
    }

    /** Convenience method that updates [engine]'s status throughout setup (auto-detecting GPU if [backend] is null). */
    suspend fun install(engine: EnhanceEngine, backend: GpuBackend? = null) {
        val chosen = backend ?: withContext(Dispatchers.IO) { GpuBackends.detect() }
            ?: run {
                engine.endSetup("No supported NVIDIA (CUDA) or AMD (ROCm) GPU was detected on this PC")
                return
            }
        engine.beginSetup()
        try {
            run(chosen) { detail, progress -> engine.showSetup(detail, progress) }
            engine.endSetup(null)
        } catch (e: CancellationException) {
            engine.endSetup("cancelled")
            throw e
        } catch (e: Throwable) {
            engine.endSetup(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Stops the engine and deletes all downloaded GPU runtime & model files. */
    suspend fun remove(engine: EnhanceEngine) = withContext(Dispatchers.IO) {
        engine.close()
        paths.root.deleteRecursively()
        engine.refresh()
    }

    /** Runs the full installation pipeline for [backend], reporting progress to [report]. */
    suspend fun run(backend: GpuBackend, report: (String, Double?) -> Unit) = withContext(Dispatchers.IO) {
        paths.root.mkdirs()
        val setupLog = BufferedWriter(OutputStreamWriter(FileOutputStream(paths.setupLog, true), StandardCharsets.UTF_8))
        fun note(line: String) {
            setupLog.write(line)
            setupLog.newLine()
            setupLog.flush()
        }
        try {
            note("---- setup started ${LocalDateTime.now().format(TIME_FMT)} for ${GpuBackends.describe(backend)}")
            runCatching { paths.ready.delete() }

            report("getting uv", null)
            ensureUv(::note)

            report("getting Python 3.12", null)
            runCmd(
                uvExe.absolutePath,
                listOf("venv", "--python", "3.12", "--managed-python", "--allow-existing", "--no-config", paths.venv.absolutePath),
                ::note,
            )

            val wheels = wheelFiles(backend)
            val torchLabel = if (backend == GpuBackend.Cuda) "downloading PyTorch for CUDA" else "downloading PyTorch for ROCm"
            downloadAll(wheels, torchLabel, report, ::note)

            report("installing PyTorch and dependencies", null)
            val constraints = writeResource("enhance/constraints.txt", File(paths.root, "constraints.txt"))
            val installArgs = buildList {
                add("pip"); add("install"); add("--no-config")
                add("--python"); add(paths.python.absolutePath)
                add("-c"); add(constraints.absolutePath)
                wheels.forEach { add(it.file.absolutePath) }
                addAll(PACKAGES)
            }
            runCmd(uvExe.absolutePath, installArgs, ::note)

            writeResource("enhance/prism_enhance.py", paths.script)

            downloadAll(modelFiles(), "downloading the models", report, ::note)

            report("checking it on the GPU", null)
            val checkLines = runCmd(
                paths.python.absolutePath,
                listOf("-I", paths.script.absolutePath, "--models", paths.models.absolutePath, "--check"),
                ::note,
            )
            val checkObj = checkLines.mapNotNull { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
                .lastOrNull { "ok" in it }
            if (checkObj?.get("ok")?.jsonPrimitive?.booleanOrNull != true) {
                throw IllegalStateException("the check on the GPU didn't pass (see setup.log)")
            }
            val device = checkObj["device"]?.jsonPrimitive?.content.orEmpty()
            note("check passed on $device: separate ${checkObj["separate_seconds"]} s, align ${checkObj["align_seconds"]} s")

            val versionLines = runCmd(
                paths.python.absolutePath,
                listOf("-I", paths.script.absolutePath, "--models", paths.models.absolutePath, "--versions"),
                ::note,
            )
            val verObj = versionLines.lastOrNull { it.trimStart().startsWith("{") }
                ?.let { json.parseToJsonElement(it).jsonObject }
                ?: throw IllegalStateException("couldn't read model versions")

            val readyObj = buildJsonObject {
                put("separator", verObj["separator"]?.jsonPrimitive?.content.orEmpty())
                put("aligner", verObj["aligner"]?.jsonPrimitive?.content.orEmpty())
                put("device", device)
                put("backend", if (backend == GpuBackend.Cuda) "cuda" else "rocm")
                put("setUp", LocalDateTime.now().format(TIME_FMT))
            }
            paths.ready.writeText(readyObj.toString(), StandardCharsets.UTF_8)

            report("cleaning up", null)
            for (dir in listOf(File(paths.root, "cache"), File(paths.root, "downloads"))) {
                runCatching { if (dir.isDirectory) dir.deleteRecursively() }
                    .onFailure { note("couldn't remove ${dir.absolutePath}: ${it.message}") }
            }
            note("setup finished")
        } catch (e: Throwable) {
            note("setup failed: $e")
            throw e
        } finally {
            runCatching { setupLog.close() }
        }
    }

    private suspend fun ensureUv(note: (String) -> Unit) {
        if (uvExe.isFile) {
            val out = runCatching { runCmd(uvExe.absolutePath, listOf("--version"), note) }.getOrNull()
            if (out != null && out.any { UV_VERSION in it }) return
        }
        uvDir.mkdirs()
        val zip = File(paths.root, "uv.zip")
        note("downloading $UV_URL")
        val req = Request.Builder().url(UV_URL).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("uv download HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty uv response")
            FileOutputStream(zip).use { out -> body.byteStream().copyTo(out) }
        }
        val got = sha256(zip)
        if (got != UV_SHA256) {
            zip.delete()
            throw IllegalStateException("uv's download has SHA-256 $got, not the expected $UV_SHA256")
        }
        ZipInputStream(FileInputStream(zip)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val dest = File(uvDir, entry.name)
                if (!dest.canonicalPath.startsWith(uvDir.canonicalPath)) continue
                if (entry.isDirectory) {
                    dest.mkdirs()
                } else {
                    dest.parentFile?.mkdirs()
                    FileOutputStream(dest).use { out -> zis.copyTo(out) }
                }
                zis.closeEntry()
            }
        }
        zip.delete()
        if (!uvExe.isFile) throw IllegalStateException("uv's download had no uv.exe")
    }

    private suspend fun downloadAll(
        files: List<Download>,
        label: String,
        report: (String, Double?) -> Unit,
        note: (String) -> Unit,
    ) {
        report("$label (finding sizes)", 0.0)
        val sizes = LongArray(files.size)
        for (i in files.indices) {
            coroutineContext.ensureActive()
            sizes[i] = remoteSize(files[i].url)
        }
        val total = sizes.sum()
        var done = 0L
        var lastReport = 0L

        fun show(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && now - lastReport < 250L) return
            lastReport = now
            val frac = if (total > 0) (done.toDouble() / total).coerceIn(0.0, 1.0) else null
            report("$label (${amount(done, total)})", frac)
        }

        val buffer = ByteArray(1 shl 20)
        for (i in files.indices) {
            coroutineContext.ensureActive()
            val f = files[i]
            f.file.parentFile?.mkdirs()
            if (f.file.isFile && f.file.length() == sizes[i] && (f.sha256 == null || sha256(f.file) == f.sha256)) {
                done += sizes[i]
                show(force = true)
                continue
            }
            val part = File(f.file.parentFile, f.file.name + ".part")
            note("downloading ${f.url} (${sizes[i]} bytes)")
            var attempt = 1
            while (true) {
                coroutineContext.ensureActive()
                var have = if (part.isFile) part.length() else 0L
                if (have > sizes[i]) {
                    part.delete()
                    have = 0L
                }
                val before = done
                try {
                    val reqBuilder = Request.Builder().url(f.url)
                    if (have > 0L) reqBuilder.header("Range", "bytes=$have-")
                    http.newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for ${f.url}")
                        if (have > 0L && resp.code != 206) have = 0L
                        val stream = resp.body?.byteStream() ?: throw IOException("empty response for ${f.url}")
                        done = before + have
                        FileOutputStream(part, have > 0L).use { out ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = stream.read(buffer)
                                if (n <= 0) break
                                out.write(buffer, 0, n)
                                done += n
                                show()
                            }
                        }
                    }
                    break
                } catch (e: IOException) {
                    if (attempt >= 5) throw e
                    note("download interrupted (${e.message}); retrying, attempt ${attempt + 1}")
                    done = before
                    delay(3_000L * attempt)
                    attempt++
                }
            }
            val gotBytes = part.length()
            if (gotBytes != sizes[i]) {
                throw IllegalStateException("${f.file.name}: $gotBytes bytes, expected ${sizes[i]}")
            }
            if (f.sha256 != null) {
                val gotSha = sha256(part)
                if (gotSha != f.sha256) {
                    part.delete()
                    throw IllegalStateException("${f.file.name}: SHA-256 $gotSha is not the expected ${f.sha256}")
                }
            }
            Files.move(part.toPath(), f.file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            show(force = true)
        }
    }

    private fun remoteSize(url: String): Long {
        val req = Request.Builder().url(url).header("Range", "bytes=0-0").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} probing size of $url")
            val contentRange = resp.header("Content-Range")
            if (contentRange != null) {
                val total = contentRange.substringAfterLast('/', "").toLongOrNull()
                if (total != null && total > 0) return total
            }
            val cl = resp.header("Content-Length")?.toLongOrNull()
            if (cl != null && cl > 0) return cl
            throw IOException("$url gave no size")
        }
    }

    private suspend fun runCmd(exe: String, args: List<String>, note: (String) -> Unit): List<String> {
        note("> ${File(exe).name} ${args.joinToString(" ") { if (' ' in it) "\"$it\"" else it }}")
        val pb = ProcessBuilder(listOf(exe) + args).directory(paths.root)
        val env = pb.environment()
        env["UV_CACHE_DIR"] = File(paths.root, "cache").absolutePath
        env["UV_PYTHON_INSTALL_DIR"] = File(paths.root, "python").absolutePath
        env["UV_NO_PROGRESS"] = "1"
        env["UV_HTTP_TIMEOUT"] = "300"
        env["HF_HOME"] = File(paths.root, "hf").absolutePath
        env["HF_HUB_DISABLE_TELEMETRY"] = "1"

        val proc = pb.start()
        val lines = mutableListOf<String>()
        val outThread = Thread({
            BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    synchronized(lines) { lines.add(line) }
                    note(line)
                }
            }
        }, "prism-setup-out").apply { isDaemon = true; start() }
        val errThread = Thread({
            BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    note(line)
                }
            }
        }, "prism-setup-err").apply { isDaemon = true; start() }

        try {
            while (proc.isAlive) {
                coroutineContext.ensureActive()
                proc.waitFor(200, TimeUnit.MILLISECONDS)
            }
        } catch (e: CancellationException) {
            proc.destroyForcibly()
            throw e
        }
        outThread.join(5_000)
        errThread.join(5_000)
        val code = proc.exitValue()
        if (code != 0) throw IllegalStateException("${File(exe).name} failed (exit $code; see setup.log)")
        return synchronized(lines) { lines.toList() }
    }
}
