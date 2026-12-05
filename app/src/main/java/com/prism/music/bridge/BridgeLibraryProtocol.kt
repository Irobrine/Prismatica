package com.prism.music.bridge

import java.io.IOException
import java.nio.ByteBuffer

/**
 * The library sync's and render streams' messages (docs/pc-library-sync.md, "Protocol"), on top of the bridge's wire
 * format ([BridgeProtocol]): little-endian, `str` = u16 length + UTF-8. Used only with a PC whose WELCOME has
 * [BridgeProtocol.FLAG_LIBRARY] ([BridgeLink.pcLibrary]).
 *
 * Writers give whole messages (header included) for the phone → PC messages; readers take a PC → phone message's
 * payload (as [BridgeLink.on] hands it over) and throw on one cut short or with counts it can't hold.
 */
object BridgeLibraryProtocol {
    /** The schema LIBRARY and LIB_STATUS carry. */
    const val SCHEMA = 1

    const val LIBRARY = 0x4A
    const val LIB_CONTROL = 0x4B
    const val LIB_STATUS = 0x4C
    const val LIB_HAVE_REQUEST = 0x4D
    const val LIB_HAVE = 0x4E
    const val LIB_LISTS = 0x4F
    const val LIB_LIST_SONGS = 0x50
    const val LIB_SONG = 0x51
    const val LIB_FILE = 0x52
    const val LIB_FILE_ACK = 0x53
    const val LIB_FILE_DATA = 0x54
    const val LIB_FILE_DONE = 0x55
    const val LIB_ART = 0x56
    const val LIB_LYRICS = 0x57
    const val LIB_REMOVE = 0x58
    const val LIB_SOUND = 0x59
    const val LIB_RESULT_REQUEST = 0x5A
    const val LIB_RESULT = 0x5B
    const val LIB_RESULT_ACK = 0x5C
    const val RSTREAM_OPEN = 0x5D
    const val RSTREAM_PIECE = 0x5E
    const val RSTREAM_FX = 0x5F
    const val RSTREAM_GRANT = 0x60
    const val RSTREAM_MISS = 0x61
    const val LIB_STEM_OFFER = 0x62
    const val LIB_STEM_REQUEST = 0x63
    const val LIB_STEM_DATA = 0x64
    const val LIB_STEM_END = 0x65

    /** The PC → phone types, which [BridgeLink.on] dispatches. */
    val PC_TYPES: Set<Int> =
        setOf(LIBRARY, LIB_CONTROL, LIB_HAVE, LIB_FILE_ACK, LIB_FILE_DONE, LIB_RESULT, RSTREAM_MISS, LIB_STEM_OFFER, LIB_STEM_DATA)

    /** The most entries one LIB_HAVE_REQUEST asks for. */
    const val MAX_HAVE_PAGE = 500
    /** The most file bytes one LIB_FILE_DATA carries. */
    const val MAX_FILE_DATA = 1 shl 20
    /** The most stem bytes one LIB_STEM_DATA carries. */
    const val MAX_STEM_DATA = 1 shl 20
    const val SHA256_LENGTH = 32
    /** RSTREAM_FX's "at" meaning now (all ones). */
    const val AT_NOW = -1L

    // LIBRARY's state.
    const val LIBRARY_OFF = 0
    const val LIBRARY_READY = 1
    const val LIBRARY_DISK_FULL = 2

    // LIB_CONTROL's control, and the scope bits that follow START.
    const val CONTROL_START = 1
    const val CONTROL_PAUSE = 2
    const val CONTROL_RESUME = 3
    const val CONTROL_CANCEL = 4
    /** Stop asking for timed lyrics and stop the stem stream after the piece in flight. */
    const val CONTROL_PAUSE_DELIVERY = 5
    /** Ask for timed lyrics again and carry the stem on from where it stopped. */
    const val CONTROL_RESUME_DELIVERY = 6
    const val SCOPE_LIKED = 1
    const val SCOPE_PLAYLISTS = 2
    const val SCOPE_DOWNLOADS = 4
    const val SCOPE_LOCAL = 8

