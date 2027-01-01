package com.prism.music.sync.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * The phone -> PC playback stream's wire format, shared by both apps (copied into the desktop's shared sources as it
 * is, like the rest of this package). It rides the encrypted Prism sync link ([SyncNode]) as frames with their own
 * tag, so it works over the home network and over USB (adb reverse/forward) without a separate connection or pairing.
 *
 * A frame is: one tag byte ([TAG]), four bytes big-endian header length, that many UTF-8 JSON bytes (a [Request] or
 * [Reply]), then optional raw audio bytes: for PCM 16-bit little-endian interleaved samples, for Opus a packet list
 * ([encodeOpusPackets]).
 *
 * The phone stays in charge: its player does all of Prism's processing and sends the finished audio (lossless PCM, or
 * Opus when the listener picked the low-bitrate mode); the PC only buffers, applies the stream gain and plays it on
 * its default output device. The PC's clock reports what it actually played, so the phone's position, lyrics and
 * transitions follow what is heard.
 */
object PcStreamWire {
    /** Frame tag distinguishing playback-stream frames from DATA (0), LIVE (1) and enhance-offload (2). */
    const val TAG: Byte = 3

    /** Bluetooth RFCOMM service UUID the desktop advertises and the phone connects to (same as the old Bridge). */
    val BLUETOOTH_SERVICE_UUID: UUID = UUID.fromString("b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a7")
    const val BLUETOOTH_SERVICE_NAME = "Prismatica Audio Bridge"
    /** Longest framed message on the raw Bluetooth transport (header + audio payload). */
    const val MAX_FRAME_BYTES = 16 * 1024 * 1024

    const val OP_OPEN = "open"
    const val OP_AUDIO = "audio"
    const val OP_PLAY = "play"
    const val OP_PAUSE = "pause"
    const val OP_GAIN = "gain"
    const val OP_DRAIN = "drain"
    const val OP_CLOSE = "close"
    /** Keeps an idle session (paused phone) alive and its streams from being reaped. */
    const val OP_PING = "ping"
    /** Asks for a stream's current played/received counters without sending audio. */
    const val OP_STATUS = "status"
    /** What the phone's player is doing now, for the PC's status and its transport buttons. */
    const val OP_NOW_PLAYING = "now_playing"

    const val CODEC_PCM = 0
    const val CODEC_OPUS = 1

    const val STATE_BUFFERING = 0
    const val STATE_PLAYING = 1
    const val STATE_PAUSED = 2
    const val STATE_ENDED = 3
    const val STATE_STARVED = 4

    // Transport commands the PC sends back in [Reply.command] (carried on the phone's next request's answer).
    const val CMD_TOGGLE = "toggle"
    const val CMD_PLAY = "play"
    const val CMD_PAUSE = "pause"
    const val CMD_NEXT = "next"
    const val CMD_PREVIOUS = "previous"
    const val CMD_SEEK_TO = "seek_to"
    const val CMD_SEEK_BY = "seek_by"
    const val CMD_SHUFFLE = "shuffle"
    const val CMD_REPEAT = "repeat"
    const val CMD_LIKE = "like"
    const val CMD_NOT_FOR_ME = "not_for_me"
    const val CMD_PLAY_QUEUED = "play_queued"

    /** Most PCM bytes one audio frame carries (about 0.4 s at 48 kHz stereo 16-bit). */
    const val MAX_AUDIO_BYTES = 192 * 1024
    /** Longest Opus packet (120 ms at 48 kHz). */
    const val MAX_OPUS_PACKET_BYTES = 1275 * 3

    val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /** One request from the phone: [op] says which, the other fields are used by the operations that need them. */
    @Serializable
    data class Request(
        val op: String,
        val streamId: Int = 0,
        val sampleRate: Int = 0,
        val channels: Int = 2,
        val bits: Int = 16,
        val startThresholdMs: Int = 250,
        val gain: Float = 1f,
        val firstFrame: Long = 0,
        val frames: Int = 0,
        val value: Float = 0f,
        /** [CODEC_PCM] or [CODEC_OPUS]. */
        val codec: Int = CODEC_PCM,
        /** Opus: decoded frames to drop at the stream's start (the encoder's look-ahead). */
        val preSkip: Int = 0,
        /** Opus: the chosen bitrate in kbit/s, for the PC's status. */
        val kbps: Int = 0,
        // OP_NOW_PLAYING: what the phone plays (all optional; older readers ignore them).
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val durationMs: Long = 0,
        val positionMs: Long = 0,
        val playing: Boolean = false,
        val shuffle: Boolean = false,
        val repeatMode: Int = 0,
        val hasNext: Boolean = false,
        val hasPrevious: Boolean = false,
        val liked: Boolean = false,
        val disliked: Boolean = false,
        val songId: String = "",
        /** OP_NOW_PLAYING: the phone's friendly name (so the desktop's player UI names it). */
        val deviceName: String = "",
        /** OP_NOW_PLAYING: the next songs in the phone's play order (a short window for the PC's queue). */
        val upNext: List<QueueItem> = emptyList(),
    )

    /** One song coming next on the phone, for the PC's queue mirror. */
    @Serializable
    data class QueueItem(
        val index: Int = 0,
        val songId: String = "",
        val title: String = "",
        val artist: String = "",
        val durationMs: Long = 0,
    )

