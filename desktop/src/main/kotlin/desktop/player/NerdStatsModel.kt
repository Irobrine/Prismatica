package desktop.player

import com.prism.music.R
import com.prism.music.tr

/**
 * Snapshot shown in the desktop's "Stats for nerds" dialog: the same fields as the phone's playback.NerdStats, filled
 * from the desktop player's own decoders, output and loudness index.
 */
data class NerdStats(
    val videoId: String = "",
    val source: String = "—",            // Downloaded / Cached / Streaming / Local file
    val itag: Int = 0,
    val container: String = "",
    val codec: String = "",
    val decoder: String = "",
    val streamBitrateKbps: Int = 0,
    val sampleRate: Int = 0,
    /** Bits per sample of uncompressed (PCM) input such as WAV; 0 when it's compressed or not known. */
    val bitDepth: Int = 0,
    val channels: Int = 0,
    val contentLength: Long = 0,
    val client: String = "",
    val outputEncoding: String = "",
    val outputSampleRate: Int = 0,
    val offload: Boolean = false,
    val bandwidthKbps: Long = 0,
    val bufferMs: Long = 0,
    /** The song's loudness: measured (LUFS) when [loudnessMeasured], else YouTube's figure (dB from its reference). */
    val loudnessDb: Double? = null,
    val loudnessMeasured: Boolean = false,
    val normalizationGainDb: Float = 0f,
    val audioSessionId: Int = 0,
    val outputDevice: String = "",
    val spatializer: String = "",
    val effects: String = "",
    val videoResolution: String = "",
    val videoCodec: String = "",
    val droppedFrames: Int = 0,
    val underruns: Int = 0,
    /** The format of a file the desktop couldn't decode, so its stream plays; blank when none. */
    val undecodedFile: String = "",
)

/** Plain-language codec name from a codec / mime string ("opus" → "Opus", "mp4a.40.2" → "AAC"), as on the phone. */
fun codecName(codec: String): String = when {
    codec.contains("opus", true) -> tr(R.string.opus)
    codec.contains("mp4a", true) || codec.contains("aac", true) -> "AAC"
    codec.contains("vorbis", true) -> tr(R.string.vorbis)
    codec.contains("flac", true) -> "FLAC"
    codec.contains("alac", true) -> "ALAC"
    codec.contains("raw", true) || codec.contains("pcm", true) || codec.contains("wav", true) -> "PCM"
    codec.contains("mp3", true) || codec.contains("mpeg", true) -> "MP3"
    codec.isBlank() -> "—"
    else -> codec.substringBefore('.').uppercase()
}

/** "48 kHz" or "44.1 kHz"; "—" when unknown. */
fun sampleRateText(hz: Int): String =
    if (hz <= 0) "—" else if (hz % 1000 == 0) "${hz / 1000} kHz" else tr(R.string.t_1f_khz).format(hz / 1000f)

/** "You're offline" style line for an undecoded file note (kept for parity with the phone's sheet). */
fun undecodedFileNote(stats: NerdStats): String? =
    stats.undecodedFile.takeIf { it.isNotBlank() }?.let { tr(R.string.file_can_t_be_decoded_stream_plays, it) }