    // LIB_STATUS's state.
    const val SYNC_IDLE = 0
    const val SYNC_LISTING = 1
    const val SYNC_COMPARING = 2
    const val SYNC_SENDING = 3
    const val SYNC_PAUSED = 4
    const val SYNC_WAITING_CABLE = 5
    const val SYNC_WAITING_WIFI = 6
    const val SYNC_DONE = 7
    const val SYNC_FAILED = 8

    // LIB_HAVE entries' flags.
    const val HAVE_AUDIO = 1
    const val HAVE_COVER = 2
    const val HAVE_LYRICS = 4
    const val HAVE_RESULT_WAITING = 8
    const val HAVE_STEMS = 16
    /**
     * The PC holds the form's file but can't play it where it is (unplaced: its decoder found no offset, say). It isn't
     * sent again, but it can't be copied by a render stream (that needs [HAVE_AUDIO]).
     */
    const val HAVE_HELD_NOT_PLAYABLE = 32

    // LIB_LISTS' kinds.
    const val LIST_LIKED = 1
    const val LIST_DOWNLOADS = 2
    const val LIST_LOCAL = 3
    const val LIST_PLAYLIST = 4

    // LIB_SONG's flags.
    const val SONG_EXPLICIT = 1
    const val SONG_LOCAL = 2
    const val SONG_UPLOAD = 4
    const val SONG_EPISODE = 8
    const val SONG_VIDEO = 16

    // LIB_FILE_ACK's answer.
    const val ACK_SEND = 0
    const val ACK_STORED_ALREADY = 1
    const val ACK_NO_ROOM = 2
    const val ACK_REFUSED = 3

    // LIB_FILE_DONE's result.
    const val DONE_STORED = 0
    const val DONE_SHA_MISMATCH = 1
    /** The PC can't decode it: send it again as FLAC from the phone's decoder. */
    const val DONE_CANT_DECODE = 2
    const val DONE_NO_ROOM = 3
    const val DONE_CANCELLED = 4

    // LIB_LYRICS' wants.
    const val WANTS_NO = 0
    const val WANTS_ALIGN = 1
    const val WANTS_ALIGN_ON_VOCALS = 2

    // LIB_RESULT_ACK's answer.
    const val RESULT_STORED = 0
    const val RESULT_STALE = 1
    const val RESULT_KEPT_OWN = 2

    // RSTREAM_PIECE's kinds.
    const val PIECE_COPY = 1
    const val PIECE_SILENCE = 2
    const val PIECE_INLINE = 3

    // RSTREAM_FX's parameters.
    const val FX_SONG_GAIN = 1
    const val FX_CHAIN_VOLUME = 2
    const val FX_EQ = 3
    const val FX_HEADPHONE_EQ = 4
    const val FX_SPATIAL = 5
    const val FX_SING = 6
    const val FX_SPEED_PITCH = 7

    // Sing's source (FX 6).
    const val SING_SONG_VOCALS = 0
    const val SING_INSTRUMENTAL = 1
    const val SING_LISTENERS = 2

    // RSTREAM_MISS's reason.
    const val MISS_NOT_HELD = 1
    const val MISS_CANT_DECODE = 2
    const val MISS_NO_STEMS = 3

    // LIB_STEM_END's result.
    const val STEM_STORED = 0
    const val STEM_CANCELLED = 1
    const val STEM_NO_ROOM = 2

    // ---- Phone → PC

    /** LIB_STATUS: the sync run's state, songs done / to do / failed, bytes done / to do, the song, the step, 0–1 within the song. */
    fun libStatus(
        state: Int, songsDone: Long, songsToDo: Long, failed: Long, bytesDone: Long, bytesToDo: Long,
        song: String, step: String, songProgress: Float,
    ): ByteArray = MessageWriter(64 + song.length * 3 + step.length * 3).begin(LIB_STATUS).u16(SCHEMA).u8(state)
        .u32(songsDone.toInt()).u32(songsToDo.toInt()).u32(failed.toInt()).u64(bytesDone).u64(bytesToDo)
        .str(song).str(step).f32(songProgress).finish().toArray()

    /** LIB_HAVE_REQUEST: entries [first].. of the PC's inventory, at most [MAX_HAVE_PAGE]. */
    fun libHaveRequest(request: Int, first: Long, count: Int): ByteArray {
        require(count in 0..MAX_HAVE_PAGE) { "LIB_HAVE_REQUEST for $count entries" }
        return MessageWriter(32).begin(LIB_HAVE_REQUEST).u32(request).u32(first.toInt()).u16(count).finish().toArray()
    }

