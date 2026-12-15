package com.prism.music.bridge

import coil3.request.allowHardware
import coil3.toBitmap
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.tr
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/*
 * The phone's side of the library sync to the PC (docs/pc-library-sync.md, "The sync"; package 8): it lists the
 * library, compares it with what the PC holds (LIB_HAVE), and sends what differs, one song at a time: details, the file
 * (only audio already on the phone, only over the cable), the cover and the lyrics. Pausable, resumable across
 * disconnects and restarts (PcLibraryState.kt), cancellable, incremental. All of it only with a PC whose WELCOME says it
 * speaks the library messages (BridgeLink.pcLibrary).
 */

// ---------------------------------------------------------------------------- What the sync needs of the link

/** A greeted session with a PC that speaks the library messages: its serial ([BridgeLink.sessionSerial]) and whether it's the cable. */
data class SyncSession(val serial: Long, val wired: Boolean)

/** The link as the sync uses it ([BridgeSyncLink]; tests use a fake). */
interface SyncLink {
    /** The session now, null while there's none (or the PC doesn't speak the library messages). */
    val session: StateFlow<SyncSession?>

    /** Sends a message on session [serial]; false when that session is gone. */
    fun send(m: ByteArray, serial: Long): Boolean

    /** Puts [upload] in the Upload lane of session [serial]; false when that session is gone. */
    fun addUpload(upload: BridgeLink.Upload, serial: Long): Boolean

    fun dropUpload(upload: BridgeLink.Upload)
}

/** [SyncLink] on the bridge's [BridgeLink]. */
class BridgeSyncLink(private val link: BridgeLink, scope: CoroutineScope) : SyncLink {
    // Both the ready flag and the session's serial: a drop and a new greeting in the same breath changes the serial,
    // which a collect of ready alone would miss.
    override val session: StateFlow<SyncSession?> = combine(link.ready, link.serialFlow) { ready, serial ->
        sessionOf(ready, serial, link.pcLibrary, link.onWire)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    companion object {
        /** The session the sync should see, from the link's flags (pure, for the tests). */
        fun sessionOf(ready: Boolean, serial: Long, pcLibrary: Boolean, wired: Boolean): SyncSession? =
            if (ready && pcLibrary && serial > 0) SyncSession(serial, wired) else null
    }

    override fun send(m: ByteArray, serial: Long): Boolean = link.sendNow(m, serial)
    override fun addUpload(upload: BridgeLink.Upload, serial: Long): Boolean = link.addUpload(upload, serial)
    override fun dropUpload(upload: BridgeLink.Upload) = link.dropUpload(upload)
}

// ---------------------------------------------------------------------------- What the sync needs of the library

/** One synced list (LIB_LISTS' kind), and its songs in order; null when they couldn't be had this time (offline). */
class PcList(val id: String, val kind: Int, val title: String, val songIds: List<String>?)

/**
 * One song of the library as the PC gets it: its [details] (LIB_SONG, with their revision), the form heard, the hash
 * of its lyrics on the phone ("" with none), whether its audio is on the phone ([onPhone]; never downloaded for this)
 * and how big the file is (0 when not known yet).
 */
class PcSong(
    val song: Song,
    val formId: String,
    val details: BridgeLibraryProtocol.Song,
    val lyricsHash: String,
    val onPhone: Boolean,
    val size: Long = 0,
    val hasArt: Boolean = true,
)

/** The library listed: its lists, and every song in them by id. [complete]: every list could be had (else nothing is removed). */
class PcListing(val lists: List<PcList>, val songs: Map<String, PcSong>, val complete: Boolean)

/** A form's file on the phone, to send. */
interface PcAudioFile : Closeable {
    val size: Long
    val mime: String
    val extension: String
    /** The length as the phone's player knows it. */
    val durationMs: Long
    /**
     * The first second's energy in 10 ms frames as the phone decodes it (the PC's offset check). Worked out off the
     * sync's own thread, on demand: decoding is cheap but not free. Empty when it can't be decoded, or the decoder
     * failed this time (asked again once).
     */
    fun energy(): FloatArray

    /** The file's bytes from [offset]. */
    fun open(offset: Long): InputStream
}

/** A song's lyrics as the PC shows them: LYRICS (0x36) and LYRICS_EXTRA (0x38) bodies, their hash, and the keys. */
class PcLyrics(
    val lyrics: com.prism.music.data.lyrics.Lyrics?,
    val body: ByteArray,
    val extra: ByteArray,
    /** [com.prism.music.data.enhance.EnhanceKeys.lyricsHash] of the lyrics shown. */
    val hash: String,
    val audioKey: String,
    val language: String = "",
)

/**
 * Where the PC's separated vocals are kept (docs/pc-library-sync.md, "Delivery to the phone"; package 6a): the phone's
 * enhancement store, then Sing. Tests use a fake.
 */
interface PcStemSink {
    /** The song is in the phone's library now (an offer for anything else is declined). */
    suspend fun knows(songId: String): Boolean

    /** The `.part` a stem's pieces are written to; its length is the offset a resumed request asks from. */
    fun part(songId: String, formId: String): File

    /**
     * The stem is whole in [part]: store it as the song's vocals and offer it to Sing. Null when kept, else why it
     * wasn't (the reason reaches the PC's log through LIB_STEM_END).
     */
    suspend fun store(songId: String, formId: String, rate: Int, frames: Long, part: File): String?
}

/** Where the sync gets the library from ([AppPcLibrarySource]; tests use a fake). */
interface PcLibrarySource {
    suspend fun listing(): PcListing
    /** [formId]'s file on the phone, or null when it isn't all here (never a download). */
    suspend fun audio(song: Song, formId: String): PcAudioFile?
    /** The song's cover, a square 512 px JPEG, or null. */
    suspend fun art(song: Song): ByteArray?
    /** The lyrics on the phone (no lyric service asked), or null with none. */
    suspend fun lyrics(song: Song): PcLyrics?
    /** The sound settings as LIB_SOUND's JSON ([PcSoundJson]). */
    fun soundJson(): String
    /** The same, each time they change. */
    fun soundChanges(): Flow<String>
}

// ---------------------------------------------------------------------------- The lyrics plan's hook (package 9)

/**
 * What the PC should time for a song (LIB_LYRICS' second half): package 9 ("Phone lyrics plan and intake") supplies it
 * through [PcLibrarySync.lyricsPlanner]. [lyricsHash] is the hash the PC keeps and echoes (that of the enhancement's
 * source); [wants] BridgeLibraryProtocol.WANTS_*; [pieces] the exact plan `alignOnPc` would send.
 */
class PcLyricsPlan(
    val lyricsHash: String,
    val language: String,
    val wants: Int,
    val planHash: Int,
    val pieces: List<BridgeLibraryProtocol.PlanPiece>,
)

fun interface PcLyricsPlanner {
    /**
     * The plan for [song] with [lyrics] as shown, or null: nothing to time ("wants" 0, the display hash kept). Null too
     * when the PC won't hold the song's audio ([pcHoldsAudio] false): its answer couldn't be used for anything there,
     * so no plan is kept for it.
     */
    suspend fun plan(song: Song, lyrics: PcLyrics, pcHoldsAudio: Boolean): PcLyricsPlan?

    companion object {
        /** No plan yet: LIB_LYRICS carries the display lyrics with wants 0. */
        val NONE = PcLyricsPlanner { _, _, _ -> null }
    }
}

// ---------------------------------------------------------------------------- Manifest and diff

/** The to-do of a run, worked out from the library listed and what the PC holds. Pure. */
object PcSyncPlan {
    const val STEP_DETAILS = 1
    const val STEP_FILE = 2
    const val STEP_COVER = 4
    const val STEP_LYRICS = 8
    /** Steps that go over the cable only. */
    const val CABLE_STEPS = STEP_FILE or STEP_COVER

    const val SCOPE_ALL = BridgeLibraryProtocol.SCOPE_LIKED or BridgeLibraryProtocol.SCOPE_PLAYLISTS or
        BridgeLibraryProtocol.SCOPE_DOWNLOADS or BridgeLibraryProtocol.SCOPE_LOCAL

    class Result(val todo: List<PcSyncItem>, val removals: List<String>)

    /** The list kinds a run's [scope] bits take in. */
    fun kinds(scope: Int): Set<Int> = buildSet {
        if (scope and BridgeLibraryProtocol.SCOPE_LIKED != 0) add(BridgeLibraryProtocol.LIST_LIKED)
        if (scope and BridgeLibraryProtocol.SCOPE_PLAYLISTS != 0) add(BridgeLibraryProtocol.LIST_PLAYLIST)
        if (scope and BridgeLibraryProtocol.SCOPE_DOWNLOADS != 0) add(BridgeLibraryProtocol.LIST_DOWNLOADS)
        if (scope and BridgeLibraryProtocol.SCOPE_LOCAL != 0) add(BridgeLibraryProtocol.LIST_LOCAL)
    }

    /**
     * The songs in [scope], downloads and local files first (then the rest in the lists' order), each with what it
     * needs against [have] (the PC's inventory by song id): its details where they changed, its file where the PC
     * lacks the form (or holds other bytes) and the audio is on the phone, its cover where the PC has none, its lyrics
     * where they changed. Removals: what the PC holds that is in no list at all (only when every list could be had).
     */
    fun plan(listing: PcListing, have: Map<String, BridgeLibraryProtocol.HaveEntry>, record: PcLibraryRecord, scope: Int): Result {
        val kinds = kinds(scope)
        val first = LinkedHashSet<String>()
        val rest = LinkedHashSet<String>()
        for (l in listing.lists) {
            if (l.kind !in kinds) continue
            val ids = l.songIds ?: continue
            if (l.kind == BridgeLibraryProtocol.LIST_DOWNLOADS || l.kind == BridgeLibraryProtocol.LIST_LOCAL) first.addAll(ids) else rest.addAll(ids)
        }
        // A file of the phone's own in another list goes first too.
        for (id in rest) if (listing.songs[id]?.song?.isLocal == true) first.add(id)
        val ordered = first + rest.filter { it !in first }
        // The forms the PC holds at all (whole, or held but not playable where it is: either way the file isn't sent
        // again), whichever song they came with.
        val held = HashMap<String, BridgeLibraryProtocol.HaveEntry>()
        for (h in have.values) if (holdsFile(h.flags) && h.formId.isNotEmpty()) held.putIfAbsent(h.formId, h)
        val todo = ArrayList<PcSyncItem>()
        for (id in ordered) {
            val s = listing.songs[id] ?: continue
            val h = have[id]
            var steps = 0
            if (h == null || h.detailsRevision != s.details.detailsRevision || h.formId != s.formId) steps = steps or STEP_DETAILS
            if (s.onPhone && s.formId !in record.cantDecode && needsFile(s, held[s.formId], record)) steps = steps or STEP_FILE
            if (s.hasArt && (h == null || h.flags and BridgeLibraryProtocol.HAVE_COVER == 0)) steps = steps or STEP_COVER
            if (s.lyricsHash.isNotEmpty()) {
                val sent = record.lyricsSent[id]?.takeIf { it.display == s.lyricsHash }
                val field = sent?.field ?: s.lyricsHash
                if (h == null || h.flags and BridgeLibraryProtocol.HAVE_LYRICS == 0 || h.lyricsHash != field) steps = steps or STEP_LYRICS
            }
            if (steps != 0) todo += PcSyncItem(id, s.formId, s.details.title, steps, if (steps and STEP_FILE != 0) s.size else 0)
        }
        // Removals: what the PC holds that is in no list at all — only when every list could be had, none of the kinds
        // that had songs last time came back empty, and the library doesn't look unloaded.
        val union = LinkedHashSet<String>()
        for (l in listing.lists) if (l.kind in kinds) l.songIds?.let(union::addAll)
        val nowKinds = HashMap<Int, Int>()
        for (l in listing.lists) if (l.kind in kinds) nowKinds[l.kind] = (nowKinds[l.kind] ?: 0) + (l.songIds?.size ?: 0)
        val emptied = record.lastKinds.any { (kind, n) -> n > 0 && (nowKinds[kind] ?: 0) == 0 }
        val removable = listing.complete && !emptied && !(union.isEmpty() && have.isNotEmpty())
        val removals = if (!removable) emptyList() else have.keys.filter { it !in union }
        return Result(todo, removals)
    }

