package desktop.enhance

import desktop.player.Decoder
import desktop.player.Resampler
import kotlinx.coroutines.CancellationException
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * High-level GPU vocal separation (BS-PolarFormer via [EnhanceEngine]) for desktop Sing and local tools.
 */
class GpuSeparator(private val engine: EnhanceEngine) {
    val isReady: Boolean get() = engine.status.value.canSeparate
    val version: String get() = engine.status.value.separatorVersion
    val device: String get() = engine.status.value.detail

    data class Result(
        val vocals: File,
        val instrumental: File,
        val frames: Long,
        val sampleRate: Int,
        val channels: Int,
        val seconds: Double,
    )

    /** Separates an existing 16-bit LE interleaved PCM file into [vocalsOut] and [instrumentalOut]. */
    suspend fun separatePcm(
        inputPcm: File,
        sampleRate: Int,
        channels: Int,
        vocalsOut: File,
        instrumentalOut: File,
        onProgress: (Float) -> Unit = {},
    ): Result {
        engine.ensureStarted()
        vocalsOut.parentFile?.mkdirs()
        instrumentalOut.parentFile?.mkdirs()
        val res = engine.separate(
            SeparateRequest(inputPcm, sampleRate, channels, vocalsOut, instrumentalOut),
            onProgress,
        )
        return Result(vocalsOut, instrumentalOut, res.frames, sampleRate, channels, res.seconds)
    }

    /**
     * Decodes [decoder] to a temporary 16-bit LE stereo PCM file at [targetRate], runs GPU vocal separation,
     * and moves the resulting vocals PCM to [vocalsOut] (and instrumental to [instrumentalOut] if provided).
     * Returns the number of stereo frames written at [targetRate].
     */
    suspend fun separateFromDecoder(
        decoder: Decoder,
        targetRate: Int,
        vocalsOut: File,
        instrumentalOut: File? = null,
        cancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
    ): Long {
        val workDir = File(engine.paths.work, "sep-${UUID.randomUUID()}").apply { mkdirs() }
        val inFile = File(workDir, "in.pcm")
        val vTmp = File(workDir, "vocals.pcm")
        val iTmp = File(workDir, "instrumental.pcm")
        try {
            val expected = if (decoder.durationFrames > 0) {
                Math.round(decoder.durationFrames.toDouble() * targetRate / decoder.sampleRate)
            } else {
                0L
            }
            val resampler = if (decoder.sampleRate != targetRate) Resampler(decoder.sampleRate, targetRate) else null
            var writtenFrames = 0L
            BufferedOutputStream(FileOutputStream(inFile), 1 shl 16).use { out ->
                val bytes = ByteArray(16 * 1024)
                fun writeFloats(samples: FloatArray, frameCount: Int) {
                    val total = frameCount * 2
                    var i = 0
                    while (i < total) {
                        var n = 0
                        while (n < bytes.size && i < total) {
                            val s = (samples[i] * 32767f).toInt().coerceIn(-32768, 32767)
                            bytes[n] = s.toByte()
                            bytes[n + 1] = (s shr 8).toByte()
                            n += 2
                            i++
                        }
                        out.write(bytes, 0, n)
                    }
                    writtenFrames += frameCount
                }

                while (true) {
                    if (cancelled()) throw CancellationException("cancelled")
                    val chunk = decoder.read() ?: break
                    val pcm = resampler?.process(chunk.data, chunk.frames) ?: chunk.data
                    val frames = if (resampler != null) pcm.size / 2 else chunk.frames
                    if (frames > 0) {
                        writeFloats(pcm, frames)
                        if (expected > 0) {
                            onProgress(0.15f * (writtenFrames.toFloat() / expected).coerceIn(0f, 1f))
                        }
                    }
                }
                if (resampler != null) {
                    val tail = resampler.flush()
                    if (tail.isNotEmpty()) writeFloats(tail, tail.size / 2)
                }
            }
            if (cancelled()) throw CancellationException("cancelled")
            if (writtenFrames <= 0L) throw IllegalStateException("decoded audio is empty")

            onProgress(0.15f)
            val res = separatePcm(
                inputPcm = inFile,
                sampleRate = targetRate,
                channels = 2,
                vocalsOut = vTmp,
                instrumentalOut = iTmp,
                onProgress = { p -> onProgress(0.15f + 0.80f * p.coerceIn(0f, 1f)) },
            )
            if (cancelled()) throw CancellationException("cancelled")

            vocalsOut.parentFile?.mkdirs()
            Files.move(vTmp.toPath(), vocalsOut.toPath(), StandardCopyOption.REPLACE_EXISTING)
            if (instrumentalOut != null && iTmp.isFile) {
                instrumentalOut.parentFile?.mkdirs()
                Files.move(iTmp.toPath(), instrumentalOut.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            onProgress(1f)
            return if (res.frames > 0) res.frames else writtenFrames
        } finally {
            workDir.deleteRecursively()
        }
    }
}
