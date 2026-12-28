package com.prism.music.data.canvas

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.random.Random

/** The sources are tiny ffmpeg files, see `canvas-loops/README.md`: 60 frames of 40 ms, a key frame every 20. */
class LoopWriterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val names = listOf("plain", "fragmented", "hls-joined")

    private fun source(name: String) = File(javaClass.classLoader!!.getResource("canvas-loops/$name.mp4")!!.toURI())

    private fun frame(v: LoopWriter.Video, s: LoopWriter.Sample): ByteArray = RandomAccessFile(v.file, "r").use { f ->
        f.seek(s.at)
        ByteArray(s.size).also(f::readFully)
    }

    /** Writes [start]..the end, reads it back and checks it against the source frames from [from] on. */
    private fun checkLoop(name: String, from: Int, rounds: Int) {
        val src = LoopWriter.read(source(name))
        val first = src.samples[from]
        val start = if (from == 0) 0L else src.us(first.pts) / 1000 * 1000
        val expected = src.samples.drop(from).filter { it.pts >= first.pts }
        val n = expected.size
        val out = tmp.newFile()
        val made = LoopWriter.write(src, start, Long.MAX_VALUE, out, rounds)
        val got = LoopWriter.read(out)

        assertEquals(n, made.frames)
        assertEquals(n * 40_000L, made.lengthUs)
        assertEquals(out.length(), made.bytes)
        assertEquals(96, got.width)
        assertEquals(96, got.height)
        assertArrayEquals(src.stsd, got.stsd)
        assertEquals(n * rounds, got.samples.size)
        assertEquals("the first frame shows at 0", 0L, got.samples[0].pts)
        assertEquals(0L, got.samples.minOf { it.pts })
        for ((i, s) in got.samples.withIndex()) {
            val round = i / n
            assertEquals(made.lengthUs * round, got.us(s.pts - got.samples[i % n].pts))
            assertEquals(expected[i % n].key, s.key)
            assertArrayEquals("frame $i", frame(src, expected[i % n]), frame(got, s))
        }
        // The pictures are stored once: the rest is lists, a few bytes a frame and round.
        val pictures = expected.sumOf { it.size.toLong() }
        assertTrue("${out.length()} for $pictures", out.length() in pictures..pictures + 1_500 + n * rounds * 30L)
    }

    @Test
    fun wholeLoop() {
        for (name in names) for (rounds in listOf(1, 5)) checkLoop(name, 0, rounds)
    }

    @Test
    fun cutFromAKeyFrameInTheMiddle() {
        for (name in names) {
            val keys = LoopWriter.read(source(name)).samples.withIndex().filter { it.value.key }.map { it.index }
            assertEquals(listOf(0, 20, 40), keys)
            for (rounds in listOf(1, 5)) checkLoop(name, 20, rounds)
        }
    }

    @Test
    fun aboutTenMinutesByItself() {
        val src = LoopWriter.read(source("plain"))
        val out = tmp.newFile()
        LoopWriter.write(src, 0, Long.MAX_VALUE, out)
        assertEquals(60 * 250, LoopWriter.read(out).samples.size)
    }

    @Test
    fun noKeyFrameAtTheStart() {
        for (name in names) {
            val src = LoopWriter.read(source(name))
            val out = File(tmp.root, "$name.mp4")
            assertThrows(LoopWriter.CantLoop::class.java) {
                LoopWriter.write(src, src.us(src.samples[20].pts) + 200_000, Long.MAX_VALUE, out, 1)
            }
            assertFalse(out.exists())
        }
    }

    @Test
    fun anEndAmongBFramesEndsWhereNothingIsLost() {
        for (name in names) {
            val src = LoopWriter.read(source(name))
            val zero = src.samples[0].pts
            var shortened = 0
            // Shorter than about this, the first key frame stands alone and there is nothing to loop.
            for (asked in 8..59) {
                val end = src.us(zero) + asked * 40_000L
                val out = tmp.newFile()
                val made = LoopWriter.write(src, 0, end, out, 1)
                val shown = LoopWriter.read(out).let { got -> got.samples.map { got.us(it.pts) }.sorted() }
                assertEquals("$name $asked: no hole", List(made.frames) { it * 40_000L }, shown)
                assertTrue("$name $asked: ${made.frames}", made.frames in asked - 4..asked)
                if (made.frames < asked) shortened++
            }
            assertTrue("$name has ends that fall among B-frames", shortened > 0)
        }
    }

    // ------------------------------------------------------------ Broken files

    /** Where the lists are: the moov and moof boxes. */
    private fun lists(b: ByteArray): List<Int> {
        val all = ArrayList<Int>()
        var p = 0
        while (p + 8 <= b.size) {
            val size = ByteBuffer.wrap(b, p, 4).int
            if (String(b, p + 4, 4, Charsets.ISO_8859_1) in listOf("moov", "moof")) all.addAll(p until p + size)
            p += size
        }
        return all
    }

    /** Reads and writes [bytes]; anything but success or an IOException fails the test. */
    private fun tryLoop(bytes: ByteArray, rounds: Int? = 2): Boolean {
        val file = File(tmp.root, "broken.mp4")
        file.writeBytes(bytes)
        val out = File(tmp.root, "out.mp4")
        return try {
            LoopWriter.write(LoopWriter.read(file), 0, Long.MAX_VALUE, out, rounds)
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun noPartLeft() = assertEquals(emptyList<String>(), tmp.root.list()!!.filter { it.endsWith(".part") })

    @Test(timeout = 20_000)
    fun cutShortOrChangedAnywhere() {
        for (name in names) {
            val good = source(name).readBytes()
            for (i in 0 until 40) tryLoop(good.copyOf(good.size * i / 40))
            for (short in 1..8) tryLoop(good.copyOf(good.size - short))
            val where = lists(good)
            val random = Random(192)
            var refused = 0
            repeat(300) {
                val bad = good.clone()
                bad[where[random.nextInt(where.size)]] = random.nextInt(256).toByte()
                if (!tryLoop(bad, if (it % 20 == 0) null else 2)) refused++
            }
            assertTrue("$name: some changes matter", refused > 0)
            noPartLeft()
        }
    }

    private fun find(b: ByteArray, type: String): Int {
        val t = type.toByteArray(Charsets.ISO_8859_1)
        val at = (4..b.size - 4).firstOrNull { i -> t.indices.all { b[i + it] == t[it] } }
        return checkNotNull(at) { "no $type" }
    }

    /** [name] with the number [offset] bytes into the box [type]'s body changed to [value]; -4 is its name, -8 its size. */
    private fun patched(name: String, type: String, offset: Int, value: Long): ByteArray {
        val b = source(name).readBytes()
        ByteBuffer.wrap(b).putInt(find(b, type) + 4 + offset, value.toInt())
        return b
    }

    private fun refused(bytes: ByteArray, what: String) {
        val file = File(tmp.root, "bad.mp4")
        file.writeBytes(bytes)
        assertThrows(what, LoopWriter.CantLoop::class.java) {
            LoopWriter.write(LoopWriter.read(file), 0, Long.MAX_VALUE, File(tmp.root, "out.mp4"), 2)
        }
        noPartLeft()
    }

    private val lies = listOf(20_001L, 5_000_000L, 0x7fffffffL, 0x80000000L, 0xffffffffL)

    @Test(timeout = 20_000)
    fun countsThatLie() {
        for (n in lies) {
            refused(patched("plain", "stsz", 8, n), "stsz $n")
            refused(patched("plain", "stco", 4, n), "stco $n")
            refused(patched("plain", "stsc", 4, n), "stsc $n")
            refused(patched("plain", "stts", 4, n), "stts $n")
            refused(patched("plain", "ctts", 4, n), "ctts $n")
            refused(patched("plain", "stss", 4, n), "stss $n")
            refused(patched("fragmented", "trun", 4, n), "trun $n")
            // A run or chunk that claims more than there is gives only what there is: no refusal needed, no hang.
            tryLoop(patched("plain", "stts", 8, n))
            tryLoop(patched("plain", "ctts", 8, n))
            tryLoop(patched("plain", "stsc", 12, n))
        }
        refused(patched("plain", "stsz", 8, 61), "one frame more than listed")
        noPartLeft()
    }

    @Test
    fun missingAndImpossibleBoxes() {
        val free = 0x66726565L // "free"
        for (type in listOf("moov", "mdia", "hdlr", "tkhd", "mdhd", "minf", "stbl", "stsd", "stco", "stsc", "stts")) {
            refused(patched("plain", type, -4, free), "no $type")
        }
        refused(patched("fragmented", "tfhd", -4, free), "no tfhd")
        for (size in listOf(1L, 4L, 7L, 0x7fffffffL, 0xffffffffL)) {
            refused(patched("plain", "trak", -8, size), "trak of $size")
        }
        // Size 0 means "to the end of the box around it", so it swallows its neighbors.
        tryLoop(patched("plain", "mdia", -8, 0))
        refused(patched("plain", "tkhd", -8, 0), "tkhd to the end")
    }

    @Test
    fun otherBrokenThings() {
        refused(patched("plain", "stco", 8, 0x7fffffff), "frames outside the file")
        refused(patched("fragmented", "trun", 8, 0x7fffffff), "trun offset beyond the file")
        refused(patched("fragmented", "trun", 8, -1_000_000), "trun offset before the file")
        refused(patched("plain", "mdhd", 12, 0), "timescale 0")
        refused(patched("plain", "stsc", 8, 2), "first chunk not listed")
        refused(patched("plain", "hdlr", 8, 0x736f756eL), "no video track")
        refused(patched("plain", "stsd", 4, 2), "two sample descriptions")
        refused(patched("fragmented", "stsd", 4, 2), "two sample descriptions")
        refused(ByteArray(0), "nothing")
        refused(ByteArray(4_000) { 0 }, "zeros")
    }

    @Test
    fun theSameBytesListedTooOften() {
        // The first fragment 16 more times, its frames 1 MB each: all inside the file, but over 300 MB written out.
        val good = source("fragmented").readBytes()
        val at = find(good, "moof") - 4
        val moof = good.copyOfRange(at, at + ByteBuffer.wrap(good, at, 4).int)
        val trun = find(moof, "trun") + 4
        val count = ByteBuffer.wrap(moof).getInt(trun + 4)
        assertEquals("data offset, first flags, then size and time a frame", 0xa05, ByteBuffer.wrap(moof).getInt(trun) and 0xffffff)
        for (i in 0 until count) ByteBuffer.wrap(moof).putInt(trun + 16 + 8 * i, 1 shl 20)
        "free".toByteArray().copyInto(moof, find(moof, "tfdt"))
        var bytes = good
        repeat(16) { bytes += moof }
        refused(bytes.copyOf(25 shl 20), "written out too big")
    }

    @Test
    fun aFailedWriteLeavesTheOldFile() {
        val file = tmp.newFile("source.mp4")
        file.writeBytes(source("plain").readBytes())
        val src = LoopWriter.read(file)
        val out = tmp.newFile("out.mp4").apply { writeText("old") }
        file.writeBytes(file.readBytes().copyOf(2_000))
        assertThrows(IOException::class.java) { LoopWriter.write(src, 0, Long.MAX_VALUE, out, 1) }
        assertEquals("old", out.readText())
        assertThrows(LoopWriter.CantLoop::class.java) { LoopWriter.write(src, 0, Long.MAX_VALUE, out, 1_000_000) }
        assertEquals("old", out.readText())
        noPartLeft()
    }
}
