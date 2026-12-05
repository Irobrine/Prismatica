package com.prism.music

import com.prism.music.bridge.BridgeLibraryProtocol as L
import com.prism.music.bridge.BridgeProtocol
import com.prism.music.bridge.toArray
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The library sync's and render streams' messages (docs/pc-library-sync.md, "Protocol"), byte for byte. */
class BridgeLibraryProtocolTest {
    /** Little-endian bytes built by hand, as the doc lays them out. */
    private class Bytes {
        val out = ByteArrayOutputStream()
        fun u8(v: Int) = apply { out.write(v) }
        fun u16(v: Int) = apply { u8(v and 0xFF); u8((v ushr 8) and 0xFF) }
        fun u32(v: Long) = apply { for (i in 0 until 4) u8(((v ushr (8 * i)) and 0xFF).toInt()) }
        fun u64(v: Long) = apply { for (i in 0 until 8) u8(((v ushr (8 * i)) and 0xFF).toInt()) }
        fun f32(v: Float) = u32(java.lang.Float.floatToRawIntBits(v).toLong() and 0xFFFF_FFFFL)
        fun str(s: String) = apply { val b = s.toByteArray(Charsets.UTF_8); u16(b.size); out.write(b) }
        fun raw(b: ByteArray) = apply { out.write(b) }
        fun payload(): ByteArray = out.toByteArray()
        /** A whole message of [type] with this payload. */
        fun message(type: Int): ByteArray = Bytes().u8(type).u32(out.size().toLong()).raw(payload()).payload()
        fun buffer(): ByteBuffer = ByteBuffer.wrap(payload()).order(ByteOrder.LITTLE_ENDIAN)
    }

    @Test fun typeNumbersFollowTheDocAndDontCollide() {
        val all = listOf(
            L.LIBRARY, L.LIB_CONTROL, L.LIB_STATUS, L.LIB_HAVE_REQUEST, L.LIB_HAVE, L.LIB_LISTS, L.LIB_LIST_SONGS, L.LIB_SONG,
            L.LIB_FILE, L.LIB_FILE_ACK, L.LIB_FILE_DATA, L.LIB_FILE_DONE, L.LIB_ART, L.LIB_LYRICS, L.LIB_REMOVE, L.LIB_SOUND,
            L.LIB_RESULT_REQUEST, L.LIB_RESULT, L.LIB_RESULT_ACK, L.RSTREAM_OPEN, L.RSTREAM_PIECE, L.RSTREAM_FX, L.RSTREAM_GRANT, L.RSTREAM_MISS,
            L.LIB_STEM_OFFER, L.LIB_STEM_REQUEST, L.LIB_STEM_DATA, L.LIB_STEM_END,
        )
        assertEquals((0x4A..0x65).toList(), all)
        // Every message type BridgeProtocol already has is below 0x4A.
        val existing = BridgeProtocol::class.java.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
            .filter { it.name == it.name.uppercase() && (it.name.startsWith("JOB") || it.name.startsWith("ENHANCE") || it.name == "ENGINE" || it.name == "COVER") }
            .map { it.isAccessible = true; it.getInt(null) }
        assertTrue(existing.isNotEmpty())
        assertTrue(existing.none { it in 0x4A..0x65 })
    }

