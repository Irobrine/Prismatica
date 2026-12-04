package com.prism.music.bridge

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Jobs for the PC's lyrics engine (docs/pc-bridge.md, "Lyrics enhancement on the PC"): a song's audio goes up after
 * the music (JOB_AUDIO, only on the cable), the PC separates it or times its units on its GPU, and the stems or the
 * times come back. The phone's [com.prism.music.data.enhance.EnhancementService] decides what to send and keeps what
 * comes back as its own.
 */
class PcEnhance(private val link: BridgeLink) {
    open class PcEnhanceFailed(message: String) : IOException(message)

    /** The PC went away (the cable out, the bridge closed): the job wasn't done, and can be again once it's back. */
    class PcGone(message: String) : PcEnhanceFailed(message)

    companion object {
        /** A job's end when its connection ended (not a JOB_DONE result). */
        private const val SESSION_ENDED = -1

        /** The PC's models by name (names, not text to translate), for the enhancement sheet. */
        const val ALIGNER_NAME = "Qwen3-ForcedAligner-0.6B (bf16)"
        const val SEPARATOR_NAME = "BS-PolarFormer"
    }

    private val jobs = ConcurrentHashMap<Int, Pending>()
    private val nextId = AtomicInteger(1)

    init {
        link.onJobMessage = ::onMessage
        link.onSessionEnded = {
            for (p in jobs.values) p.done.complete(SESSION_ENDED to "the connection to the PC ended")
        }
    }

    /** The engine the PC offers now (on the cable), or null. */
    val engine: BridgeLink.Engine? get() = link.engine.value

    fun canSeparate(): Boolean = engine?.can(BridgeProtocol.ABILITY_SEPARATE) == true
    fun canAlign(): Boolean = engine?.can(BridgeProtocol.ABILITY_ALIGN) == true

    private class Pending(val id: Int) {
        val done = CompletableDeferred<Pair<Int, String>>()
        @Volatile var stage = 0
        @Volatile var stageProgress = 0f
        @Volatile var onStem: ((stem: Int, firstFrame: Long, pcm: ByteBuffer) -> Unit)? = null
        @Volatile var aligned: List<BridgeProtocol.AlignedPiece>? = null
        @Volatile var stemFailure: Throwable? = null
    }

