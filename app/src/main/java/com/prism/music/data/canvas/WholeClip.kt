package com.prism.music.data.canvas

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * An animated cover (or Spotify's canvas) as one file (1.9.2), for [LoopWriter]: the clip as it is when it comes as one MP4,
 * else its init piece and its pieces one after another. Read through [sources] ([CanvasStore.sources]), which says whether
 * the network may be used; [going] false ends it early. Anything missing, too big or too long is an [IOException].
 */
@OptIn(UnstableApi::class)
internal class WholeClip(private val url: String, private val sources: DataSource.Factory, private val going: () -> Boolean) {

    /** Writes the clip to [out]. With [any], a size above [SIDE] will do too (it is on the phone already). */
    fun write(out: File, any: Boolean) {
        if (!url.substringBefore('?').endsWith(".m3u8")) return into(out) { copy(DataSpec(Uri.parse(url)), it, MAX_BYTES) }
        when (val list = playlist(Uri.parse(url))) {
            is HlsMediaPlaylist -> pieces(list, 0, out)
            is HlsMultivariantPlaylist -> {
                var why: IOException? = null
                for (v in sizes(list, any)) {
                    try {
                        return pieces(playlist(v.url) as? HlsMediaPlaylist ?: throw IOException("no pieces"), v.format.averageBitrate, out)
                    } catch (e: IOException) {
                        if (!going()) throw e
                        why = e
                    }
                }
                throw why ?: IOException("no size that fits")
            }
            else -> throw IOException("unknown list")
        }
    }

    /** The sizes to try, best first: H.264 where there is any (every phone plays it), the sharpest up to [SIDE], then the next ones up. */
    private fun sizes(list: HlsMultivariantPlaylist, any: Boolean): List<HlsMultivariantPlaylist.Variant> {
        val avc = list.variants.filter { it.format.codecs?.contains("avc1") == true }.ifEmpty { list.variants }
        val (fits, over) = avc.partition { it.format.width <= SIDE && it.format.height <= SIDE }
        val best = fits.sortedByDescending { it.format.bitrate }
        val bigger = over.filter { it.format.width <= CANVAS_MAX_SIDE && it.format.height <= CANVAS_MAX_SIDE }.sortedBy { it.format.width }
        // Fetching: one size and one lighter, in case the first is too big, never the whole list.
        return if (any) best + bigger else best.take(2).ifEmpty { bigger.take(1) }
    }

    private fun pieces(list: HlsMediaPlaylist, averageBitrate: Int, out: File) {
        if (!list.hasEndTag || list.segments.isEmpty()) throw IOException("not a finished clip")
        if (list.durationUs > MAX_US) throw IOException("too long")
        if (averageBitrate > 0 && averageBitrate / 8.0 * list.durationUs / 1_000_000 > MAX_BYTES) throw IOException("too big")
        if (list.segments.any { it.fullSegmentEncryptionKeyUri != null }) throw IOException("locked")
        val init = list.segments.mapNotNull { it.initializationSegment }.distinctBy { Triple(it.url, it.byteRangeOffset, it.byteRangeLength) }
        if (init.size != 1) throw IOException("${init.size} beginnings")
        into(out) { o ->
            var left = MAX_BYTES
            for (s in init + list.segments) {
                left -= copy(DataSpec.Builder().setUri(UriUtil.resolveToUri(list.baseUri, s.url)).setPosition(s.byteRangeOffset).setLength(s.byteRangeLength).build(), o, left)
            }
        }
    }

    private fun playlist(uri: Uri) = HlsPlaylistParser().parse(uri, ByteArrayInputStream(ByteArrayOutputStream().also { copy(DataSpec(uri), it, 1 shl 20) }.toByteArray()))

    private fun into(out: File, write: (OutputStream) -> Unit) {
        var whole = false
        try { out.outputStream().buffered().use(write); whole = true } finally { if (!whole) out.delete() }
    }

    /** Copies what [spec] asks for and says how much it was; more than [most] bytes, or fewer than there should be, is an error. */
    private fun copy(spec: DataSpec, out: OutputStream, most: Long): Long {
        val source = sources.createDataSource()
        try {
            val length = source.open(spec)
            if (length > most) throw IOException("too big")
            val buffer = ByteArray(1 shl 16)
            var n = 0L
            while (true) {
                if (!going()) throw IOException("not wanted any more")
                val read = source.read(buffer, 0, buffer.size)
                if (read == C.RESULT_END_OF_INPUT) break
                n += read
                if (n > most) throw IOException("too big")
                out.write(buffer, 0, read)
            }
            if (length != C.LENGTH_UNSET.toLong() && n != length) throw IOException("cut short")
            return n
        } finally {
            runCatching { source.close() }
        }
    }

    private fun copy(spec: DataSpec, out: OutputStream, most: Int): Long = copy(spec, out, most.toLong())

    companion object {
        /** The size fetched: covers come at 768, and the next one up is three to five times as heavy (the trial of 28 Dec 2026). */
        const val SIDE = 768
        /** Longer or heavier than this isn't a short loop any more. */
        const val MAX_US = 30_000_000L
        const val MAX_BYTES = 10_000_000L
    }
}