    /** One synced list (LIB_LISTS): its id, [kind] ([LIST_LIKED]…), title and song count. */
    class ListEntry(val listId: String, val kind: Int, val title: String, val count: Long)

    fun libLists(revision: Long, lists: List<ListEntry>): ByteArray {
        require(lists.size <= 0xFFFF) { "LIB_LISTS with ${lists.size} lists" }
        val w = MessageWriter(16 + lists.sumOf { 12 + (it.listId.length + it.title.length) * 3 }).begin(LIB_LISTS).u32(revision.toInt()).u16(lists.size)
        for (l in lists) w.str(l.listId).u8(l.kind).str(l.title).u32(l.count.toInt())
        return w.finish().toArray()
    }

    /** LIB_LIST_SONGS: the song ids at [first].. of a list ([total] in all); the PC replaces the list when its last part is in. */
    fun libListSongs(listId: String, revision: Long, total: Long, first: Long, songIds: List<String>): ByteArray {
        require(songIds.size <= 0xFFFF) { "LIB_LIST_SONGS with ${songIds.size} songs" }
        val w = MessageWriter(32 + listId.length * 3 + songIds.sumOf { 2 + it.length * 3 }).begin(LIB_LIST_SONGS)
            .str(listId).u32(revision.toInt()).u32(total.toInt()).u32(first.toInt()).u16(songIds.size)
        for (id in songIds) w.str(id)
        return w.finish().toArray()
    }

    /** A song's details for LIB_SONG; [lufs] NaN when unknown, [loudnessSource] as the phone counts it. */
    class Song(
        val songId: String, val formId: String, val detailsRevision: Long, val title: String,
        /** (name, id) pairs, at most 255. */
        val artists: List<Pair<String, String>>,
        val album: String, val albumId: String, val durationMs: Long, val flags: Int,
        val lufs: Float, val peakDb: Float, val loudnessSource: Int,
    )

    fun libSong(s: Song): ByteArray {
        require(s.artists.size <= 255) { "LIB_SONG with ${s.artists.size} artists" }
        val w = MessageWriter(128).begin(LIB_SONG).str(s.songId).str(s.formId).u32(s.detailsRevision.toInt()).str(s.title).u8(s.artists.size)
        for ((name, id) in s.artists) w.str(name).str(id)
        w.str(s.album).str(s.albumId).u32(s.durationMs.coerceIn(0, 0xFFFF_FFFFL).toInt()).u8(s.flags).f32(s.lufs).f32(s.peakDb).u8(s.loudnessSource)
        return w.finish().toArray()
    }

    /**
     * LIB_FILE: transfer [transfer] of a form's file: its MIME type and extension, size, [sha256] (32 bytes), the
     * duration as the phone's player knows it, and the first second's energy in 10 ms frames ([energy]).
     */
    fun libFile(
        transfer: Int, songId: String, formId: String, mime: String, extension: String, size: Long,
        sha256: ByteArray, durationMs: Long, energy: FloatArray,
    ): ByteArray {
        require(sha256.size == SHA256_LENGTH) { "a SHA-256 is $SHA256_LENGTH bytes, not ${sha256.size}" }
        require(energy.size <= 0xFFFF) { "LIB_FILE with ${energy.size} energy frames" }
        val w = MessageWriter(128 + energy.size * 4).begin(LIB_FILE).u32(transfer).str(songId).str(formId).str(mime).str(extension)
            .u64(size).bytes(sha256).u32(durationMs.coerceIn(0, 0xFFFF_FFFFL).toInt()).u16(energy.size)
        for (e in energy) w.f32(e)
        return w.finish().toArray()
    }

    /** LIB_FILE_DATA: [count] bytes of [bytes] from [from], the file's bytes from [offset] (at most [MAX_FILE_DATA]). */
    fun libFileData(transfer: Int, offset: Long, bytes: ByteArray, from: Int = 0, count: Int = bytes.size - from): ByteArray {
        require(count in 0..MAX_FILE_DATA) { "LIB_FILE_DATA of $count bytes" }
        return MessageWriter(count + 24).begin(LIB_FILE_DATA).u32(transfer).u64(offset).bytes(bytes, from, count).finish().toArray()
    }