    /** The PC holds the file: whole ([BridgeLibraryProtocol.HAVE_AUDIO]) or held but not playable where it is. */
    fun holdsFile(flags: Int): Boolean = flags and (BridgeLibraryProtocol.HAVE_AUDIO or BridgeLibraryProtocol.HAVE_HELD_NOT_PLAYABLE) != 0

    /** The PC lacks [s]'s form, or holds other bytes than the phone hashed last. */
    private fun needsFile(s: PcSong, held: BridgeLibraryProtocol.HaveEntry?, record: PcLibraryRecord): Boolean {
        if (held == null) return true
        val mine = record.shas[s.formId] ?: return false
        return !mine.sha256.equals(hex(held.sha256), ignoreCase = true)
    }

    /**
     * LIB_SONG's details revision: a stable hash of everything else LIB_SONG carries (so a change to any of it sends
     * it again), never 0.
     */
    fun detailsRevision(s: BridgeLibraryProtocol.Song): Long {
        val zero = BridgeLibraryProtocol.Song(s.songId, s.formId, 0, s.title, s.artists, s.album, s.albumId, s.durationMs, s.flags, s.lufs, s.peakDb, s.loudnessSource)
        val crc = CRC32().apply { update(BridgeLibraryProtocol.libSong(zero)) }.value
        return if (crc == 0L) 1L else crc
    }

    /** [s] with its [detailsRevision] filled in. */
    fun withRevision(s: BridgeLibraryProtocol.Song): BridgeLibraryProtocol.Song =
        BridgeLibraryProtocol.Song(s.songId, s.formId, detailsRevision(s), s.title, s.artists, s.album, s.albumId, s.durationMs, s.flags, s.lufs, s.peakDb, s.loudnessSource)

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

/** A file's kind from its first bytes: MIME type and extension, or null when it can't be told. */
object PcAudioKind {
    fun sniff(head: ByteArray): Pair<String, String>? {
        fun at(i: Int) = if (i < head.size) head[i].toInt() and 0xFF else -1
        fun text(i: Int, s: String) = s.indices.all { at(i + it) == s[it].code }
        return when {
            at(0) == 0x1A && at(1) == 0x45 && at(2) == 0xDF && at(3) == 0xA3 -> "audio/webm" to "webm"
            text(4, "ftyp") -> "audio/mp4" to "m4a"
            text(0, "fLaC") -> "audio/flac" to "flac"
            text(0, "OggS") -> "audio/ogg" to "ogg"
            text(0, "ID3") -> "audio/mpeg" to "mp3"
            text(0, "RIFF") && text(8, "WAVE") -> "audio/wav" to "wav"
            text(0, "FORM") -> "audio/aiff" to "aiff"
            at(0) == 0xFF && at(1) >= 0 && at(1) and 0xF6 == 0xF0 -> "audio/aac" to "aac"
            at(0) == 0xFF && at(1) >= 0 && at(1) and 0xE0 == 0xE0 -> "audio/mpeg" to "mp3"
            else -> null
        }
    }

    /**
     * LIB_FILE's energy envelope, exactly as the PC's `DecodeProbe.Envelope` works it out: per 10 ms window of
     * rate / 100 frames, the mean of x² over every sample of every channel (x in −1..1), at most [windows] whole windows,
     * from the first [count] interleaved samples of [pcm].
     */
    fun envelope(pcm: FloatArray, count: Int, channels: Int, rate: Int, windows: Int = 100): FloatArray {
        val w = rate / 100
        if (channels <= 0 || w <= 0) return FloatArray(0)
        val n = minOf(windows, count / channels / w).coerceAtLeast(0)
        val len = w * channels
        return FloatArray(n) { k ->
            var sum = 0.0
            val from = k * len
            for (i in from until from + len) sum += pcm[i].toDouble() * pcm[i]
            (sum / len).toFloat()
        }
    }

    /**
     * Whether the form is lossless (FLAC, WAV, AIFF/ALAC): the PC's decode probe places it at offset 0 without
     * correlating, so LIB_FILE needs no energy envelope for it. An ALAC file is an MP4 (`m4a`), which the header can't
     * tell from AAC: those keep the lossy envelope (correct, just not skipped).
     */
    fun isLosslessExtension(extension: String): Boolean = extension.lowercase() in setOf("flac", "wav", "aiff", "aif")

    /** An extension for a MIME type the file's bytes didn't tell. */
    fun extensionOf(mime: String): String = when (mime.lowercase()) {
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/mpeg" -> "mp3"
        "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/aac" -> "m4a"
        "audio/ogg", "audio/opus" -> "ogg"
        "audio/webm" -> "webm"
        "audio/wav", "audio/x-wav" -> "wav"
        else -> "bin"
    }
}

// ---------------------------------------------------------------------------- The PC's inventory

/** What the PC holds ([PcInventory]), from its LIB_HAVE pages and the files it stored since. Any thread. */
class PcLibraryInventory : PcInventory {
    @Volatile private var id: String? = null
    @Volatile private var rev: Long = -1
    @Volatile private var held: Set<String> = emptySet()
    @Volatile private var withStems: Set<String> = emptySet()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    override val libraryId: String? get() = id
    override val revision: Long get() = rev
    override fun hasForm(formId: String): Boolean = formId !in missing && formId in held
    override fun stems(formId: String): Boolean = formId in withStems
    override fun markMissing(formId: String) { missing.add(formId) }

    /** The PC's library is [libraryId] (LIBRARY): another one empties what was known. */
    fun libraryIs(libraryId: String) {
        if (libraryId == id) return
        clear()
        id = libraryId
    }

    /**
     * The whole inventory at [revision], as the LIB_HAVE pages gave it. [hasForm] counts only whole forms
     * ([BridgeLibraryProtocol.HAVE_AUDIO]): a form held but not playable where it is can't be copied by a render stream.
     */
    fun replace(revision: Long, entries: Collection<BridgeLibraryProtocol.HaveEntry>) {
        held = entries.filter { it.audioComplete && it.formId.isNotEmpty() }.mapTo(HashSet()) { it.formId }
        withStems = entries.filter { it.flags and BridgeLibraryProtocol.HAVE_STEMS != 0 && it.formId.isNotEmpty() }.mapTo(HashSet()) { it.formId }
        // What was stored since stays held until the next pages say: they may be older than the file that just came in.
        rev = revision
    }

    /** Whether any whole form is held (render streams need one to be worth opening). */
    fun anyHeld(): Boolean = held.isNotEmpty()

    /** The forms the PC holds whole (bit 0): what it can play and a render stream can copy. */
    fun playableForms(): Set<String> = held

    /** No PC now (the session ended): nothing is known until one says. */
    fun clear() {
        id = null
        rev = -1
        held = emptySet()
        withStems = emptySet()
        missing.clear()
    }
}

/**
 * Whether render mode may be on by itself: the PC has a library and holds at least one whole form. Nothing synced means
 * nothing to copy, so the players stream their audio as before.
 */
fun renderable(inv: PcInventory?): Boolean =
    inv != null && inv.libraryId != null && inv is PcLibraryInventory && inv.anyHeld()

/**
 * LIB_FILE's energy envelope: empty for a lossless form (the PC places every lossless form at offset 0 without
 * correlating, so it needs none), the decoded first second for a lossy one.
 */
fun pcEnergyFor(extension: String, decode: () -> FloatArray): FloatArray =
    if (PcAudioKind.isLosslessExtension(extension)) FloatArray(0) else decode()

/**
 * A [PcAudioFile] whose bytes are read at an offset through [read] (a download or a wholly cached song, read straight
 * from ExoPlayer's cache): no scratch copy is made, so [close] has nothing to remove.
 */
class CachedPcAudio(
    override val size: Long,
    override val mime: String,
    override val extension: String,
    override val durationMs: Long,
    private val read: (Long) -> InputStream,
    private val energyNow: () -> FloatArray,
) : PcAudioFile {
    override fun energy(): FloatArray = energyNow()
    override fun open(offset: Long): InputStream = read(offset)
    override fun close() = Unit
}

// ---------------------------------------------------------------------------- The run

/** Where the sync is (LIB_STATUS's, plus what the Settings card needs). */
data class PcSyncStatus(
    /** BridgeLibraryProtocol.SYNC_*. */
    val state: Int = BridgeLibraryProtocol.SYNC_IDLE,
    val songsDone: Long = 0,
    val songsToDo: Long = 0,
    val failed: Long = 0,
    val bytesDone: Long = 0,
    val bytesToDo: Long = 0,
    /** The song being sent ("" with none). */
    val song: String = "",
    /** [PcLibrarySync.STEP_LISTING]… ("" with none). */
    val step: String = "",
    /** 0–1 within the song's file. */
    val progress: Float = 0f,
    /** A PC with a library has connected at some time: the card shows. */
    val known: Boolean = false,
    /** One is connected now. */
    val connected: Boolean = false,
    /** Its library is full. */
    val diskFull: Boolean = false,
    /** A run is under way (also paused or waiting): Pause/Resume/Cancel apply. */
    val running: Boolean = false,
    val paused: Boolean = false,
    /** How fast the file transfer is going now, in bytes per second over the last few seconds; 0 when not sending. */
    val bytesPerSecond: Long = 0,
)

/**
 * How fast a transfer is going, from the bytes it has written: the change over the last [windowMs] (about 3 s), in bytes
 * per second. A sample is kept at most every [SAMPLE_MS] and the oldest fall out of the window, so a transfer that stalls
 * falls back to 0; [sending] false (paused, waiting, done) is 0 at once. Any thread.
 */
class PcTransferRate(private val windowMs: Long = RATE_WINDOW_MS) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    /** [bytes] written by [nowMs]; [sending] false gives 0 and forgets what was seen. 0 while too little time has passed. */
    @Synchronized
    fun rate(nowMs: Long, bytes: Long, sending: Boolean): Long {
        if (!sending) {
            samples.clear()
            return 0
        }
        val last = samples.lastOrNull()
        if (last == null || nowMs - last.first >= SAMPLE_MS) samples.addLast(nowMs to bytes)
        if (samples.size > MAX_SAMPLES) samples.removeFirst()
        // Keep one sample at or before the window's start: the rate is over that one and now.
        val from = nowMs - windowMs
        while (samples.size >= 2 && samples[1].first <= from) samples.removeFirst()
        val first = samples.first()
        val elapsed = nowMs - first.first
        if (elapsed < MIN_MS) return 0
        return ((bytes - first.second) * 1000L / elapsed).coerceAtLeast(0)
    }

