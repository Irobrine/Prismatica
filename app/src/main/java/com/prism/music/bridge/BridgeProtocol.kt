package com.prism.music.bridge

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * The PC audio bridge's wire format (docs/pc-bridge.md, "Protocol"): a 5-byte header (type, payload length) and a
 * little-endian payload. Prismatica Bridge on the PC (pc-bridge/) reads and writes the same.
 */
object BridgeProtocol {
    const val VERSION = 1
    val SERVICE_UUID: UUID = UUID.fromString("b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a7")
    /** The phone's doorbell: the PC knocks here to have the phone call it now (docs/pc-bridge.md, "Reconnecting from the PC"). */
    val DOORBELL_UUID: UUID = UUID.fromString("b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a8")
    const val SERVICE_NAME = "Prismatica Audio Bridge"
    const val TCP_PORT = 47820
    const val MAX_PAYLOAD = 4 shl 20

    const val HELLO = 0x01
    const val WELCOME = 0x02
    const val BYE = 0x03
    const val PING = 0x04
    const val PONG = 0x05
    const val OUTPUT = 0x06
    /** Phone → PC: a line for Prismatica Bridge's log (the phone's view of the link; some phones keep no app logs). */
    const val LOG = 0x07
    /** Phone → PC: what's playing (title, artist, album, playing / shuffle / repeat, duration, position). */
    const val NOW_PLAYING = 0x08
    /** PC → phone: a press of one of Prismatica Bridge's buttons ([CMD_TOGGLE] … [CMD_REPEAT]). */
    const val COMMAND = 0x09
    /** Phone → PC: the queue's version, length and the song playing (docs/pc-bridge.md, "The queue on the PC"). */
    const val QUEUE = 0x0A
    /** Phone → PC: some of the queue's songs (text only), at most [QUEUE_ITEMS_MAX] a message. */
    const val QUEUE_ITEMS = 0x0B
    /** PC → phone: the PC wants these positions of the queue. */
    const val QUEUE_REQUEST = 0x0C
    /** Lists, search and lyrics (docs/pc-bridge.md, "Lists, search and lyrics on the PC"). */
    const val LISTS = 0x30
    const val LIST_INFO = 0x31
    const val LIST_ITEMS = 0x32
    const val LIST_REQUEST = 0x33
    const val SEARCH = 0x34
    const val LYRICS_REQUEST = 0x35
    const val LYRICS = 0x36
    const val OPEN = 0x37
    const val LYRICS_EXTRA = 0x38
    const val SONG_ACTION = 0x39
    const val NOTICE = 0x3A
    const val LYRICS_SOURCES_REQUEST = 0x3B
    const val LYRICS_SOURCES = 0x3C
    const val LYRICS_SOURCE = 0x3D
    const val COVER = 0x3E
    /** PC → phone: one action for several songs of a list or the queue (docs/pc-bridge.md). */
    const val SONG_ACTIONS = 0x3F
    const val ACTION_ADD_TO_PLAYLIST = 7
    const val ACTION_NEW_PLAYLIST = 8
    const val ACTION_PLAY_NEXT = 9
    const val ACTION_ADD_TO_QUEUE = 10
    const val ACTION_SYNC_LYRICS = 11
    const val ACTION_REMOVE_FROM_QUEUE = 12
    const val LIST_SONGS = 1
    const val LIST_DOWNLOADS = 2
    const val LIST_LOCAL = 3
    const val LIST_PLAYLIST = 4
    const val LIST_SEARCH = 5
    const val LIST_OPENED = 6
    const val LIST_LIBRARY = 7
    const val LIST_HOME = 8
    const val LIST_TARGETS = 9
    const val QUEUE_ITEMS_MAX = 25
    const val QUEUE_REQUEST_MAX = 100

