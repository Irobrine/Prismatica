package com.prism.music.sync

import com.prism.music.sync.link.SyncPeer
import com.prism.music.sync.link.SyncTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offloads heavy vocal separation (BS-PolarFormer) and word-level lyrics alignment (Qwen3-ForcedAligner-0.6B)
 * from Android to a paired Prismatica Desktop PC with a GPU over [SyncTransport]'s encrypted [SealedChannel].
 *
 * Uses [FRAME_TAG] (`0x02`) prefix frames handled by `desktop.sync.EnhanceOffloadServer` on the desktop side.
 */
class EnhanceOffloadClient(
    private val transport: SyncTransport,
    private val scope: CoroutineScope,
) {
    /** One piece of a song to align ([fromMs]..[toMs], song ms) with its units. */
    @Serializable
    data class JobPiece(val fromMs: Long, val toMs: Long, val units: List<String>)

    /** The desktop GPU's aligned timestamps for one [JobPiece]. */
    class AlignedPiece(
        val confidence: Float,
        val starts: LongArray,
        val ends: LongArray,
        val certainty: FloatArray? = null,
    )

    /** The GPU engine offered by a connected paired desktop, or null when none is ready. */
    data class Engine(
        val peerId: String,
        val pcName: String,
        val ready: Boolean,
        val canSeparate: Boolean,
        val canAlign: Boolean,
        val separatorVersion: String,
        val alignerVersion: String,
        val gpuSummary: String,
    )

    open class EnhanceFailed(message: String) : IOException(message)

    /** The paired PC went away mid-job: not a failure, caller may re-queue and wait for reconnect. */
    class PcGone(message: String) : EnhanceFailed(message)

    companion object {
        /** Prefix byte distinguishing enhance-offload frames from SyncRounds DATA (0) and LIVE (1). */
        const val FRAME_TAG: Byte = 2
        const val STEM_VOCALS = 1
        const val STEM_INSTRUMENTAL = 2
        const val ALIGNER_NAME = "Qwen3-ForcedAligner-0.6B (bf16)"
        const val SEPARATOR_NAME = "BS-PolarFormer"

        /** Chunk size for PCM uploads/downloads (fits comfortably under SyncLimits.maxMessage = 12 MiB). */
        private const val CHUNK_BYTES = 2 * 1024 * 1024
        private const val INLINE_ALIGN_LIMIT = 4 * 1024 * 1024
        private const val POLL_MS = 15_000L
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val nextJobId = AtomicInteger(1)
    private val _engine = MutableStateFlow<Engine?>(null)
    val engine: StateFlow<Engine?> = _engine.asStateFlow()

    @Volatile private var activePeer: SyncPeer? = null
    private var pollJob: Job? = null

    init {
        pollJob = scope.launch(Dispatchers.IO) {
            transport.peers().collect { peers ->
                probePeers(peers)
            }
        }
    }

    fun canSeparate(): Boolean = _engine.value?.let { it.ready && it.canSeparate } == true
    fun canAlign(): Boolean = _engine.value?.let { it.ready && it.canAlign } == true

    /** Re-queries currently visible paired desktops for GPU engine availability. */
    fun refreshNow() {
        scope.launch(Dispatchers.IO) {
            probePeers(transport.peers().value)
        }
    }

    private suspend fun probePeers(peers: List<SyncPeer>) {
        if (peers.isEmpty()) {
            activePeer = null
            _engine.value = null
            return
        }
        for (peer in peers) {
            val status = runCatching { queryStatus(peer) }.getOrNull() ?: continue
            if (status.ready) {
                activePeer = peer
                _engine.value = Engine(
                    peerId = peer.device,
                    pcName = status.pcName.ifBlank { peer.name },
                    ready = true,
                    canSeparate = status.canSeparate,
                    canAlign = status.canAlign,
                    separatorVersion = status.separatorVersion,
                    alignerVersion = status.alignerVersion,
                    gpuSummary = status.gpuSummary,
                )
                return
            }
        }
        activePeer = null
        _engine.value = null
    }

    private suspend fun queryStatus(peer: SyncPeer): StatusReply {
        val req = encodeFrame(json.encodeToString(SimpleOp("status")))
        val raw = transport.exchange(peer, req)
        val (hdr, _) = decodeFrame(raw)
        return json.decodeFromString(hdr)
    }

    /**
     * Separates [pcm] (16-bit LE [channels]-channel PCM at [sampleRate]) on the paired PC's GPU.
     * Delivers vocals ([STEM_VOCALS]) then instrumental ([STEM_INSTRUMENTAL]) in order to [onStem].
     */
    suspend fun separate(
        pcm: File,
        sampleRate: Int,
        channels: Int,
        title: String,
        cancelled: () -> Boolean,
        report: (Float) -> Unit,
        stage: (String) -> Unit = {},
        onStem: (stem: Int, firstFrame: Long, pcm: ByteBuffer) -> Unit,
    ) {
        val peer = resolvePeer()
        val jobId = nextJobId.getAndIncrement()
        val frameBytes = channels * 2
        val totalBytes = (pcm.length() / frameBytes) * frameBytes
        val totalFrames = totalBytes / frameBytes

        try {
            transport.session(peer) { conv ->
                checkCancel(cancelled)
                stage("sending the song to the PC")
                val startReq = StartSeparateReq(
                    op = "start_separate",
                    jobId = jobId,
                    sampleRate = sampleRate,
                    channels = channels,
                    frames = totalFrames,
                    title = title,
                )
                expectOk(conv.exchange(encodeFrame(json.encodeToString(startReq))))

                // Upload PCM in frame-aligned chunks (0..20% progress).
                val chunkLimit = (CHUNK_BYTES / frameBytes) * frameBytes
                val buf = ByteArray(chunkLimit)
                var sentBytes = 0L
                RandomAccessFile(pcm, "r").use { raf ->
                    while (sentBytes < totalBytes) {
                        checkCancel(cancelled)
                        val n = minOf(chunkLimit.toLong(), totalBytes - sentBytes).toInt()
                        raf.readFully(buf, 0, n)
                        val pushHdr = json.encodeToString(PushAudioReq("push_audio", jobId, sentBytes / frameBytes))
                        expectOk(conv.exchange(encodeFrame(pushHdr, buf, n)))
                        sentBytes += n
                        report(0.20f * (sentBytes.toFloat() / totalBytes.coerceAtLeast(1)))
                    }
                }

                // Run GPU separation (20..75% progress).
                checkCancel(cancelled)
                stage("separating on the PC")
                report(0.25f)
                val runRaw = conv.exchange(encodeFrame(json.encodeToString(JobIdOp("run_separate", jobId))))
                val (runHdr, _) = decodeFrame(runRaw)
                val runReply = json.decodeFromString<RunSeparateReply>(runHdr)
                if (!runReply.ok) throw EnhanceFailed(runReply.error ?: "PC separation failed")
                report(0.75f)

                // Pull vocals then instrumental (75..100% progress).
                stage("receiving the stems")
                val stems = intArrayOf(STEM_VOCALS, STEM_INSTRUMENTAL)
                for ((idx, stem) in stems.withIndex()) {
                    var offset = 0L
                    while (true) {
                        checkCancel(cancelled)
                        val pullRaw = conv.exchange(
                            encodeFrame(json.encodeToString(PullStemReq("pull_stem", jobId, stem, offset, chunkLimit))),
                        )
                        val (pullHdr, tail) = decodeFrame(pullRaw)
                        val pullReply = json.decodeFromString<PullStemReply>(pullHdr)
                        if (!pullReply.ok) throw EnhanceFailed(pullReply.error ?: "PC stem transfer failed")
                        if (tail.isNotEmpty()) {
                            onStem(stem, offset / frameBytes, ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN))
                            offset += tail.size
                        }
                        val stemFrac = (offset.toFloat() / totalBytes.coerceAtLeast(1)).coerceIn(0f, 1f)
                        report(0.75f + 0.25f * ((idx + stemFrac) / 2f))
                        if (pullReply.eof || tail.isEmpty()) break
                    }
                }

                runCatching { conv.exchange(encodeFrame(json.encodeToString(JobIdOp("finish", jobId)))) }
            }
        } catch (e: CancellationException) {
            runCatching { transport.exchange(peer, encodeFrame(json.encodeToString(JobIdOp("cancel", jobId)))) }
            throw e
        } catch (e: EnhanceFailed) {
            throw e
        } catch (e: IOException) {
            _engine.value = null
            throw PcGone("the connection to the PC ended: ${e.message}")
        }
    }

    /**
     * Times [pieces]' units in [audio16k] (16 kHz mono float PCM) on the paired PC's GPU.
     */
    suspend fun align(
        audio16k: FloatArray,
        pieces: List<JobPiece>,
        title: String,
        cancelled: () -> Boolean,
        report: (Float) -> Unit,
        stage: (String) -> Unit = {},
    ): List<AlignedPiece> {
        val peer = resolvePeer()
        val jobId = nextJobId.getAndIncrement()
        val pcm = ByteArray(audio16k.size * 2)
        for (i in audio16k.indices) {
            val s = (audio16k[i].coerceIn(-1f, 1f) * 32767f).toInt()
            pcm[2 * i] = s.toByte()
            pcm[2 * i + 1] = (s shr 8).toByte()
        }

        try {
            return transport.session(peer) { conv ->
                checkCancel(cancelled)
                stage("sending the audio to the PC")
                val inlineAudio = pcm.size <= INLINE_ALIGN_LIMIT
                if (!inlineAudio) {
                    var offset = 0
                    while (offset < pcm.size) {
                        checkCancel(cancelled)
                        val n = minOf(CHUNK_BYTES, pcm.size - offset)
                        val pushHdr = json.encodeToString(PushAudioReq("push_audio", jobId, (offset / 2).toLong()))
                        expectOk(conv.exchange(encodeFrame(pushHdr, pcm, offset, n)))
                        offset += n
                        report(0.30f * (offset.toFloat() / pcm.size.coerceAtLeast(1)))
                    }
                } else {
                    report(0.25f)
                }

                checkCancel(cancelled)
                stage("timing the lyrics on the PC")
                val req = RunAlignReq(
                    op = "run_align",
                    jobId = jobId,
                    sampleRate = 16_000,
                    channels = 1,
                    title = title,
                    pieces = pieces,
                )
                val frame = if (inlineAudio) {
                    encodeFrame(json.encodeToString(req), pcm, 0, pcm.size)
                } else {
                    encodeFrame(json.encodeToString(req))
                }
                val raw = conv.exchange(frame)
                val (hdr, _) = decodeFrame(raw)
                val reply = json.decodeFromString<RunAlignReply>(hdr)
                if (!reply.ok) throw EnhanceFailed(reply.error ?: "PC alignment failed")
                report(1f)

                val out = reply.pieces.map { p ->
                    AlignedPiece(
                        confidence = p.confidence,
                        starts = p.starts.toLongArray(),
                        ends = p.ends.toLongArray(),
                        certainty = p.certainty?.toFloatArray(),
                    )
                }
                if (out.size != pieces.size || out.indices.any { out[it].starts.size != pieces[it].units.size }) {
                    throw EnhanceFailed("the PC's times don't match the lyrics sent")
                }
                out
            }
        } catch (e: CancellationException) {
            runCatching { transport.exchange(peer, encodeFrame(json.encodeToString(JobIdOp("cancel", jobId)))) }
            throw e
        } catch (e: EnhanceFailed) {
            throw e
        } catch (e: IOException) {
            _engine.value = null
            throw PcGone("the connection to the PC ended: ${e.message}")
        }
    }

    private fun resolvePeer(): SyncPeer {
        val peer = activePeer ?: transport.peers().value.firstOrNull()
            ?: throw PcGone("no paired PC is connected")
        return peer
    }

    private fun checkCancel(cancelled: () -> Boolean) {
        if (cancelled()) throw CancellationException("cancelled")
    }

    private fun expectOk(raw: ByteArray) {
        val (hdr, _) = decodeFrame(raw)
        val reply = json.decodeFromString<BasicReply>(hdr)
        if (!reply.ok) throw EnhanceFailed(reply.error ?: "PC rejected request")
    }

    private fun encodeFrame(headerJson: String, tail: ByteArray? = null, tailLen: Int = tail?.size ?: 0): ByteArray =
        encodeFrame(headerJson, tail, 0, tailLen)

    private fun encodeFrame(headerJson: String, tail: ByteArray?, tailOffset: Int, tailLen: Int): ByteArray {
        val hdrBytes = headerJson.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(1 + 4 + hdrBytes.size + tailLen)
        out.write(FRAME_TAG.toInt())
        val len = hdrBytes.size
        out.write((len ushr 24) and 0xFF)
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(hdrBytes)
        if (tail != null && tailLen > 0) out.write(tail, tailOffset, tailLen)
        return out.toByteArray()
    }

    private fun decodeFrame(raw: ByteArray): Pair<String, ByteArray> {
        if (raw.size < 5 || raw[0] != FRAME_TAG) throw EnhanceFailed("unexpected response from PC")
        val hdrLen = ((raw[1].toInt() and 0xFF) shl 24) or
            ((raw[2].toInt() and 0xFF) shl 16) or
            ((raw[3].toInt() and 0xFF) shl 8) or
            (raw[4].toInt() and 0xFF)
        if (hdrLen < 0 || 5 + hdrLen > raw.size) throw EnhanceFailed("corrupt response from PC")
        val hdr = String(raw, 5, hdrLen, Charsets.UTF_8)
        val tailStart = 5 + hdrLen
        val tail = if (tailStart < raw.size) raw.copyOfRange(tailStart, raw.size) else ByteArray(0)
        return hdr to tail
    }

    @Serializable private data class SimpleOp(val op: String)
    @Serializable private data class JobIdOp(val op: String, val jobId: Int)
    @Serializable private data class StartSeparateReq(
        val op: String, val jobId: Int, val sampleRate: Int, val channels: Int, val frames: Long, val title: String,
    )
    @Serializable private data class PushAudioReq(val op: String, val jobId: Int, val firstFrame: Long)
    @Serializable private data class PullStemReq(val op: String, val jobId: Int, val stem: Int, val offset: Long, val length: Int)
    @Serializable private data class RunAlignReq(
        val op: String, val jobId: Int, val sampleRate: Int, val channels: Int, val title: String, val pieces: List<JobPiece>,
    )
    @Serializable private data class BasicReply(val ok: Boolean = false, val error: String? = null)
    @Serializable private data class RunSeparateReply(val ok: Boolean = false, val frames: Long = 0, val error: String? = null)
    @Serializable private data class PullStemReply(val ok: Boolean = false, val eof: Boolean = false, val error: String? = null)
    @Serializable private data class WireAlignedPiece(
        val confidence: Float = 0f,
        val starts: List<Long> = emptyList(),
        val ends: List<Long> = emptyList(),
        val certainty: List<Float>? = null,
    )
    @Serializable private data class RunAlignReply(
        val ok: Boolean = false,
        val pieces: List<WireAlignedPiece> = emptyList(),
        val error: String? = null,
    )
    @Serializable private data class StatusReply(
        val ready: Boolean = false,
        val canSeparate: Boolean = false,
        val canAlign: Boolean = false,
        val separatorVersion: String = "",
        val alignerVersion: String = "",
        val gpuSummary: String = "",
        val pcName: String = "",
    )
}
