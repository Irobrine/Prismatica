package desktop.sync

import com.prism.music.sync.link.SyncHandler
import com.prism.music.sync.link.SyncPeer
import desktop.enhance.AlignPiece
import desktop.enhance.AlignRequest
import desktop.enhance.EnhanceEngine
import desktop.enhance.SeparateRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Serves GPU vocal separation and word-level lyrics alignment requests offloaded from a paired Android
 * phone (`com.prism.music.sync.EnhanceOffloadClient`) over [com.prism.music.sync.link.SyncNode]'s
 * encrypted channel.
 *
 * Wraps an existing [SyncHandler] via [wrap]: frames starting with [FRAME_TAG] (`0x02`) are handled here,
 * and all other frames (sync `DATA` = `0x00`, `LIVE` = `0x01`, JSON account check `{`) are forwarded to
 * the delegate untouched.
 */
class EnhanceOffloadServer(
    private val engine: EnhanceEngine,
    private val pcName: () -> String = ::defaultPcName,
    private val log: (String) -> Unit = { System.err.println(it) },
) : Closeable {
    companion object {
        const val FRAME_TAG: Byte = 2
        const val STEM_VOCALS = 1
        const val STEM_INSTRUMENTAL = 2
        private const val MAX_PULL_BYTES = 4 * 1024 * 1024
        private const val STALE_SESSION_MS = 30 * 60_000L

        private fun defaultPcName(): String =
            runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
                ?: "Desktop"
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private data class JobKey(val peerId: String, val jobId: Int)

    private class JobSession(
        val dir: File,
        @Volatile var sampleRate: Int,
        @Volatile var channels: Int,
        @Volatile var expectedFrames: Long,
        @Volatile var title: String,
    ) {
        val inputFile: File = File(dir, "in.pcm")
        val vocalsFile: File = File(dir, "vocals.pcm")
        val instrumentalFile: File = File(dir, "instrumental.pcm")
        val activeJob = AtomicReference<Job?>(null)
        val lastTouchMs = AtomicLong(System.currentTimeMillis())

        fun touch() {
            lastTouchMs.set(System.currentTimeMillis())
        }

        fun cancelAndCleanup() {
            activeJob.getAndSet(null)?.cancel()
            dir.deleteRecursively()
        }
    }

    private val sessions = ConcurrentHashMap<JobKey, JobSession>()

    /**
     * Wraps [delegate] so requests starting with [FRAME_TAG] (`0x02`) are handled by this offload server
     * and all other requests are forwarded to [delegate].
     */
    fun wrap(delegate: SyncHandler?): SyncHandler = SyncHandler { peer, request ->
        if (request.isNotEmpty() && request[0] == FRAME_TAG) {
            handle(peer, request)
        } else {
            delegate?.onRequest(peer, request)
                ?: throw IllegalStateException("no delegate handler for sync request")
        }
    }

    private suspend fun handle(peer: SyncPeer, request: ByteArray): ByteArray {
        reapStaleSessions()
        val (hdrStr, tail) = try {
            decodeFrame(request)
        } catch (e: Throwable) {
            return errorFrame(e.message ?: "malformed frame")
        }
        val obj = try {
            json.parseToJsonElement(hdrStr).jsonObject
        } catch (e: Throwable) {
            return errorFrame("invalid JSON header: ${e.message}")
        }
        val op = obj["op"]?.jsonPrimitive?.content ?: return errorFrame("missing op")
        return try {
            when (op) {
                "status" -> handleStatus()
                "start_separate" -> handleStartSeparate(peer, obj)
                "push_audio" -> handlePushAudio(peer, obj, tail)
                "run_separate" -> handleRunSeparate(peer, obj)
                "pull_stem" -> handlePullStem(peer, obj)
                "run_align" -> handleRunAlign(peer, obj, tail)
                "cancel" -> handleCancel(peer, obj)
                "finish" -> handleFinish(peer, obj)
                else -> errorFrame("unknown op: $op")
            }
        } catch (e: CancellationException) {
            errorFrame("cancelled")
        } catch (e: Throwable) {
            log("enhance-offload: op=$op failed: ${e.message}")
            errorFrame(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun handleStatus(): ByteArray {
        val st = engine.status.value
        val reply = StatusReply(
            ready = st.ready,
            canSeparate = st.canSeparate,
            canAlign = st.canAlign,
            separatorVersion = st.separatorVersion,
            alignerVersion = st.alignerVersion,
            gpuSummary = st.detail,
            pcName = pcName(),
        )
        return encodeFrame(json.encodeToString(reply))
    }

    private fun handleStartSeparate(peer: SyncPeer, obj: JsonObject): ByteArray {
        val jobId = obj["jobId"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing jobId")
        val sampleRate = obj["sampleRate"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing sampleRate")
        val channels = obj["channels"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing channels")
        val frames = obj["frames"]?.jsonPrimitive?.longOrNull ?: 0L
        val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
        if (sampleRate <= 0 || channels !in 1..8) return errorFrame("invalid audio format: $sampleRate Hz, $channels ch")

        val key = JobKey(peer.device, jobId)
        sessions.remove(key)?.cancelAndCleanup()
        val dir = newJobDir(peer.device, jobId)
        sessions[key] = JobSession(dir, sampleRate, channels, frames, title)
        return okFrame()
    }

    private suspend fun handlePushAudio(peer: SyncPeer, obj: JsonObject, tail: ByteArray): ByteArray {
        val jobId = obj["jobId"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing jobId")
        val firstFrame = obj["firstFrame"]?.jsonPrimitive?.longOrNull ?: return errorFrame("missing firstFrame")
        if (firstFrame < 0L) return errorFrame("negative firstFrame")

        val key = JobKey(peer.device, jobId)
        // Chunked align uploads push_audio directly without a preceding start_separate (16 kHz mono).
        val session = sessions.computeIfAbsent(key) {
            JobSession(newJobDir(peer.device, jobId), sampleRate = 16_000, channels = 1, expectedFrames = 0L, title = "")
        }
        session.touch()
        if (tail.isNotEmpty()) {
            val offset = firstFrame * session.channels * 2L
            withContext(Dispatchers.IO) {
                session.dir.mkdirs()
                RandomAccessFile(session.inputFile, "rw").use { raf ->
                    raf.seek(offset)
                    raf.write(tail)
                }
            }
        }
        return okFrame()
    }

    private suspend fun handleRunSeparate(peer: SyncPeer, obj: JsonObject): ByteArray {
        val jobId = obj["jobId"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing jobId")
        val key = JobKey(peer.device, jobId)
        val session = sessions[key] ?: return errorFrame("unknown separation job $jobId")
        session.touch()
        if (!session.inputFile.isFile) return errorFrame("no audio uploaded for job $jobId")

        var frames = 0L
        coroutineScope {
            val runner = launch {
                val res = engine.separate(
                    SeparateRequest(
                        input = session.inputFile,
                        sampleRate = session.sampleRate,
                        channels = session.channels,
                        vocals = session.vocalsFile,
                        instrumental = session.instrumentalFile,
                    ),
                )
                frames = res.frames
            }
            session.activeJob.set(runner)
            try {
                runner.join()
                if (runner.isCancelled) throw CancellationException("cancelled")
            } finally {
                session.activeJob.compareAndSet(runner, null)
            }
        }
        session.touch()
        // Input PCM is no longer needed once both stems are written.
        runCatching { session.inputFile.delete() }
        return encodeFrame(json.encodeToString(RunSeparateReply(ok = true, frames = frames)))
    }

    private suspend fun handlePullStem(peer: SyncPeer, obj: JsonObject): ByteArray {
        val jobId = obj["jobId"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing jobId")
        val stem = obj["stem"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing stem")
        val offset = obj["offset"]?.jsonPrimitive?.longOrNull ?: return errorFrame("missing offset")
        val length = obj["length"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing length")
        if (offset < 0L || length < 0) return errorFrame("invalid pull range")

        val key = JobKey(peer.device, jobId)
        val session = sessions[key] ?: return errorFrame("unknown job $jobId")
        session.touch()
        val file = when (stem) {
            STEM_VOCALS -> session.vocalsFile
            STEM_INSTRUMENTAL -> session.instrumentalFile
            else -> return errorFrame("unknown stem $stem")
        }
        if (!file.isFile) return errorFrame("stem $stem is not available")

        val maxRead = length.coerceAtMost(MAX_PULL_BYTES)
        val (chunk, eof) = withContext(Dispatchers.IO) {
            val fileLen = file.length()
            if (offset >= fileLen || maxRead == 0) {
                ByteArray(0) to true
            } else {
                val toRead = minOf(maxRead.toLong(), fileLen - offset).toInt()
                val buf = ByteArray(toRead)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(offset)
                    raf.readFully(buf, 0, toRead)
                }
                buf to (offset + toRead >= fileLen)
            }
        }
        return encodeFrame(json.encodeToString(PullStemReply(ok = true, eof = eof)), chunk)
    }

    private suspend fun handleRunAlign(peer: SyncPeer, obj: JsonObject, tail: ByteArray): ByteArray {
        val jobId = obj["jobId"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing jobId")
        val sampleRate = obj["sampleRate"]?.jsonPrimitive?.intOrNull ?: 16_000
        val channels = obj["channels"]?.jsonPrimitive?.intOrNull ?: 1
        val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
        val piecesArr = obj["pieces"]?.jsonArray ?: return errorFrame("missing pieces")
        val alignPieces = piecesArr.map { elem ->
            val p = elem.jsonObject
            AlignPiece(
                fromMs = p["fromMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                toMs = p["toMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                units = p["units"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            )
        }

        val key = JobKey(peer.device, jobId)
        val session = sessions.computeIfAbsent(key) {
            JobSession(newJobDir(peer.device, jobId), sampleRate, channels, 0L, title)
        }
        session.sampleRate = sampleRate
        session.channels = channels
        session.title = title
        session.touch()

        try {
            if (tail.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    session.dir.mkdirs()
                    session.inputFile.writeBytes(tail)
                }
            }
            if (!session.inputFile.isFile) return errorFrame("no audio provided for alignment job $jobId")

            var aligned: List<desktop.enhance.AlignedPieceResult> = emptyList()
            coroutineScope {
                val runner = launch {
                    aligned = engine.align(
                        AlignRequest(
                            input = session.inputFile,
                            sampleRate = sampleRate,
                            channels = channels,
                            pieces = alignPieces,
                        ),
                    )
                }
                session.activeJob.set(runner)
                try {
                    runner.join()
                    if (runner.isCancelled) throw CancellationException("cancelled")
                } finally {
                    session.activeJob.compareAndSet(runner, null)
                }
            }
            val wirePieces = aligned.map { p ->
                WireAlignedPiece(
                    confidence = p.confidence,
                    starts = p.starts.toList(),
                    ends = p.ends.toList(),
                    certainty = p.certainty?.toList(),
                )
            }
            return encodeFrame(json.encodeToString(RunAlignReply(ok = true, pieces = wirePieces)))
        } finally {
            sessions.remove(key)?.cancelAndCleanup()
        }
    }

    private fun handleCancel(peer: SyncPeer, obj: JsonObject): ByteArray {
        val jobId = obj["jobId"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing jobId")
        sessions.remove(JobKey(peer.device, jobId))?.cancelAndCleanup()
        return okFrame()
    }

    private fun handleFinish(peer: SyncPeer, obj: JsonObject): ByteArray {
        val jobId = obj["jobId"]?.jsonPrimitive?.intOrNull ?: return errorFrame("missing jobId")
        sessions.remove(JobKey(peer.device, jobId))?.cancelAndCleanup()
        return okFrame()
    }

    private fun newJobDir(peerId: String, jobId: Int): File {
        val safePeer = peerId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24)
        return File(engine.paths.work, "offload-$safePeer-$jobId-${System.nanoTime()}").apply { mkdirs() }
    }

    private fun reapStaleSessions() {
        val cutoff = System.currentTimeMillis() - STALE_SESSION_MS
        for ((key, session) in sessions) {
            if (session.activeJob.get() == null && session.lastTouchMs.get() < cutoff) {
                if (sessions.remove(key, session)) {
                    runCatching { session.cancelAndCleanup() }
                }
            }
        }
    }

    private fun okFrame(): ByteArray = encodeFrame(json.encodeToString(BasicReply(ok = true)))

    private fun errorFrame(message: String): ByteArray = encodeFrame(json.encodeToString(BasicReply(ok = false, error = message)))

    private fun decodeFrame(raw: ByteArray): Pair<String, ByteArray> {
        if (raw.size < 5 || raw[0] != FRAME_TAG) throw IOException("invalid enhance frame tag")
        val hdrLen = ((raw[1].toInt() and 0xFF) shl 24) or
            ((raw[2].toInt() and 0xFF) shl 16) or
            ((raw[3].toInt() and 0xFF) shl 8) or
            (raw[4].toInt() and 0xFF)
        if (hdrLen < 0 || 5 + hdrLen > raw.size) throw IOException("corrupt enhance frame header length")
        val hdr = String(raw, 5, hdrLen, Charsets.UTF_8)
        val tailStart = 5 + hdrLen
        val tail = if (tailStart < raw.size) raw.copyOfRange(tailStart, raw.size) else ByteArray(0)
        return hdr to tail
    }

    private fun encodeFrame(headerJson: String, tail: ByteArray? = null): ByteArray {
        val hdrBytes = headerJson.toByteArray(Charsets.UTF_8)
        val tailLen = tail?.size ?: 0
        val out = ByteArrayOutputStream(1 + 4 + hdrBytes.size + tailLen)
        out.write(FRAME_TAG.toInt())
        val len = hdrBytes.size
        out.write((len ushr 24) and 0xFF)
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(hdrBytes)
        if (tail != null && tailLen > 0) out.write(tail)
        return out.toByteArray()
    }

    override fun close() {
        val all = sessions.keys.toList()
        for (key in all) {
            sessions.remove(key)?.cancelAndCleanup()
        }
    }

    @Serializable
    private data class BasicReply(val ok: Boolean = false, val error: String? = null)

    @Serializable
    private data class RunSeparateReply(val ok: Boolean = false, val frames: Long = 0, val error: String? = null)

    @Serializable
    private data class PullStemReply(val ok: Boolean = false, val eof: Boolean = false, val error: String? = null)

    @Serializable
    private data class WireAlignedPiece(
        val confidence: Float = 0f,
        val starts: List<Long> = emptyList(),
        val ends: List<Long> = emptyList(),
        val certainty: List<Float>? = null,
    )

    @Serializable
    private data class RunAlignReply(
        val ok: Boolean = false,
        val pieces: List<WireAlignedPiece> = emptyList(),
        val error: String? = null,
    )

    @Serializable
    private data class StatusReply(
        val ready: Boolean = false,
        val canSeparate: Boolean = false,
        val canAlign: Boolean = false,
        val separatorVersion: String = "",
        val alignerVersion: String = "",
        val gpuSummary: String = "",
        val pcName: String = "",
    )
}