    @Test fun stemMessages() {
        assertArrayEquals(
            Bytes().u32(7).u64(1000).message(0x63),
            L.libStemRequest(7, 1000),
        )
        assertArrayEquals(Bytes().u32(7).u8(L.STEM_NO_ROOM).str("").message(0x65), L.libStemEnd(7, L.STEM_NO_ROOM))
        // A decline carries the phone's reason, after the result.
        assertArrayEquals(
            Bytes().u32(7).u8(L.STEM_CANCELLED).str("not on the cable").message(0x65),
            L.libStemEnd(7, L.STEM_CANCELLED, "not on the cable"),
        )
        val end = L.readStemEnd(Bytes().u32(7).u8(L.STEM_CANCELLED).str("nothing keeps vocals here").buffer())
        assertEquals(7L, end.offer)
        assertEquals(L.STEM_CANCELLED, end.result)
        assertEquals("nothing keeps vocals here", end.reason)
        // An older phone ends after the result.
        assertEquals("", L.readStemEnd(Bytes().u32(7).u8(L.STEM_STORED).buffer()).reason)
        val offer = L.readStemOffer(
            Bytes().u32(7).str("s").str("f").u32(44100).u8(2).u64(120_000).u64(480_000).buffer(),
        )
        assertEquals(7L, offer.offer)
        assertEquals("s", offer.songId)
        assertEquals("f", offer.formId)
        assertEquals(44100, offer.rate)
        assertEquals(2, offer.channels)
        assertEquals(120_000L, offer.frames)
        assertEquals(480_000L, offer.bytes)
        val data = L.readStemData(Bytes().u32(7).u64(2000).raw(byteArrayOf(1, 2, 3)).buffer())
        assertEquals(7L, data.offer)
        assertEquals(2000L, data.offset)
        assertArrayEquals(byteArrayOf(1, 2, 3), data.bytes)
        // More than a piece's worth can't be read.
        assertThrows { L.readStemData(Bytes().u32(7).u64(0).raw(ByteArray(L.MAX_STEM_DATA + 1)).buffer()) }
    }

    @Test fun helloCarriesTheLibraryFlagAndWelcomeIsRead() {
        val hello = BridgeProtocol.hello("P", "1").finish().toArray()
        assertArrayEquals(Bytes().raw("PRSM".toByteArray()).u16(1).u16(1).str("P").str("1").message(BridgeProtocol.HELLO), hello)
        val w = BridgeProtocol.readWelcome(Bytes().raw("PRSM".toByteArray()).u16(1).u16(1).u32(8000).str("PC").str("2").buffer())
        assertTrue(w.library)
        assertEquals(8000L, w.maxBufferMs)
        assertEquals("PC", w.pcName)
        assertFalse(BridgeProtocol.readWelcome(Bytes().raw("PRSM".toByteArray()).u16(1).u16(0).u32(8000).str("PC").str("2").buffer()).library)
    }

    @Test fun libFile() {
        val sha = ByteArray(32) { it.toByte() }
        assertArrayEquals(
            Bytes().u32(5).str("s").str("f").str("audio/webm").str("webm").u64(4096).raw(sha).u32(1000).u16(2).f32(0.5f).f32(1f).message(0x52),
            L.libFile(5, "s", "f", "audio/webm", "webm", 4096, sha, 1000, floatArrayOf(0.5f, 1f)),
        )
    }

    @Test fun libLyrics() {
        val lyrics = byteArrayOf(1, 2, 3)
        assertArrayEquals(
            Bytes().str("s").u32(3).raw(lyrics).u32(0).str("h").str("k").str("ja").u8(2).u32(0x01020304)
                .u16(1).u32(10).u32(20).u16(1).str("は").str("春").u16(2).u16(3).u16(4).u16(5).message(0x57),
            L.libLyrics("s", lyrics, ByteArray(0), "h", "k", "ja", L.WANTS_ALIGN_ON_VOCALS, 0x01020304,
                listOf(L.PlanPiece(10, 20, listOf(L.PlanUnit("は", "春", 2, 3, 4, 5))))),
        )
    }

    @Test fun rstreamPieceOfEachKind() {
        assertArrayEquals(Bytes().u32(3).u64(44100).u8(1).str("f").str("s").u64(7).message(0x5E), L.rstreamPieceCopy(3, 44100, "f", "s", 7))
        assertArrayEquals(Bytes().u32(3).u64(1).u8(2).message(0x5E), L.rstreamPieceSilence(3, 1))
        assertArrayEquals(Bytes().u32(3).u64(2).u8(3).message(0x5E), L.rstreamPieceInline(3, 2))
    }