    companion object {
        /** The span the rate is smoothed over. */
        const val RATE_WINDOW_MS = 3_000L
        /** The least time between two samples. */
        private const val SAMPLE_MS = 100L
        /** Below this, the rate is noise: say nothing yet. */
        private const val MIN_MS = 500L
        private const val MAX_SAMPLES = 64
    }
}

/**
 * The sync: one per app ([forApp]); its state per PC library in [store]. The PC's messages come in by [onPcMessage]
 * (the link's reader thread); the listener's and the PC's controls by [startSync], [pause], [resume], [cancel] (any
 * thread). Everything else runs on one coroutine thread of its own, reading files on [io].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PcLibrarySync(
    private val link: SyncLink,
    private val source: PcLibrarySource,
    private val store: PcLibraryStore,
    private val scope: CoroutineScope,
    private val timing: Timing = Timing(),
    private val log: (String) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Where the PC's separated vocals go; null: none are taken. */
    private val stems: PcStemSink? = null,
) {
    /** How long it waits for the PC, how often LIB_STATUS goes, how it paces itself on Bluetooth. */
    class Timing(
        val replyMs: Long = 30_000,
        /** After a file's last piece: the PC hashes it and test-decodes it. */
        val doneMs: Long = 120_000,
        /** LIB_STATUS at most 4 a second. */
        val statusEveryMs: Long = 250,
        /** Between two messages over Bluetooth, so the music's audio keeps its room. */
        val bluetoothPaceMs: Long = 20,
        /** The cursor is saved at most this often while songs go (and at every stop). */
        val saveEveryMs: Long = 2_000,
    )

    private val main = Dispatchers.Default.limitedParallelism(1)

    // Touched only on [main].
    private var file = PcLibraryFile()
    private var record: PcLibraryRecord? = null
    private var session: SyncSession? = null
    private var runJob: Job? = null
    private var inventoryJob: Job? = null
    private var listing: PcListing? = null
    private var stateCode = BridgeLibraryProtocol.SYNC_IDLE
    private var song = ""
    private var step = ""
    private var lastRun: PcSyncRun? = null
    private var lastSavedAt = 0L
    /** When the run under way started (a resume restarts the clock): the end log's MB/s. */
    private var runStartedAt = 0L
    /** The session the light check was considered for, and the one a run finished in. */
    private var checkedSerial = -1L
    private var doneSerial = -1L
    private var lastSound: String? = null

    /** The file transfer under way: how far it has got, and its size (the writer's thread sets the offset). */
    private val liveOffset = AtomicLong(0)
    private val liveSize = AtomicLong(0)

    // Files whose DONE hasn't come yet: the PC checks each beside its receiver, so the next LIB_FILE doesn't wait for it.
    // Touched only on [main].
    private var pendingDones = 0
    private var pendingIdle: CompletableDeferred<Unit>? = null
    /** A DONE said the PC's library is full: no more files go until the run pauses. */
    @Volatile private var deferredDiskFull = false
    /**
     * Every transfer this run sent, by id, until its DONE is taken: a check can answer after the run has finished (the
     * receiver checks beside the stream), and that answer still belongs to the run's figures ([onDoneAnswer]). Cleared
     * when a new run starts, so an answer for an older run is never counted into the new one.
     */
    private val sentItems = HashMap<Int, PcSyncItem>()

    /** The stem coming now (one at a time), and the offers waiting behind it. Touched only on [main]. */
    private var stem: StemDownload? = null
    private val stemQueue = ArrayDeque<StemDownload>()

    /** A stem the PC offered: whose, at what rate and length, where its pieces go, and how many are written. */
    private class StemDownload(
        val offer: Long, val songId: String, val formId: String, val rate: Int, val frames: Long, val bytes: Long,
        val part: File, var written: Long,
    )

    private val loaded = CompletableDeferred<Unit>()
    private val started = AtomicBoolean(false)
    private val haveWaiting = ConcurrentHashMap<Long, CompletableDeferred<BridgeLibraryProtocol.LibHave>>()
    private val ackWaiting = ConcurrentHashMap<Int, CompletableDeferred<BridgeLibraryProtocol.LibFileAck>>()
    // DONE answers are taken by [onDoneAnswer] through [sentItems], end of run or not.
    private val requests = AtomicLong(0)
    private val transfers = AtomicInteger(0)
    private val pokes = Channel<Unit>(Channel.CONFLATED)

    private val _inventory = PcLibraryInventory()
    /** What the connected PC holds (package 10 reads it). */
    val inventory: PcInventory get() = _inventory

    private val _status = MutableStateFlow(PcSyncStatus())
    /** Where the sync is, for the Settings card (updated with LIB_STATUS, at most 4 a second). */
    val status: StateFlow<PcSyncStatus> = _status.asStateFlow()

    /** How fast the file transfer is going (bytes written over the last few seconds). */
    private val transferRate = PcTransferRate()

    private val _library = MutableStateFlow<BridgeLibraryProtocol.Library?>(null)
    /** The connected PC's library as its last LIBRARY said (results waiting, disk), null while none is connected. */
    val library: StateFlow<BridgeLibraryProtocol.Library?> = _library.asStateFlow()

    private val _deliveryPaused = MutableStateFlow(false)
    /**
     * The PC paused the delivery of timed lyrics and vocals (LIB_CONTROL 5) or resumed it (6). While paused the results'
     * intake asks for nothing more; a result already in flight is still taken.
     */
    val deliveryPaused: StateFlow<Boolean> = _deliveryPaused.asStateFlow()

    /** The lyrics plan for LIB_LYRICS (package 9 sets it); without one, the display lyrics go with wants 0. */
    @Volatile var lyricsPlanner: PcLyricsPlanner = PcLyricsPlanner.NONE

    /**
     * Lets the plans the phone kept for the PC's answers go when they're too old to be answered (package 9's store);
     * called at the start of every run. Its own storage's work, so it may take a moment.
     */
    @Volatile var prunePlans: () -> Unit = {}

    /**
     * The PC couldn't decode a form's file as it is (LIB_FILE_DONE 2): it's noted ([PcLibraryRecord.cantDecode]) and
     * skipped. This hears it, for the FLAC fallback to come (the phone's decoder sends it again as FLAC).
     */
    @Volatile var onCantDecode: (PcSyncItem) -> Unit = {}

    init {
        scope.launch(main) {
            file = runCatching { withContext(io) { store.load() } }.getOrElse { PcLibraryFile() }
            record = file.lastLibraryId?.let { file.libraries[it] }
            stateCode = restingState()
            loaded.complete(Unit)
            publish()
        }
    }

    /** Starts following the link (once): its sessions, the sound settings, and LIB_STATUS. */
    fun start() {
        if (started.getAndSet(true)) return
        scope.launch(main) {
            loaded.await()
            launch { link.session.collect { onSession(it) } }
            launch { source.soundChanges().distinctUntilChanged().collect { sendSound(it, force = false) } }
            launch {
                for (x in pokes) {
                    sendStatus()
                    delay(timing.statusEveryMs)
                }
            }
        }
    }

    // ------------------------------------------------------------------ controls

    /** Start a run over [scope] (BridgeLibraryProtocol.SCOPE_* bits): the plan is made anew. Any thread. */
    fun startSync(scope: Int = PcSyncPlan.SCOPE_ALL) {
        this.scope.launch(main) { loaded.await(); begin(if (scope and PcSyncPlan.SCOPE_ALL == 0) PcSyncPlan.SCOPE_ALL else scope) }
    }

    /** Pause: the piece being sent finishes, then nothing more until [resume]. Any thread. */
    fun pause() {
        scope.launch(main) { loaded.await(); pauseNow(diskFull = false) }
    }

    /** Go on from where the run stopped. Any thread. */
    fun resume() {
        scope.launch(main) {
            loaded.await()
            val run = record?.run ?: return@launch
            // A paused run's count is from before: forms the PC has since repaired (or still can't take) aren't a
            // failure of the run now, so only what this run tried and the PC refused is counted.
            record = record?.let { r -> r.copy(cantDecode = r.cantDecode - _inventory.playableForms()) }
            editRun { forgetStaleFailures(run.copy(paused = false, diskFull = false)) }
            save(now = true)
            launchRun()
        }
    }

    /** Drop the plan (the PC keeps the files it completed). Any thread. */
    fun cancel() {
        scope.launch(main) {
            loaded.await()
            stopRun()
            val r = record ?: return@launch
            record = r.copy(run = null)
            lastRun = null
            song = ""; step = ""
            stateCode = restingState()
            save(now = true)
            publish()
        }
    }

    // ------------------------------------------------------------------ the PC's messages

    /** A library message from the PC ([BridgeLink.on]'s handler), on the link's reader thread. */
    fun onPcMessage(type: Int, p: ByteBuffer) {
        try {
            when (type) {
                BridgeLibraryProtocol.LIBRARY -> {
                    val l = BridgeLibraryProtocol.readLibrary(p)
                    scope.launch(main) { loaded.await(); onLibrary(l) }
                }
                BridgeLibraryProtocol.LIB_CONTROL -> {
                    val c = BridgeLibraryProtocol.readLibControl(p)
                    when (c.control) {
                        BridgeLibraryProtocol.CONTROL_START -> startSync(c.scope)
                        BridgeLibraryProtocol.CONTROL_PAUSE -> pause()
                        BridgeLibraryProtocol.CONTROL_RESUME -> resume()
                        BridgeLibraryProtocol.CONTROL_CANCEL -> cancel()
                        BridgeLibraryProtocol.CONTROL_PAUSE_DELIVERY -> _deliveryPaused.value = true
                        BridgeLibraryProtocol.CONTROL_RESUME_DELIVERY -> _deliveryPaused.value = false
                    }
                }
                BridgeLibraryProtocol.LIB_STEM_OFFER -> {
                    val o = BridgeLibraryProtocol.readStemOffer(p)
                    scope.launch(main) { loaded.await(); onStemOffer(o) }
                }
                BridgeLibraryProtocol.LIB_STEM_DATA -> {
                    val d = BridgeLibraryProtocol.readStemData(p)
                    scope.launch(main) { loaded.await(); onStemData(d) }
                }
                BridgeLibraryProtocol.LIB_HAVE -> {
                    val h = BridgeLibraryProtocol.readLibHave(p)
                    haveWaiting[h.request]?.complete(h)
                }
                BridgeLibraryProtocol.LIB_FILE_ACK -> {
                    val a = BridgeLibraryProtocol.readLibFileAck(p)
                    ackWaiting[a.transfer]?.complete(a)
                }
                BridgeLibraryProtocol.LIB_FILE_DONE -> {
                    val d = BridgeLibraryProtocol.readLibFileDone(p)
                    // Always on [main]: it may come after the run's own end, and is still its figures' ([onDoneAnswer]).
                    scope.launch(main) { loaded.await(); onDoneAnswer(d) }
                }
            }
        } catch (e: Exception) {
            log("the PC's library message 0x${type.toString(16)} couldn't be read: ${e.message}")
        }
    }

    private suspend fun onSession(s: SyncSession?) {
        val was = session
        session = s
        if (was != null && s?.serial != was.serial) {
            // That session's gone: what the PC holds is unknown until it says again, and a run waits for the next.
            _library.value = null
            lastSound = null
            _deliveryPaused.value = false
            stem = null
            stemQueue.clear()
            _inventory.clear()
            inventoryJob?.cancel()
            failWaiting()
            if (runJob?.isActive == true) {
                stopRun()
                stateCode = BridgeLibraryProtocol.SYNC_WAITING_CABLE
            }
        }
        publish()
    }

    private suspend fun onLibrary(l: BridgeLibraryProtocol.Library) {
        val s = session ?: link.session.value?.also { onSession(it) } ?: return
        if (record?.libraryId != l.libraryId) {
            stopRun()
            // The known forms (hashes, can't-decode) live beside the state: a reset or a model change still finds them.
            record = store.withKnown(file.libraries[l.libraryId] ?: PcLibraryRecord(l.libraryId))
            listing = null
            lastRun = null
            stateCode = restingState()
        }
        _inventory.libraryIs(l.libraryId)
        _library.value = l
        if (file.lastLibraryId != l.libraryId) {
            file = file.copy(lastLibraryId = l.libraryId)
            save(now = true)
        }
        var r = record!!
        // A run that finished in this session: the PC's revision now includes what it sent.
        if (r.run == null && doneSerial == s.serial && r.lastRevision != l.inventoryRevision) {
            r = r.copy(lastRevision = l.inventoryRevision)
            record = r
            save(now = true)
        }
        if (_inventory.revision != l.inventoryRevision && runJob?.isActive != true && inventoryJob?.isActive != true) {
            inventoryJob = scope.launch(main) { runCatching { fetchInventory(s) } }
        }
        val run = r.run
        when {
            l.state == BridgeLibraryProtocol.LIBRARY_DISK_FULL -> if (run != null && !run.paused) pauseNow(diskFull = true)
            run != null && !run.paused && runJob?.isActive != true &&
                (s.wired || run.phase != PcSyncRun.PHASE_SEND || run.todo.any { it.steps and PcSyncPlan.CABLE_STEPS.inv() != 0 }) -> launchRun()
            run == null && r.synced && s.wired && checkedSerial != s.serial && l.inventoryRevision != r.lastRevision -> {
                // The light check: something changed on the PC since the last run; only differences go.
                checkedSerial = s.serial
                log("library ${l.libraryId}: revision ${l.inventoryRevision} (was ${r.lastRevision}), a light check")
                begin(PcSyncPlan.SCOPE_ALL)
            }
        }
        if (s.serial != checkedSerial) checkedSerial = s.serial
        // The PC shows where the sync is from the start.
        if (lastSound == null) sendSound(source.soundJson(), force = true)
        publish()
    }

    // ------------------------------------------------------------------ the PC's separated vocals (LIB_STEM_*)

    /**
     * LIB_STEM_OFFER: a set of vocals the PC holds. Accepted as the PC's word: it only offers over the cable, and its
     * songs table is the phone's library, so a manifest that is stale (a paused or partial listing, a cold start) must
     * not turn an offer away; a song the phone can't load yet simply keeps its stem waiting. Only a phone with nowhere to
     * keep vocals declines (LIB_STEM_END 1, with the reason). The offers wait in turn, one stem streamed at a time; a
     * kept `.part` says where to resume.
     */
    private suspend fun onStemOffer(o: BridgeLibraryProtocol.StemOffer) {
        // The PC offers right after its welcome, which can be a few milliseconds before this side's session flow has
        // caught up: wait for it rather than dropping the offer on the floor.
        val s = session ?: withTimeoutOrNull(3000) { link.session.first { it != null } } ?: return
        val sink = stems
        if (sink == null) return declineStem(s, o.offer.toInt(), "nothing keeps vocals here", o.songId)
        if (!runCatching { sink.knows(o.songId) }.getOrDefault(false))
            log("library stems: ${o.songId} isn't in the listing now: taking the PC's word for it")
        if (o.bytes <= 0 || o.frames <= 0 || o.rate <= 0)
            return declineStem(s, o.offer.toInt(), "a stem of ${o.bytes} bytes at ${o.rate} Hz", o.songId)
        if (stem?.offer == o.offer || stemQueue.any { it.offer == o.offer }) return
        val part = sink.part(o.songId, o.formId)
        var written = if (part.isFile) part.length() else 0
        if (written > o.bytes) { part.delete(); written = 0 }
        stemQueue.addLast(StemDownload(o.offer, o.songId, o.formId, o.rate, o.frames, o.bytes, part, written))
        log("library stems: offered ${o.songId} (${o.bytes / 1_000_000.0} MB, ${if (written > 0) "resuming at $written" else "from the start"})")
        pumpStem(s)
    }

    /** Asks for the next stem waiting, from its kept part's length (0 first). */
    private suspend fun pumpStem(s: SyncSession) {
        if (stem != null) return
        val next = stemQueue.removeFirstOrNull() ?: return
        if (session?.serial != s.serial) { stemQueue.clear(); return }
        if (next.written >= next.bytes) return finishStem(s, next)
        // No cable check here: the PC only offers a stem over the cable, and its data comes back on the same session.
        // The phone's own notion of "wired" can lag the link the offer arrived on, and waiting on it left the stem
        // queued for ever.
        stem = next
        if (!link.send(BridgeLibraryProtocol.libStemRequest(next.offer.toInt(), next.written), s.serial)) stem = null
    }

    /** LIB_STEM_DATA: pieces in order into the kept `.part`; the last one stores it as the song's vocals. */
    private suspend fun onStemData(d: BridgeLibraryProtocol.StemData) {
        val st = stem ?: return
        if (st.offer != d.offer) return
        val s = session ?: return
        if (d.offset != st.written || st.written + d.bytes.size > st.bytes) {
            // Anything but the next offset would leave the file wrong: this stem stops, keeping what came in order.
            log("library stems: ${st.songId}: a piece at ${d.offset} where ${st.written} was due: stopped")
            stem = null
            runCatching { link.send(BridgeLibraryProtocol.libStemEnd(st.offer.toInt(), BridgeLibraryProtocol.STEM_CANCELLED, "a piece out of order"), s.serial) }
            return pumpStem(s)
        }
        try {
            // Written here, not on [io]: a second piece must find this one's bytes in place (and its offset), and the
            // suspend would let the next message in between the two.
            java.io.FileOutputStream(st.part, true).use { it.write(d.bytes) }
        } catch (e: IOException) {
            stem = null
            val noRoom = e.message?.contains("space", ignoreCase = true) == true || e.message?.contains("ENOSPC") == true
            log("library stems: ${st.songId} couldn't be written at ${st.written}: ${e.message}")
            runCatching {
                link.send(
                    BridgeLibraryProtocol.libStemEnd(
                        st.offer.toInt(), if (noRoom) BridgeLibraryProtocol.STEM_NO_ROOM else BridgeLibraryProtocol.STEM_CANCELLED,
                        if (noRoom) "no room on the phone" else "the write failed",
                    ),
                    s.serial,
                )
            }
            return pumpStem(s)
        }
        st.written += d.bytes.size
        if (st.written >= st.bytes) finishStem(s, st)
    }

    /** The stem is whole: stored as the song's vocals (and offered to Sing); the next offer goes then. */
    private suspend fun finishStem(s: SyncSession, st: StemDownload) {
        stem = null
        val sink = stems
        val why = when {
            sink == null -> "nothing keeps vocals here"
            session?.serial != s.serial -> "the session went"
            else -> withContext(io) { runCatching { sink.store(st.songId, st.formId, st.rate, st.frames, st.part) }.getOrElse { "the store failed: ${it.message}" } }
        }
        val kept = why == null
        log("library stems: ${st.songId} ${if (kept) "stored as its vocals" else "not kept: $why"}")
        if (!kept) st.part.delete()
        runCatching {
            link.send(
                BridgeLibraryProtocol.libStemEnd(
                    st.offer.toInt(), if (kept) BridgeLibraryProtocol.STEM_STORED else BridgeLibraryProtocol.STEM_CANCELLED,
                    if (kept) "stored" else why!!,
                ),
                s.serial,
            )
        }
        pumpStem(s)
    }

    private fun declineStem(s: SyncSession, offer: Int, why: String, songId: String) {
        log("library stems: declining $songId: $why")
        runCatching { link.send(BridgeLibraryProtocol.libStemEnd(offer, BridgeLibraryProtocol.STEM_CANCELLED, why), s.serial) }
    }

    // ------------------------------------------------------------------ running

    private suspend fun begin(scope: Int) {
        stopRun()
        deferredDiskFull = false
        // A new run's transfers; an answer to an older run's won't be counted into it. The pending count restarts too.
        sentItems.clear()
        pendingDones = 0
        pendingIdle = null
        val r = record ?: run {
            // No PC library known yet: nothing to sync with.
            stateCode = restingState()
            publish()
            return
        }
        // A form the PC can't take is skipped, not failed: its old answer doesn't count in this run.
        record = r.copy(cantDecode = r.cantDecode - _inventory.playableForms(), run = PcSyncRun(scope))
        listing = null
        lastRun = null
        save(now = true)
        wipe()
        launchRun()
    }

    private suspend fun pauseNow(diskFull: Boolean) {
        val run = record?.run ?: return
        stopRun()
        editRun { run.copy(paused = true, diskFull = diskFull || run.diskFull) }
        stateCode = BridgeLibraryProtocol.SYNC_PAUSED
        step = ""
        save(now = true)
        publish()
    }

    /**
     * A form the PC can't take (still noted, or now playable after its repair) is skipped rather than tried, so its old
     * failure isn't this run's: the count falls to what this run itself saw.
     */
    private fun forgetStaleFailures(run: PcSyncRun, cantDecode: Set<String> = record?.cantDecode.orEmpty()): PcSyncRun {
        val notAttempted = cantDecode + _inventory.playableForms()
        val forms = run.failedForms.filterNot { it in notAttempted }
        return if (forms.size == run.failedForms.size) run else run.copy(failedForms = forms, failed = forms.size.toLong())
    }

    /** Plans too old for the PC to answer go before a run (the store's own files). */
    private suspend fun wipe() {
        runCatching { withContext(io) { prunePlans() } }.onFailure { log("library sync: old lyrics plans weren't pruned: ${it.message}") }
    }

    private fun launchRun() {
        if (runJob?.isActive == true) return
        runStartedAt = nowMs()
        runJob = scope.launch(main) { runSync() }
    }

    private suspend fun stopRun() {
        val j = runJob ?: return
        runJob = null
        j.cancelAndJoin()
        liveOffset.set(0)
        liveSize.set(0)
    }

    /** Why a run stopped short. */
    private class Stop(val reason: Int, message: String) : Exception(message) {
        companion object {
            const val CABLE = 1
            const val LOST = 2
            const val DISK_FULL = 3
            const val NO_REPLY = 4
        }
    }

    private suspend fun runSync() {
        val s = session
        if (s == null || _library.value == null) {
            stateCode = BridgeLibraryProtocol.SYNC_WAITING_CABLE
            publish()
            return
        }
        try {
            sendSound(source.soundJson(), force = true)
            var run = record?.run ?: return
            if (run.phase == PcSyncRun.PHASE_LIST || listing == null) {
                setState(BridgeLibraryProtocol.SYNC_LISTING, STEP_LISTING)
                listing = withContext(io) { source.listing() }
                if (run.phase == PcSyncRun.PHASE_LIST) {
                    run = run.copy(phase = PcSyncRun.PHASE_COMPARE)
                    editRun { run }
                }
            }
            val listed = listing!!
            if (run.phase == PcSyncRun.PHASE_COMPARE) {
                setState(BridgeLibraryProtocol.SYNC_COMPARING, STEP_COMPARING)
                val have = fetchInventory(s) ?: throw Stop(Stop.NO_REPLY, "no LIB_HAVE")
                val r = record!!
                val plan = PcSyncPlan.plan(listed, have, r, run.scope)
                val kinds = HashMap<Int, Int>()
                for (l in listed.lists) if (l.kind in PcSyncPlan.kinds(run.scope)) kinds[l.kind] = (kinds[l.kind] ?: 0) + (l.songIds?.size ?: 0)
                record = r.copy(listsRevision = (r.listsRevision + 1) and 0xFFFF_FFFFL, lastKinds = kinds)
                sendLists(s, listed, record!!.listsRevision)
                if (plan.removals.isNotEmpty()) sendRemovals(s, plan.removals)
                run = run.copy(
                    phase = PcSyncRun.PHASE_SEND, todo = plan.todo, songsDone = 0, songsToDo = plan.todo.size.toLong(), failed = 0,
                    bytesDone = 0, bytesToDo = plan.todo.sumOf { if (it.steps and PcSyncPlan.STEP_FILE != 0) it.size else 0L }, transfer = null,
                )
                editRun { run }
                save(now = true)
                log("library sync: ${plan.todo.size} songs to send, ${plan.removals.size} removed")
            }
            sendAll(s, listed)
            // A pause stops sendAll partway: the run is waiting, not finished (finish() would mark it done and lose
            // the Resume button).
            if (record?.run?.paused == true) return
            // The last files' checks are still going: their DONEs count before the run is called done (a few checks,
            // not the whole run: the earlier ones went as each file was received).
            awaitPendingDones()
            if (deferredDiskFull) throw Stop(Stop.DISK_FULL, "the PC's library is full")
            finish(s)
        } catch (e: Stop) {
            song = ""
            step = ""
            when (e.reason) {
                Stop.DISK_FULL -> {
                    record?.run?.let { r -> editRun { r.copy(paused = true, diskFull = true) } }
                    stateCode = BridgeLibraryProtocol.SYNC_PAUSED
                }
                Stop.NO_REPLY -> stateCode = BridgeLibraryProtocol.SYNC_FAILED
                else -> stateCode = BridgeLibraryProtocol.SYNC_WAITING_CABLE
            }
            log("library sync stopped: ${e.message}")
            save(now = true)
            publish()
        } catch (e: CancellationException) {
            withContext(NonCancellable) { save(now = true) }
            throw e
        } catch (e: Exception) {
            log("library sync failed: ${e.javaClass.simpleName}: ${e.message}")
            stateCode = BridgeLibraryProtocol.SYNC_FAILED
            song = ""
            step = ""
            save(now = true)
            publish()
        }
    }

    private suspend fun finish(s: SyncSession) {
        val r = record ?: return
        val done = r.run
        lastRun = done
        // One line a run: songs, bytes and the average (listing, comparing and every check included).
        val ms = (nowMs() - runStartedAt).coerceAtLeast(1)
        val mb = (done?.bytesDone ?: 0) / 1e6
        log("library sync: ${done?.songsDone ?: 0} songs, ${"%.1f".format(mb)} MB in ${"%.1f".format(ms / 1000.0)} s: ${"%.1f".format(mb * 1000.0 / ms)} MB/s")
        record = r.copy(
            run = null, synced = true, lastDoneAt = nowMs(),
            lastRevision = _library.value?.inventoryRevision ?: r.lastRevision,
        )
        doneSerial = s.serial
        checkedSerial = s.serial
        stateCode = BridgeLibraryProtocol.SYNC_DONE
        song = ""
        step = ""
        save(now = true)
        publish()
        // The files it just stored may be placed now (whole, which a render stream can copy): the inventory is read
        // again rather than waiting for the next connection.
        inventoryJob = scope.launch(main) { runCatching { fetchInventory(s) } }
    }

    /** Sends the plan's songs in order; those left needing the cable keep their place, and the run waits for it. */
    private suspend fun sendAll(s: SyncSession, listed: PcListing) {
        val todo = ArrayList(record?.run?.todo.orEmpty())
        var i = 0
        while (i < todo.size) {
            ensureSession(s)
            if (record?.run?.paused == true) return
            if (deferredDiskFull) throw Stop(Stop.DISK_FULL, "the PC's library is full")
            val item = todo[i]
            val ps = listed.songs[item.songId]
            if (ps == null) {
                // Gone from the library meanwhile.
                todo.removeAt(i)
                editRun { r -> r.copy(todo = todo.toList(), songsToDo = (r.songsToDo - 1).coerceAtLeast(0), bytesToDo = (r.bytesToDo - item.size).coerceAtLeast(0)) }
                continue
            }
            song = item.title
            // This attempt is the one that counts: an earlier attempt's failure (a resumed run) goes now; a DONE that
            // arrives while this item goes is added after and stays.
            editRun { r -> val forms = r.failedForms - item.formId; r.copy(failedForms = forms, failed = forms.size.toLong()) }
            setState(BridgeLibraryProtocol.SYNC_SENDING, "")
            var steps = item.steps
            var failed = false
            if (steps and PcSyncPlan.STEP_DETAILS != 0) {
                setStep(STEP_DETAILS)
                send(s, BridgeLibraryProtocol.libSong(ps.details))
                steps = steps and PcSyncPlan.STEP_DETAILS.inv()
                pace(s)
            }
            val wired = session?.let { it.serial == s.serial && it.wired } == true
            if (steps and PcSyncPlan.STEP_FILE != 0 && wired) {
                setStep(STEP_AUDIO)
                if (sendFile(s, item, ps) == FILE_FAILED) failed = true
                steps = steps and PcSyncPlan.STEP_FILE.inv()
            }
            if (steps and PcSyncPlan.STEP_COVER != 0 && wired) {
                setStep(STEP_COVER)
                val jpeg = runCatching { withContext(io) { source.art(ps.song) } }.getOrNull()
                if (jpeg != null && jpeg.isNotEmpty()) send(s, BridgeLibraryProtocol.libArt(item.songId, jpeg))
                steps = steps and PcSyncPlan.STEP_COVER.inv()
            }
            if (steps and PcSyncPlan.STEP_LYRICS != 0) {
                setStep(STEP_LYRICS)
                sendLyrics(s, ps)
                steps = steps and PcSyncPlan.STEP_LYRICS.inv()
                pace(s)
            }
            // Only what this attempt was refused for counts (a form it already can't take is skipped). A failure the
            // PC's own answer added meanwhile stays: this attempt's start already cleared an older one.
            fun counts(r: PcSyncRun): PcSyncRun {
                val forms = if (failed) (r.failedForms + item.formId).distinct() else r.failedForms
                return r.copy(failedForms = forms, failed = forms.size.toLong())
            }
            if (steps == 0) {
                todo.removeAt(i)
                editRun { r -> counts(r).copy(todo = todo.toList(), songsDone = r.songsDone + 1) }
            } else {
                todo[i] = item.copy(steps = steps)
                editRun { r -> counts(r).copy(todo = todo.toList()) }
                i++
            }
            save(now = false)
        }
        if (todo.isNotEmpty()) throw Stop(Stop.CABLE, "${todo.size} songs wait for the cable")
    }

    /**
     * One song's file: LIB_FILE → ACK → the pieces. The DONE is NOT waited for: the PC checks the file beside its
     * receiver, so the next song's LIB_FILE goes at once ([onDoneAnswer] counts its answer by transfer id). Returns
     * [FILE_SENT] once the bytes are in (a DONE's failure is counted later), [FILE_FAILED] or [FILE_SKIPPED].
     */
    private suspend fun sendFile(s: SyncSession, item: PcSyncItem, ps: PcSong): Int {
        var counted = item.size
        val audio = withContext(io) { source.audio(ps.song, item.formId) }
        if (audio == null) {
            // No longer on the phone (a download removed meanwhile): nothing to send.
            editRun { r -> r.copy(bytesToDo = (r.bytesToDo - counted).coerceAtLeast(0)) }
            return FILE_SKIPPED
        }
        try {
            val size = audio.size
            if (size != counted) {
                val was = counted
                editRun { r -> r.copy(bytesToDo = (r.bytesToDo - was + size).coerceAtLeast(0)) }
                counted = size
            }
            // LIB_FILE carries the hash, so a form not seen before is hashed here (one read); the kept `shas` cache
            // spares the read on every later run.
            val known = record?.shas?.get(item.formId)?.takeIf { it.size == size }
            val sha = known?.sha256 ?: withContext(io) { sha256Hex(audio) }.also { hex ->
                record = record?.let { it.copy(shas = it.shas + (item.formId to PcFileSha(size, hex))) }
            }
            val t = record?.run?.transfer?.takeIf { it.formId == item.formId && it.songId == item.songId && it.sha256 == sha && it.size == size }
                ?: PcTransfer(transfers.incrementAndGet() and 0x7FFF_FFFF, item.songId, item.formId, size, sha)
            editRun { r -> r.copy(transfer = t) }
            save(now = true)
            val ackD = CompletableDeferred<BridgeLibraryProtocol.LibFileAck>()
            ackWaiting[t.id] = ackD
            // Registered before LIB_FILE goes, so an answer can't be seen before its transfer is known (it counts
            // even when it comes after the run's own end).
            sentItems[t.id] = item
            pendingDones++
            if (pendingDones == 1) pendingIdle = CompletableDeferred()
            try {
                // The first second's energy as the phone decodes it (the PC's offset check): computed off this
                // thread, and asked once more when the decoder failed the first time. Empty after that: the PC
                // then skips its offset check (the form stays unplaced, copied inline).
                var energy = withContext(io) { runCatching { audio.energy() }.getOrDefault(FloatArray(0)) }
                if (energy.isEmpty()) energy = withContext(io) { runCatching { audio.energy() }.getOrDefault(FloatArray(0)) }
                if (energy.isEmpty()) log("library sync: no energy envelope for ${item.formId}: the PC skips its offset check")
                send(s, BridgeLibraryProtocol.libFile(t.id, item.songId, item.formId, audio.mime, audio.extension, size, PcSyncPlan.unhex(sha), audio.durationMs, energy))
                val ack = withTimeoutOrNull(timing.replyMs) { ackD.await() } ?: throw Stop(Stop.NO_REPLY, "no LIB_FILE_ACK for ${item.songId}")
                when (ack.result) {
                    // No DONE comes for these: stop waiting for one.
                    BridgeLibraryProtocol.ACK_STORED_ALREADY -> { dropPending(t.id); fileDone(t); return FILE_SENT }
                    BridgeLibraryProtocol.ACK_NO_ROOM -> { dropPending(t.id); throw Stop(Stop.DISK_FULL, "the PC's library is full") }
                    BridgeLibraryProtocol.ACK_SEND -> Unit
                    else -> { dropPending(t.id); fileDone(t); return FILE_FAILED }
                }
                val from = ack.offset.coerceIn(0, size)
                liveSize.set(size)
                liveOffset.set(from)
                val upload = PcLibraryUpload(t.id, size, from, audio::open, onSent = { off, _ -> liveOffset.set(off); poke() })
                if (!link.addUpload(upload, s.serial)) throw Stop(Stop.LOST, "the session ended")
                try {
                    try {
                        upload.finished.await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("library sync: ${item.songId}'s file couldn't be read: ${e.message}")
                        dropPending(t.id)
                        fileDone(t)
                        return FILE_FAILED
                    }
                    // The pieces are all in: go on with the next song; this one's DONE is taken when it comes.
                    fileDone(t)
                    return FILE_SENT
                } finally {
                    link.dropUpload(upload)
                    upload.stop()
                }
            } catch (e: Throwable) {
                // The transfer didn't get its pieces (the session went, a refuse, a pause): no answer will come.
                dropPending(t.id)
                throw e
            } finally {
                ackWaiting.remove(t.id)
            }
        } finally {
            // Closed here, not off on [io]: for a cached form it is nothing, for a file it is a quick close, and the
            // next song's LIB_FILE must not wait on another dispatcher hop.
            runCatching { audio.close() }
        }
    }

    /**
     * Every LIB_FILE_DONE this run's transfer is answered with (on [main], one path only): stored is nothing more to
     * say; the others are counted into the figures the card shows, with the cache/plan updated as before. It may come
     * long after the run has finished — [sentItems] keeps the transfer that long.
     */
    private fun onDoneAnswer(done: BridgeLibraryProtocol.LibFileDone) {
        val item = sentItems.remove(done.transfer) ?: return // not this run's (an older run, whose figures are settled)
        pendingDones = (pendingDones - 1).coerceAtLeast(0)
        if (pendingDones == 0) pendingIdle?.complete(Unit)
        onDone(done, item)
    }

    /** The transfer will get no DONE (stored already, refused, or its pieces never went): stop waiting for one. */
    private fun dropPending(id: Int) {
        if (sentItems.remove(id) == null) return
        pendingDones = (pendingDones - 1).coerceAtLeast(0)
        if (pendingDones == 0) pendingIdle?.complete(Unit)
    }

    private fun onDone(done: BridgeLibraryProtocol.LibFileDone, item: PcSyncItem) {
        when (done.result) {
            BridgeLibraryProtocol.DONE_STORED -> Unit
            BridgeLibraryProtocol.DONE_SHA_MISMATCH -> {
                record = record?.let { it.copy(shas = it.shas - item.formId) }
                countFailure(item)
            }
            BridgeLibraryProtocol.DONE_CANT_DECODE -> {
                record = record?.let { it.copy(cantDecode = it.cantDecode + item.formId) }
                log("library sync: the PC can't decode ${item.formId}")
                runCatching { onCantDecode(item) }
                countFailure(item)
            }
            BridgeLibraryProtocol.DONE_NO_ROOM -> {
                deferredDiskFull = true
                countFailure(item)
            }
            else -> countFailure(item)
        }
    }

    /**
     * One more failed form for the figures the card shows: the run under way (running, or paused) or, once it has
     * finished, [lastRun] (so the count the listener sees is not short). A cancelled run is gone with its figures: an
     * answer that late never brings it back.
     */
    private fun countFailure(item: PcSyncItem) {
        val r = record ?: return
        val run = r.run
        if (run != null) {
            val forms = (run.failedForms + item.formId).distinct()
            record = r.copy(run = run.copy(failedForms = forms, failed = forms.size.toLong()))
            publish()
            return
        }
        val finished = lastRun
        if (finished != null && stateCode == BridgeLibraryProtocol.SYNC_DONE) {
            val forms = (finished.failedForms + item.formId).distinct()
            lastRun = finished.copy(failedForms = forms, failed = forms.size.toLong())
            publish()
        }
    }

    /**
     * The last files' checks finish before the run is called done (bounded: a lost reply must not hang it). Anything
     * later is still counted by [onDoneAnswer] into the finished run's figures.
     */
    private suspend fun awaitPendingDones() {
        if (pendingDones <= 0) return
        val idle = pendingIdle ?: return
        withTimeoutOrNull(timing.doneMs + 5_000) { idle.await() }
    }

    /**
     * A transfer is over: its bytes count as done (sent, held already, or given up on). The inventory isn't told here:
     * the PC may have stored the file unplaced, so only its next LIB_HAVE pages say what it can copy.
     */
    private fun fileDone(t: PcTransfer) {
        // The next file may already be the run's transfer (its LIB_FILE goes before this one's DONE): keep that one.
        editRun { r -> r.copy(transfer = r.transfer?.takeIf { it.id != t.id }, bytesDone = r.bytesDone + t.size) }
        liveOffset.set(0)
        liveSize.set(0)
    }

    private suspend fun sendLyrics(s: SyncSession, ps: PcSong) {
        val l = runCatching { withContext(io) { source.lyrics(ps.song) } }.getOrNull() ?: return
        // A PC that won't hold the audio has nothing to time against: its words would never be usable.
        val plan = lyricsPlan(ps.song, l, ps.onPhone || _inventory.hasForm(ps.formId))
        val field = plan?.lyricsHash ?: l.hash
        send(
            s, BridgeLibraryProtocol.libLyrics(
                ps.song.id, l.body, l.extra, field, l.audioKey, plan?.language ?: l.language,
                plan?.wants ?: BridgeLibraryProtocol.WANTS_NO, plan?.planHash ?: 0, plan?.pieces.orEmpty(),
            ),
        )
        record = record?.let { it.copy(lyricsSent = it.lyricsSent + (ps.song.id to PcSentLyrics(l.hash, field))) }
    }

    /**
     * Sends [song]'s lyrics to the PC again as the phone shows them now (package 9: after a result the PC timed was
     * stored, with its final word timing). Any thread; nothing without a session.
     */
    fun resendLyrics(song: Song) {
        scope.launch(main) {
            loaded.await()
            val s = session ?: return@launch
            try {
                val l = withContext(io) { source.lyrics(song) } ?: return@launch
                val plan = lyricsPlan(song, l, pcHoldsAudio = true)
                send(s, BridgeLibraryProtocol.libLyrics(
                    song.id, l.body, l.extra, plan?.lyricsHash ?: l.hash, l.audioKey, plan?.language ?: l.language,
                    plan?.wants ?: BridgeLibraryProtocol.WANTS_NO, plan?.planHash ?: 0, plan?.pieces.orEmpty(),
                ))
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                log("library sync: ${song.id}'s lyrics couldn't go again: ${e.message}")
            }
        }
    }

    /**
     * The hook for package 9: what the PC should time for [song] ([lyricsPlanner]); null (wants 0) until it's there, or
     * when it fails.
     */
    private suspend fun lyricsPlan(song: Song, lyrics: PcLyrics, pcHoldsAudio: Boolean): PcLyricsPlan? =
        try { lyricsPlanner.plan(song, lyrics, pcHoldsAudio) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            log("library sync: no lyrics plan for ${song.id}: ${e.message}")
            null
        }

    private suspend fun sendLists(s: SyncSession, listed: PcListing, revision: Long) {
        send(s, BridgeLibraryProtocol.libLists(revision, listed.lists.map { BridgeLibraryProtocol.ListEntry(it.id, it.kind, it.title.take(200), (it.songIds?.size ?: 0).toLong()) }))
        for (l in listed.lists) {
            val ids = l.songIds ?: continue
            var first = 0
            do {
                val part = ids.subList(first, minOf(ids.size, first + LIST_PART))
                send(s, BridgeLibraryProtocol.libListSongs(l.id, revision, ids.size.toLong(), first.toLong(), part))
                first += part.size
                pace(s)
            } while (first < ids.size)
        }
    }

    private suspend fun sendRemovals(s: SyncSession, ids: List<String>) {
        for (part in ids.chunked(LIST_PART)) {
            send(s, BridgeLibraryProtocol.libRemove(part))
            pace(s)
        }
    }

    /** The PC's whole inventory, a page at a time (again from the start if it changes meanwhile); null when it doesn't answer. */
    private suspend fun fetchInventory(s: SyncSession): Map<String, BridgeLibraryProtocol.HaveEntry>? {
        repeat(3) {
            val out = LinkedHashMap<String, BridgeLibraryProtocol.HaveEntry>()
            var first = 0L
            var revision: Long? = null
            var changed = false
            while (true) {
                val req = requests.incrementAndGet() and 0x7FFF_FFFFL
                val d = CompletableDeferred<BridgeLibraryProtocol.LibHave>()
                haveWaiting[req] = d
                val page = try {
                    if (!link.send(BridgeLibraryProtocol.libHaveRequest(req.toInt(), first, BridgeLibraryProtocol.MAX_HAVE_PAGE), s.serial)) throw Stop(Stop.LOST, "the session ended")
                    withTimeoutOrNull(timing.replyMs) { d.await() } ?: return null
                } finally {
                    haveWaiting.remove(req)
                }
                if (revision == null) revision = page.revision
                else if (page.revision != revision) { changed = true; break }
                for (e in page.entries) out[e.songId] = e
                first += page.entries.size
                if (page.entries.isEmpty() || first >= page.total) break
            }
            if (!changed) {
                _inventory.replace(revision ?: 0, out.values)
                // A form the phone thought the PC couldn't take, which the PC now holds whole (its startup re-check
                // repairs them): forgotten, so it's sent (and copied) as any other. What it still can't take stays
                // noted, but the failures counted for it are the PC's old answer, not this run's.
                val playable = out.values.filter { it.audioComplete && it.formId.isNotEmpty() }.mapTo(HashSet()) { it.formId }
                record = record?.let { r ->
                    val cantDecode = r.cantDecode - playable
                    r.copy(cantDecode = cantDecode, run = r.run?.let { forgetStaleFailures(it, cantDecode) })
                }
                return out
            }
        }
        return null
    }

    // ------------------------------------------------------------------ helpers

    private fun ensureSession(s: SyncSession) {
        if (session?.serial != s.serial) throw Stop(Stop.LOST, "the session ended")
    }

    private fun send(s: SyncSession, m: ByteArray) {
        if (!link.send(m, s.serial)) throw Stop(Stop.LOST, "the session ended")
    }

    /** Over Bluetooth a breath between messages, so the music's audio keeps its room. */
    private suspend fun pace(s: SyncSession) {
        if (!s.wired && timing.bluetoothPaceMs > 0) delay(timing.bluetoothPaceMs) else yield()
    }

    private fun sendSound(json: String, force: Boolean) {
        if (!force && json == lastSound) return
        val s = session ?: return
        if (_library.value == null) return
        if (runCatching { link.send(BridgeLibraryProtocol.libSound(json), s.serial) }.getOrDefault(false)) lastSound = json
    }

    private fun failWaiting() {
        val gone = IOException("the session ended")
        haveWaiting.values.forEach { it.completeExceptionally(gone) }
        ackWaiting.values.forEach { it.completeExceptionally(gone) }
    }

    private fun editRun(f: (PcSyncRun) -> PcSyncRun) {
        val r = record ?: return
        val run = r.run ?: return
        record = r.copy(run = f(run))
        poke()
    }

    private fun setState(state: Int, newStep: String) {
        stateCode = state
        step = newStep
        if (state != BridgeLibraryProtocol.SYNC_SENDING) song = ""
        publish()
    }

    private fun setStep(newStep: String) {
        step = newStep
        publish()
    }

    /** The state with no run going: done once a run has finished, else idle; a kept run is paused or waits. */
    private fun restingState(): Int {
        val r = record ?: return BridgeLibraryProtocol.SYNC_IDLE
        val run = r.run
        return when {
            run == null -> if (r.synced) BridgeLibraryProtocol.SYNC_DONE else BridgeLibraryProtocol.SYNC_IDLE
            run.paused -> BridgeLibraryProtocol.SYNC_PAUSED
            else -> BridgeLibraryProtocol.SYNC_WAITING_CABLE
        }
    }

    /** Writes the state ([now], or when the last save is [Timing.saveEveryMs] old). On [main]. */
    private suspend fun save(now: Boolean) {
        val t = nowMs()
        if (!now && t - lastSavedAt < timing.saveEveryMs) return
        lastSavedAt = t
        record?.let { r -> file = file.copy(libraries = file.libraries + (r.libraryId to r)) }
        val snapshot = file
        runCatching { withContext(io) { store.save(snapshot) } }.onFailure { log("the library sync's state couldn't be saved: ${it.message}") }
    }

    private fun publish() = poke()

    private fun poke() {
        pokes.trySend(Unit)
        if (!started.get()) _status.value = compute()
    }

    private fun compute(): PcSyncStatus {
        val run = record?.run
        val shown = run ?: lastRun.takeIf { stateCode == BridgeLibraryProtocol.SYNC_DONE }
        val size = liveSize.get()
        val live = if (size > 0) liveOffset.get() else 0L
        val lib = _library.value
        val done = (shown?.bytesDone ?: 0) + live
        return PcSyncStatus(
            state = stateCode,
            songsDone = shown?.songsDone ?: 0,
            songsToDo = shown?.songsToDo ?: 0,
            failed = shown?.failed ?: 0,
            bytesDone = done,
            bytesToDo = shown?.bytesToDo ?: 0,
            song = song,
            step = step,
            progress = if (size > 0 && step == STEP_AUDIO) (live.toFloat() / size).coerceIn(0f, 1f) else 0f,
            known = file.lastLibraryId != null,
            connected = lib != null,
            diskFull = run?.diskFull == true || lib?.state == BridgeLibraryProtocol.LIBRARY_DISK_FULL,
            running = run != null,
            paused = run?.paused == true,
            bytesPerSecond = transferRate.rate(nowMs(), done, sending = stateCode == BridgeLibraryProtocol.SYNC_SENDING && run?.paused != true),
        )
    }

    /** LIB_STATUS (and the card's state): at most every [Timing.statusEveryMs], always the latest. On [main]. */
    private fun sendStatus() {
        val st = compute()
        _status.value = st
        val s = session ?: return
        if (_library.value == null) return
        runCatching {
            link.send(
                BridgeLibraryProtocol.libStatus(st.state, st.songsDone, st.songsToDo, st.failed, st.bytesDone, st.bytesToDo, st.song.take(200), st.step, st.progress),
                s.serial,
            )
        }
    }

    companion object {
        /** LIB_STATUS' steps (shown on the PC as they are; the phone's card words them). */
        const val STEP_LISTING = "listing"
        const val STEP_COMPARING = "comparing"
        const val STEP_DETAILS = "details"
        const val STEP_AUDIO = "audio"
        const val STEP_COVER = "cover"
        const val STEP_LYRICS = "lyrics"

        const val FILE_SENT = 0
        const val FILE_FAILED = 1
        const val FILE_SKIPPED = 2

        /** Song ids in one LIB_LIST_SONGS or LIB_REMOVE. */
        private const val LIST_PART = 1000

        /** The SHA-256 of [audio]'s whole file, in hex. */
        fun sha256Hex(audio: PcAudioFile): String {
            val md = MessageDigest.getInstance("SHA-256")
            audio.open(0).use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return PcSyncPlan.hex(md.digest())
        }

        /** The app's sync, on the bridge's link, its state under the app's files. */
        fun forApp(c: AppContainer): PcLibrarySync {
            val link = c.pcBridge.link
            val sync = PcLibrarySync(
                BridgeSyncLink(link, c.scope), AppPcLibrarySource(c), PcLibraryStore(File(c.app.filesDir, "pc-library")), c.scope,
                log = { com.prism.music.playback.AudioDiagnostics.log("pclibrary", it) },
                stems = AppPcStems(c),
            )
            for (type in listOf(
                BridgeLibraryProtocol.LIBRARY, BridgeLibraryProtocol.LIB_CONTROL, BridgeLibraryProtocol.LIB_HAVE,
                BridgeLibraryProtocol.LIB_FILE_ACK, BridgeLibraryProtocol.LIB_FILE_DONE,
                BridgeLibraryProtocol.LIB_STEM_OFFER, BridgeLibraryProtocol.LIB_STEM_DATA,
            )) link.on(type) { sync.onPcMessage(type, it) }
            return sync
        }
    }
}