    private fun onMessage(type: Int, p: ByteBuffer) {
        if (p.remaining() < 4) return
        val job = jobs[p.int] ?: return
        when (type) {
            BridgeProtocol.JOB_PROGRESS -> if (p.remaining() >= 5) {
                job.stage = p.get().toInt() and 0xFF
                job.stageProgress = p.float.coerceIn(0f, 1f)
            }
            BridgeProtocol.JOB_STEM -> if (p.remaining() >= 9 && job.stemFailure == null) {
                val stem = p.get().toInt() and 0xFF
                val first = p.long
                try {
                    job.onStem?.invoke(stem, first, p.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN))
                } catch (e: Throwable) {
                    job.stemFailure = e
                }
            }
            BridgeProtocol.JOB_ALIGNED -> job.aligned = runCatching { BridgeProtocol.readAligned(p) }.getOrNull()
            BridgeProtocol.JOB_DONE -> if (p.remaining() >= 1) job.done.complete(BridgeProtocol.readJobDoneMessage(p))
        }
    }

    /** 16-bit PCM from a file, [BridgeProtocol.MAX_JOB_PCM] at a time; [sent] counts what has gone. */
    private class FileUpload(private val id: Int, file: File, private val frameBytes: Int) : BridgeLink.Upload {
        private val raf = RandomAccessFile(file, "r")
        val total = raf.length() / frameBytes * frameBytes
        @Volatile var sent = 0L
        private val buffer = ByteArray(BridgeProtocol.MAX_JOB_PCM / frameBytes * frameBytes)

        override fun next(): ByteArray? {
            if (sent >= total) { close(); return null }
            val n = minOf(buffer.size.toLong(), total - sent).toInt()
            raf.seek(sent)
            raf.readFully(buffer, 0, n)
            val m = BridgeProtocol.jobAudio(id, sent / frameBytes, buffer, n)
            sent += n
            return m
        }

        fun close() = runCatching { raf.close() }.let { }
    }

    /** 16-bit PCM from memory (an aligner's 16 kHz mono). */
    private class ArrayUpload(private val id: Int, private val pcm: ByteArray, private val frameBytes: Int) : BridgeLink.Upload {
        val total = pcm.size.toLong()
        @Volatile var sent = 0L
        override fun next(): ByteArray? {
            if (sent >= total) return null
            val n = minOf((BridgeProtocol.MAX_JOB_PCM / frameBytes * frameBytes).toLong(), total - sent).toInt()
            val m = BridgeProtocol.jobAudio(id, sent / frameBytes, pcm.copyOfRange(sent.toInt(), sent.toInt() + n), n)
            sent += n
            return m
        }
    }

    /**
     * Separates [pcm] (16-bit [channels]-channel PCM at [sampleRate]); the stems come to [onStem] in order (on the link's
     * reader thread: vocals whole, then the instrumental), each exactly the input's length. [report] 0–1.
     */
    suspend fun separate(
        pcm: File,
        sampleRate: Int,
        channels: Int,
        title: String,
        cancelled: () -> Boolean,
        report: (Float) -> Unit,
        /** What it's doing, in words ("sending the song to the PC", "separating on the PC"…). */
        stage: (String) -> Unit = {},
        onStem: (stem: Int, firstFrame: Long, pcm: ByteBuffer) -> Unit,
    ) {
        val id = nextId.getAndIncrement()
        val upload = FileUpload(id, pcm, channels * 2)
        val frames = upload.total / (channels * 2)
        val job = Pending(id).also { it.onStem = onStem }
        try {
            run(job, BridgeProtocol.job(id, BridgeProtocol.JOB_SEPARATE, sampleRate, channels, frames, title = title), upload, cancelled) {
                // Up 15 %, the work 65 %, the stems back 20 %.
                val up = upload.sent.toFloat() / upload.total.coerceAtLeast(1)
                stage(when (job.stage) {
                    BridgeProtocol.STAGE_WAITING -> "waiting for the PC's engine"
                    BridgeProtocol.STAGE_WORKING -> "separating on the PC"
                    BridgeProtocol.STAGE_SENDING -> "receiving the stems"
                    else -> if (up < 1f) "sending the song to the PC" else "waiting for the PC"
                })
                report(when (job.stage) {
                    BridgeProtocol.STAGE_WORKING -> 0.15f + 0.65f * job.stageProgress
                    BridgeProtocol.STAGE_SENDING -> 0.8f + 0.2f * job.stageProgress
                    else -> 0.15f * up
                })
            }
            job.stemFailure?.let { throw it }
        } finally {
            upload.close()
        }
    }

    /**
     * Times [pieces]' units in [audio16k] (the song at 16 kHz mono, from its start): per piece the model's confidence
     * and a start and end per unit, in song ms.
     */
    suspend fun align(
        audio16k: FloatArray,
        pieces: List<BridgeProtocol.JobPiece>,
        title: String,
        cancelled: () -> Boolean,
        report: (Float) -> Unit,
        /** What it's doing, in words. */
        stage: (String) -> Unit = {},
    ): List<BridgeProtocol.AlignedPiece> {
        val id = nextId.getAndIncrement()
        val pcm = ByteArray(audio16k.size * 2)
        for (i in audio16k.indices) {
            val s = (audio16k[i].coerceIn(-1f, 1f) * 32767f).toInt()
            pcm[2 * i] = s.toByte(); pcm[2 * i + 1] = (s shr 8).toByte()
        }
        val upload = ArrayUpload(id, pcm, 2)
        val job = Pending(id)
        run(job, BridgeProtocol.job(id, BridgeProtocol.JOB_ALIGN, 16_000, 1, audio16k.size.toLong(), pieces, title), upload, cancelled) {
            val up = upload.sent.toFloat() / upload.total.coerceAtLeast(1)
            report(if (job.stage == BridgeProtocol.STAGE_WORKING) 0.3f + 0.7f * job.stageProgress else 0.3f * up)
            stage(when (job.stage) {
                BridgeProtocol.STAGE_WAITING -> "waiting for the PC's engine"
                BridgeProtocol.STAGE_WORKING -> "timing the lyrics on the PC"
                else -> if (up < 1f) "sending the audio to the PC" else "waiting for the PC"
            })
        }
        val aligned = job.aligned ?: throw PcEnhanceFailed("the PC sent no times")
        if (aligned.size != pieces.size || aligned.indices.any { aligned[it].starts.size != pieces[it].units.size }) {
            throw PcEnhanceFailed("the PC's times don't match the lyrics sent")
        }
        return aligned
    }

    private suspend fun run(job: Pending, start: ByteArray, upload: BridgeLink.Upload, cancelled: () -> Boolean, tick: () -> Unit) {
        val serial = link.sessionSerial
        jobs[job.id] = job
        try {
            if (!link.sendNow(start, serial) || !link.addUpload(upload, serial)) throw PcGone("the PC isn't connected")
            while (true) {
                val result = withTimeoutOrNull(200) { job.done.await() }
                if (result != null) {
                    val (code, message) = result
                    when (code) {
                        BridgeProtocol.JOB_DONE_OK -> return
                        BridgeProtocol.JOB_DONE_CANCELLED -> throw CancellationException("cancelled")
                        SESSION_ENDED -> throw PcGone(message)
                        else -> throw PcEnhanceFailed(message.ifBlank { "the PC couldn't do it" })
                    }
                }
                tick()
                if (cancelled()) {
                    link.dropUpload(upload)
                    link.sendNow(BridgeProtocol.jobCancel(job.id), serial)
                    // The PC stops between pieces of its work; its answer isn't waited for long.
                    withTimeoutOrNull(5_000) { job.done.await() }
                    throw CancellationException("cancelled")
                }
            }
        } finally {
            link.dropUpload(upload)
            jobs.remove(job.id)
        }
    }
}