    /** LIB_ART: a song's cover, a square 512 px JPEG. */
    fun libArt(songId: String, jpeg: ByteArray): ByteArray =
        MessageWriter(jpeg.size + 16 + songId.length * 3).begin(LIB_ART).str(songId).bytes(jpeg).finish().toArray()

    /**
     * One unit of a plan (LIB_LYRICS): what is sung ([spoken], as the aligner gets it), the text it stands for ([clean],
     * "" when the same), its line, its UTF-16 range [start]..[end] in that line, and its group.
     */
    class PlanUnit(val spoken: String, val clean: String, val line: Int, val start: Int, val end: Int, val group: Int)

    /** One piece of a plan: the part of the song (ms) and its units. */
    class PlanPiece(val fromMs: Long, val toMs: Long, val units: List<PlanUnit>)

    /**
     * LIB_LYRICS: [lyricsBody] and [extraBody] are LYRICS (0x36) and LYRICS_EXTRA (0x38) payloads (empty: none), then
     * what to time: the lyrics' hash, the audio key, the language, [wants] ([WANTS_NO]…), and the plan.
     */
    fun libLyrics(
        songId: String, lyricsBody: ByteArray, extraBody: ByteArray, lyricsHash: String, audioKey: String, language: String,
        wants: Int, planHash: Int, pieces: List<PlanPiece>,
    ): ByteArray {
        require(pieces.size <= 0xFFFF) { "LIB_LYRICS with ${pieces.size} pieces" }
        val w = MessageWriter(128 + lyricsBody.size + extraBody.size + pieces.sumOf { 10 + it.units.sumOf { u -> 12 + (u.spoken.length + u.clean.length) * 3 } })
            .begin(LIB_LYRICS).str(songId)
            .u32(lyricsBody.size).bytes(lyricsBody).u32(extraBody.size).bytes(extraBody)
            .str(lyricsHash).str(audioKey).str(language).u8(wants).u32(planHash).u16(pieces.size)
        for (p in pieces) {
            require(p.units.size <= 0xFFFF) { "a plan piece with ${p.units.size} units" }
            w.u32(p.fromMs.toInt()).u32(p.toMs.toInt()).u16(p.units.size)
            for (u in p.units) w.str(u.spoken).str(u.clean).u16(u.line).u16(u.start).u16(u.end).u16(u.group)
        }
        return w.finish().toArray()
    }

    /** LIB_REMOVE: songs no longer in any synced list. */
    fun libRemove(songIds: List<String>): ByteArray {
        require(songIds.size <= 0xFFFF) { "LIB_REMOVE with ${songIds.size} songs" }
        val w = MessageWriter(16 + songIds.sumOf { 2 + it.length * 3 }).begin(LIB_REMOVE).u16(songIds.size)
        for (id in songIds) w.str(id)
        return w.finish().toArray()
    }

    /** LIB_SOUND: the phone's sound settings as JSON (`schema` 1), at most 65535 bytes of UTF-8 (cut short it would be broken). */
    fun libSound(json: String): ByteArray {
        val b = json.toByteArray(Charsets.UTF_8)
        require(b.size <= 0xFFFF) { "LIB_SOUND's JSON is ${b.size} bytes" }
        return MessageWriter(b.size + 16).begin(LIB_SOUND).u16(b.size).bytes(b).finish().toArray()
    }

    /** LIB_RESULT_REQUEST: the result for [songId] ("": the next one waiting). */
    fun libResultRequest(songId: String): ByteArray =
        MessageWriter(16 + songId.length * 3).begin(LIB_RESULT_REQUEST).str(songId).finish().toArray()

    /** LIB_RESULT_ACK: what the phone did with a result ([RESULT_STORED]…). */
    fun libResultAck(songId: String, result: Int): ByteArray =
        MessageWriter(16 + songId.length * 3).begin(LIB_RESULT_ACK).str(songId).u8(result).finish().toArray()

    /** LIB_STEM_REQUEST: send the stem [offer] from [offset] (0 first; the kept part's length after a drop). */
    fun libStemRequest(offer: Int, offset: Long): ByteArray =
        MessageWriter(24).begin(LIB_STEM_REQUEST).u32(offer).u64(offset).finish().toArray()