// ---------------------------------------------------------------------------- The sound settings (LIB_SOUND)

/** LIB_SOUND's JSON (schema 1): the phone's sound settings, for the PC's render streams' defaults and its own player. */
object PcSoundJson {
    fun of(s: com.prism.music.data.prefs.AppSettings): String = buildJsonObject {
        put("schema", 1)
        putJsonObject("eq") {
            put("on", s.eq.enabled)
            put("preset", s.eq.preset)
            put("preampDb", s.eq.preampDb)
            putJsonArray("bands") { s.eq.bands.forEach { add(JsonPrimitive(it)) } }
            put("bassBoost", s.eq.bassBoost)
            put("virtualizer", s.eq.virtualizer)
            put("loudnessGainMb", s.eq.loudnessGainMb)
        }
        putJsonObject("spatial") {
            put("on", s.spatial)
            put("amount", s.spatialAmount)
        }
        putJsonObject("normalization") {
            put("on", s.normalize)
            put("targetLufs", s.sound.normalizeTarget)
            put("albums", s.sound.normalizeAlbums)
        }
        put("pauseFade", s.sound.pauseFade)
        putJsonObject("crossfade") {
            put("on", s.mix.on)
            put("seconds", s.mix.seconds)
            put("auto", s.mix.auto)
            put("curve", s.sound.crossfadeCurve.name)
            put("beatMatch", s.mix.beatMatch)
        }
        putJsonObject("skipSilence") {
            put("songs", s.skipSilence)
            put("episodes", s.sound.skipSilenceEpisodes)
        }
        put("speed", s.sound.musicSpeed)
        put("pitch", s.sound.musicPitch)
    }.toString()
}

