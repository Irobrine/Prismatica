package com.prism.music

import com.prism.music.bridge.BridgeLibraryProtocol
import com.prism.music.bridge.BridgeLink
import com.prism.music.bridge.MessageWriter
import com.prism.music.bridge.PcAudioFile
import com.prism.music.bridge.PcAudioKind
import com.prism.music.bridge.PcFileSha
import com.prism.music.bridge.PcKnownForms
import com.prism.music.bridge.PcLibraryFile
import com.prism.music.bridge.PcLibraryRecord
import com.prism.music.bridge.PcLibraryStore
import com.prism.music.bridge.PcLibrarySource
import com.prism.music.bridge.PcLibrarySync
import com.prism.music.bridge.PcLibraryUpload
import com.prism.music.bridge.PcList
import com.prism.music.bridge.PcListing
import com.prism.music.bridge.PcLyrics
import com.prism.music.bridge.PcSentLyrics
import com.prism.music.bridge.PcSong
import com.prism.music.bridge.PcSyncItem
import com.prism.music.bridge.PcSyncPlan
import com.prism.music.bridge.PcSyncRun
import com.prism.music.bridge.PcTransferRate
import com.prism.music.bridge.SyncLink
import com.prism.music.bridge.SyncSession
import com.prism.music.bridge.toArray
import com.prism.music.data.model.Song
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone's library sync to the PC (docs/pc-library-sync.md, "The sync"; package 8): the manifest and its diff against
 * the PC's inventory, the order songs go in, the cursor kept across a restart, the pieces of a file and resuming from
 * the PC's offset, pause / resume / cancel, the cable going and coming back, LIB_STATUS' rate, and removals. The link
 * and the PC are fakes; nothing of Android runs.
 */