    const val CMD_TOGGLE = 1
    const val CMD_PLAY = 2
    const val CMD_PAUSE = 3
    const val CMD_NEXT = 4
    const val CMD_PREVIOUS = 5
    const val CMD_SHUFFLE = 6
    const val CMD_REPEAT = 7
    /** Seek to the u32 that follows (ms). */
    const val CMD_SEEK_TO = 8
    /** Seek by the i32 that follows (ms, negative back). */
    const val CMD_SEEK_BY = 9
    /** Play a queued song: the u32 queue index and the str uid that follow. */
    const val CMD_PLAY_QUEUED = 10
    /** Move a queued song: its u32 index and str uid, then the u32 index and str uid of the song it goes beside. */
    const val CMD_MOVE_QUEUED = 11
    /** Play from a list: str list id, u32 position, str key, u8 how (0 the list from there, 1 next, 2 at the end). */
    const val CMD_PLAY_FROM_LIST = 12
    /** Like (u32 1) or not (0) the song playing. */
    const val CMD_LIKE = 13
    /** Not for me (u32 1: and the next song plays) or undone (0). */
    const val CMD_NOT_FOR_ME = 14
    /** Remove a queued song: its u32 index and str uid (never the one playing). */
    const val CMD_REMOVE_QUEUED = 15
    /** Clear the queue after the song playing. */
    const val CMD_CLEAR_QUEUE = 16
    /** Sing on (u32 1) or off. */
    const val CMD_SING = 17
    /** Sing's level, u32 0–100. */
    const val CMD_SING_LEVEL = 18
    /** Sing's key, i32 semitones. */
    const val CMD_SING_KEY = 19
    /** The lyrics' offset for this song, i32 ms. */
    const val CMD_LYRIC_OFFSET = 20
    const val STREAM_OPEN = 0x10
    const val STREAM_AUDIO = 0x11
    const val STREAM_PLAY = 0x12
    const val STREAM_PAUSE = 0x13
    const val STREAM_GAIN = 0x14
    const val STREAM_DRAIN = 0x15
    const val STREAM_CLOSE = 0x16
    const val STATUS = 0x20
    /** The PC's lyrics engine and jobs for it (docs/pc-bridge.md, "Lyrics enhancement on the PC"). */
    const val ENGINE = 0x40
    const val JOB = 0x41
    const val JOB_AUDIO = 0x42
    const val JOB_CANCEL = 0x43
    const val JOB_PROGRESS = 0x44
    const val JOB_STEM = 0x45
    const val JOB_ALIGNED = 0x46
    const val JOB_DONE = 0x47
    /** Phone → PC: what the phone's enhancement queue is doing (the song, the step, a batch's count). */
    const val ENHANCE_STATUS = 0x48
    /** PC → phone: pause, resume or cancel the phone's enhancement queue. */
    const val ENHANCE_CONTROL = 0x49
    const val CONTROL_PAUSE = 1
    const val CONTROL_RESUME = 2
    const val CONTROL_CANCEL = 3
    const val ENGINE_READY = 3
    const val ABILITY_SEPARATE = 1
    const val ABILITY_ALIGN = 2
    const val JOB_SEPARATE = 1
    const val JOB_ALIGN = 2
    const val STAGE_WAITING = 1
    const val STAGE_WORKING = 2
    const val STAGE_SENDING = 3
    const val STEM_VOCALS = 1
    const val STEM_INSTRUMENTAL = 2
    const val JOB_DONE_OK = 0
    const val JOB_DONE_FAILED = 1
    const val JOB_DONE_CANCELLED = 2
    const val JOB_DONE_NO_ENGINE = 3
    /** The most PCM bytes one JOB_AUDIO carries. */
    const val MAX_JOB_PCM = 1 shl 20

    const val CODEC_FLAC = 1
    const val CODEC_OPUS = 2

    const val BYE_NORMAL = 0
    const val BYE_USER = 1
    const val BYE_REPLACED = 2
    const val BYE_VERSION = 3
    const val BYE_SHUTDOWN = 4

    const val STATE_BUFFERING = 0
    const val STATE_PLAYING = 1
    const val STATE_PAUSED = 2
    const val STATE_ENDED = 3
    const val STATE_STARVED = 4

    /**
     * HELLO's and WELCOME's flags bit 0: library sync and render streams (docs/pc-library-sync.md). The phone uses those
     * messages only when WELCOME has it; an older PC sends 0 and ignores the phone's.
     */
    const val FLAG_LIBRARY = 1

    private val MAGIC = byteArrayOf('P'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 'M'.code.toByte())

    internal fun hello(phoneName: String, appVersion: String, flags: Int = FLAG_LIBRARY): MessageWriter = MessageWriter().begin(HELLO)
        .bytes(MAGIC).u16(VERSION).u16(flags).str(phoneName).str(appVersion)

    /** What the PC said about itself (WELCOME); [flags] bit 0 ([FLAG_LIBRARY]): it speaks the library messages. */
    class Welcome(val version: Int, val maxBufferMs: Long, val pcName: String, val appVersion: String, val flags: Int = 0) {
        val library: Boolean get() = flags and FLAG_LIBRARY != 0
    }

