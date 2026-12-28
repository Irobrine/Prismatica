package com.prism.music.data.canvas

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * One loop as a plain, silent MP4, listed [write]'s `rounds` times over with its pictures stored once. Does cutting,
 * joining and repeating in one go, with nothing but java.io: no MediaExtractor, no MediaMuxer, no network, no
 * re-encoding.
 *
 * Why not Android's own: on Android 9 MediaExtractor doesn't count the edit list YouTube's pieces carry (every time is a
 * frame off, no key frame is found at the loop's start) and reads an animated cover's joined pieces as empty. The same
 * bytes read here give the same file on every phone.
 *
 * Why `rounds`: MediaPlayer stops and starts its decoder each time a looping file goes round (on the A16 2 to 4 frames'
 * worth of standstill). Inside a file it runs straight on. An MP4 lists where each frame lies, and the same bytes may be
 * listed as often as one likes.
 *
 * [read] takes a kept Prism Canvas file, a cover's init piece and segments one after another, or a plain MP4.
 *
 * The bytes may be cut short or wrong, so everything they claim is checked against a limit before it is believed: a bad
 * file ends in [CantLoop] (or another IOException), never in a crash, an endless loop or a huge allocation.
 */
internal object LoopWriter {
    class CantLoop(message: String) : IOException(message)

    /** One stored frame: where its bytes lie, when it is decoded and shown (the track's ticks), whether it stands alone. */
    class Sample(val at: Long, val size: Int, val dts: Long, val duration: Long, val pts: Long, val key: Boolean)

    class Video(
        val file: File,
        val timescale: Long,
        val width: Int,
        val height: Int,
        /** The decoder's setup, copied as it is. */
        val stsd: ByteArray,
        val samples: List<Sample>,
    ) {
        fun us(ticks: Long) = ticks * 1_000_000 / timescale
    }

    class Made(
        val frames: Int,
        val lengthUs: Long,
        val startOffUs: Long,
        val endOffUs: Long,
        val bytes: Long,
        val width: Int,
        val height: Int,
    )

    // ------------------------------------------------------------ Limits

    // Real loops are a few seconds and a few megabytes; these are far above any of them.
    private const val MAX_FILE = 256L shl 20
    private const val MAX_FRAMES = 20_000
    private const val MAX_FRAME = 16 shl 20
    private const val MAX_BOXES = 100_000
    private const val MAX_BOX_BYTES = 8 shl 20
    /** Frames listed in the written file, all rounds together: what keeps its lists, built in memory, small. */
    private const val MAX_LISTED = 200_000
    private const val MAX_LENGTH_US = 3_600_000_000L
    /** Ticks beyond this would overflow when turned into microseconds. */
    private const val MAX_TICKS = Long.MAX_VALUE / 1_000_000

    /** Index, size and arithmetic errors all mean the same here: the file is broken. */
    private inline fun <T> guarded(file: File, block: () -> T): T = try {
        block()
    } catch (e: RuntimeException) {
        throw CantLoop("broken file ${file.name}: ${e.javaClass.simpleName}")
    }

    // ------------------------------------------------------------ Reading

    private class Box(val type: String, val at: Long, val body: Long, val end: Long)

    /** The file being read, and how many boxes it has shown so far. */
    private class Source(file: File) : RandomAccessFile(file, "r") {
        var seen = 0
    }

    fun read(file: File): Video = guarded(file) { Source(file).use { f -> parse(file, f) } }