// ---------------------------------------------------------------------------- The app's library

/**
 * The library as Prismatica's Library has it (as BridgeLists gathers it for the PC): liked songs, downloads, local
 * files, and every playlist (the app's own, saved ones signed out, YouTube Music's, cut at 2000 songs), with their
 * episodes and videos.
 */
internal class AppPcLibrarySource(private val c: AppContainer) : PcLibrarySource {
    override suspend fun listing(): PcListing = withContext(Dispatchers.IO) {
        val lists = ArrayList<PcList>()
        val songs = LinkedHashMap<String, Song>()
        var complete = true
        fun add(id: String, kind: Int, title: String, list: List<Song>?) {
            if (list == null) complete = false
            lists += PcList(id, kind, title, list?.map { it.id }?.distinct())
            list?.forEach { if (!it.isLive) songs.putIfAbsent(it.id, it) }
        }
        add(BridgeLists.SONGS, BridgeLibraryProtocol.LIST_LIKED, tr(R.string.liked_songs), c.library.likedShown.value)
        add(BridgeLists.DOWNLOADS, BridgeLibraryProtocol.LIST_DOWNLOADS, tr(R.string.downloads), runCatching { c.downloads.completedSongs() }.getOrNull())
        if (c.localMusic.hasPermission()) {
            runCatching { c.localMusic.ensureScanned() }
            add(BridgeLists.LOCAL, BridgeLibraryProtocol.LIST_LOCAL, tr(R.string.local_files), c.localMusic.tracks.value.map { it.song })
        } else {
            // The phone's files can't be listed now: nothing may be removed (they may be on the PC).
            complete = false
        }
        val loggedIn = c.library.playlists.value.isNotEmpty()
        val items = c.prismLibrary.lists.value.map { it.item() } +
            (if (loggedIn) emptyList() else c.prismLibrary.playlists.value.map { it.item() }) +
            c.library.playlists.value.filterIsInstance<com.prism.music.data.model.PlaylistItem>().filter { com.prism.music.download.PlaylistDownloads.canKeep(it.id) }
        for (item in items.distinctBy { it.id }) add("pl:" + item.id, BridgeLibraryProtocol.LIST_PLAYLIST, item.title, playlistSongs(item.id))
        // Each song's details and lyrics' hash: the lyrics are read from the phone's own store, a few at a time.
        val gate = Semaphore(4)
        val made = coroutineScope {
            songs.values.map { s -> async { gate.withPermit { runCatching { pcSong(s) }.getOrNull() } } }.awaitAll()
        }
        // A song that couldn't be made up may still be in a list: removals can't be told from this listing.
        if (made.any { it == null }) complete = false
        PcListing(lists, made.filterNotNull().associateBy { it.song.id }, complete)
    }

