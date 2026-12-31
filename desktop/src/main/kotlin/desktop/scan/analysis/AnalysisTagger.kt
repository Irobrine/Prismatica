package desktop.scan.analysis

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.prism.music.R
import com.prism.music.tr
import desktop.sing.OrtNetworks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.security.MessageDigest

/** A tagger's answer for one song: each class's pooled probability, and the song's embedding (mean over frames). */
class TaggerOutput(val scores: FloatArray, val embedding: FloatArray, val frames: Int)

/**
 * A model that hears a song's [com.prism.music.analysis.TaggerTap] windows and says what's in them. Replaceable: [id]
 * and [version] go into every row it writes, so a different model analyses songs again instead of mixing its tags with
 * another's. [TagVocabulary] reads its classes.
 */
interface AudioTagger : AutoCloseable {
    val id: String
    val version: Int
    fun run(windows: List<FloatArray>, step: () -> Unit = {}): TaggerOutput?
}

/**
 * Google's YAMNet (Apache-2.0) on ONNX Runtime, as on the phone (`AudioTagger.kt`): AudioSet's 521 classes and a
 * 1024-value embedding, every 0.96 s (0.48 s apart) of mono 16 kHz audio. Frame scores are pooled per class as the mean
 * of the top quarter of frames.
 */
class YamnetTagger(private val env: OrtEnvironment, private val session: OrtSession) : AudioTagger {
    override val id = ID
    override val version = VERSION
    private val input = session.inputNames.first()

    override fun run(windows: List<FloatArray>, step: () -> Unit): TaggerOutput? {
        val frames = ArrayList<FloatArray>()
        val embedding = DoubleArray(EMBEDDING)
        var embedded = 0
        for (w in windows) {
            step()
            if (w.size < MIN_SAMPLES) continue
            OnnxTensor.createTensor(env, FloatBuffer.wrap(w), longArrayOf(w.size.toLong())).use { t ->
                session.run(mapOf(input to t)).use { r ->
                    @Suppress("UNCHECKED_CAST") val scores = r[0].value as Array<FloatArray>
                    @Suppress("UNCHECKED_CAST") val emb = r[1].value as Array<FloatArray>
                    frames += scores
                    for (e in emb) { for (i in 0 until minOf(EMBEDDING, e.size)) embedding[i] += e[i].toDouble(); embedded++ }
                }
            }
        }
        if (frames.isEmpty()) return null
        return TaggerOutput(pool(frames), FloatArray(EMBEDDING) { (embedding[it] / embedded.coerceAtLeast(1)).toFloat() }, frames.size)
    }

    override fun close() = session.close()

    companion object {
        const val ID = "yamnet"
        /** Bumped when the model file or its pooling changes: songs are tagged again. */
        const val VERSION = 1
        const val CLASSES = 521
        const val EMBEDDING = 1024
        /** One YAMNet frame (0.96 s at 16 kHz). */
        private const val MIN_SAMPLES = 15_600

        /** Each class's mean over the top quarter of [frames] (at least one frame). */
        fun pool(frames: List<FloatArray>): FloatArray {
            val classes = frames.first().size
            val top = (frames.size / 4).coerceAtLeast(1)
            val column = FloatArray(frames.size)
            return FloatArray(classes) { c ->
                for (f in frames.indices) column[f] = frames[f][c]
                column.sortDescending()
                var s = 0f
                for (i in 0 until top) s += column[i]
                s / top
            }
        }

        /** How the network runs: one thread (a background job beside playback), no spinning, memory handed back. */
        fun options(): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
        }
    }
}

sealed interface TaggerModelState {
    data object Missing : TaggerModelState
    data class Downloading(val fraction: Float) : TaggerModelState
    data object Ready : TaggerModelState
    data class Failed(val message: String) : TaggerModelState
}

/**
 * The tagger model a desktop analysis runs on. The real one is [YamnetAnalysisTagger] (YAMNet's ONNX file, optionally
 * downloaded on demand); tests hand in a fake. Descriptors and sleep scores work without any model.
 */
interface AnalysisTaggerModel {
    val state: StateFlow<TaggerModelState>
    fun ready(): Boolean
    suspend fun download(): Boolean
    fun delete()

    /** Opens a session on the model now, or null when it isn't ready or can't start. */
    fun open(): AudioTagger?
}

