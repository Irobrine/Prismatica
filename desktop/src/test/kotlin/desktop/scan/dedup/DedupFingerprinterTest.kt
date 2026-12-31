package desktop.scan.dedup

import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.Matcher
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * The desktop fingerprinter decodes real files with Prism's own decoders and the same Shazam landmark algorithm as the
 * phone. Synthetic WAV files are written directly, so the test needs no FFmpeg or network: a gain-changed copy matches,
 * a different recording does not, and short/corrupt/missing files throw ordinary errors instead of crashing.
 */
class DedupFingerprinterTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun music(seconds: Int, seed: Int, gain: Float = 1f): ShortArray {
        val rate = 16_000
        val n = rate * seconds
        return ShortArray(n) { i ->
            val t = i.toDouble() / rate
            val section = ((t * 4).toInt() + seed) % 8
            val base = 180.0 + section * 67.0 + seed * 11.0
            val v = sin(2 * PI * base * t) + 0.6 * sin(2 * PI * base * 1.5 * t) +
                0.4 * sin(2 * PI * base * 2.0 * t + section) + 0.25 * sin(2 * PI * base * 3.0 * t)
            (gain * v * 8000).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun writeWav(name: String, seconds: Int, seed: Int, gain: Float = 1f): File {
        val rate = 16_000
        val samples = music(seconds, seed, gain)
        val dataSize = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(dataSize).array()
        val data = ByteArray(dataSize)
        for (i in samples.indices) {
            val s = samples[i].toInt()
            data[i * 2] = (s and 0xFF).toByte()
            data[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        val file = File(tmp.newFolder(), name)
        file.writeBytes(header + data)
        return file
    }

    @Test
    fun sameRecordingMatchesAndADifferentOneDoesNot() {
        val original = writeWav("original.wav", 30, 1)
        val quieterCopy = writeWav("copy.wav", 30, 1, gain = 0.82f)
        val different = writeWav("other.wav", 30, 7)
        val a = DedupFingerprinter.of(original, 30_000)
        val copy = DedupFingerprinter.of(quieterCopy, 30_000)
        val other = DedupFingerprinter.of(different, 30_000)
        assertTrue("landmarks ${a.size}", a.size > 50)
        assertEquals(AudioFingerprint.VERSION, a.version)
        assertEquals(Matcher.Level.HIGH, Matcher.compare(a, copy).level)
        assertEquals(Matcher.Level.NONE, Matcher.compare(a, other).level)
    }

    @Test
    fun windowsWorkForLongFilesToo() {
        val file = writeWav("long.wav", 60, 2)
        val fp = DedupFingerprinter.of(file, 60_000)
        assertTrue(fp.size > 50)
        val back = AudioFingerprint.decode(fp.encode())
        assertTrue(fp.sameAs(back))
    }

    @Test
    fun shortCorruptAndMissingFilesThrowOrdinaryErrors() {
        val short = writeWav("short.wav", 2, 1)
        val shortError = runCatching { DedupFingerprinter.of(short, 2_000) }.exceptionOrNull()
        assertTrue("expected a short-file error, got $shortError", shortError is IllegalStateException)

        val corrupt = File(tmp.newFolder(), "corrupt.mp3").apply { writeBytes(ByteArray(256) { 7 }) }
        val corruptError = runCatching { DedupFingerprinter.of(corrupt, 30_000) }.exceptionOrNull()
        assertTrue("expected a decode error, got $corruptError", corruptError != null && corruptError !is java.lang.OutOfMemoryError)

        val missing = File(tmp.root, "missing.wav")
        val missingError = runCatching { DedupFingerprinter.of(missing, 30_000) }.exceptionOrNull()
        assertTrue("expected a missing-file error, got $missingError", missingError is IllegalStateException)
    }

    @Test
    fun aCancelledScanStopsWithCancellationInsteadOfAFailure() {
        val file = writeWav("cancel.wav", 30, 1)
        val error = runCatching { DedupFingerprinter.of(file, 30_000) { true } }.exceptionOrNull()
        assertTrue("expected cancellation, got $error", error is CancellationException)
    }
}