    private suspend fun playlistSongs(id: String): List<Song>? {
        if (com.prism.music.data.PrismLibrary.isPrismList(id)) return c.prismLibrary.list(id)?.songs.orEmpty()
        val cached: List<Song>? = withTimeoutOrNull(30_000) { runCatching { c.playlistSongs.songs(id) }.getOrNull() }
        return cached ?: withTimeoutOrNull(30_000) { runCatching { c.ytm.playlistAll(id, limit = 2000).songs }.getOrNull() }
    }

    private suspend fun pcSong(song: Song): PcSong {
        val shown = com.prism.music.data.SongVersions.shownOf(song)
        val loud = c.loudnessIndex
        val form = loud.formId(song.id)
        var lufs = Float.NaN
        var peak = Float.NaN
        var from = com.prism.music.playback.Loudness.Source.NONE.ordinal
        if (loud.measuredCurrent(form)) loud.measured(form)?.let { lufs = it; peak = loud.peak(form) ?: Float.NaN; from = com.prism.music.playback.Loudness.Source.MEASURED.ordinal }
        else loud.youtubeDb(form)?.let { lufs = com.prism.music.playback.Loudness.YOUTUBE_REFERENCE_LUFS + it; from = com.prism.music.playback.Loudness.Source.YOUTUBE.ordinal }
        val flags = (if (shown.explicit) BridgeLibraryProtocol.SONG_EXPLICIT else 0) or
            (if (song.isLocal) BridgeLibraryProtocol.SONG_LOCAL else 0) or
            (if (song.isUpload) BridgeLibraryProtocol.SONG_UPLOAD else 0) or
            (if (song.isEpisode) BridgeLibraryProtocol.SONG_EPISODE else 0) or
            (if (song.isVideo) BridgeLibraryProtocol.SONG_VIDEO else 0)
        val details = PcSyncPlan.withRevision(
            BridgeLibraryProtocol.Song(
                song.id, form, 0, shown.title.take(500), shown.artists.take(255).map { it.name.take(300) to it.id.orEmpty() },
                shown.album?.title.orEmpty().take(500), shown.album?.id.orEmpty(), shown.durationSec.coerceAtLeast(0) * 1000L, flags, lufs, peak, from,
            ),
        )
        val onPhone = onPhone(form) || (form != song.id && c.versions.streamedOf(song.id) == form && onPhone(song.id))
        val size = when {
            form.startsWith(Song.LOCAL_PREFIX) -> c.localMusic.track(form)?.size ?: 0L
            else -> c.downloadState.value[form]?.bytes ?: c.downloadState.value[song.id]?.bytes ?: 0L
        }
        val lyricsHash = if (song.isEpisode) "" else shownLyrics(song)?.let { com.prism.music.data.enhance.EnhanceKeys.lyricsHash(it) }.orEmpty()
        return PcSong(song, form, details, lyricsHash, onPhone, size.coerceAtLeast(0), hasArt = song.thumbnail != null || song.isLocal)
    }