    /** The PC's output device (OUTPUT). */
    class Output(val deviceName: String, val sampleRate: Int, val channels: Int, val bits: Int)

    /** One stream's line in STATUS. */
    class StreamStatus(val id: Int, val played: Long, val received: Long, val state: Int, val underruns: Long)

    class Bye(val reason: Int, val message: String)

    internal fun readWelcome(p: ByteBuffer): Welcome {
        val magic = ByteArray(4).also { p.get(it) }
        if (!magic.contentEquals(MAGIC)) throw IOException("not a Prismatica Bridge")
        val version = p.u16()
        val flags = p.u16()
        val maxBufferMs = p.u32()
        return Welcome(version, maxBufferMs, p.str(), p.str(), flags)
    }

    internal fun readOutput(p: ByteBuffer) = Output(p.str(), p.u32().toInt(), p.u16(), p.u16())

    internal fun readStatus(p: ByteBuffer): List<StreamStatus> {
        val n = p.u32().toInt()
        if (n < 0 || n > 4096) throw IOException("STATUS with $n streams")
        return List(n) { StreamStatus(p.int, p.long, p.long, p.get().toInt() and 0xFF, p.u32()) }
    }

    internal fun readBye(p: ByteBuffer) = Bye(p.get().toInt() and 0xFF, p.str())

    /** ENGINE, or null when it's cut short. */
    internal fun readEngine(p: ByteBuffer): BridgeLink.Engine? = runCatching {
        BridgeLink.Engine(p.get().toInt() and 0xFF, p.get().toInt() and 0xFF, p.str(), p.str(), p.str())
    }.getOrNull()

    /** One piece of an alignment job: the part of the song (ms) and the units sung in it. */
    class JobPiece(val fromMs: Long, val toMs: Long, val units: List<String>)

    /** JOB; [title] names the song in the PC's window (sent last: an older PC reads past it). */
    internal fun job(id: Int, kind: Int, sampleRate: Int, channels: Int, frames: Long, pieces: List<JobPiece> = emptyList(), title: String = ""): ByteArray {
        val w = MessageWriter(64 + pieces.sumOf { 10 + it.units.sumOf { u -> 2 + u.length * 3 } })
            .begin(JOB).u32(id).u8(kind).u32(sampleRate).u8(channels).u64(frames)
        if (kind == JOB_ALIGN) {
            w.u16(pieces.size)
            for (p in pieces) {
                w.u32(p.fromMs.toInt()).u32(p.toMs.toInt()).u16(p.units.size)
                for (u in p.units) w.str(u)
            }
        }
        if (title.isNotEmpty()) w.str(title)
        return w.finish().toArray()
    }

    internal fun jobAudio(id: Int, firstFrame: Long, pcm: ByteArray, count: Int): ByteArray =
        MessageWriter(count + 32).begin(JOB_AUDIO).u32(id).u64(firstFrame).bytes(pcm, 0, count).finish().toArray()

    internal fun jobCancel(id: Int): ByteArray = MessageWriter(16).begin(JOB_CANCEL).u32(id).finish().toArray()

    /**
     * A piece's answer in JOB_ALIGNED: the model's confidence and a start and end (ms) per unit, and (from newer PCs) how
     * sure it was of each unit, 0–1; null when the PC didn't say.
     */
    class AlignedPiece(val confidence: Float, val starts: LongArray, val ends: LongArray, val certainty: FloatArray? = null)

    internal fun readAligned(p: ByteBuffer): List<AlignedPiece> {
        val n = p.u16()
        val pieces = MutableList(n) {
            val confidence = p.float
            val units = p.u16()
            if (units * 8L > p.remaining()) throw IOException("JOB_ALIGNED cut short")
            val starts = LongArray(units)
            val ends = LongArray(units)
            for (i in 0 until units) { starts[i] = p.u32(); ends[i] = p.u32() }
            AlignedPiece(confidence, starts, ends)
        }
        // Each unit's certainty, piece by piece (added later).
        if (p.remaining() >= 2) for (i in 0 until n) {
            val count = p.u16()
            if (count > p.remaining()) throw IOException("JOB_ALIGNED certainty cut short")
            val c = FloatArray(count) { (p.get().toInt() and 0xFF) / 255f }
            if (count == pieces[i].starts.size) pieces[i] = AlignedPiece(pieces[i].confidence, pieces[i].starts, pieces[i].ends, c)
        }
        return pieces
    }