    /**
     * LIB_STEM_END: what the phone did with the stem [offer] ([STEM_STORED]…), and [reason] for a decline in the phone's
     * own words ("not on the cable", "nothing keeps vocals here"), which the PC logs.
     */
    fun libStemEnd(offer: Int, result: Int, reason: String = ""): ByteArray =
        MessageWriter(24 + reason.length * 3).begin(LIB_STEM_END).u32(offer).u8(result).str(reason).finish().toArray()

    /** LIB_STEM_END's PC → phone form: [offer], [result], [reason] (the same body; read the same way). */
    class StemEnd(val offer: Long, val result: Int, val reason: String)

    fun readStemEnd(p: ByteBuffer): StemEnd {
        val offer = p.u32(); val result = p.u8()
        return StemEnd(offer, result, if (p.hasRemaining()) p.str() else "")
    }

    /** One effect parameter of a render stream (RSTREAM_OPEN's and RSTREAM_FX's FX block). */
    sealed class Fx(val param: Int) {
        /** 1: the song's gain in dB, reached over [glideS] seconds. */
        data class SongGain(val gainDb: Float, val glideS: Float) : Fx(FX_SONG_GAIN)
        /** 2: the chain's volume (app × fade × sleep), linear. */
        data class ChainVolume(val volume: Float) : Fx(FX_CHAIN_VOLUME)
        /** 3: the equalizer (on, preamp dB, each band's dB), bass boost and loudness boost. */
        data class Eq(val on: Boolean, val preampDb: Float, val bands: List<Float>, val bass: Float, val loudness: Float) : Fx(FX_EQ)
        /** 4: the headphone EQ's filters, strength and the profile's preamp dB (no filters: none). */
        data class HeadphoneEq(val filters: List<HeadphoneFilter>, val strength: Float, val preampDb: Float = 0f) : Fx(FX_HEADPHONE_EQ)
        /** 5: Prism Spatial's amount (0: off). */
        data class Spatial(val amount: Float) : Fx(FX_SPATIAL)
        /** 6: Sing: on, its level 0–1, [source] ([SING_SONG_VOCALS]…). */
        data class Sing(val on: Boolean, val level: Float, val source: Int) : Fx(FX_SING)
        /** 7: speed and pitch (Sonic). */
        data class SpeedPitch(val speed: Float, val pitch: Float) : Fx(FX_SPEED_PITCH)
    }

    /** One filter of a headphone EQ profile: its type (as EqProfile numbers them), frequency, gain dB and Q. */
    data class HeadphoneFilter(val type: Int, val hz: Float, val gainDb: Float, val q: Float)

    private fun MessageWriter.fx(fx: List<Fx>): MessageWriter {
        require(fx.size <= 255) { "an FX block with ${fx.size} parameters" }
        u8(fx.size)
        for (f in fx) {
            u8(f.param)
            when (f) {
                is Fx.SongGain -> f32(f.gainDb).f32(f.glideS)
                is Fx.ChainVolume -> f32(f.volume)
                is Fx.Eq -> {
                    require(f.bands.size <= 255) { "an EQ with ${f.bands.size} bands" }
                    u8(if (f.on) 1 else 0).f32(f.preampDb).u8(f.bands.size)
                    for (b in f.bands) f32(b)
                    f32(f.bass).f32(f.loudness)
                }
                is Fx.HeadphoneEq -> {
                    require(f.filters.size <= 255) { "a headphone EQ with ${f.filters.size} filters" }
                    u8(f.filters.size)
                    for (h in f.filters) u8(h.type).f32(h.hz).f32(h.gainDb).f32(h.q)
                    f32(f.strength).f32(f.preampDb)
                }
                is Fx.Spatial -> f32(f.amount)
                is Fx.Sing -> u8(if (f.on) 1 else 0).f32(f.level).u8(f.source)
                is Fx.SpeedPitch -> f32(f.speed).f32(f.pitch)
            }
        }
        return this
    }

    /** RSTREAM_OPEN: a render stream (its id shared with STREAM_OPEN's), with the effects at its frame 0. */
    fun rstreamOpen(id: Int, sampleRate: Int, channels: Int, channelMask: Int, startThresholdMs: Int, gain: Float, fx: List<Fx>): ByteArray =
        MessageWriter(64 + fx.size * 64).begin(RSTREAM_OPEN).u32(id).u32(sampleRate).u8(channels).u32(channelMask)
            .u32(startThresholdMs).f32(gain).fx(fx).finish().toArray()