    private fun onPhone(id: String): Boolean = runCatching { c.availableOffline(id) }.getOrDefault(false)

    /** The lyrics on the phone as the player shows them (a source's parenthesized readings as furigana). */
    private suspend fun shownLyrics(song: Song): com.prism.music.data.lyrics.Lyrics? {
        val l = runCatching { c.lyrics.savedOnly(song) }.getOrNull() ?: return null
        if (l.lines.none { !it.isGap && it.text.isNotBlank() }) return null
        return l.copy(lines = l.lines.map { line -> com.prism.music.data.lyrics.SourceFurigana.of(line.text)?.cleanLine(line) ?: line })
    }

    override suspend fun audio(song: Song, formId: String): PcAudioFile? = withContext(Dispatchers.IO) {
        val loc = c.pcAudioLocation(formId, song.id) ?: return@withContext null
        val durationMs = song.durationSec.coerceAtLeast(0) * 1000L
        when (loc) {
            is com.prism.music.PcAudioLocation.File -> fileAudio(formId, loc.uri, durationMs)
            is com.prism.music.PcAudioLocation.Cached -> cachedAudio(loc, durationMs) ?: fallbackAudio(loc, durationMs)
        }
    }

    /** A file or content URI's bytes (a local file, a picked version, a matched lossless file): read as it is. */
    private fun fileAudio(formId: String, uri: android.net.Uri, durationMs: Long, scratch: File? = null): PcAudioFile? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return null)
            if (!f.isFile || f.length() <= 0) return null
            val head = f.inputStream().use { headOf(it) }
            val (mime, ext) = PcAudioKind.sniff(head) ?: ("application/octet-stream" to "bin")
            return object : PcAudioFile {
                override val size = f.length()
                override val mime = mime
                override val extension = ext
                override val durationMs = durationMs
                override fun energy(): FloatArray = pcEnergyFor(ext) { firstSecondEnergy(android.net.Uri.fromFile(f)) }
                override fun open(offset: Long): InputStream = java.io.FileInputStream(f).also { it.channel.position(offset) }
                override fun close() { scratch?.delete() }
            }
        }
        val resolver = c.app.contentResolver
        val size = c.localMusic.track(formId)?.size?.takeIf { it > 0 }
            ?: runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1L
        if (size <= 0) return null
        val head = runCatching { resolver.openInputStream(uri)?.use { headOf(it) } }.getOrNull() ?: return null
        val trackMime = c.localMusic.track(formId)?.mime
        val (mime, ext) = PcAudioKind.sniff(head) ?: trackMime?.let { it to PcAudioKind.extensionOf(it) } ?: ("application/octet-stream" to "bin")
        return object : PcAudioFile {
            override val size = size
            override val mime = mime
            override val extension = ext
            override val durationMs = durationMs
            override fun energy(): FloatArray = pcEnergyFor(ext) { firstSecondEnergy(uri) }
            override fun open(offset: Long): InputStream =
                (resolver.openInputStream(uri) ?: throw IOException("can't open $uri")).seek(offset)
            override fun close() = Unit
        }
    }

    private fun InputStream.seek(offset: Long): InputStream = apply {
        var left = offset
        while (left > 0) {
            val n = skip(left)
            if (n <= 0) { if (read() < 0) throw IOException("the file ended before $offset"); left-- } else left -= n
        }
    }

    /**
     * A downloaded or wholly cached form, read straight from ExoPlayer's cache at an offset: no scratch copy, so the
     * sync reads each byte once (where it used to write a whole copy and then read it twice).
     */
    private fun cachedAudio(loc: com.prism.music.PcAudioLocation.Cached, durationMs: Long): PcAudioFile? {
        // The head tells the kind; a lossless form needs no envelope (the PC places it at offset 0).
        val head = runCatching { cacheStream(loc, 0).use { headOf(it) } }.getOrNull() ?: return null
        val (mime, ext) = PcAudioKind.sniff(head) ?: ("application/octet-stream" to "bin")
        return CachedPcAudio(
            size = loc.length,
            mime = mime,
            extension = ext,
            durationMs = durationMs,
            read = { offset -> cacheStream(loc, offset) },
            energyNow = { pcEnergyFor(ext) { cacheEnergy(loc) } },
        )
    }

    /** The last resort: a cache that can't be read as a stream, copied into the scratch file as it always was. */
    private fun fallbackAudio(loc: com.prism.music.PcAudioLocation.Cached, durationMs: Long): PcAudioFile? {
        val dir = File(c.app.cacheDir, "pc-library").apply { mkdirs() }
        val scratch = File(dir, "sending.bin").apply { delete() }
        val uri = c.pcAudioFallback(loc, scratch) ?: return null
        com.prism.music.playback.AudioDiagnostics.log("pclibrary", "library sync: ${loc.key} read from a scratch copy (the cache couldn't be streamed)")
        return fileAudio(loc.key, uri, durationMs, scratch)
    }

    /** The cache's bytes from [offset] as a stream (an ExoPlayer [CacheDataSource] at that position). */
    private fun cacheStream(loc: com.prism.music.PcAudioLocation.Cached, offset: Long): InputStream {
        val source = androidx.media3.datasource.cache.CacheDataSource(loc.cache, null)
        source.open(
            androidx.media3.datasource.DataSpec.Builder()
                .setUri("prism://audio/${loc.key}").setKey(loc.key).setPosition(offset).build(),
        )
        return DataSourceInputStream(source)
    }

    /** The first second decoded from a cached form, for a lossy one's offset check. */
    private fun cacheEnergy(loc: com.prism.music.PcAudioLocation.Cached): FloatArray {
        val src = CacheMediaDataSource(loc.cache, loc.key, loc.length)
        val ex = android.media.MediaExtractor()
        return try {
            ex.setDataSource(src)
            decodeFirstSecond(ex)
        } catch (e: Exception) {
            FloatArray(0)
        } finally {
            runCatching { ex.release() }
            src.close()
        }
    }

    override suspend fun art(song: Song): ByteArray? = withContext(Dispatchers.IO) {
        val url = runCatching { c.covers.art(song) }.getOrNull() ?: return@withContext null
        runCatching {
            val req = coil3.request.ImageRequest.Builder(c.app).data(com.prism.music.data.model.hiRes(url, ART_PX)).size(ART_PX).allowHardware(false).build()
            val bmp = (coil3.SingletonImageLoader.get(c.app).execute(req) as? coil3.request.SuccessResult)?.image?.toBitmap() ?: return@runCatching null
            val side = minOf(bmp.width, bmp.height)
            if (side <= 0) return@runCatching null
            val square = android.graphics.Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
            val out = if (side != ART_PX) android.graphics.Bitmap.createScaledBitmap(square, ART_PX, ART_PX, true) else square
            java.io.ByteArrayOutputStream().also { out.compress(android.graphics.Bitmap.CompressFormat.JPEG, ART_QUALITY, it) }.toByteArray()
        }.getOrNull()
    }

    override suspend fun lyrics(song: Song): PcLyrics? {
        if (song.isEpisode) return null
        val l = shownLyrics(song) ?: return null
        val body = BridgeLists.encodeLyrics(song.id, l, 0)
        val extra = runCatching { extras(song, l) }.getOrNull() ?: ByteArray(0)
        return PcLyrics(l, body, extra, com.prism.music.data.enhance.EnhanceKeys.lyricsHash(l), com.prism.music.data.enhance.EnhanceKeys.audioKey(song))
    }

    /** LYRICS_EXTRA as the phone would show it now: romanized lines (worked out on the phone only) and furigana. */
    private suspend fun extras(song: Song, lyrics: com.prism.music.data.lyrics.Lyrics): ByteArray {
        val s = c.settings.current
        val lines = lyrics.lines
        val override = c.romanizer.overrides.value[song.id]
        val mode = when (override) {
            false -> com.prism.music.data.prefs.RomanizeMode.OFF
            true -> if (s.romanize == com.prism.music.data.prefs.RomanizeMode.OFF) com.prism.music.data.prefs.RomanizeMode.UNDER else s.romanize
            null -> s.romanize
        }
        val skip = if (s.romanizeAll || override == true) emptySet() else com.prism.music.data.lyrics.roman.Script.native(java.util.Locale.getDefault().language)
        val roman = if (mode == com.prism.music.data.prefs.RomanizeMode.OFF || lines.none { (com.prism.music.data.lyrics.roman.Script.foreignIn(it.text) - skip).isNotEmpty() }) null
        else runCatching { c.romanizer.romanize(song.id, lines, skip, network = false, title = song.title) }.getOrNull()?.takeIf { r -> r.any { it != null } }
        val japanese = com.prism.music.data.lyrics.roman.Script.KANA in com.prism.music.data.lyrics.roman.Script.foreignIn(song.title) ||
            lines.any { com.prism.music.data.lyrics.roman.Script.KANA in com.prism.music.data.lyrics.roman.Script.foreignIn(it.text) }
        val readable = lines.any { l -> l.text.any { ch -> ch.isDigit() || Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN } }
        val ruby = if (!s.lyricsFurigana || !japanese || !readable || !c.romanizer.furiganaReady) null else runCatching { c.romanizer.furigana(lines) }.getOrNull()
        val above = s.lyricsExtraPlace == com.prism.music.data.prefs.LyricsExtraPlace.ABOVE
        return BridgeLists.encodeExtras(song.id, lines, if (roman == null) com.prism.music.data.prefs.RomanizeMode.OFF else mode, above, roman, ruby)
    }

    override fun soundJson(): String = PcSoundJson.of(c.settings.current)

    override fun soundChanges(): Flow<String> = c.settings.flow.map { PcSoundJson.of(it) }.distinctUntilChanged()

    /**
     * The first second's energy (LIB_FILE's, [PcAudioKind.envelope]) as Android's decoder gives the file, after the
     * gapless trimming the player does: an MP4's or MP3's encoder delay is dropped here (MediaCodec leaves it in),
     * Opus' pre-skip the decoder drops itself. Empty when it can't be decoded: the PC then skips its offset check.
     */
    private fun firstSecondEnergy(uri: android.net.Uri): FloatArray {
        val ex = android.media.MediaExtractor()
        return try {
            ex.setDataSource(c.app, uri, null)
            decodeFirstSecond(ex)
        } catch (e: Exception) {
            FloatArray(0)
        } finally {
            runCatching { ex.release() }
        }
    }

    /** The decode loop shared by a URI's extractor and a cached form's. */
    private fun decodeFirstSecond(ex: android.media.MediaExtractor): FloatArray {
        var codec: android.media.MediaCodec? = null
        return try {
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: return FloatArray(0)
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            val mime = format.getString(android.media.MediaFormat.KEY_MIME) ?: return FloatArray(0)
            var rate = format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
            var float = false
            val delayFrames = if (mime != android.media.MediaFormat.MIMETYPE_AUDIO_OPUS && format.containsKey(ENCODER_DELAY)) format.getInteger(ENCODER_DELAY).coerceAtLeast(0) else 0
            val dec = android.media.MediaCodec.createDecoderByType(mime).also { codec = it }
            dec.configure(format, null, null, 0)
            dec.start()
            var pcm = FloatArray(48_000 * 2)
            var count = 0
            var skip = -1 // samples still to drop, once the output's channel count is known
            var inputDone = false
            val info = android.media.MediaCodec.BufferInfo()
            var turns = 0
            while (turns++ < 20_000) {
                if (skip >= 0 && count >= (rate + rate / 100) * channels) break
                if (!inputDone) {
                    val i = dec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = dec.getInputBuffer(i) ?: break
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, ex.sampleTime.coerceAtLeast(0), 0)
                            ex.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 10_000)
                if (o == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = dec.outputFormat
                    rate = out.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
                    channels = out.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                    float = out.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING) &&
                        out.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    continue
                }
                if (o < 0) continue
                if (skip < 0) skip = delayFrames * channels
                val buf = dec.getOutputBuffer(o)
                if (buf != null && info.size > 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val b = buf.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val samples = if (float) info.size / 4 else info.size / 2
                    if (count + samples > pcm.size) pcm = pcm.copyOf(maxOf(pcm.size * 2, count + samples))
                    for (k in 0 until samples) {
                        val x = if (float) b.getFloat(k * 4) else b.getShort(k * 2) / 32768f
                        if (skip > 0) { skip--; continue }
                        pcm[count++] = x
                    }
                }
                dec.releaseOutputBuffer(o, false)
                if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            PcAudioKind.envelope(pcm, count, channels, rate)
        } catch (e: Exception) {
            FloatArray(0)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    /** A [androidx.media3.datasource.DataSource] as an [InputStream] (from where its spec started). */
    private class DataSourceInputStream(private val source: androidx.media3.datasource.DataSource) : InputStream() {
        private val one = ByteArray(1)
        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = source.read(b, off, len)
            return if (n < 0) -1 else n
        }
        override fun close() { runCatching { source.close() } }
    }

    /** MediaExtractor's view of a cached form: a read at a position is a cache read from there (the first second only). */
    private class CacheMediaDataSource(
        private val cache: androidx.media3.datasource.cache.Cache,
        private val key: String,
        private val length: Long,
    ) : android.media.MediaDataSource() {
        private var source: androidx.media3.datasource.DataSource? = null
        private var at = -1L

        override fun getSize(): Long = length

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0 || position >= length) return -1
            val want = minOf(size.toLong(), length - position).toInt()
            if (want <= 0) return -1
            if (source == null || at != position) {
                runCatching { source?.close() }
                val opened = androidx.media3.datasource.cache.CacheDataSource(cache, null)
                opened.open(
                    androidx.media3.datasource.DataSpec.Builder()
                        .setUri("prism://audio/$key").setKey(key).setPosition(position).build(),
                )
                source = opened
                at = position
            }
            var got = 0
            while (got < want) {
                val n = source!!.read(buffer, offset + got, want - got)
                if (n < 0) break
                got += n
            }
            at += got
            return if (got == 0) -1 else got
        }

        override fun close() {
            runCatching { source?.close() }
            source = null
            at = -1
        }
    }

    /** The first bytes of a file (its kind). */
    private fun headOf(input: InputStream): ByteArray {
        val b = ByteArray(16)
        var got = 0
        while (got < b.size) {
            val n = input.read(b, got, b.size - got)
            if (n < 0) break
            got += n
        }
        return b.copyOf(got)
    }

    private companion object {
        const val ART_PX = 512
        const val ART_QUALITY = 85
        /** MediaFormat's encoder delay in frames (an MP4's edit list, an MP3's LAME header), named by its key. */
        const val ENCODER_DELAY = "encoder-delay"
    }
}