    @Test fun rstreamFxWithEveryParameter() {
        val fx = listOf(
            L.Fx.SongGain(-3f, 0.03f), L.Fx.ChainVolume(0.5f), L.Fx.Eq(true, 1f, listOf(2f), 3f, 4f),
            L.Fx.HeadphoneEq(listOf(L.HeadphoneFilter(2, 100f, 6f, 0.7f)), 1f, -6.5f), L.Fx.Spatial(0.25f), L.Fx.Sing(true, 0.5f, L.SING_LISTENERS),
            L.Fx.SpeedPitch(1.25f, 0.5f),
        )
        val expected = Bytes().u32(9).u64(-1L).u8(7)
            .u8(1).f32(-3f).f32(0.03f)
            .u8(2).f32(0.5f)
            .u8(3).u8(1).f32(1f).u8(1).f32(2f).f32(3f).f32(4f)
            .u8(4).u8(1).u8(2).f32(100f).f32(6f).f32(0.7f).f32(1f).f32(-6.5f)
            .u8(5).f32(0.25f)
            .u8(6).u8(1).f32(0.5f).u8(2)
            .u8(7).f32(1.25f).f32(0.5f)
        assertArrayEquals(expected.message(0x5F), L.rstreamFx(9, L.AT_NOW, fx))
        // RSTREAM_OPEN ends in the same block (the effects at frame 0).
        assertArrayEquals(
            Bytes().u32(1).u32(44100).u8(2).u32(3).u32(250).f32(1f).u8(1).u8(5).f32(0f).message(0x5D),
            L.rstreamOpen(1, 44100, 2, 3, 250, 1f, listOf(L.Fx.Spatial(0f))),
        )
    }

