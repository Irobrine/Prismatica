package com.prism.music.sync.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * The phone → PC playback stream's wire format, shared by both apps (copied into the desktop's shared sources as it
 * is, like the rest of this package). It rides the encrypted Prism sync link ([SyncNode]) as frames with their own
 * tag, so it works over the home network and over USB (adb reverse/forward) without a separate connection or pairing.
 *
 * A frame is: one tag byte ([TAG]), four bytes big-endian header length, that many UTF-8 JSON bytes (a [Request] or
 * [Reply]), then optional raw audio bytes (16-bit little-endian interleaved PCM for [OP_AUDIO]).
 *
 * The phone stays in charge: its player does all of Prism's processing and sends the finished stereo PCM; the PC only
 * buffers, applies the stream gain and plays it on its default output device. The PC's clock reports what it actually
 * played, so the phone's position, lyrics and transitions follow what is heard.
 */
object PcStreamWire {
    /** Frame tag distinguishing playback-stream frames from DATA (0), LIVE (1) and enhance-offload (2). */
    const val TAG: Byte = 3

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

    const val STATE_BUFFERING = 0
    const val STATE_PLAYING = 1
    const val STATE_PAUSED = 2
    const val STATE_ENDED = 3
    const val STATE_STARVED = 4

    /** Most PCM bytes one audio frame carries (about 0.4 s at 48 kHz stereo 16-bit). */
    const val MAX_AUDIO_BYTES = 192 * 1024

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