// ---------------------------------------------------------------------------- The PC's vocals in the enhancement store

/**
 * [PcStemSink] on the app's enhancement store (docs/pc-library-sync.md, "Delivery to the phone"): a stem's pieces go to a
 * `.part` beside the store's vocals; once whole it is moved in as the song's vocals — the same `StemStore` format and
 * `Meta` as the phone's own separations, method [com.prism.music.data.enhance.PC_SEPARATION_METHOD] — and Sing takes it
 * in place of its own. Only the vocals travel: Sing's mix takes the voice out of the song with them, so no instrumental
 * file is kept.
 */
internal class AppPcStems(private val c: com.prism.music.AppContainer) : PcStemSink {
    private fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_")

    override suspend fun knows(songId: String): Boolean =
        withContext(Dispatchers.IO) { runCatching { c.db.songs().get(songId) != null }.getOrDefault(false) }

    override fun part(songId: String, formId: String): File =
        File(c.enhanceStore.vocals.dir, "${safe(songId)}-${safe(formId)}.stem.part")

    override suspend fun store(songId: String, formId: String, rate: Int, frames: Long, part: File): String? = withContext(Dispatchers.IO) {
        val length = if (part.isFile) part.length() else -1L
        if (rate <= 0 || frames <= 0) return@withContext "a stem of $rate Hz, $frames frames"
        if (length != frames * 4) return@withContext "a stem of $length bytes for $frames frames"
        val store = c.enhanceStore
        // The file is taken on its own terms: a song the songs table doesn't know (a music video, a song added
        // elsewhere) still gets its vocals, and only the enrichment record needs the song.
        if (!store.adoptPcStem(songId, rate, frames, part)) return@withContext "the enhancement store wouldn't take it ($rate Hz, $frames frames, ${length} bytes)"
        runCatching {
            val song = runCatching { c.db.songs().get(songId)?.toSong() }.getOrNull()
            if (song != null) {
                store.putSeparation(
                    com.prism.music.data.enhance.SeparationRecord(
                        songId = songId, audioKey = com.prism.music.data.enhance.EnhanceKeys.audioKey(song),
                        audioFingerprint = store.currentFingerprint(songId).orEmpty(), modelVersion = "pc:stems",
                        createdAt = System.currentTimeMillis(), rate = rate, frames = frames, vocalsFrames = frames,
                        instrumentalFrames = 0, method = com.prism.music.data.enhance.PC_SEPARATION_METHOD,
                    ),
                )
            }
            // Sing takes the PC's vocals in place of its own: they're better, and it needn't separate the song here.
            runCatching { c.sing.offerPcVocals(songId) }
        }
        null
    }
}