    private fun parse(file: File, f: Source): Video {
        if (f.length() > MAX_FILE) throw CantLoop("file too big")
        val top = boxes(f, 0, f.length())
        val moov = top.firstOrNull { it.type == "moov" } ?: throw CantLoop("no moov")
        val inside = boxes(f, moov)
        for (trak in inside.filter { it.type == "trak" }) {
            val t = boxes(f, trak)
            val mdia = boxes(f, t.first { it.type == "mdia" })
            val hdlr = bytes(f, mdia.first { it.type == "hdlr" })
            if (String(hdlr, 8, 4, Charsets.ISO_8859_1) != "vide") continue
            val tkhd = bytes(f, t.first { it.type == "tkhd" })
            val mdhd = bytes(f, mdia.first { it.type == "mdhd" })
            val id = u32(tkhd, if (tkhd[0].toInt() == 1) 20 else 12)
            val scale = u32(mdhd, if (mdhd[0].toInt() == 1) 20 else 12)
            if (scale <= 0) throw CantLoop("no timescale")
            // Where in the track's time the picture starts (the B-frames' delay): taken off every time.
            val elst = t.firstOrNull { it.type == "edts" }?.let { e -> boxes(f, e).firstOrNull { it.type == "elst" } }
            val shift = elst?.let { firstEdit(bytes(f, it)) } ?: 0
            val stbl = boxes(f, boxes(f, mdia.first { it.type == "minf" }).first { it.type == "stbl" })
            val stsd = bytes(f, stbl.first { it.type == "stsd" })
            if (u32(stsd, 4) != 1L) throw CantLoop("more than one picture format")
            val samples = plain(f, stbl).ifEmpty { fragments(f, top, inside, id) }
            if (samples.isEmpty()) throw CantLoop("no frames")
            val length = f.length()
            if (samples.any { it.at < 0 || it.size <= 0 || it.size > MAX_FRAME || it.at > length - it.size }) {
                throw CantLoop("a frame's bytes aren't there")
            }
            if (samples.any { it.dts !in -MAX_TICKS..MAX_TICKS || it.pts !in -MAX_TICKS..MAX_TICKS } ||
                shift > MAX_TICKS
            ) {
                throw CantLoop("times out of range")
            }
            return Video(
                file,
                scale,
                (u32(tkhd, tkhd.size - 8) shr 16).toInt(),
                (u32(tkhd, tkhd.size - 4) shr 16).toInt(),
                stsd,
                samples.map { Sample(it.at, it.size, it.dts - shift, it.duration, it.pts - shift, it.key) },
            )
        }
        throw CantLoop("no video track")
    }

    private fun firstEdit(b: ByteArray): Long {
        val v1 = b[0].toInt() == 1
        var p = 8
        repeat(u32(b, 4).toInt()) {
            val media = if (v1) u64(b, p + 8) else u32(b, p + 4).toInt().toLong()
            // -1 is an empty stretch before the picture: nothing to take off.
            if (media >= 0) return media
            p += if (v1) 20 else 12
        }
        return 0
    }

    /** The frames a plain MP4 lists. */
    private fun plain(f: Source, stbl: List<Box>): List<Sample> {
        fun table(vararg type: String) = stbl.firstOrNull { it.type in type }
        val stsz = bytes(f, table("stsz") ?: return emptyList())
        val count = capped(u32(stsz, 8), "frames")
        if (count == 0) return emptyList()
        val each = u32(stsz, 4).toInt()
        val chunks = table("stco", "co64") ?: throw CantLoop("no chunks")
        val co = bytes(f, chunks)
        val long = chunks.type == "co64"
        val stsc = bytes(f, table("stsc") ?: throw CantLoop("no stsc"))
        // Every chunk holds a frame or more, so there are no more chunks or runs of them than frames.
        val chunkCount = capped(u32(co, 4), "chunks")
        val runCount = capped(u32(stsc, 4), "runs of chunks")
        if (runCount == 0 || u32(stsc, 8) > 1) throw CantLoop("chunks not listed")
        val durations = runs(bytes(f, table("stts") ?: throw CantLoop("no stts")), count)
        val offsets = table("ctts")?.let { runs(bytes(f, it), count) } ?: LongArray(count)
        val keys = table("stss")?.let { bytes(f, it) }?.let { b ->
            (0 until capped(u32(b, 4), "key frames")).mapTo(HashSet()) { u32(b, 8 + 4 * it).toInt() - 1 }
        }
        val out = ArrayList<Sample>(count)
        var dts = 0L
        var n = 0
        var run = 0
        for (c in 0 until chunkCount) {
            var at = if (long) u64(co, 8 + 8 * c) else u32(co, 8 + 4 * c)
            while (run + 1 < runCount && u32(stsc, 8 + 12 * (run + 1)) <= c + 1) run++
            if (u32(stsc, 8 + 12 * run + 8) != 1L) throw CantLoop("more than one picture format")
            repeat(minOf(u32(stsc, 8 + 12 * run + 4), (count - n).toLong()).toInt()) {
                val size = if (each != 0) each else u32(stsz, 12 + 4 * n).toInt()
                out += Sample(at, size, dts, durations[n], dts + offsets[n], keys == null || n in keys)
                at += size
                dts += durations[n]
                n++
            }
        }
        if (n != count) throw CantLoop("$n of $count frames listed")
        return out
    }

