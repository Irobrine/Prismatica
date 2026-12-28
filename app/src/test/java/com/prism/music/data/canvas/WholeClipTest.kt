package com.prism.music.data.canvas

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

/** An animated cover put together as one file from its pieces ([WholeClip]). */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class WholeClipTest {
    @get:Rule val folder = TemporaryFolder()
    private val web = HashMap<String, ByteArray>()
    private val opened = mutableListOf<String>()
    private var going = true

    /** Opens what [web] has, nothing else. */
    private inner class Source : DataSource {
        private var now: ByteArrayDataSource? = null
        override fun addTransferListener(l: TransferListener) {}
        override fun open(spec: DataSpec): Long {
            opened += spec.uri.toString()
            return ByteArrayDataSource(web[spec.uri.toString()] ?: throw IOException("not here")).also { now = it }.open(spec)
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int) = now!!.read(buffer, offset, length)
        override fun getUri(): Uri? = now?.uri
        override fun close() { now?.close() }
    }

    private fun write(url: String, any: Boolean = false): File = folder.newFile().also { WholeClip(url, { Source() }, { going }).write(it, any) }
    private fun refused(url: String, any: Boolean = false): String {
        val out = File(folder.root, "refused.mp4")
        val why = assertThrows(IOException::class.java) { WholeClip(url, { Source() }, { going }).write(out, any) }.message.orEmpty()
        assertFalse("nothing half made stays", out.exists())
        return why
    }

    private fun size(side: Int, codec: String = "avc1.64001f", bitrate: Int = side * 1000) =
        "#EXT-X-STREAM-INF:BANDWIDTH=$bitrate,AVERAGE-BANDWIDTH=$bitrate,CODECS=\"$codec\",RESOLUTION=${side}x$side\n$side/list.m3u8\n"

    private fun master(vararg sizes: String) { web["$AT/all.m3u8"] = ("#EXTM3U\n#EXT-X-VERSION:6\n" + sizes.joinToString("")).toByteArray() }

    /** A size's list: its init piece and two pieces cut out of one file by their place in it, as the covers come. */
    private fun pieces(name: String, seconds: Double = 5.0, end: String = "#EXT-X-ENDLIST\n", extra: String = "") {
        web["$AT/$name/list.m3u8"] = ("#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-TARGETDURATION:20\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n" +
            "#EXT-X-MAP:URI=\"clip.mp4\",BYTERANGE=\"4@0\"\n#EXTINF:$seconds,\n#EXT-X-BYTERANGE:3@4\nclip.mp4\n$extra#EXTINF:$seconds,\n#EXT-X-BYTERANGE:5@7\nclip.mp4\n$end").toByteArray()
        web["$AT/$name/clip.mp4"] = "INITone12345rest of $name".toByteArray()
    }

    @Test fun oneFileIsTakenAsItIs() {
        web["$AT/a.mp4?x=1"] = "a whole file".toByteArray()
        assertEquals("a whole file", write("$AT/a.mp4?x=1").readText())
    }

    @Test fun piecesComeInOrderAfterTheirBeginning() {
        master(size(768)); pieces("768")
        assertEquals("INITone12345", write("$AT/all.m3u8").readText())
        // A cover with a single size has no list of sizes.
        assertEquals("INITone12345", write("$AT/768/list.m3u8").readText())
    }

    @Test fun theSharpestUpTo768IsFetchedAndH264First() {
        master(size(1080), size(486), size(768), size(768, "hvc1.2.4.L123", 9_000_000)); listOf("1080", "486", "768").forEach { pieces(it) }
        web["$AT/768/clip.mp4"] = "INITtwo67890".toByteArray()
        assertEquals("INITtwo67890", write("$AT/all.m3u8").readText())
        assertEquals("one size, not the others", listOf("768"), opened.mapNotNull { Regex("/(\\d+)/").find(it)?.groupValues?.get(1) }.distinct())
    }

    @Test fun aBiggerOneIsTakenOnlyIfItIsHereAlready() {
        master(size(1080), size(768)); pieces("1080")
        web["$AT/1080/clip.mp4"] = "INITbig67890".toByteArray()
        refused("$AT/all.m3u8")
        assertEquals("INITbig67890", write("$AT/all.m3u8", any = true).readText())
    }

    @Test fun aMissingOrCutPieceIsNoLoop() {
        master(size(768)); pieces("768")
        web["$AT/768/clip.mp4"] = "INITone12".toByteArray()
        refused("$AT/all.m3u8")
        web.remove("$AT/768/clip.mp4")
        refused("$AT/all.m3u8")
        web.remove("$AT/all.m3u8")
        refused("$AT/all.m3u8")
    }

    @Test fun tooLongTooBigUnfinishedOrInTwoPartsIsNoLoop() {
        master(size(768)); pieces("768", seconds = 16.0)
        assertEquals("too long", refused("$AT/all.m3u8"))
        pieces("768", end = "")
        assertEquals("not a finished clip", refused("$AT/all.m3u8"))
        pieces("768", extra = "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"other.mp4\"\n")
        assertEquals("2 beginnings", refused("$AT/all.m3u8"))
        master(size(768, bitrate = 9_000_000)); pieces("768", seconds = 10.0)
        assertEquals("too big", refused("$AT/all.m3u8"))
        web["$AT/big.mp4"] = ByteArray(WholeClip.MAX_BYTES.toInt() + 1)
        assertEquals("too big", refused("$AT/big.mp4"))
    }

    @Test fun aSizeThatIsTooHeavyGivesWayToTheNextOne() {
        master(size(768, bitrate = 9_000_000), size(486)); pieces("768", seconds = 10.0); pieces("486", seconds = 10.0)
        web["$AT/486/clip.mp4"] = "INITsml67890".toByteArray()
        assertEquals("INITsml67890", write("$AT/all.m3u8").readText())
    }

    @Test fun itStopsWhenNobodyWantsIt() {
        master(size(768)); pieces("768")
        going = false
        assertEquals("not wanted any more", refused("$AT/all.m3u8"))
        assertEquals("and tries no other size", 1, opened.size)
    }

    private companion object { const val AT = "https://covers.example" }
}