    internal fun readJobDoneMessage(p: ByteBuffer): Pair<Int, String> = (p.get().toInt() and 0xFF) to runCatching { p.str() }.getOrDefault("")

    private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
    private fun ByteBuffer.u32(): Long = int.toLong() and 0xFFFF_FFFFL
    private fun ByteBuffer.str(): String {
        val n = u16()
        val b = ByteArray(n).also { get(it) }
        return String(b, Charsets.UTF_8)
    }
}

/** One message being written: [begin] its type, put the payload, then [finish] fills in the length. Reusable. */
internal class MessageWriter(initial: Int = 256) {
    var bytes = ByteArray(initial)
        private set
    var size = 0
        private set

    fun begin(type: Int): MessageWriter {
        size = 0
        u8(type)
        u32(0)
        return this
    }

    /** The finished message: bytes 0 until [size]. */
    fun finish(): MessageWriter {
        val len = size - 5
        require(len <= BridgeProtocol.MAX_PAYLOAD) { "message too large: $len" }
        bytes[1] = len.toByte(); bytes[2] = (len ushr 8).toByte(); bytes[3] = (len ushr 16).toByte(); bytes[4] = (len ushr 24).toByte()
        return this
    }

    private fun room(n: Int) {
        if (size + n > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + n))
    }

    fun u8(v: Int): MessageWriter { room(1); bytes[size++] = v.toByte(); return this }
    fun u16(v: Int): MessageWriter { room(2); bytes[size++] = v.toByte(); bytes[size++] = (v ushr 8).toByte(); return this }
    fun u32(v: Int): MessageWriter {
        room(4)
        bytes[size++] = v.toByte(); bytes[size++] = (v ushr 8).toByte(); bytes[size++] = (v ushr 16).toByte(); bytes[size++] = (v ushr 24).toByte()
        return this
    }
    fun u64(v: Long): MessageWriter { u32(v.toInt()); return u32((v ushr 32).toInt()) }
    fun f32(v: Float): MessageWriter = u32(java.lang.Float.floatToRawIntBits(v))

    /** Rewrites a u32 written earlier at [at] (a count known only once the rest is written). */
    fun patchU32(at: Int, v: Int) {
        bytes[at] = v.toByte(); bytes[at + 1] = (v ushr 8).toByte(); bytes[at + 2] = (v ushr 16).toByte(); bytes[at + 3] = (v ushr 24).toByte()
    }

    fun patchU16(at: Int, v: Int) {
        bytes[at] = v.toByte(); bytes[at + 1] = (v ushr 8).toByte()
    }
    fun bytes(b: ByteArray, from: Int = 0, count: Int = b.size - from): MessageWriter {
        room(count)
        System.arraycopy(b, from, bytes, size, count)
        size += count
        return this
    }
    fun str(s: String): MessageWriter {
        var b = s.toByteArray(Charsets.UTF_8)
        if (b.size > 0xFFFF) b = b.copyOf(0xFFFF)
        u16(b.size)
        return bytes(b)
    }
}

/** Reads messages off a byte stream, one at a time, into a reused buffer. */
internal class MessageReader(private val input: InputStream) {
    private var payload = ByteArray(1024)
    private val header = ByteArray(5)

    /** The next message's type, with its payload in [last] (little-endian, valid until the next call). */
    var last: ByteBuffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        private set

    fun next(): Int {
        readFully(header, 5)
        val type = header[0].toInt() and 0xFF
        val len = (header[1].toInt() and 0xFF) or ((header[2].toInt() and 0xFF) shl 8) or
            ((header[3].toInt() and 0xFF) shl 16) or ((header[4].toInt() and 0xFF) shl 24)
        if (len < 0 || len > BridgeProtocol.MAX_PAYLOAD) throw IOException("bad message length $len")
        if (len > payload.size) payload = ByteArray(maxOf(len, payload.size * 2))
        readFully(payload, len)
        last = ByteBuffer.wrap(payload, 0, len).slice().order(ByteOrder.LITTLE_ENDIAN)
        return type
    }

    private fun readFully(b: ByteArray, n: Int) {
        var at = 0
        while (at < n) {
            val r = input.read(b, at, n - at)
            if (r < 0) throw EOFException("the PC closed the connection")
            at += r
        }
    }
}