/** No model here: tagging stays off and only descriptors are recorded. */
object NoTaggerModel : AnalysisTaggerModel {
    override val state: StateFlow<TaggerModelState> = MutableStateFlow<TaggerModelState>(TaggerModelState.Missing)
    override fun ready(): Boolean = false
    override suspend fun download(): Boolean = false
    override fun delete() {}
    override fun open(): AudioTagger? = null
}

/**
 * YAMNet on this computer, kept like the phone's models (`<dataDir>/models/yamnet/yamnet.onnx` + `.ready`): Google's
 * YAMNet as ONNX from the pinned Hugging Face conversion the phone uses, checked against the same SHA-256, run on the
 * ONNX Runtime that ships with Prism for Sing. On by default only once the listener turns tagging on and the file is
 * downloaded; offline or a failed download leaves it missing honestly.
 */
class YamnetAnalysisTagger(
    root: File,
    private val http: OkHttpClient? = null,
    private val url: String = URL,
    private val sha256: String = SHA256,
) : AnalysisTaggerModel {
    private val modelsDir = File(root, "models")
    private val dir = File(modelsDir, "yamnet")
    private val file = File(dir, "yamnet.onnx")
    private val marker = File(dir, ".ready")
    private val _state = MutableStateFlow<TaggerModelState>(if (ready()) TaggerModelState.Ready else TaggerModelState.Missing)
    override val state: StateFlow<TaggerModelState> = _state
    private val lock = Mutex()
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun ready(): Boolean = file.isFile && marker.isFile

    override suspend fun download(): Boolean = work.async {
        lock.withLock {
            if (ready()) return@withLock true.also { _state.value = TaggerModelState.Ready }
            val client = http
            if (client == null) {
                _state.value = TaggerModelState.Failed(tr(R.string.download_failed))
                return@withLock false
            }
            _state.value = TaggerModelState.Downloading(0f)
            val result = runCatching { fetch(client) }
            _state.value = when {
                ready() -> TaggerModelState.Ready
                else -> TaggerModelState.Failed(result.exceptionOrNull()?.message ?: tr(R.string.download_failed))
            }
            ready()
        }
    }.await()

    private fun fetch(client: OkHttpClient) {
        modelsDir.mkdirs()
        dir.mkdirs()
        val part = File(modelsDir, "yamnet.onnx.part")
        runCatching { receive(client, part) }.onFailure { part.delete() }.getOrThrow()
        if (file.exists()) file.delete()
        if (!part.renameTo(file)) {
            part.copyTo(file, overwrite = true)
            part.delete()
        }
        marker.writeText(sha256)
    }

    private fun receive(client: OkHttpClient, part: File) {
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException(tr(R.string.the_download_answered_http, resp.code))
            val body = resp.body
            val total = body.contentLength().takeIf { it > 0 } ?: BYTES
            val digest = MessageDigest.getInstance("SHA-256")
            part.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var shown = 0f
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        val f = (done.toFloat() / total).coerceIn(0f, 1f)
                        if (f - shown >= 0.01f) {
                            shown = f
                            _state.value = TaggerModelState.Downloading(f)
                        }
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (sha != sha256) throw IOException(tr(R.string.the_download_didn_t_check_out))
        }
    }

    override fun delete() {
        runCatching { dir.deleteRecursively() }
        _state.value = TaggerModelState.Missing
    }

    override fun open(): AudioTagger? {
        if (!ready()) return null
        return runCatching {
            val env = OrtNetworks.environment()
            val session = YamnetTagger.options().use { options -> env.createSession(file.path, options) }
            YamnetTagger(env, session)
        }.onFailure { android.util.Log.w(TAG, "YAMNet didn't start: $it") }.getOrNull()
    }

    companion object {
        private const val TAG = "PrismAnalysis"
        /** The phone's ModelStore.Model.YAMNET URL, checksum and size. */
        const val URL = "https://huggingface.co/zeropointnine/yamnet-onnx/resolve/ac2ca3bd45d12ec1f19f1144205ea529b4e9dedf/yamnet.onnx"
        const val SHA256 = "1510041dce24a2e9e84ec546807ac408ae496da6d1ed41bc3ccba649623f8e19"
        const val BYTES = 16_093_603L
        val SIZE_TEXT: String get() = "${BYTES / 1_000_000} MB"
    }
}