    /** RSTREAM_PIECE copy: from pre-Sonic frame [at], the PC's copy of [formId] (of [songId]) from [sourceFrame]. */
    fun rstreamPieceCopy(id: Int, at: Long, formId: String, songId: String, sourceFrame: Long): ByteArray =
        MessageWriter(48 + (formId.length + songId.length) * 3).begin(RSTREAM_PIECE).u32(id).u64(at).u8(PIECE_COPY)
            .str(formId).str(songId).u64(sourceFrame).finish().toArray()

    /** RSTREAM_PIECE silence from pre-Sonic frame [at]. */
    fun rstreamPieceSilence(id: Int, at: Long): ByteArray =
        MessageWriter(24).begin(RSTREAM_PIECE).u32(id).u64(at).u8(PIECE_SILENCE).finish().toArray()

    /** RSTREAM_PIECE inline from pre-Sonic frame [at]: the PCM follows as STREAM_AUDIO FLAC frames numbered in pre-Sonic frames. */
    fun rstreamPieceInline(id: Int, at: Long): ByteArray =
        MessageWriter(24).begin(RSTREAM_PIECE).u32(id).u64(at).u8(PIECE_INLINE).finish().toArray()

    /** RSTREAM_FX: effects from pre-Sonic frame [at] on ([AT_NOW]: now). */
    fun rstreamFx(id: Int, at: Long, fx: List<Fx>): ByteArray =
        MessageWriter(32 + fx.size * 64).begin(RSTREAM_FX).u32(id).u64(at).fx(fx).finish().toArray()

    /** RSTREAM_GRANT: the output frames (after Sonic) the phone has produced; the PC never plays past them. */
    fun rstreamGrant(id: Int, outputFrames: Long): ByteArray =
        MessageWriter(24).begin(RSTREAM_GRANT).u32(id).u64(outputFrames).finish().toArray()

    // ---- PC → phone

    /** LIBRARY: the PC's library, its state ([LIBRARY_OFF]…), disk, songs held, inventory revision, results waiting. */
    data class Library(
        val schema: Int, val libraryId: String, val state: Int, val bytesUsed: Long, val bytesFree: Long, val cap: Long,
        val songsHeld: Long, val inventoryRevision: Long, val resultsWaiting: Long,
    )

    fun readLibrary(p: ByteBuffer) = Library(p.u16(), p.str(), p.u8(), p.long, p.long, p.long, p.u32(), p.u32(), p.u32())

    /** LIB_CONTROL: [control] ([CONTROL_START]…) and, for START, the [scope] bits ([SCOPE_LIKED]…). */
    data class LibControl(val control: Int, val scope: Int)

    fun readLibControl(p: ByteBuffer): LibControl {
        val control = p.u8()
        return LibControl(control, if (control == CONTROL_START) p.u8() else 0)
    }

    /** One song the PC holds (LIB_HAVE): its form, the file's SHA-256, the details' revision, the lyrics' hash, [flags] ([HAVE_AUDIO]…). */
    class HaveEntry(val songId: String, val formId: String, val sha256: ByteArray, val detailsRevision: Long, val lyricsHash: String, val flags: Int) {
        val audioComplete: Boolean get() = flags and HAVE_AUDIO != 0
    }

    /** LIB_HAVE: a page of the PC's inventory (of [revision], [total] entries in all). */
    class LibHave(val request: Long, val revision: Long, val total: Long, val first: Long, val entries: List<HaveEntry>)

    fun readLibHave(p: ByteBuffer): LibHave {
        val request = p.u32(); val revision = p.u32(); val total = p.u32(); val first = p.u32()
        val n = p.u16()
        // An entry is at least 43 bytes (three empty strings, the SHA-256, a revision, flags).
        if (n * 43L > p.remaining()) throw IOException("LIB_HAVE with $n entries in ${p.remaining()} bytes")
        val entries = List(n) {
            val songId = p.str(); val formId = p.str()
            val sha = ByteArray(SHA256_LENGTH).also { p.get(it) }
            HaveEntry(songId, formId, sha, p.u32(), p.str(), p.u8())
        }
        return LibHave(request, revision, total, first, entries)
    }