    @Test fun theOtherPhoneMessages() {
        assertArrayEquals(
            Bytes().u16(1).u8(3).u32(1).u32(2).u32(0).u64(3).u64(4).str("s").str("t").f32(0.5f).message(0x4C),
            L.libStatus(L.SYNC_SENDING, 1, 2, 0, 3, 4, "s", "t", 0.5f),
        )
        assertArrayEquals(Bytes().u32(4).u32(1000).u16(500).message(0x4D), L.libHaveRequest(4, 1000, 500))
        assertArrayEquals(
            Bytes().u32(3).u16(1).str("liked").u8(1).str("Liked").u32(12).message(0x4F),
            L.libLists(3, listOf(L.ListEntry("liked", L.LIST_LIKED, "Liked", 12))),
        )
        assertArrayEquals(Bytes().str("l").u32(3).u32(2).u32(0).u16(2).str("a").str("b").message(0x50), L.libListSongs("l", 3, 2, 0, listOf("a", "b")))
        assertArrayEquals(
            Bytes().str("id").str("f").u32(9).str("T").u8(1).str("A").str("a1").str("Al").str("al1").u32(1000).u8(L.SONG_EXPLICIT)
                .f32(Float.NaN).f32(-1f).u8(2).message(0x51),
            L.libSong(L.Song("id", "f", 9, "T", listOf("A" to "a1"), "Al", "al1", 1000, L.SONG_EXPLICIT, Float.NaN, -1f, 2)),
        )
        assertArrayEquals(Bytes().u32(5).u64(1L shl 20).raw(byteArrayOf(1, 2)).message(0x54), L.libFileData(5, 1L shl 20, byteArrayOf(0, 1, 2), 1, 2))
        assertArrayEquals(Bytes().str("s").raw(byteArrayOf(-1, -40)).message(0x56), L.libArt("s", byteArrayOf(-1, -40)))
        assertArrayEquals(Bytes().u16(2).str("a").str("b").message(0x58), L.libRemove(listOf("a", "b")))
        assertArrayEquals(Bytes().str("{}").message(0x59), L.libSound("{}"))
        assertArrayEquals(Bytes().str("").message(0x5A), L.libResultRequest(""))
        assertArrayEquals(Bytes().str("s").u8(1).message(0x5C), L.libResultAck("s", L.RESULT_STALE))
        assertArrayEquals(Bytes().u32(3).u64(-1L).message(0x60), L.rstreamGrant(3, -1L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun libFileDataRefusesMoreThanAMebibyte() {
        L.libFileData(1, 0, ByteArray(L.MAX_FILE_DATA + 1))
    }

    @Test fun readsLibraryAndControl() {
        val lib = L.readLibrary(Bytes().u16(1).str("guid").u8(1).u64(10).u64(20).u64(30).u32(40).u32(0xFFFF_FFFFL).u32(2).buffer())
        assertEquals(L.Library(1, "guid", L.LIBRARY_READY, 10, 20, 30, 40, 0xFFFF_FFFFL, 2), lib)
        assertEquals(L.LibControl(L.CONTROL_START, L.SCOPE_LIKED or L.SCOPE_LOCAL), L.readLibControl(Bytes().u8(1).u8(9).buffer()))
        assertEquals(L.LibControl(L.CONTROL_PAUSE, 0), L.readLibControl(Bytes().u8(2).buffer()))
    }

    @Test fun readsLibHave() {
        val sha = ByteArray(32) { (it * 3).toByte() }
        val have = L.readLibHave(Bytes().u32(7).u32(42).u32(1).u32(0).u16(1).str("s").str("f").raw(sha).u32(3).str("h").u8(L.HAVE_AUDIO or L.HAVE_STEMS).buffer())
        assertEquals(7L, have.request)
        assertEquals(42L, have.revision)
        val e = have.entries.single()
        assertEquals("s", e.songId)
        assertEquals("f", e.formId)
        assertArrayEquals(sha, e.sha256)
        assertEquals(3L, e.detailsRevision)
        assertEquals("h", e.lyricsHash)
        assertTrue(e.audioComplete)
        // A count the payload can't hold.
        assertThrows { L.readLibHave(Bytes().u32(7).u32(42).u32(1).u32(0).u16(2).raw(ByteArray(43)).buffer()) }
    }

    @Test fun readsFileAckAndDoneAndMiss() {
        assertEquals(L.LibFileAck(5, L.ACK_SEND, 1L shl 33), L.readLibFileAck(Bytes().u32(5).u8(0).u64(1L shl 33).buffer()))
        assertEquals(L.LibFileDone(5, L.DONE_STORED, "fp", 48000, 2, 10_000_000), L.readLibFileDone(Bytes().u32(5).u8(0).str("fp").u32(48000).u8(2).u64(10_000_000).buffer()))
        assertEquals(L.RstreamMiss(3, "f", L.MISS_NO_STEMS), L.readRstreamMiss(Bytes().u32(3).str("f").u8(3).buffer()))
    }

    @Test fun readsLibResult() {
        val b = Bytes().str("s").str("lh").str("ak").str("ja").u8(1).str("fp").str("qwen").str("polar").u32(77).u64(1_765_000_000_000)
            // by readings: one piece, one unit, its certainty
            .u16(1).f32(0.5f).u16(1).u32(100).u32(200).u16(1).u8(255)
            // as written: present, one piece without units, no certainty
            .u8(1).u16(1).f32(0.25f).u16(0).u16(0)
            .u32(2).f32(0.5f).f32(0f)
        val r = L.readLibResult(b.buffer())
        assertEquals("s", r.songId)
        assertTrue(r.usedVocals)
        assertEquals("polar", r.separator)
        assertEquals(77, r.planHash)
        assertEquals(1_765_000_000_000, r.createdUnixMs)
        val p = r.byReadings.single()
        assertEquals(0.5f, p.confidence)
        assertArrayEquals(longArrayOf(100), p.starts)
        assertArrayEquals(longArrayOf(200), p.ends)
        assertEquals(1f, p.certainty!![0])
        assertEquals(0.25f, r.asWritten!!.single().confidence)
        assertArrayEquals(floatArrayOf(0.5f, 0f), r.rms, 0f)

        val none = L.readLibResult(
            Bytes().str("s").str("").str("").str("").u8(0).str("").str("").str("").u32(0).u64(0).u16(0).u8(0).u32(0).buffer(),
        )
        assertNull(none.asWritten)
        assertTrue(none.byReadings.isEmpty())
        assertEquals(0, none.rms.size)
    }

    private fun assertThrows(block: () -> Unit) {
        val thrown = runCatching(block).exceptionOrNull()
        assertTrue("expected an exception", thrown != null)
    }
}
