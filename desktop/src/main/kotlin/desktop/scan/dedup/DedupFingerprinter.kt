package desktop.scan.dedup

import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.Landmarks
import com.prism.music.data.recognize.ShazamSignature
import com.prism.music.playback.QuickScan
import desktop.player.Decoders
import desktop.player.FileSource
import desktop.player.Resampler
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * Decodes bounded stretches of a file on this computer and fingerprints them, entirely offline.
 *
 * This is the desktop counterpart of the phone's DedupFingerprinter: desktop decoders decode three ~25 s stretches
 * spread across the recording (or the whole file when it is short) through [QuickScan.windows], then they are brought
 * to Shazam's 16 kHz input rate and turned into [AudioFingerprint]s with the same landmark generator as the phone.
 * A missing, corrupt or too-short file throws an ordinary exception; the scanner records it as failed and carries on.
 */
internal object DedupFingerprinter {
    /** The shortest audio worth fingerprinting: the same ten seconds the phone's bounded decode requires. */
    const val MIN_SECONDS = 10

    fun of(
        file: File,
        durationMs: Long,
        cancelled: () -> Boolean = { false },
    ): AudioFingerprint {
        if (!file.isFile) error("the audio file is missing")
        if (cancelled()) throw CancellationException("the scan was stopped")
        val source = FileSource(file)
        val decoder = try {
            Decoders.open(source, null)
        } catch (e: Throwable) {
            runCatching { source.close() }
            throw e
        }
        try {
            val rate = decoder.sampleRate
            if (rate <= 0) error("the audio has no sample rate")
            val fromFile = if (decoder.durationFrames > 0) decoder.durationFrames * 1000 / rate else 0L
            val lengthMs = if (durationMs > 0) durationMs else if (fromFile > 0) fromFile else 180_000L
            val windows = QuickScan.windows(lengthMs)
            val pieces = ArrayList<ShortArray>(windows.size)
            var decodedFrames = 0
            for ((startMs, lengthMsWindow) in windows) {
                if (cancelled()) throw CancellationException("the scan was stopped")
                val startFrame = (startMs * rate / 1000).coerceAtLeast(0)
                val want = ((lengthMsWindow * rate / 1000).toInt().coerceAtLeast(1))
                decoder.seek(startFrame)
                val mono = FloatArray(want)
                var got = 0
                var emptyReads = 0
                while (got < want) {
                    if (cancelled()) throw CancellationException("the scan was stopped")
                    val chunk = decoder.read() ?: break
                    if (chunk.frames <= 0) {
                        if (++emptyReads > 8) break
                        continue
                    }
                    emptyReads = 0
                    val n = minOf(chunk.frames, want - got)
                    for (i in 0 until n) {
                        val k = i * 2
                        mono[got + i] = (chunk.data[k] + chunk.data[k + 1]) * 0.5f
                    }
                    got += n
                }
                if (got > 0) {
                    decodedFrames += got
                    pieces += resampleTo16k(mono, got, rate)
                }
            }
            if (cancelled()) throw CancellationException("the scan was stopped")
            if (decodedFrames < rate.toLong() * MIN_SECONDS) error("the audio is too short to fingerprint")
            val total = pieces.sumOf { it.size }
            if (total == 0) error("the audio is too short to fingerprint")
            val pcm = ShortArray(total)
            var at = 0
            for (piece in pieces) {
                piece.copyInto(pcm, at)
                at += piece.size
            }
            val signature = ShazamSignature.of(pcm)
            return AudioFingerprint(
                AudioFingerprint.VERSION,
                if (durationMs > 0) durationMs else lengthMs,
                ShazamSignature.RATE,
                Landmarks.of(signature),
            )
        } finally {
            runCatching { decoder.close() }
        }
    }

    /** [mono] holds [frames] samples at [rate]; returns 16 kHz mono shorts. */
    private fun resampleTo16k(mono: FloatArray, frames: Int, rate: Int): ShortArray {
        if (rate == ShazamSignature.RATE) {
            return ShortArray(frames) { i -> (mono[i] * 32767f).toInt().coerceIn(-32768, 32767).toShort() }
        }
        // Resampler works on stereo frames; copy the mono signal to both sides.
        val stereo = FloatArray(frames * 2) { mono[it / 2] }
        val r = Resampler(rate, ShazamSignature.RATE)
        val a = r.process(stereo, frames)
        val b = r.flush()
        val outFrames = (a.size + b.size) / 2
        return ShortArray(outFrames) { i ->
            val v = if (i * 2 < a.size) a[i * 2] else b[i * 2 - a.size]
            (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
    }
}