    /** A count the file claims, if it is one a loop could have. */
    private fun capped(claimed: Long, what: String): Int {
        if (claimed > MAX_FRAMES) throw CantLoop("too many $what")
        return claimed.toInt()
    }

    /** stts and ctts: runs of (how many, value), as one value a frame. */
    private fun runs(b: ByteArray, count: Int): LongArray {
        val out = LongArray(count)
        var n = 0
        for (i in 0 until capped(u32(b, 4), "runs of times")) {
            val value = u32(b, 12 + 8 * i).toInt().toLong()
            repeat(minOf(u32(b, 8 + 8 * i), (count - n).toLong()).toInt()) { out[n++] = value }
        }
        return out
    }

    /** The frames the fragments (moof) list: YouTube's pieces and HLS covers. */
    private fun fragments(f: Source, top: List<Box>, moov: List<Box>, id: Long): List<Sample> {
        val trex = moov.firstOrNull { it.type == "mvex" }?.let { m ->
            boxes(f, m).filter { it.type == "trex" }.map { bytes(f, it) }.firstOrNull { u32(it, 4) == id }
        }
        val out = ArrayList<Sample>()
        var next = 0L
        for (moof in top.filter { it.type == "moof" }) for (traf in boxes(f, moof).filter { it.type == "traf" }) {
            val inner = boxes(f, traf)
            val h = bytes(f, inner.first { it.type == "tfhd" })
            val hf = u32(h, 0).toInt()
            if (u32(h, 4) != id) continue
            var p = 8
            var base = moof.at
            if (hf and 0x1 != 0) {
                base = u64(h, p)
                p += 8
            }
            if (hf and 0x2 != 0) {
                if (u32(h, p) != 1L) throw CantLoop("more than one picture format")
                p += 4
            }
            var duration = trex?.let { u32(it, 12) } ?: 0
            var size = trex?.let { u32(it, 16) } ?: 0
            var flags = trex?.let { u32(it, 20) } ?: 0
            if (hf and 0x8 != 0) {
                duration = u32(h, p)
                p += 4
            }
            if (hf and 0x10 != 0) {
                size = u32(h, p)
                p += 4
            }
            if (hf and 0x20 != 0) flags = u32(h, p)
            inner.firstOrNull { it.type == "tfdt" }?.let { bytes(f, it) }?.let {
                next = if (it[0].toInt() == 1) u64(it, 4) else u32(it, 4)
            }
            var at = base
            for (trun in inner.filter { it.type == "trun" }) {
                val b = bytes(f, trun)
                val tf = u32(b, 0).toInt() and 0xffffff
                var q = 8
                if (tf and 0x1 != 0) {
                    at = base + u32(b, q).toInt()
                    q += 4
                }
                val first = if (tf and 0x4 != 0) u32(b, q).also { q += 4 } else null
                for (i in 0 until capped(u32(b, 4), "frames")) {
                    // A run without per-frame fields costs no bytes, so the count alone must not be trusted.
                    if (out.size >= MAX_FRAMES) throw CantLoop("too many frames")
                    val d = if (tf and 0x100 != 0) u32(b, q).also { q += 4 } else duration
                    val s = if (tf and 0x200 != 0) u32(b, q).also { q += 4 } else size
                    val fl = if (tf and 0x400 != 0) u32(b, q).also { q += 4 } else if (i == 0 && first != null) first else flags
                    val c = if (tf and 0x800 != 0) u32(b, q).toInt().toLong().also { q += 4 } else 0
                    out += Sample(at, s.toInt(), next, d, next + c, fl and 0x10000L == 0L)
                    at += s
                    next += d
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------ Which frames

    /** How far from the asked start its key frame may lie (kept times are whole milliseconds). */
    private const val START_SLACK_US = 5_000L

    /**
     * The frames of the loop at [startUs]..[endUs] (0 and Long.MAX_VALUE: all of it). It starts on a key frame, or it can't be cut;
     * it ends at the last place before [endUs] where every frame stored so far shows before every later one, as frames are
     * stored in decoding order and the last ones may be drawn from one that shows after them.
     */
    fun pick(v: Video, startUs: Long, endUs: Long): List<Sample> {
        val all = v.samples
        val from = if (startUs <= 0) {
            0
        } else {
            all.indices.filter { all[it].key }.minByOrNull { abs(v.us(all[it].pts) - startUs) }
                ?: throw CantLoop("no key frame")
        }
        val first = all[from]
        if (!first.key) throw CantLoop("doesn't start on a key frame")
        if (startUs > 0 && abs(v.us(first.pts) - startUs) > START_SLACK_US) {
            throw CantLoop("no key frame at the start: ${v.us(first.pts) - startUs} us off")
        }
        // Stored after the first but shown before it: the part before the loop's.
        val rest = all.subList(from, all.size)
        val laterMin = LongArray(rest.size + 1)
        laterMin[rest.size] = Long.MAX_VALUE
        for (i in rest.indices.reversed()) {
            laterMin[i] = minOf(laterMin[i + 1], if (rest[i].pts < first.pts) Long.MAX_VALUE else rest[i].pts)
        }
        var max = Long.MIN_VALUE
        var count = 0
        for (i in rest.indices) {
            max = maxOf(max, rest[i].pts)
            if (endUs != Long.MAX_VALUE && v.us(max) >= endUs) break
            if (laterMin[i + 1] > max) count = i + 1
        }
        val picked = rest.subList(0, count).filter { it.pts >= first.pts }
        if (picked.size < 2) throw CantLoop("nothing whole in there")
        return picked
    }

    // ------------------------------------------------------------ Writing

    /** The most times over that keeps the file at about [totalMs], so it goes round (and hesitates) once in that time. */
    fun roundsFor(lengthUs: Long, totalMs: Long = 600_000): Int = (totalMs * 1000 / lengthUs.coerceAtLeast(1)).toInt().coerceIn(1, 1000)

    fun write(v: Video, startUs: Long, endUs: Long, out: File, rounds: Int? = null): Made =
        guarded(v.file) { make(v, startUs, endUs, out, rounds) }

    private fun make(v: Video, startUs: Long, endUs: Long, out: File, rounds: Int?): Made {
        val s = pick(v, startUs, endUs)
        val n = s.size
        val shown = s.map { it.pts }.sorted()
        val step = shown.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
        val length = shown.last() - shown.first() + step
        if (v.us(length) > MAX_LENGTH_US) throw CantLoop("too long")
        val times = rounds ?: roundsFor(v.us(length)).coerceAtMost((MAX_LISTED / n).coerceAtLeast(1))
        // The file's own clock counts milliseconds in 32 bits.
        if (times < 1 || n.toLong() * times > MAX_LISTED || v.us(length) * times / 1000 > Int.MAX_VALUE) {
            throw CantLoop("too many rounds")
        }
        // Decoding times from 0, the last frame's length such that a round is exactly as long as it shows.
        var dts = LongArray(n + 1) { if (it < n) s[it].dts - s[0].dts else length }
        // Frames left out after the first (HEVC's open groups) leave a hole that wouldn't fit in a round: spaced evenly then.
        if ((0 until n).any { dts[it + 1] <= dts[it] }) dts = LongArray(n + 1) { length * it / n }
        if ((0 until n).any { dts[it + 1] <= dts[it] }) throw CantLoop("decoding times out of order")
        // How long after its decoding each frame shows, never below 0; the first frame's own wait is what the edit takes off.
        val lift = maxOf(0L, s.indices.maxOf { (dts[it]) - (s[it].pts - shown.first()) })
        val wait = LongArray(n) { s[it].pts - shown.first() + lift - dts[it] }

        val ftyp = box("ftyp") {
            ascii("isom")
            writeInt(512)
            ascii("isom")
            ascii("iso2")
            ascii("mp41")
        }
        val media = s.sumOf { it.size.toLong() }
        // A bad file can list the same bytes over and over: what is written stays as small as what may be read.
        if (media > MAX_FILE) throw CantLoop("too big")
        val bytesAt = ftyp.size + 8L
        val chunks = s.indices.chunked(CHUNK)
        val total = length * times
        /** A table of (count, value) runs, one round's written out once for every round. */
        fun timeTable(type: String, values: LongArray) = box(type) {
            val runs = runsOf(values)
            writeInt(0)
            writeInt(runs.size * times)
            repeat(times) {
                runs.forEach { (count, value) ->
                    writeInt(count)
                    writeInt(value.toInt())
                }
            }
        }
        val stbl = box("stbl") {
            write(wrap("stsd", v.stsd))
            write(timeTable("stts", LongArray(n) { dts[it + 1] - dts[it] }))
            if (wait.any { it != 0L }) write(timeTable("ctts", wait))
            write(box("stss") {
                val keys = s.indices.filter { s[it].key }
                writeInt(0)
                writeInt(keys.size * times)
                for (r in 0 until times) keys.forEach { writeInt(it + 1 + r * n) }
            })
            write(box("stsz") {
                writeInt(0)
                writeInt(0)
                writeInt(n * times)
                repeat(times) { s.forEach { writeInt(it.size) } }
            })
            // A round's last chunk is shorter than the others, if it isn't full.
            write(box("stsc") {
                val short = chunks.last().size != CHUNK && chunks.size > 1
                writeInt(0)
                writeInt(if (short) 2 * times else 1)
                if (!short) {
                    writeInt(1)
                    writeInt(chunks.first().size)
                    writeInt(1)
                } else {
                    for (r in 0 until times) {
                        writeInt(r * chunks.size + 1)
                        writeInt(CHUNK)
                        writeInt(1)
                        writeInt((r + 1) * chunks.size)
                        writeInt(chunks.last().size)
                        writeInt(1)
                    }
                }
            })
            write(box("stco") {
                val at = LongArray(chunks.size)
                var p = bytesAt
                chunks.forEachIndexed { i, c ->
                    at[i] = p
                    c.forEach { p += s[it].size }
                }
                if (p > Int.MAX_VALUE) throw CantLoop("too big")
                writeInt(0)
                writeInt(chunks.size * times)
                repeat(times) { at.forEach { writeInt(it.toInt()) } }
            })
        }
        val moov = box("moov") {
            val ms = total * 1000 / v.timescale
            write(box("mvhd") {
                writeInt(0)
                writeInt(0)
                writeInt(0)
                writeInt(1000)
                writeInt(ms.toInt())
                writeInt(0x10000)
                writeShort(0x100)
                writeShort(0)
                writeLong(0)
                matrix()
                repeat(6) { writeInt(0) }
                writeInt(2)
            })
            write(box("trak") {
                write(box("tkhd") {
                    writeInt(3)
                    writeInt(0)
                    writeInt(0)
                    writeInt(1)
                    writeInt(0)
                    writeInt(ms.toInt())
                    writeLong(0)
                    repeat(4) { writeShort(0) }
                    matrix()
                    writeInt(v.width shl 16)
                    writeInt(v.height shl 16)
                })
                if (wait[0] != 0L) {
                    write(box("edts") {
                        write(box("elst") {
                            writeInt(0)
                            writeInt(1)
                            writeInt(ms.toInt())
                            writeInt(wait[0].toInt())
                            writeInt(0x10000)
                        })
                    })
                }
                write(box("mdia") {
                    // Long lengths: ten minutes at 90,000 a second fit in 32 bits, but not much more.
                    write(box("mdhd") {
                        writeInt(1 shl 24)
                        writeLong(0)
                        writeLong(0)
                        writeInt(v.timescale.toInt())
                        writeLong(total)
                        writeShort(0x55c4)
                        writeShort(0)
                    })
                    write(box("hdlr") {
                        writeInt(0)
                        writeInt(0)
                        ascii("vide")
                        repeat(3) { writeInt(0) }
                        ascii("Video")
                        writeByte(0)
                    })
                    write(box("minf") {
                        write(box("vmhd") {
                            writeInt(1)
                            writeLong(0)
                        })
                        write(box("dinf") {
                            write(box("dref") {
                                writeInt(0)
                                writeInt(1)
                                write(box("url ") { writeInt(1) })
                            })
                        })
                        write(stbl)
                    })
                })
            })
        }
        val tmp = File(out.path + ".part")
        try {
            RandomAccessFile(v.file, "r").use { f ->
                DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { o ->
                    o.write(ftyp)
                    o.writeInt(Math.toIntExact(media + 8))
                    o.ascii("mdat")
                    var buffer = ByteArray(1 shl 16)
                    for (x in s) {
                        if (x.size > buffer.size) buffer = ByteArray(x.size)
                        f.seek(x.at)
                        f.readFully(buffer, 0, x.size)
                        o.write(buffer, 0, x.size)
                    }
                    o.write(moov)
                }
            }
            // In one step: whatever fails, a file that was there before stays as it was.
            Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
        val startOff = if (startUs <= 0) 0 else v.us(shown.first()) - startUs
        val endOff = if (endUs == Long.MAX_VALUE) 0 else v.us(shown.first() + length) - endUs
        return Made(n, v.us(length), startOff, endOff, out.length(), v.width, v.height)
    }

    private const val CHUNK = 30

    private fun runsOf(a: LongArray): List<Pair<Int, Long>> {
        val out = ArrayList<Pair<Int, Long>>()
        for (x in a) {
            if (out.isNotEmpty() && out.last().second == x) out[out.size - 1] = out.last().first + 1 to x else out += 1 to x
        }
        return out
    }

    // ------------------------------------------------------------ Boxes and bytes

    private fun boxes(f: Source, b: Box) = boxes(f, b.body, b.end)

    private fun boxes(f: Source, from: Long, to: Long): List<Box> {
        val all = ArrayList<Box>()
        var p = from
        while (p + 8 <= to) {
            if (++f.seen > MAX_BOXES) throw CantLoop("too many boxes")
            f.seek(p)
            var size = f.readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also(f::readFully).toString(Charsets.ISO_8859_1)
            var body = p + 8
            if (size == 1L) {
                size = f.readLong()
                body = p + 16
            } else if (size == 0L) {
                size = to - p
            }
            // Compared this way round, a huge size can't overflow.
            if (size < body - p || size > to - p) throw CantLoop("$type cut short")
            all += Box(type, p, body, p + size)
            p += size
        }
        return all
    }

    private fun bytes(f: Source, b: Box): ByteArray {
        if (b.end - b.body > MAX_BOX_BYTES) throw CantLoop("${b.type} too big")
        f.seek(b.body)
        return ByteArray((b.end - b.body).toInt()).also(f::readFully)
    }

    private fun u32(b: ByteArray, p: Int): Long =
        ((b[p].toLong() and 0xff) shl 24) or ((b[p + 1].toLong() and 0xff) shl 16) or
            ((b[p + 2].toLong() and 0xff) shl 8) or (b[p + 3].toLong() and 0xff)

    private fun u64(b: ByteArray, p: Int): Long = (u32(b, p) shl 32) or u32(b, p + 4)

    private fun abs(x: Long) = kotlin.math.abs(x)

    private fun box(type: String, fill: DataOutputStream.() -> Unit): ByteArray =
        wrap(type, ByteArrayOutputStream().also { DataOutputStream(it).fill() }.toByteArray())

    private fun wrap(type: String, body: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(body.size + 8)
        DataOutputStream(o).run {
            writeInt(body.size + 8)
            ascii(type)
            write(body)
        }
        return o.toByteArray()
    }

    private fun DataOutputStream.ascii(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))

    private fun DataOutputStream.matrix() =
        intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000).forEach(::writeInt)
}