    /** LIB_FILE_ACK: [result] ([ACK_SEND]…) and the offset to send from (0 unless resuming). */
    data class LibFileAck(val transfer: Int, val result: Int, val offset: Long)

    fun readLibFileAck(p: ByteBuffer) = LibFileAck(p.int, p.u8(), p.long)

    /** LIB_FILE_DONE: [result] ([DONE_STORED]…), and when stored the fingerprint, rate, channels and frames the PC found. */
    data class LibFileDone(val transfer: Int, val result: Int, val fingerprint: String, val sampleRate: Long, val channels: Int, val frames: Long)

    fun readLibFileDone(p: ByteBuffer) = LibFileDone(p.int, p.u8(), p.str(), p.u32(), p.u8(), p.long)

    /**
     * LIB_RESULT: lyrics timed on the PC for these keys, by the engines named, the plan's hash and when (Unix ms); the
     * times by readings and, when aligned too, as written ([BridgeProtocol.readAligned]'s pieces), and the 20 ms RMS
     * envelope of the 16 kHz mono audio aligned.
     */
    class LibResult(
        val songId: String, val lyricsHash: String, val audioKey: String, val language: String, val usedVocals: Boolean,
        val fingerprint: String, val aligner: String, val separator: String, val planHash: Int, val createdUnixMs: Long,
        val byReadings: List<BridgeProtocol.AlignedPiece>, val asWritten: List<BridgeProtocol.AlignedPiece>?, val rms: FloatArray,
    )

    fun readLibResult(p: ByteBuffer): LibResult {
        val songId = p.str(); val hash = p.str(); val audioKey = p.str(); val language = p.str()
        val vocals = p.u8() == 1
        val fingerprint = p.str(); val aligner = p.str(); val separator = p.str()
        val planHash = p.int
        val created = p.long
        // Embedded JOB_ALIGNED bodies always carry their certainty, and more follows them, so readAligned reads it.
        val byReadings = BridgeProtocol.readAligned(p)
        val asWritten = if (p.u8() == 1) BridgeProtocol.readAligned(p) else null
        val n = p.u32()
        if (n * 4 > p.remaining()) throw IOException("LIB_RESULT with $n RMS frames in ${p.remaining()} bytes")
        val rms = FloatArray(n.toInt()) { p.float }
        return LibResult(songId, hash, audioKey, language, vocals, fingerprint, aligner, separator, planHash, created, byReadings, asWritten, rms)
    }

    /** RSTREAM_MISS: the PC can't copy [formId] ([reason]: [MISS_NOT_HELD]…): stop copying it for the session and seek. */
    data class RstreamMiss(val streamId: Int, val formId: String, val reason: Int)

    fun readRstreamMiss(p: ByteBuffer) = RstreamMiss(p.int, p.str(), p.u8())

    /** LIB_STEM_OFFER: separated vocals the PC holds for [songId]'s form: [rate], 16-bit stereo, [frames] long, [bytes] in all. */
    data class StemOffer(val offer: Long, val songId: String, val formId: String, val rate: Int, val channels: Int, val frames: Long, val bytes: Long)

    fun readStemOffer(p: ByteBuffer) =
        StemOffer(p.u32(), p.str(), p.str(), p.u32().toInt(), p.u8(), p.long, p.long)

    /** LIB_STEM_DATA: [bytes] of stem [offer] from [offset]. */
    class StemData(val offer: Long, val offset: Long, val bytes: ByteArray)

    fun readStemData(p: ByteBuffer): StemData {
        val offer = p.u32()
        val offset = p.long
        if (p.remaining() > MAX_STEM_DATA) throw IOException("LIB_STEM_DATA with ${p.remaining()} bytes")
        return StemData(offer, offset, ByteArray(p.remaining()).also { p.get(it) })
    }

    private fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
    private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
    private fun ByteBuffer.u32(): Long = int.toLong() and 0xFFFF_FFFFL
    private fun ByteBuffer.str(): String {
        val n = u16()
        if (n > remaining()) throw IOException("a string runs past the message")
        val b = ByteArray(n).also { get(it) }
        return String(b, Charsets.UTF_8)
    }
}