    /** The PC's answer: whether it worked, why not, and the stream's position/counters when there is one. */
    @Serializable
    data class Reply(
        val ok: Boolean = true,
        val error: String? = null,
        val played: Long = 0,
        val received: Long = 0,
        val state: Int = STATE_BUFFERING,
        val underruns: Long = 0,
        val sampleRate: Int = 0,
        val channels: Int = 0,
        val codec: Int = CODEC_PCM,
        val kbps: Int = 0,
        /** Frames buffered at the PC now (for the status line). */
        val bufferedMs: Long = 0,
        /** A command from the PC's window for the phone to carry out (OP_NOW_PLAYING's transport buttons). */
        val command: String? = null,
        val commandArg: Long = 0,
    )

    fun encodeRequest(request: Request, tail: ByteArray? = null): ByteArray =
        encode(json.encodeToString(request), tail)

    fun encodeReply(reply: Reply, tail: ByteArray? = null): ByteArray =
        encode(json.encodeToString(reply), tail)

    fun decodeRequest(raw: ByteArray): Pair<Request, ByteArray> {
        val (header, tail) = decode(raw)
        return json.decodeFromString<Request>(header) to tail
    }

    fun decodeReply(raw: ByteArray): Pair<Reply, ByteArray> {
        val (header, tail) = decode(raw)
        return json.decodeFromString<Reply>(header) to tail
    }

    /** [OP_AUDIO]'s Opus payload: u16 packet count, then per packet u16 length and its bytes. */
    fun encodeOpusPackets(packets: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        u16(packets.size)
        for (p in packets) {
            u16(p.size)
            out.write(p, 0, p.size)
        }
        return out.toByteArray()
    }

    fun decodeOpusPackets(bytes: ByteArray): List<ByteArray> {
        var at = 0
        fun u16(): Int {
            if (at + 2 > bytes.size) throw IOException("truncated Opus packet list")
            val v = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
            at += 2
            return v
        }
        val count = u16()
        if (count > 1024) throw IOException("too many Opus packets in one message: $count")
        val out = ArrayList<ByteArray>(count)
        repeat(count) {
            val len = u16()
            if (len <= 0 || len > MAX_OPUS_PACKET_BYTES || at + len > bytes.size) throw IOException("bad Opus packet length $len")
            out += bytes.copyOfRange(at, at + len)
            at += len
        }
        if (at != bytes.size) throw IOException("trailing bytes after Opus packet list")
        return out
    }

    /** How many 48 kHz frames an Opus packet decodes to (from its TOC byte, RFC 6716 3.1). */
    fun opusPacketFrames(packet: ByteArray): Int {
        if (packet.isEmpty()) return 0
        val toc = packet[0].toInt() and 0xFF
        val config = toc shr 3
        val perFrame = when {
            config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
            config < 16 -> intArrayOf(480, 960)[config and 1]
            else -> intArrayOf(120, 240, 480, 960)[config and 3]
        }
        val count = when (toc and 3) {
            0 -> 1
            1, 2 -> 2
            else -> if (packet.size >= 2) packet[1].toInt() and 0x3F else 0
        }
        return perFrame * count
    }

    /** Writes [frame] with a 4-byte big-endian length prefix (the raw Bluetooth transport). */
    fun writeFrame(out: OutputStream, frame: ByteArray) {
        val n = frame.size
        out.write((n ushr 24) and 0xFF)
        out.write((n ushr 16) and 0xFF)
        out.write((n ushr 8) and 0xFF)
        out.write(n and 0xFF)
        out.write(frame)
        out.flush()
    }

    /** Reads one 4-byte-length-prefixed frame; null at a clean end of stream. */
    fun readFrame(input: InputStream): ByteArray? {
        val head = ByteArray(4)
        var got = 0
        while (got < 4) {
            val n = input.read(head, got, 4 - got)
            if (n < 0) {
                if (got == 0) return null
                throw IOException("truncated frame header")
            }
            got += n
        }
        val len = ((head[0].toInt() and 0xFF) shl 24) or ((head[1].toInt() and 0xFF) shl 16) or
            ((head[2].toInt() and 0xFF) shl 8) or (head[3].toInt() and 0xFF)
        if (len !in 1..MAX_FRAME_BYTES) throw IOException("bad frame length $len")
        val out = ByteArray(len)
        got = 0
        while (got < len) {
            val n = input.read(out, got, len - got)
            if (n < 0) throw IOException("truncated frame body")
            got += n
        }
        return out
    }

    private fun encode(headerJson: String, tail: ByteArray?): ByteArray {
        val header = headerJson.toByteArray(Charsets.UTF_8)
        val tailLen = tail?.size ?: 0
        val out = ByteArrayOutputStream(1 + 4 + header.size + tailLen)
        out.write(TAG.toInt())
        out.write((header.size ushr 24) and 0xFF)
        out.write((header.size ushr 16) and 0xFF)
        out.write((header.size ushr 8) and 0xFF)
        out.write(header.size and 0xFF)
        out.write(header)
        if (tail != null && tailLen > 0) out.write(tail, 0, tailLen)
        return out.toByteArray()
    }

    fun decode(raw: ByteArray): Pair<String, ByteArray> {
        if (raw.size < 5 || raw[0] != TAG) throw IOException("not a playback stream frame")
        val headerLength = ((raw[1].toInt() and 0xFF) shl 24) or
            ((raw[2].toInt() and 0xFF) shl 16) or
            ((raw[3].toInt() and 0xFF) shl 8) or
            (raw[4].toInt() and 0xFF)
        if (headerLength < 0 || 5 + headerLength > raw.size) throw IOException("corrupt playback stream header length")
        val header = String(raw, 5, headerLength, Charsets.UTF_8)
        val tailStart = 5 + headerLength
        val tail = if (tailStart < raw.size) raw.copyOfRange(tailStart, raw.size) else ByteArray(0)
        return header to tail
    }
}