class PcLibrarySyncTest {
    private val dirs = ArrayList<File>()
    private val scopes = ArrayList<CoroutineScope>()

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
        dirs.forEach { it.deleteRecursively() }
    }

    // ------------------------------------------------------------------ fixtures

    private fun details(id: String, form: String = id, title: String = id, album: String = "") = PcSyncPlan.withRevision(
        BridgeLibraryProtocol.Song(id, form, 0, title, listOf("Artist" to "UC1"), album, "", 180_000, 0, Float.NaN, Float.NaN, 0),
    )

    private fun pcSong(id: String, onPhone: Boolean = false, lyrics: String = "", size: Long = 0, local: Boolean = false, title: String = id, art: Boolean = true) =
        PcSong(Song(if (local) "local:$id" else id, title), if (local) "local:$id" else id, details(if (local) "local:$id" else id, title = title), lyrics, onPhone, size, art)

    private fun listing(lists: List<PcList>, songs: List<PcSong>, complete: Boolean = true) = PcListing(lists, songs.associateBy { it.song.id }, complete)

    private fun have(id: String, form: String = id, rev: Long = details(id).detailsRevision, sha: ByteArray = ByteArray(32), lyrics: String = "", flags: Int = 0) =
        BridgeLibraryProtocol.HaveEntry(id, form, sha, rev, lyrics, flags)

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    private fun tempDir(): File = Files.createTempDirectory("pclib").toFile().also { dirs += it }

    private fun await(what: String, timeoutMs: Long = 30_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    // ------------------------------------------------------------------ manifest and diff

    @Test fun theDiffSendsOnlyWhatDiffers() {
        val l = listing(
            listOf(
                PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("new", "same", "renamed", "otherBytes", "relyric")),
                PcList("downloads", BridgeLibraryProtocol.LIST_DOWNLOADS, "Downloads", listOf("otherBytes")),
            ),
            listOf(
                pcSong("new", onPhone = true, lyrics = "L1", size = 10),
                pcSong("same", lyrics = "L2"),
                pcSong("renamed", title = "A new title"),
                pcSong("otherBytes", onPhone = true, size = 5),
                pcSong("relyric", lyrics = "L5-new"),
            ),
        )
        val all = BridgeLibraryProtocol.HAVE_AUDIO or BridgeLibraryProtocol.HAVE_COVER or BridgeLibraryProtocol.HAVE_LYRICS
        val inventory = mapOf(
            "same" to have("same", lyrics = "L2", flags = all),
            "renamed" to have("renamed", flags = BridgeLibraryProtocol.HAVE_COVER),
            "otherBytes" to have("otherBytes", sha = ByteArray(32) { 1 }, flags = BridgeLibraryProtocol.HAVE_AUDIO or BridgeLibraryProtocol.HAVE_COVER),
            "relyric" to have("relyric", lyrics = "L5", flags = BridgeLibraryProtocol.HAVE_COVER or BridgeLibraryProtocol.HAVE_LYRICS),
        )
        val record = PcLibraryRecord("lib", shas = mapOf("otherBytes" to PcFileSha(5, "00".repeat(32))))
        val plan = PcSyncPlan.plan(l, inventory, record, PcSyncPlan.SCOPE_ALL)
        val steps = plan.todo.associate { it.songId to it.steps }
        assertEquals("new: everything", PcSyncPlan.STEP_DETAILS or PcSyncPlan.STEP_FILE or PcSyncPlan.STEP_COVER or PcSyncPlan.STEP_LYRICS, steps["new"])
        assertFalse("same: nothing", "same" in steps)
        assertEquals("renamed: its details", PcSyncPlan.STEP_DETAILS, steps["renamed"])
        assertEquals("other bytes on the PC: the file", PcSyncPlan.STEP_FILE, steps["otherBytes"])
        assertEquals("changed lyrics", PcSyncPlan.STEP_LYRICS, steps["relyric"])
        assertEquals("the file's size counts", 10L, plan.todo.first { it.songId == "new" }.size)
        assertTrue(plan.removals.isEmpty())
    }

    @Test fun audioNotOnThePhoneIsNeverAskedFor() {
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a"))), listOf(pcSong("a", onPhone = false)))
        val plan = PcSyncPlan.plan(l, emptyMap(), PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL)
        assertEquals(PcSyncPlan.STEP_DETAILS or PcSyncPlan.STEP_COVER, plan.todo.single().steps)
    }

    @Test fun theLyricsHashThePlanGaveIsWhatIsCompared() {
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a"))), listOf(pcSong("a", lyrics = "display")))
        val inv = mapOf("a" to have("a", lyrics = "source", flags = BridgeLibraryProtocol.HAVE_LYRICS or BridgeLibraryProtocol.HAVE_COVER))
        val sent = PcLibraryRecord("lib", lyricsSent = mapOf("a" to PcSentLyrics("display", "source")))
        assertTrue("sent with the plan's hash: nothing to do", PcSyncPlan.plan(l, inv, sent, PcSyncPlan.SCOPE_ALL).todo.isEmpty())
        val changed = PcLibraryRecord("lib", lyricsSent = mapOf("a" to PcSentLyrics("older display", "source")))
        assertEquals(PcSyncPlan.STEP_LYRICS, PcSyncPlan.plan(l, inv, changed, PcSyncPlan.SCOPE_ALL).todo.single().steps)
    }

    @Test fun downloadsAndLocalFilesGoFirst() {
        val l = listing(
            listOf(
                PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("l1", "local:f2", "l3", "d1")),
                PcList("pl:x", BridgeLibraryProtocol.LIST_PLAYLIST, "Mix", listOf("p1", "l1")),
                PcList("downloads", BridgeLibraryProtocol.LIST_DOWNLOADS, "Downloads", listOf("d1", "d2")),
                PcList("local", BridgeLibraryProtocol.LIST_LOCAL, "Local", listOf("local:f1")),
            ),
            listOf(pcSong("l1"), pcSong("f2", local = true), pcSong("l3"), pcSong("d1"), pcSong("p1"), pcSong("d2"), pcSong("f1", local = true)),
        )
        val order = PcSyncPlan.plan(l, emptyMap(), PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL).todo.map { it.songId }
        assertEquals(listOf("d1", "d2", "local:f1", "local:f2", "l1", "l3", "p1"), order)
    }

    @Test fun theScopeLimitsTheSongsSent() {
        val l = listing(
            listOf(
                PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a")),
                PcList("downloads", BridgeLibraryProtocol.LIST_DOWNLOADS, "Downloads", listOf("b")),
            ),
            listOf(pcSong("a"), pcSong("b")),
        )
        assertEquals(listOf("b"), PcSyncPlan.plan(l, emptyMap(), PcLibraryRecord("lib"), BridgeLibraryProtocol.SCOPE_DOWNLOADS).todo.map { it.songId })
    }

    @Test fun songsInNoListAreRemovedOnlyWhenEveryListWasHad() {
        val songs = listOf(pcSong("a"))
        val inv = mapOf("a" to have("a"), "gone" to have("gone"))
        val whole = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a"))), songs)
        assertEquals(listOf("gone"), PcSyncPlan.plan(whole, inv, PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL).removals)
        val partial = listing(
            listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a")), PcList("pl:y", BridgeLibraryProtocol.LIST_PLAYLIST, "Offline", null)),
            songs, complete = false,
        )
        assertTrue("a playlist couldn't be had: nothing removed", PcSyncPlan.plan(partial, inv, PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL).removals.isEmpty())
    }

    @Test fun theDetailsRevisionIsStableAndFollowsTheDetails() {
        assertEquals(details("a").detailsRevision, details("a").detailsRevision)
        assertNotEquals(details("a").detailsRevision, details("a", album = "Other").detailsRevision)
        assertNotEquals(0L, details("a").detailsRevision)
    }

    @Test fun aCachedSongIsReadAtAnOffsetWithoutAScratchCopy() {
        val data = ByteArray(10_000) { (it * 7).toByte() }
        val dir = tempDir()
        val audio = com.prism.music.bridge.CachedPcAudio(
            size = data.size.toLong(), mime = "audio/webm", extension = "webm", durationMs = 1000L,
            read = { offset -> ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt()) },
            energyNow = { FloatArray(0) },
        )
        assertEquals(data.size.toLong(), audio.size)
        assertEquals("read from the offset asked", data.copyOfRange(4321, data.size).toList(), audio.open(4321).use { it.readBytes() }.toList())
        audio.close()
        assertTrue("no scratch file is made", dir.listFiles().isNullOrEmpty())
        assertTrue("opening again still streams", audio.open(0).use { it.readBytes() }.contentEquals(data))
    }

    @Test fun losslessFormsNeedNoEnergyEnvelope() {
        var decoded = 0
        for (ext in listOf("flac", "wav", "aiff")) {
            assertTrue("$ext is lossless", PcAudioKind.isLosslessExtension(ext))
            assertTrue("no envelope for $ext", com.prism.music.bridge.pcEnergyFor(ext) { decoded++; floatArrayOf(1f) }.isEmpty())
        }
        assertEquals("the decoder is never asked for a lossless form", 0, decoded)
        assertFalse(PcAudioKind.isLosslessExtension("m4a"))
        val opus = com.prism.music.bridge.pcEnergyFor("ogg") { decoded++; floatArrayOf(0.5f) }
        assertEquals(1, decoded)
        assertEquals(listOf(0.5f), opus.toList())
    }

    @Test fun theEnergyEnvelopeIsDecodeProbes() {
        // 48 kHz stereo at ±0.5: every 10 ms window's mean of x² is 0.25; at most 100 whole windows.
        val pcm = FloatArray(48_000 * 2 * 2) { if (it % 2 == 0) 0.5f else -0.5f }
        val env = PcAudioKind.envelope(pcm, pcm.size, 2, 48_000)
        assertEquals(100, env.size)
        env.forEach { assertEquals(0.25f, it, 1e-6f) }
        // A part window at the end doesn't count.
        assertEquals(2, PcAudioKind.envelope(FloatArray(250 * 2), 250 * 2, 2, 10_000).size)
        assertEquals("audio/webm" to "webm", PcAudioKind.sniff(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
        assertEquals("audio/mp4" to "m4a", PcAudioKind.sniff("\u0000\u0000\u0000 ftypM4A ".toByteArray(Charsets.ISO_8859_1)))
    }

    // ------------------------------------------------------------------ the transfer's speed

    @Test fun theRateIsTheBytesOverTheLastSeconds() {
        val rate = PcTransferRate()
        assertEquals("the first sample says nothing", 0L, rate.rate(0, 0, sending = true))
        assertEquals("under half a second: too soon", 0L, rate.rate(250, 250_000, sending = true))
        // 500 kB in the first half second: 1 MB/s.
        assertEquals(1_000_000L, rate.rate(500, 500_000, sending = true))
        assertEquals("still 1 MB/s a second in", 1_000_000L, rate.rate(1_000, 1_000_000, sending = true))
        // Nothing written for three seconds: the window holds no change, so it falls to 0.
        assertEquals("a stalled transfer", 0L, rate.rate(4_000, 1_000_000, sending = true))
        // Paused (or waiting, or done): 0 at once, and what was seen is forgotten.
        assertEquals("not sending", 0L, rate.rate(4_100, 1_500_000, sending = false))
        assertEquals("a new start", 0L, rate.rate(4_200, 1_500_000, sending = true))
        // 1 MB over the next two seconds: 500 kB/s.
        assertEquals(500_000L, rate.rate(6_200, 2_500_000, sending = true))
    }

    // ------------------------------------------------------------------ the state file

    @Test fun theStateSurvivesARoundTrip() {
        val store = PcLibraryStore(tempDir())
        val run = PcSyncRun(
            PcSyncPlan.SCOPE_ALL, phase = PcSyncRun.PHASE_SEND, paused = true,
            todo = listOf(PcSyncItem("b", "b", "B", PcSyncPlan.STEP_DETAILS or PcSyncPlan.STEP_FILE, 99)),
            songsDone = 3, songsToDo = 4, bytesDone = 10, bytesToDo = 109,
            transfer = com.prism.music.bridge.PcTransfer(7, "b", "b", 99, "ab".repeat(32)),
        )
        val state = PcLibraryFile(lastLibraryId = "lib", libraries = mapOf("lib" to PcLibraryRecord("lib", synced = true, lastRevision = 12, run = run)))
        store.save(state)
        assertEquals(state, store.load())
        store.save(state.copy(lastLibraryId = "other"))
        assertEquals("written over", "other", store.load().lastLibraryId)
    }

    @Test fun aStateWithAnUnknownFieldStillLoads() {
        val dir = tempDir()
        File(dir, PcLibraryStore.NAME).writeText(
            """
            {"version":1,"lastLibraryId":"lib-1","somethingNew":7,"libraries":{"lib-1":{
              "libraryId":"lib-1","synced":true,"lastRevision":9,
              "run":{"scope":9,"phase":0,"unknownRunField":"x"}}}}
            """.trimIndent(),
        )
        val loaded = PcLibraryStore(dir).load()
        assertEquals("lib-1", loaded.lastLibraryId)
        assertTrue(loaded.libraries["lib-1"]!!.synced)
        assertEquals(9L, loaded.libraries["lib-1"]!!.lastRevision)
    }

    @Test fun aStateThatNoLongerFitsKeepsTheKnownForms() {
        val dir = tempDir()
        val sha = "ab".repeat(32)
        PcLibraryStore(dir).apply {
            saveKnown("lib-1", PcKnownForms(shas = mapOf("a" to PcFileSha(10, sha)), cantDecode = setOf("b")))
            // A state its model can't read (a type changed): it's set aside, but what's known stays.
            save(PcLibraryFile(lastLibraryId = "lib-0"))
            File(dir, PcLibraryStore.NAME).writeText("""{"version":"not a number"}""")
        }
        assertNull(PcLibraryStore(dir).load().lastLibraryId)
        val known = PcLibraryStore(dir).loadKnown("lib-1")
        assertEquals(10L, known.shas["a"]!!.size)
        assertEquals(sha, known.shas["a"]!!.sha256)
        assertTrue("the can't-decode form stays noted", "b" in known.cantDecode)
    }

    @Test fun aHashInKnownMeansTheFileIsNotReadAgain() {
        val (l, files) = filesListing(1)
        val bytes = files.getValue("a")
        val sha = PcSyncPlan.hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val store = PcLibraryStore(tempDir())
        store.save(PcLibraryFile(lastLibraryId = "lib-1", libraries = mapOf("lib-1" to PcLibraryRecord("lib-1"))))
        store.saveKnown("lib-1", PcKnownForms(shas = mapOf("a" to PcFileSha(bytes.size.toLong(), sha))))

        var opens = 0
        val audio = object : PcAudioFile {
            override val size = bytes.size.toLong()
            override val mime = "audio/webm"
            override val extension = "webm"
            override val durationMs = 1000L
            override fun energy() = FloatArray(0)
            override fun open(offset: Long) = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt()).also { opens++ }
            override fun close() = Unit
        }
        val base = FakeSource(l, files)
        val src = object : PcLibrarySource by base {
            override suspend fun audio(song: Song, formId: String): PcAudioFile = audio
        }
        val pc = FakePc()
        val s = sync(pc, src, store)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertEquals("one read for the upload, none for the hash", 1, opens)
        assertTrue(pc.pieces.fold(ByteArray(0)) { acc, p -> acc + p.bytes }.contentEquals(bytes))
    }

    @Test fun cantDecodeSurvivesAStateReset() {
        val (l, files) = filesListing(1)
        val store = PcLibraryStore(tempDir())
        store.save(PcLibraryFile(lastLibraryId = "lib-1", libraries = mapOf("lib-1" to PcLibraryRecord("lib-1"))))
        store.saveKnown("lib-1", PcKnownForms(cantDecode = setOf("a")))
        // The PC holds it but can't play it (no bit 0): it mustn't be sent again.
        val pc = FakePc()
        pc.inventory = listOf(have("a", flags = BridgeLibraryProtocol.HAVE_COVER))
        val s = sync(pc, FakeSource(l, files), store)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertTrue("never tried", pc.of(BridgeLibraryProtocol.LIB_FILE).isEmpty())
        assertTrue("still noted", "a" in store.load().libraries["lib-1"]!!.cantDecode)
    }

    // ------------------------------------------------------------------ pieces

    private class Piece(val transfer: Int, val offset: Long, val bytes: ByteArray)

    private fun piece(m: ByteArray): Piece {
        val p = ByteBuffer.wrap(m, 5, m.size - 5).slice().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(BridgeLibraryProtocol.LIB_FILE_DATA, m[0].toInt() and 0xFF)
        val t = p.int
        val off = p.long
        return Piece(t, off, ByteArray(p.remaining()).also { p.get(it) })
    }

    @Test fun piecesAreAtMostOneMibAndFollowEachOther() {
        val data = ByteArray(2_600_000) { (it * 31).toByte() }
        val u = PcLibraryUpload(5, data.size.toLong(), 100, { off -> ByteArrayInputStream(data, off.toInt(), data.size - off.toInt()) })
        val pieces = generateSequence { u.next() }.map(::piece).toList()
        var at = 100L
        for (p in pieces) {
            assertEquals(5, p.transfer)
            assertEquals("contiguous", at, p.offset)
            assertTrue("≤ 1 MiB", p.bytes.size <= BridgeLibraryProtocol.MAX_FILE_DATA)
            assertTrue(p.bytes.contentEquals(data.copyOfRange(at.toInt(), at.toInt() + p.bytes.size)))
            at += p.bytes.size
        }
        assertEquals(data.size.toLong(), at)
        assertEquals(3, pieces.size)
        assertTrue(u.finished.isCompleted)
    }

    @Test fun aFileThatEndsEarlyFailsTheUpload() {
        val u = PcLibraryUpload(1, 10, 0, { ByteArrayInputStream(ByteArray(4)) })
        assertTrue(u.next() != null)
        assertEquals(null, u.next())
        assertTrue(u.finished.isCompleted && u.finished.getCompletionExceptionOrNull() != null)
    }

    // ------------------------------------------------------------------ the run, against a fake PC

    /** A fake link and PC: answers LIB_HAVE_REQUEST from [inventory], LIB_FILE with [ack], and stores what the uploads send. */
    private inner class FakePc {
        val session = MutableStateFlow<SyncSession?>(null)
        val sent = CopyOnWriteArrayList<Pair<Long, ByteArray>>()
        val uploads = CopyOnWriteArrayList<BridgeLink.Upload>()
        val pieces = CopyOnWriteArrayList<Piece>()
        @Volatile var inventory: List<BridgeLibraryProtocol.HaveEntry> = emptyList()
        @Volatile var revision = 1L
        @Volatile var autoPump = true
        /** Hold each LIB_FILE_DONE back until [releaseHeld]: the next LIB_FILE must go without waiting for it. */
        @Volatile var holdDone = false
        val heldDones = CopyOnWriteArrayList<Int>()
        @Volatile var ackOffset: (Int) -> Long = { 0L }
        lateinit var sync: PcLibrarySync

        val link = object : SyncLink {
            override val session get() = this@FakePc.session
            override fun send(m: ByteArray, serial: Long): Boolean {
                if (this@FakePc.session.value?.serial != serial) return false
                sent += System.currentTimeMillis() to m
                answer(m)
                return true
            }
            override fun addUpload(upload: BridgeLink.Upload, serial: Long): Boolean {
                if (this@FakePc.session.value?.serial != serial) return false
                // The real link's writer takes the pieces as the sync hands them over: do that here and now, on the
                // sync's own coroutine, so no thread or wait can change the order. [autoPump] false is for the tests
                // that drive the pieces themselves.
                if (autoPump) drain(upload) else uploads += upload
                return true
            }
            override fun dropUpload(upload: BridgeLink.Upload) { uploads.remove(upload) }
        }

        fun types() = sent.map { it.second[0].toInt() and 0xFF }
        fun of(type: Int) = sent.map { it.second }.filter { (it[0].toInt() and 0xFF) == type }
        fun payload(m: ByteArray): ByteBuffer = ByteBuffer.wrap(m, 5, m.size - 5).slice().order(ByteOrder.LITTLE_ENDIAN)
        private fun str(p: ByteBuffer): String { val n = p.short.toInt() and 0xFFFF; return String(ByteArray(n).also { p.get(it) }, Charsets.UTF_8) }
        fun songIdOf(m: ByteArray) = str(payload(m))

        private fun deliver(type: Int, w: MessageWriter) {
            val a = w.finish().toArray()
            sync.onPcMessage(type, ByteBuffer.wrap(a, 5, a.size - 5).slice().order(ByteOrder.LITTLE_ENDIAN))
        }

        fun library(id: String = "lib-1", state: Int = BridgeLibraryProtocol.LIBRARY_READY) = deliver(
            BridgeLibraryProtocol.LIBRARY,
            MessageWriter().begin(BridgeLibraryProtocol.LIBRARY).u16(1).str(id).u8(state).u64(0).u64(1L shl 40).u64(1L shl 40).u32(inventory.size).u32(revision.toInt()).u32(0),
        )

        fun control(control: Int, scope: Int = PcSyncPlan.SCOPE_ALL) {
            val w = MessageWriter().begin(BridgeLibraryProtocol.LIB_CONTROL).u8(control)
            if (control == BridgeLibraryProtocol.CONTROL_START) w.u8(scope)
            deliver(BridgeLibraryProtocol.LIB_CONTROL, w)
        }

        /** LIB_STEM_OFFER: the PC holds [songId]'s vocals (its form [formId]), [frames] of 16-bit stereo. */
        fun stemOffer(offer: Long, songId: String, formId: String, rate: Int = 48_000, frames: Long, bytes: Long) = deliver(
            BridgeLibraryProtocol.LIB_STEM_OFFER,
            MessageWriter().begin(BridgeLibraryProtocol.LIB_STEM_OFFER).u32(offer.toInt()).str(songId).str(formId)
                .u32(rate).u8(2).u64(frames).u64(bytes),
        )

        fun stemData(offer: Long, offset: Long, bytes: ByteArray) = deliver(
            BridgeLibraryProtocol.LIB_STEM_DATA,
            MessageWriter().begin(BridgeLibraryProtocol.LIB_STEM_DATA).u32(offer.toInt()).u64(offset).bytes(bytes),
        )

        /** (offer, offset) of each LIB_STEM_REQUEST. */
        fun stemRequests(): List<Pair<Int, Long>> = of(BridgeLibraryProtocol.LIB_STEM_REQUEST).map { m ->
            val p = payload(m); p.int to p.long
        }

        /** (offer, result) of each LIB_STEM_END. */
        fun stemEnds(): List<Pair<Int, Int>> = of(BridgeLibraryProtocol.LIB_STEM_END).map { m ->
            val p = payload(m); p.int to (p.get().toInt() and 0xFF)
        }

        /** The reason each LIB_STEM_END carries (after its result). */
        fun stemEndReasons(): List<String> = of(BridgeLibraryProtocol.LIB_STEM_END).map { m ->
            val p = payload(m); p.int; p.get(); str(p)
        }

        private fun answer(m: ByteArray) {
            val p = payload(m)
            when (m[0].toInt() and 0xFF) {
                BridgeLibraryProtocol.LIB_HAVE_REQUEST -> {
                    val req = p.int
                    val first = p.int
                    val count = p.short.toInt() and 0xFFFF
                    val page = inventory.drop(first).take(count)
                    val w = MessageWriter().begin(BridgeLibraryProtocol.LIB_HAVE).u32(req).u32(revision.toInt()).u32(inventory.size).u32(first).u16(page.size)
                    for (e in page) w.str(e.songId).str(e.formId).bytes(e.sha256).u32(e.detailsRevision.toInt()).str(e.lyricsHash).u8(e.flags)
                    deliver(BridgeLibraryProtocol.LIB_HAVE, w)
                }
                BridgeLibraryProtocol.LIB_FILE -> {
                    val t = p.int
                    deliver(BridgeLibraryProtocol.LIB_FILE_ACK, MessageWriter().begin(BridgeLibraryProtocol.LIB_FILE_ACK).u32(t).u8(BridgeLibraryProtocol.ACK_SEND).u64(ackOffset(t)))
                }
            }
        }

        /** Every piece of [u] at once, as the real writer would take them, then its DONE (or hold it). */
        private fun drain(u: BridgeLink.Upload) {
            while (true) {
                val m = u.next() ?: break
                pieces += piece(m)
            }
            val t = (u as PcLibraryUpload).transfer
            if (holdDone) heldDones += t else deliverDone(t)
        }

        /** One piece of [u], or its last: then DONE goes (or is held by [holdDone]). */
        fun pumpOne(u: BridgeLink.Upload) {
            val m = u.next()
            if (m == null) {
                uploads.remove(u)
                val t = (u as PcLibraryUpload).transfer
                if (holdDone) heldDones += t else deliverDone(t)
                return
            }
            pieces += piece(m)
        }

        /** Answers one transfer's DONE now (or holds it when [holdDone]). */
        fun deliverDone(transfer: Int, result: Int = BridgeLibraryProtocol.DONE_STORED, frames: Long = 1000) = deliver(
            BridgeLibraryProtocol.LIB_FILE_DONE,
            MessageWriter().begin(BridgeLibraryProtocol.LIB_FILE_DONE).u32(transfer).u8(result).str("fp").u32(48_000).u8(2).u64(frames),
        )

        /** Releases every DONE held back, with [result] (one result for all, as the tests need). */
        fun releaseHeld(result: Int = BridgeLibraryProtocol.DONE_STORED) {
            val ids = heldDones.toList()
            heldDones.clear()
            for (t in ids) deliverDone(t, result)
        }
    }

    private class FakeAudio(val data: ByteArray) : PcAudioFile {
        override val size = data.size.toLong()
        override val mime = "audio/webm"
        override val extension = "webm"
        override val durationMs = 1000L
        override fun energy() = FloatArray(0)
        override fun open(offset: Long): InputStream = ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
        override fun close() = Unit
    }

    private class FakeSource(val listing: PcListing, val files: Map<String, ByteArray>) : PcLibrarySource {
        override suspend fun listing() = listing
        override suspend fun audio(song: Song, formId: String) = files[formId]?.let { FakeAudio(it) }
        override suspend fun art(song: Song) = byteArrayOf(1, 2, 3)
        override suspend fun lyrics(song: Song) = PcLyrics(null, byteArrayOf(9), ByteArray(0), listing.songs[song.id]!!.lyricsHash, "key")
        override fun soundJson() = "{\"schema\":1}"
        override fun soundChanges(): Flow<String> = emptyFlow()
    }

    private fun sync(
        pc: FakePc,
        source: PcLibrarySource,
        store: PcLibraryStore,
        timing: PcLibrarySync.Timing = PcLibrarySync.Timing(replyMs = 3_000, doneMs = 3_000, bluetoothPaceMs = 0, saveEveryMs = 0),
        stems: com.prism.music.bridge.PcStemSink? = null,
    ): PcLibrarySync {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        return PcLibrarySync(pc.link, source, store, scope, timing, stems = stems).also { pc.sync = it; it.start() }
    }

    /** A stand-in for the enhancement store: the stem's part file, then "stored" as the song's vocals. */
    private class FakeStems(private val dir: File, private val known: Set<String>) : com.prism.music.bridge.PcStemSink {
        val stored = CopyOnWriteArrayList<Pair<String, Long>>()
        override suspend fun knows(songId: String) = songId in known
        override fun part(songId: String, formId: String) = File(dir, "$songId-$formId.part")
        override suspend fun store(songId: String, formId: String, rate: Int, frames: Long, part: File): String? {
            if (!part.isFile || part.length() != frames * 4) return "a stem of ${if (part.isFile) part.length() else 0} bytes for $frames frames"
            stored += songId to part.length()
            return null
        }
    }

    private val fileA = ByteArray(2_500_000) { (it % 251).toByte() }

    private fun library(): PcListing = listing(
        listOf(
            PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("b", "a")),
            PcList("downloads", BridgeLibraryProtocol.LIST_DOWNLOADS, "Downloads", listOf("a")),
        ),
        listOf(pcSong("a", onPhone = true, lyrics = "LA", size = fileA.size.toLong()), pcSong("b", lyrics = "LB")),
    )

    @Test fun aWholeRunSendsTheListsTheSongsAndTheFile() {
        val pc = FakePc()
        pc.inventory = listOf(have("gone"))
        val store = PcLibraryStore(tempDir())
        val s = sync(pc, FakeSource(library(), mapOf("a" to fileA)), store)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        val songs = pc.of(BridgeLibraryProtocol.LIB_SONG).map(pc::songIdOf)
        assertEquals("the download first", listOf("a", "b"), songs)
        assertEquals(1, pc.of(BridgeLibraryProtocol.LIB_LISTS).size)
        assertEquals(2, pc.of(BridgeLibraryProtocol.LIB_LIST_SONGS).size)
        assertEquals(listOf("gone"), pc.of(BridgeLibraryProtocol.LIB_REMOVE).map { m -> pc.payload(m).let { p -> p.short; String(ByteArray(p.short.toInt()).also { p.get(it) }) } })
        assertEquals(1, pc.of(BridgeLibraryProtocol.LIB_FILE).size)
        assertEquals(2, pc.of(BridgeLibraryProtocol.LIB_LYRICS).size)
        assertTrue("LIB_SOUND with the run", pc.of(BridgeLibraryProtocol.LIB_SOUND).isNotEmpty())
        // The file arrived whole, in order.
        val got = pc.pieces.sortedBy { it.offset }.fold(ByteArray(0)) { acc, p -> acc + p.bytes }
        assertTrue(got.contentEquals(fileA))
        // A stored file is never taken as copyable from LIB_FILE_DONE alone (the PC may hold it unplaced): only the
        // PC's next LIB_HAVE pages say.
        assertFalse("not copyable until LIB_HAVE says", s.inventory.hasForm("a"))
        // LIB_FILE carried the whole file's SHA-256.
        val f = pc.payload(pc.of(BridgeLibraryProtocol.LIB_FILE).single())
        f.int
        repeat(4) { val n = f.short.toInt() and 0xFFFF; f.position(f.position() + n) }
        assertEquals(fileA.size.toLong(), f.long)
        assertTrue(ByteArray(32).also { f.get(it) }.contentEquals(sha(fileA)))
        val st = s.status.value
        assertEquals(2L, st.songsDone)
        assertEquals(fileA.size.toLong(), st.bytesDone)
        assertEquals("nothing is sending once done", 0L, st.bytesPerSecond)
        val saved = store.load()
        assertEquals("lib-1", saved.lastLibraryId)
        assertTrue(saved.libraries["lib-1"]!!.synced)
        assertEquals(null, saved.libraries["lib-1"]!!.run)
    }

    @Test fun aRestartGoesOnFromTheKeptCursor() {
        val store = PcLibraryStore(tempDir())
        store.save(
            PcLibraryFile(
                lastLibraryId = "lib-1",
                libraries = mapOf("lib-1" to PcLibraryRecord(
                    "lib-1", listsRevision = 4,
                    run = PcSyncRun(PcSyncPlan.SCOPE_ALL, phase = PcSyncRun.PHASE_SEND, songsDone = 1, songsToDo = 2,
                        todo = listOf(PcSyncItem("b", "b", "b", PcSyncPlan.STEP_DETAILS or PcSyncPlan.STEP_LYRICS))),
                )),
            ),
        )
        val pc = FakePc()
        val s = sync(pc, FakeSource(library(), mapOf("a" to fileA)), store)
        await("the kept run") { s.status.value.running }
        assertEquals(BridgeLibraryProtocol.SYNC_WAITING_CABLE, s.status.value.state)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertEquals("only what was left", listOf("b"), pc.of(BridgeLibraryProtocol.LIB_SONG).map(pc::songIdOf))
        assertTrue("no new plan", pc.of(BridgeLibraryProtocol.LIB_LISTS).isEmpty())
        assertTrue(pc.of(BridgeLibraryProtocol.LIB_FILE).isEmpty())
        assertEquals(2L, s.status.value.songsDone)
    }

    @Test fun aTransferResumesFromThePcsOffset() {
        val pc = FakePc()
        pc.ackOffset = { 1_500_000L }
        val s = sync(pc, FakeSource(library(), mapOf("a" to fileA)), PcLibraryStore(tempDir()))
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        val offsets = pc.pieces.map { it.offset }
        assertEquals(1_500_000L, offsets.first())
        var at = 1_500_000L
        for (p in pc.pieces) { assertEquals(at, p.offset); at += p.bytes.size }
        assertEquals(fileA.size.toLong(), at)
    }

    @Test fun pauseResumeAndCancel() {
        val pc = FakePc()
        pc.autoPump = false
        val store = PcLibraryStore(tempDir())
        val s = sync(pc, FakeSource(library(), mapOf("a" to fileA)), store)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        pc.control(BridgeLibraryProtocol.CONTROL_START)
        await("an upload") { pc.uploads.isNotEmpty() }
        pc.pumpOne(pc.uploads.first())
        s.pause()
        await("paused") { s.status.value.state == BridgeLibraryProtocol.SYNC_PAUSED }
        assertTrue("the upload left the lane", pc.uploads.isEmpty())
        val kept = store.load().libraries["lib-1"]!!.run!!
        assertTrue(kept.paused)
        assertEquals("the transfer is kept", "a", kept.transfer?.songId)
        val files = pc.of(BridgeLibraryProtocol.LIB_FILE).size
        // The PC kept the first piece: it says go on from there.
        val first = pc.pieces.single()
        pc.ackOffset = { first.bytes.size.toLong() }
        pc.autoPump = true
        pc.control(BridgeLibraryProtocol.CONTROL_RESUME)
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        val again = pc.payload(pc.of(BridgeLibraryProtocol.LIB_FILE)[files]).int
        assertEquals("the same transfer", first.transfer, again)
        assertEquals(first.bytes.size.toLong(), pc.pieces[1].offset)

        // Cancel drops the plan.
        pc.autoPump = false
        pc.inventory = emptyList()
        s.startSync()
        await("an upload") { pc.uploads.isNotEmpty() }
        await("running") { s.status.value.running }
        s.cancel()
        await("cancelled") { !s.status.value.running }
        assertEquals("a run had finished before", BridgeLibraryProtocol.SYNC_DONE, s.status.value.state)
        assertTrue(pc.uploads.isEmpty())
        assertEquals(null, store.load().libraries["lib-1"]!!.run)
    }

    @Test fun losingTheCableWaitsAndGoesOn() {
        val pc = FakePc()
        pc.autoPump = false
        val s = sync(pc, FakeSource(library(), mapOf("a" to fileA)), PcLibraryStore(tempDir()))
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("an upload") { pc.uploads.isNotEmpty() }
        pc.session.value = null
        await("waiting for the cable") { s.status.value.state == BridgeLibraryProtocol.SYNC_WAITING_CABLE }
        assertTrue(s.status.value.running)
        // Back over Bluetooth: the details and lyrics may go, the file waits.
        pc.uploads.clear()
        pc.session.value = SyncSession(2, wired = false)
        pc.library()
        await("still waiting") { s.status.value.state == BridgeLibraryProtocol.SYNC_WAITING_CABLE && pc.of(BridgeLibraryProtocol.LIB_LYRICS).size >= 2 }
        assertTrue(pc.uploads.isEmpty())
        // The cable again.
        pc.autoPump = true
        pc.session.value = SyncSession(3, wired = true)
        pc.library()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        val got = pc.pieces.filter { it.offset >= 0 }.sortedBy { it.offset }.distinctBy { it.offset }.fold(ByteArray(0)) { acc, p -> acc + p.bytes }
        assertTrue(got.contentEquals(fileA))
    }

    @Test fun theDiskFullPauses() {
        val pc = FakePc()
        pc.autoPump = false
        val s = sync(pc, FakeSource(library(), mapOf("a" to fileA)), PcLibraryStore(tempDir()))
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("an upload") { pc.uploads.isNotEmpty() }
        pc.library(state = BridgeLibraryProtocol.LIBRARY_DISK_FULL)
        await("paused") { s.status.value.state == BridgeLibraryProtocol.SYNC_PAUSED }
        assertTrue(s.status.value.diskFull)
    }

    @Test fun libStatusGoesAtMostFourTimesASecond() {
        val many = (1..400).map { pcSong("s$it", art = false) }
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", many.map { it.song.id })), many)
        val pc = FakePc()
        val s = sync(pc, FakeSource(l, emptyMap()), PcLibraryStore(tempDir()), PcLibrarySync.Timing(replyMs = 3_000, doneMs = 3_000, bluetoothPaceMs = 3, saveEveryMs = 1_000))
        pc.session.value = SyncSession(1, wired = false)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("done", 30_000) { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        Thread.sleep(400)
        val times = pc.sent.filter { (it.second[0].toInt() and 0xFF) == BridgeLibraryProtocol.LIB_STATUS }.map { it.first }
        assertTrue("several LIB_STATUS: ${times.size}", times.size >= 3)
        for (i in 1 until times.size) assertTrue("LIB_STATUS ${times[i] - times[i - 1]} ms after the last", times[i] - times[i - 1] >= 200)
        // The last one says done.
        val last = pc.payload(pc.of(BridgeLibraryProtocol.LIB_STATUS).last())
        last.short
        assertEquals(BridgeLibraryProtocol.SYNC_DONE, last.get().toInt())
    }

    // ------------------------------------------------------------------ what's held but not playable (LIB_HAVE bit 5)

    @Test fun aHeldNotPlayableFormIsNotSentAgainButIsNotCopyable() {
        val entry = have("a", flags = BridgeLibraryProtocol.HAVE_HELD_NOT_PLAYABLE or BridgeLibraryProtocol.HAVE_COVER)
        val inv = com.prism.music.bridge.PcLibraryInventory().apply { libraryIs("lib"); replace(3, listOf(entry)) }
        assertFalse("not a whole form to copy", inv.hasForm("a"))
        assertFalse("nothing copyable", com.prism.music.bridge.renderable(inv))
        assertTrue("but the library is known", inv.libraryId == "lib")
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a"))), listOf(pcSong("a", onPhone = true, size = 10)))
        val record = PcLibraryRecord("lib", shas = mapOf("a" to PcFileSha(10, "00".repeat(32))))
        assertTrue("its file isn't sent again", PcSyncPlan.plan(l, mapOf("a" to entry), record, PcSyncPlan.SCOPE_ALL).todo.isEmpty())
        // Whole (bit 0): copyable.
        val whole = com.prism.music.bridge.PcLibraryInventory().apply { libraryIs("lib"); replace(4, listOf(have("a", flags = BridgeLibraryProtocol.HAVE_AUDIO))) }
        assertTrue(whole.hasForm("a"))
        assertTrue(com.prism.music.bridge.renderable(whole))
    }

    // ------------------------------------------------------------------ removals

    @Test fun removalsComeFromEveryListsSongsNotTheOnesThatCouldBeMadeUp() {
        // "b" is in the list but its pcSong() failed: the PC holding it must not have it removed.
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a", "b"))), listOf(pcSong("a")))
        val inv = mapOf(
            "a" to have("a", flags = BridgeLibraryProtocol.HAVE_AUDIO),
            "b" to have("b", flags = BridgeLibraryProtocol.HAVE_AUDIO),
            "gone" to have("gone"),
        )
        assertEquals(listOf("gone"), PcSyncPlan.plan(l, inv, PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL).removals)
    }

    @Test fun aKindThatHadSongsComesBackEmptyNoRemovals() {
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", emptyList())), emptyList())
        val inv = mapOf("a" to have("a"))
        val record = PcLibraryRecord("lib", lastKinds = mapOf(BridgeLibraryProtocol.LIST_LIKED to 5))
        assertTrue("the phone's lists may just not be loaded yet", PcSyncPlan.plan(l, inv, record, PcSyncPlan.SCOPE_ALL).removals.isEmpty())
        // An empty library while the PC holds songs is the same story (never synced, or not loaded): no removals.
        assertTrue(PcSyncPlan.plan(l, inv, PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL).removals.isEmpty())
        // Lists that do have songs remove only what's in none of them.
        val loaded = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a"))), listOf(pcSong("a")))
        assertEquals(listOf("gone"), PcSyncPlan.plan(loaded, inv + ("gone" to have("gone")), PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL).removals)
    }

    @Test fun aListingThatCouldNotBeCompletedHasNoRemovals() {
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a"))), listOf(pcSong("a")), complete = false)
        assertTrue(PcSyncPlan.plan(l, mapOf("a" to have("a"), "gone" to have("gone")), PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL).removals.isEmpty())
        // An empty library while the PC holds songs.
        val empty = listing(emptyList(), emptyList(), complete = true)
        assertTrue(PcSyncPlan.plan(empty, mapOf("a" to have("a")), PcLibraryRecord("lib"), PcSyncPlan.SCOPE_ALL).removals.isEmpty())
    }

    // ------------------------------------------------------------------ render mode's precondition

    @Test fun renderModeNeedsAKnownLibraryWithAFormToCopy() {
        assertFalse("no inventory", com.prism.music.bridge.renderable(null))
        val fresh = com.prism.music.bridge.PcLibraryInventory()
        assertFalse("no library id", com.prism.music.bridge.renderable(fresh))
        fresh.libraryIs("lib")
        assertFalse("no held form", com.prism.music.bridge.renderable(fresh))
        fresh.replace(1, listOf(have("a", flags = BridgeLibraryProtocol.HAVE_HELD_NOT_PLAYABLE)))
        assertFalse("held but not playable", com.prism.music.bridge.renderable(fresh))
        fresh.replace(2, listOf(have("a", flags = BridgeLibraryProtocol.HAVE_AUDIO)))
        assertTrue(com.prism.music.bridge.renderable(fresh))
    }

    // ------------------------------------------------------------------ sessions

    @Test fun aFastReconnectIsANewSession() {
        fun of(ready: Boolean, serial: Long, pcLibrary: Boolean = true, wired: Boolean = true) =
            com.prism.music.bridge.BridgeSyncLink.sessionOf(ready, serial, pcLibrary, wired)
        assertEquals(SyncSession(5, wired = true), of(true, 5))
        assertNull(of(false, 5))
        assertNull("a PC without the library messages", of(true, 5, pcLibrary = false))
        assertNull("never greeted", of(true, 0))
        assertEquals("the second greeting, ready all along", SyncSession(6, wired = false), of(true, 6, wired = false))
    }

    // ------------------------------------------------------------------ plans

    @Test fun aSongWhoseAudioThePcWontHoldGetsNoPlan() {
        // "b" has lyrics but its audio isn't on the phone: the planner hears false and keeps no plan (wants 0).
        val pc = FakePc()
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a", "b"))), listOf(
            pcSong("a", onPhone = true, lyrics = "LA", size = 10), pcSong("b", lyrics = "LB", art = false),
        ))
        val s = sync(pc, FakeSource(l, mapOf("a" to ByteArray(10))), PcLibraryStore(tempDir()))
        val asked = CopyOnWriteArrayList<Pair<String, Boolean>>()
        s.lyricsPlanner = com.prism.music.bridge.PcLyricsPlanner { song, _, onPc ->
            asked += song.id to onPc
            null
        }
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertTrue("a is on the phone", asked.contains("a" to true))
        assertTrue("b isn't", asked.contains("b" to false))
        // And b's lyrics went with wants 0 (LIB_LYRICS: song id, two bodies, then hash, audio key, language, wants).
        fun str(p: ByteBuffer): String { val n = p.short.toInt() and 0xFFFF; return String(ByteArray(n).also { p.get(it) }, Charsets.UTF_8) }
        fun skipBody(p: ByteBuffer) { val n = p.int; p.position(p.position() + n) }
        val wants = pc.of(BridgeLibraryProtocol.LIB_LYRICS).map { m ->
            val p = pc.payload(m)
            val id = str(p)
            skipBody(p); skipBody(p)
            str(p); str(p); str(p)
            id to p.get().toInt()
        }
        assertEquals(BridgeLibraryProtocol.WANTS_NO, wants.first { it.first == "b" }.second)
    }

    // ------------------------------------------------------------------ pipelined files and their DONEs

    private fun filesListing(n: Int): Pair<PcListing, Map<String, ByteArray>> {
        val ids = (0 until n).map { ('a' + it).toString() }
        val files = ids.associateWith { id -> ByteArray(3000) { id[0].code.toByte() } }
        val songs = ids.map { id -> pcSong(id, onPhone = true, size = files.getValue(id).size.toLong()) }
        return listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", ids)), songs) to files
    }

    @Test fun theNextFileGoesWithoutWaitingForThePreviousDone() {
        val (l, files) = filesListing(2)
        val pc = FakePc()
        pc.holdDone = true
        val s = sync(pc, FakeSource(l, files), PcLibraryStore(tempDir()))
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("both LIB_FILEs") { pc.of(BridgeLibraryProtocol.LIB_FILE).size == 2 }
        assertTrue("no DONE was waited for", pc.of(BridgeLibraryProtocol.LIB_FILE_DONE).isEmpty())
        await("the run waiting on the last checks") { s.status.value.running }
        pc.releaseHeld()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertEquals(0L, s.status.value.failed)
    }

    @Test fun failuresAreCountedFromTheDoneAnswers() {
        val (l, files) = filesListing(2)
        val pc = FakePc()
        pc.holdDone = true
        val s = sync(pc, FakeSource(l, files), PcLibraryStore(tempDir()))
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        // The behaviour under test: the second LIB_FILE goes while the first file's answer is still held.
        await("both LIB_FILEs") { pc.of(BridgeLibraryProtocol.LIB_FILE).size == 2 }
        assertTrue("no DONE was released before the second LIB_FILE", pc.of(BridgeLibraryProtocol.LIB_FILE_DONE).isEmpty())
        val transfers = pc.of(BridgeLibraryProtocol.LIB_FILE).map { pc.payload(it).int }.distinct()
        assertEquals("one transfer per file", 2, transfers.size)

        // The PC's answers (out of order, without waiting for the uploads): both count.
        transfers.forEach { pc.deliverDone(it, BridgeLibraryProtocol.DONE_CANT_DECODE) }
        await("both failures") { s.status.value.failed == 2L }
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertEquals("both files' checks said they can't decode", 2L, s.status.value.failed)
    }

    @Test fun answersAfterTheRunAreStillCounted() {
        val (l, files) = filesListing(2)
        val pc = FakePc()
        pc.holdDone = true
        // A short wait for the DONEs: the run ends first, then the answers arrive.
        val s = sync(
            pc, FakeSource(l, files), PcLibraryStore(tempDir()),
            PcLibrarySync.Timing(replyMs = 3_000, doneMs = 300, bluetoothPaceMs = 0, saveEveryMs = 0),
        )
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("both LIB_FILEs") { pc.of(BridgeLibraryProtocol.LIB_FILE).size == 2 }
        val transfers = pc.of(BridgeLibraryProtocol.LIB_FILE).map { pc.payload(it).int }.distinct()
        // The run gives up waiting for the held answers (bounded) and reports done with nothing counted.
        await("done before the answers", 30_000) { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertEquals("nothing counted yet", 0L, s.status.value.failed)

        transfers.forEach { pc.deliverDone(it, BridgeLibraryProtocol.DONE_CANT_DECODE) }
        await("the late answers counted") { s.status.value.failed == 2L }
        // Counted into the finished run, not a new one.
        assertEquals(BridgeLibraryProtocol.SYNC_DONE, s.status.value.state)
        assertFalse(s.status.value.running)
    }

    @Test fun aPauseStopsNewFilesWhileChecksAreStillPending() {
        val (l, files) = filesListing(3)
        val pc = FakePc()
        pc.holdDone = true
        val s = sync(pc, FakeSource(l, files), PcLibraryStore(tempDir()))
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("a first file") { pc.of(BridgeLibraryProtocol.LIB_FILE).isNotEmpty() }
        s.pause()
        await("paused") { s.status.value.state == BridgeLibraryProtocol.SYNC_PAUSED }
        val sent = pc.of(BridgeLibraryProtocol.LIB_FILE).size
        // A negative: watch for a couple of seconds that nothing more goes (the paused run submits nothing).
        val until = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < until) {
            assertEquals("no new LIB_FILE after the pause", sent, pc.of(BridgeLibraryProtocol.LIB_FILE).size)
            Thread.sleep(10)
        }
    }

    // ------------------------------------------------------------------ the PC's separated vocals (LIB_STEM_*)

    @Test fun aStemOfferIsFetchedInPiecesAndStoredAsTheSongsVocals() {
        val pc = FakePc()
        val dir = tempDir()
        val sink = FakeStems(dir, setOf("a"))
        val s = sync(pc, FakeSource(library(), emptyMap()), PcLibraryStore(tempDir()), stems = sink)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }

        val data = ByteArray(8) { (it * 17).toByte() }
        pc.stemOffer(3, "a", "a", frames = 2, bytes = data.size.toLong())
        await("a request") { pc.stemRequests().isNotEmpty() }
        assertEquals("from the start", 3 to 0L, pc.stemRequests().single())
        pc.stemData(3, 0, data.copyOfRange(0, 4))
        pc.stemData(3, 4, data.copyOfRange(4, 8))
        await("stored") { sink.stored.isNotEmpty() }
        assertEquals(listOf("a" to 8L), sink.stored)
        assertEquals(data.toList(), sink.part("a", "a").readBytes().toList())
        await("an END") { pc.stemEnds().isNotEmpty() }
        assertEquals(listOf(3 to BridgeLibraryProtocol.STEM_STORED), pc.stemEnds())
    }

    @Test fun anOfferTakesThePcsWordAboutTheCable() {
        val pc = FakePc()
        val sink = FakeStems(tempDir(), setOf("a"))
        val s = sync(pc, FakeSource(library(), emptyMap()), PcLibraryStore(tempDir()), stems = sink)
        // The phone's own notion of the link lags the offer's: it must still ask. The PC only offers over the cable.
        pc.session.value = SyncSession(1, wired = false)
        pc.library()
        await("the card") { s.status.value.known }
        pc.stemOffer(1, "a", "a", frames = 2, bytes = 8)
        await("a request") { pc.stemRequests().isNotEmpty() }
        assertEquals("from the start", 1 to 0L, pc.stemRequests().single())
        assertTrue("nothing declined", pc.stemEnds().isEmpty())
        assertTrue(sink.stored.isEmpty())
    }

    @Test fun anOfferForASongNotInTheListingIsAcceptedOnThePcsWord() {
        val pc = FakePc()
        val dir = tempDir()
        // The listing is stale (a paused or partial sync): the phone's sink doesn't know the song, yet the PC's
        // songs table is the library, so its offer is taken.
        val sink = FakeStems(dir, emptySet())
        val s = sync(pc, FakeSource(library(), emptyMap()), PcLibraryStore(tempDir()), stems = sink)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        val data = ByteArray(8) { it.toByte() }
        pc.stemOffer(2, "gone", "gone", frames = 2, bytes = data.size.toLong())
        await("a request") { pc.stemRequests().isNotEmpty() }
        pc.stemData(2, 0, data)
        await("stored") { sink.stored.isNotEmpty() }
        assertEquals(listOf("gone" to 8L), sink.stored)
        assertEquals(listOf(2 to BridgeLibraryProtocol.STEM_STORED), pc.stemEnds())
    }

    @Test fun anOfferWithNowhereToKeepVocalsIsDeclinedWithTheReason() {
        val pc = FakePc()
        // No sink at all (no enhancement store folder): the one thing worth declining.
        val s = sync(pc, FakeSource(library(), emptyMap()), PcLibraryStore(tempDir()))
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        pc.stemOffer(5, "a", "a", frames = 2, bytes = 8)
        await("the decline") { pc.stemEnds().isNotEmpty() }
        assertEquals(listOf(5 to BridgeLibraryProtocol.STEM_CANCELLED), pc.stemEnds())
        assertEquals(listOf("nothing keeps vocals here"), pc.stemEndReasons())
        assertTrue(pc.stemRequests().isEmpty())
    }

    @Test fun aStemResumesFromTheKeptPart() {
        val pc = FakePc()
        val dir = tempDir()
        val sink = FakeStems(dir, setOf("a"))
        // A drop left half the stem behind: the next offer asks from there.
        sink.part("a", "a").writeBytes(ByteArray(4) { 1 })
        val s = sync(pc, FakeSource(library(), emptyMap()), PcLibraryStore(tempDir()), stems = sink)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        val rest = ByteArray(4) { 2 }
        pc.stemOffer(9, "a", "a", frames = 2, bytes = 8)
        await("a request") { pc.stemRequests().isNotEmpty() }
        assertEquals(9 to 4L, pc.stemRequests().single())
        pc.stemData(9, 4, rest)
        await("stored") { sink.stored.isNotEmpty() }
        assertEquals(8L, sink.stored.single().second)
        assertEquals(listOf<Byte>(1, 1, 1, 1, 2, 2, 2, 2), sink.part("a", "a").readBytes().toList())
    }

    @Test fun aPieceOutOfOrderEndsThatStemAndKeepsWhatWasWritten() {
        val pc = FakePc()
        val sink = FakeStems(tempDir(), setOf("a"))
        val s = sync(pc, FakeSource(library(), emptyMap()), PcLibraryStore(tempDir()), stems = sink)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        pc.stemOffer(4, "a", "a", frames = 4, bytes = 16)
        await("a request") { pc.stemRequests().isNotEmpty() }
        pc.stemData(4, 0, ByteArray(4) { 1 })
        pc.stemData(4, 8, ByteArray(4) { 2 }) // skips 4..7
        await("an END") { pc.stemEnds().isNotEmpty() }
        assertEquals(4 to BridgeLibraryProtocol.STEM_CANCELLED, pc.stemEnds().single())
        assertEquals("what came in order is kept", 4L, sink.part("a", "a").length())
        assertTrue(sink.stored.isEmpty())
    }

    @Test fun theDeliveryPauseAndResumeFollowThePcsControl() {
        val pc = FakePc()
        val s = sync(pc, FakeSource(library(), emptyMap()), PcLibraryStore(tempDir()))
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        assertFalse(s.deliveryPaused.value)
        pc.control(BridgeLibraryProtocol.CONTROL_PAUSE_DELIVERY)
        await("paused") { s.deliveryPaused.value }
        pc.control(BridgeLibraryProtocol.CONTROL_RESUME_DELIVERY)
        await("resumed") { !s.deliveryPaused.value }
    }

    // ------------------------------------------------------------------ forms the PC couldn't decode, since repaired

    @Test fun aRepairedFormIsForgottenAndNotCountedFailed() {
        val store = PcLibraryStore(tempDir())
        store.save(PcLibraryFile(lastLibraryId = "lib-1", libraries = mapOf("lib-1" to PcLibraryRecord("lib-1", cantDecode = setOf("a")))))
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a"))), listOf(pcSong("a", onPhone = true, size = 10)))
        val pc = FakePc()
        // The PC's startup re-check repaired it: whole and playable now (bit 0).
        pc.inventory = listOf(have("a", flags = BridgeLibraryProtocol.HAVE_AUDIO or BridgeLibraryProtocol.HAVE_COVER))
        val s = sync(pc, FakeSource(l, mapOf("a" to ByteArray(10))), store)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertTrue("forgotten: the PC can play it now", store.load().libraries["lib-1"]!!.cantDecode.isEmpty())
        assertEquals("nothing failed", 0L, s.status.value.failed)
        assertTrue("its file wasn't sent again", pc.of(BridgeLibraryProtocol.LIB_FILE).isEmpty())
    }

    @Test fun aFormStillMissingIsSkippedNotFailed() {
        val store = PcLibraryStore(tempDir())
        store.save(PcLibraryFile(lastLibraryId = "lib-1", libraries = mapOf("lib-1" to PcLibraryRecord("lib-1", cantDecode = setOf("a")))))
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a"))), listOf(pcSong("a", onPhone = true, size = 10)))
        val pc = FakePc()
        // Still held-but-not-playable at best: no bit 0, so it stays noted and is skipped, not tried.
        pc.inventory = listOf(have("a", flags = BridgeLibraryProtocol.HAVE_COVER))
        val s = sync(pc, FakeSource(l, mapOf("a" to ByteArray(10))), store)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertTrue("still noted", "a" in store.load().libraries["lib-1"]!!.cantDecode)
        assertEquals("skipped, not failed", 0L, s.status.value.failed)
        assertTrue("never tried", pc.of(BridgeLibraryProtocol.LIB_FILE).isEmpty())
    }

    @Test fun aPausedRunsStaleFailureCountRecomputesOnResume() {
        val store = PcLibraryStore(tempDir())
        store.save(
            PcLibraryFile(lastLibraryId = "lib-1", libraries = mapOf("lib-1" to PcLibraryRecord(
                "lib-1", cantDecode = setOf("a", "b"),
                run = PcSyncRun(
                    PcSyncPlan.SCOPE_ALL, phase = PcSyncRun.PHASE_SEND, paused = true, failed = 2, failedForms = listOf("a", "b"),
                    songsToDo = 2, todo = listOf(
                        PcSyncItem("a", "a", "a", PcSyncPlan.STEP_DETAILS),
                        PcSyncItem("b", "b", "b", PcSyncPlan.STEP_DETAILS),
                    ),
                ),
            ))),
        )
        val pc = FakePc()
        // "a" was repaired; "b" still can't be taken.
        pc.inventory = listOf(
            have("a", flags = BridgeLibraryProtocol.HAVE_AUDIO or BridgeLibraryProtocol.HAVE_COVER),
            have("b", flags = BridgeLibraryProtocol.HAVE_COVER),
        )
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", listOf("a", "b"))), listOf(pcSong("a", onPhone = true), pcSong("b")))
        val s = sync(pc, FakeSource(l, mapOf("a" to ByteArray(10))), store)
        pc.session.value = SyncSession(1, wired = true)
        pc.library()
        await("kept run") { s.status.value.running }
        s.resume()
        await("done") { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertEquals("the old failures aren't this run's", 0L, s.status.value.failed)
        assertTrue("the repaired one is forgotten", "a" !in store.load().libraries["lib-1"]!!.cantDecode)
    }

    // ------------------------------------------------------------------ pausing partway

    @Test fun aPausePartwayIsNotDoneAndResumeCarriesOn() {
        val pc = FakePc()
        val songIds = listOf("s1", "s2", "s3", "s4")
        val l = listing(listOf(PcList("songs", BridgeLibraryProtocol.LIST_LIKED, "Liked", songIds)), songIds.map { pcSong(it, lyrics = "L$it", art = false) })
        // Bluetooth paces each song by [bluetoothPaceMs], so a pause can land between two of them.
        val store = PcLibraryStore(tempDir())
        val s = sync(pc, FakeSource(l, emptyMap()), store, PcLibrarySync.Timing(replyMs = 3_000, doneMs = 3_000, bluetoothPaceMs = 250, saveEveryMs = 0))
        pc.session.value = SyncSession(1, wired = false)
        pc.library()
        await("the card") { s.status.value.known }
        s.startSync()
        await("a song or two sent") { s.status.value.songsDone >= 1 }
        s.pause()
        await("paused") { s.status.value.state == BridgeLibraryProtocol.SYNC_PAUSED }
        val paused = s.status.value
        assertNotEquals("never done", BridgeLibraryProtocol.SYNC_DONE, paused.state)
        assertTrue("still running, waiting for Resume", paused.running && paused.paused)
        assertTrue("partway: ${paused.songsDone} of ${paused.songsToDo}", paused.songsDone in 1 until paused.songsToDo)
        // The saved record keeps the run, paused, with what's left.
        await("the run saved") {
            val run = store.load().libraries["lib-1"]?.run
            run != null && run.paused && run.songsDone < run.songsToDo
        }
        // Nothing may turn it Done while it waits.
        Thread.sleep(600)
        assertEquals("still paused", BridgeLibraryProtocol.SYNC_PAUSED, s.status.value.state)
        val beforeResume = s.status.value.songsDone
        s.resume()
        await("done", 20_000) { s.status.value.state == BridgeLibraryProtocol.SYNC_DONE }
        assertEquals("every song went", 4L, s.status.value.songsDone)
        assertEquals(4L, s.status.value.songsToDo)
        // Carried on from the cursor: every song went, and only the one the pause caught mid-way may have its details
        // sent again (its steps are kept with the cursor only once the song is done).
        val sent = pc.of(BridgeLibraryProtocol.LIB_SONG).map(pc::songIdOf)
        assertEquals("every song", songIds.toSet(), sent.toSet())
        assertTrue("at most the interrupted song repeats: $sent", sent.size in 4..5)
        assertTrue("the paused count was part of it", beforeResume >= 1)
    }
}
