package com.prism.music.bridge

import com.prism.music.data.enhance.AlignmentRecord
import com.prism.music.data.enhance.EnhanceKeys
import com.prism.music.data.enhance.PC_MODEL_PREFIX
import com.prism.music.data.enhance.PcAlignFinish
import com.prism.music.data.enhance.PcAlignPlan
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/*
 * Lyrics the PC timed while the phone was away (docs/pc-library-sync.md, "Lyrics timed on the PC"; package 9): the
 * phone asks for each result LIBRARY says is waiting, checks it against what it has now, finishes it with the same
 * steps as a live job (PcAlignFinish.finish) and keeps it, and tells the PC what it did.
 */

// ---------------------------------------------------------------------------- The plan sent ahead (LIB_LYRICS)

/** LIB_LYRICS' plan from the one kept ([PcAlignPlan]): a unit's clean text goes as "" when it's what's sung. */
fun wirePlan(plan: PcAlignPlan): List<BridgeLibraryProtocol.PlanPiece> = plan.pieces.map { p ->
    BridgeLibraryProtocol.PlanPiece(
        p.fromMs, p.toMs,
        p.units.map { u -> BridgeLibraryProtocol.PlanUnit(u.spoken, if (u.clean == u.spoken) "" else u.clean, u.line, u.start, u.end, u.group) },
    )
}

/** LIB_LYRICS' u32 plan hash and the kept plan's key ([PcAlignFinish.planHash], an unsigned 32-bit number in a Long). */
fun wirePlanHash(planHash: Long): Int = planHash.toInt()
fun keptPlanHash(wire: Int): Long = wire.toLong() and 0xFFFF_FFFFL

// ---------------------------------------------------------------------------- The rules

/** What the intake needs of the app ([AppPcResultHost]; tests use a fake). */
interface PcResultHost {
    /** The plan kept for [songId] under [planHash], or null. */
    fun plan(songId: String, planHash: Long): PcAlignPlan?
    fun deletePlan(songId: String, planHash: Long)
    /** The song, as it was when the plan was made (or as the library knows it), or null. */
    suspend fun song(songId: String): Song?
    /** The enhancement's source lyrics for [song] now (the same as a live job would time), or null. */
    suspend fun source(song: Song): Lyrics?
    /** The fingerprint the phone last measured for [songId]'s audio, or null before any. */
    fun knownFingerprint(songId: String): String?
    /** The alignment the phone has for [songId], or null. */
    fun own(songId: String): AlignmentRecord?
    /** Whether [record] is current for [song] with lyrics hashed [lyricsHash] (what the overlay would show). */
    fun current(record: AlignmentRecord, song: Song, lyricsHash: String): Boolean
    /** Whether the listener has asked for [songId]'s words to be timed and it's queued or running now. */
    fun listenerAsked(songId: String): Boolean
    /** The settings key a live job would give a record in [language] (the vocals setting now). */
    fun settingsKey(language: String): String
    fun put(record: AlignmentRecord)
    fun overlayChanged()
}

/**
 * The conflict rules (docs/pc-library-sync.md) and the finish, without the link. A result is:
 * - **stale** (dropped) when its plan is gone, the song or its lyrics are, the lyrics' hash isn't that of the current
 *   enhancement source, the audio key differs, its fingerprint conflicts with the one the phone measured for this song,
 *   or it doesn't fit its plan;
 * - **kept the phone's own** when the phone has a current record that is a `pc:` one newer than the result, or one the
 *   listener asked for: made by the phone's own aligner (it runs only when asked), or a timing job queued or running;
 * - otherwise **stored**, finished exactly as a live job finishes the PC's answer.
 */
class PcResultIntake(private val host: PcResultHost) {
    class Outcome(val ack: Int, val record: AlignmentRecord? = null, val song: Song? = null, val why: String = "") {
        /** The phone couldn't tell (offline, the song not loaded): nothing is ACKed and the plan stays for a retry. */
        val undecided: Boolean get() = ack == NO_ACK
    }

    suspend fun take(r: BridgeLibraryProtocol.LibResult): Outcome {
        val planHash = keptPlanHash(r.planHash)
        val plan = host.plan(r.songId, planHash) ?: return stale("no plan ${"%08x".format(planHash)}")
        var decided = true
        fun undecided(why: String): Outcome { decided = false; return Outcome(NO_ACK, why = why) }
        try {
            // Can't tell yet, rather than a conflict: the song may not be loaded, or the lyrics not reachable offline.
            val song = host.song(r.songId) ?: return undecided("the song isn't known yet")
            val lyrics = host.source(song) ?: return undecided("no lyrics now")
            val hash = EnhanceKeys.lyricsHash(lyrics)
            if (r.lyricsHash != hash) return stale("the lyrics changed")
            if (r.audioKey != EnhanceKeys.audioKey(song)) return stale("the audio key changed")
            val known = host.knownFingerprint(r.songId)
            if (known != null && r.fingerprint.isNotEmpty() && known != r.fingerprint) return stale("another recording")
            val own = host.own(r.songId)?.takeIf { host.current(it, song, hash) }
            if (own != null) {
                val fromPc = own.modelVersion.startsWith(PC_MODEL_PREFIX)
                if (!fromPc) return Outcome(BridgeLibraryProtocol.RESULT_KEPT_OWN, song = song, why = "the phone's own words")
                if (own.createdAt > r.createdUnixMs) return Outcome(BridgeLibraryProtocol.RESULT_KEPT_OWN, song = song, why = "newer words here")
            }
            if (host.listenerAsked(r.songId)) return Outcome(BridgeLibraryProtocol.RESULT_KEPT_OWN, song = song, why = "the listener's job")
            val done = try {
                PcAlignFinish.finish(plan, r.byReadings, r.asWritten, lyrics.lines, r.rms)
            } catch (e: IllegalArgumentException) {
                return stale("it doesn't fit its plan: ${e.message}")
            }
            val record = AlignmentRecord(
                songId = r.songId, lyricsHash = r.lyricsHash, audioKey = r.audioKey, audioFingerprint = r.fingerprint,
                modelVersion = PC_MODEL_PREFIX + r.aligner, settingsKey = host.settingsKey(r.language),
                createdAt = r.createdUnixMs, language = r.language, usedVocals = r.usedVocals, quality = done.quality,
                lines = done.lines,
            )
            host.put(record)
            host.overlayChanged()
            return Outcome(BridgeLibraryProtocol.RESULT_STORED, record, song)
        } finally {
            // A decided result has done its work, so its plan goes (the PC drops the result once told). An undecided one
            // keeps it: the same result is asked for again on the next connection.
            if (decided) host.deletePlan(r.songId, planHash)
        }
    }

    private fun stale(why: String) = Outcome(BridgeLibraryProtocol.RESULT_STALE, why = why)

    companion object {
        /** No ACK: the phone couldn't decide, and the result is asked for again on the next connection. */
        const val NO_ACK = -1
    }
}

// ---------------------------------------------------------------------------- On the link

/**
 * Whether the intake may ask the PC for another result now: the delivery isn't paused, results are still waiting
 * (`waiting` less the `taken` this LIBRARY said), and this session hasn't given up on one already.
 */
internal fun mayAskResult(paused: Boolean, waiting: Long, taken: Long, serial: Long, givenUpSerial: Long): Boolean =
    !paused && waiting - taken > 0 && serial != givenUpSerial

/**
 * Asks for the PC's results while its LIBRARY says some are waiting, one at a time, and takes each in off the link's
 * reader thread. After one is stored, the song's lyrics go to the PC again with their final word timing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PcLibraryResults(
    private val link: BridgeLink,
    private val library: StateFlow<BridgeLibraryProtocol.Library?>,
    private val intake: PcResultIntake,
    private val resendLyrics: (Song) -> Unit,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
    private val replyMs: Long = 60_000,
    /** The PC paused the delivery (LIB_CONTROL 5/6): nothing more is asked for until it resumes. */
    private val paused: StateFlow<Boolean> = MutableStateFlow(false),
) {
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val results = Channel<ByteBuffer>(Channel.UNLIMITED)
    private val wakes = Channel<Unit>(Channel.CONFLATED)
    private val started = AtomicBoolean(false)
    /** A session in which a result couldn't be decided: nothing more is asked for on it (the next one tries again). */
    @Volatile private var pausedSerial = -1L

    fun start() {
        if (started.getAndSet(true)) return
        link.on(BridgeLibraryProtocol.LIB_RESULT) { p -> results.trySend(p); wakes.trySend(Unit) }
        scope.launch { library.collect { wakes.trySend(Unit) } }
        // A resume asks again; a pause leaves the result in flight to be taken (the PC doesn't retract it).
        scope.launch { paused.collect { if (!it) wakes.trySend(Unit) } }
        scope.launch(worker) { for (w in wakes) runCatching { drain() }.onFailure { if (it is CancellationException) throw it; log("PC results: ${it.message}") } }
    }

    private suspend fun drain() {
        // One the PC sent without being asked is taken first.
        while (true) take(results.tryReceive().getOrNull() ?: break)
        var seen: BridgeLibraryProtocol.Library? = null
        var taken = 0L
        while (true) {
            val l = library.value ?: return
            if (l !== seen) { seen = l; taken = 0 }
            // LIBRARY says again how many wait once the PC has counted the last one; until then, the count it gave.
            if (!link.pcLibrary) return
            val serial = link.sessionSerial
            // Paused: nothing more is asked for (a result already on its way is still taken, below).
            if (!mayAskResult(paused.value, l.resultsWaiting, taken, serial, pausedSerial)) return
            if (!link.sendNow(BridgeLibraryProtocol.libResultRequest(""), serial)) return
            val p = withTimeoutOrNull(replyMs) { results.receive() } ?: return log("PC results: no answer to a request")
            take(p, serial)
            taken++
        }
    }

    private suspend fun take(p: ByteBuffer, serial: Long = link.sessionSerial) {
        val r = try { BridgeLibraryProtocol.readLibResult(p) } catch (e: Exception) { return log("PC results: a result couldn't be read: ${e.message}") }
        val o = try { intake.take(r) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            log("PC results: ${r.songId} failed: $e")
            return
        }
        if (o.undecided) {
            // Nothing said to the PC: the result stays, and the next connection asks for it again.
            pausedSerial = serial
            log("PC results: ${r.songId} left for the next connection (${o.why})")
            return
        }
        log("PC results: ${r.songId} ${when (o.ack) { BridgeLibraryProtocol.RESULT_STORED -> "stored"; BridgeLibraryProtocol.RESULT_STALE -> "stale"; else -> "kept the phone's own" }}${if (o.why.isEmpty()) "" else " (${o.why})"}")
        link.sendNow(BridgeLibraryProtocol.libResultAck(r.songId, o.ack), serial)
        if (o.ack == BridgeLibraryProtocol.RESULT_STORED) o.song?.let(resendLyrics)
    }

    companion object {
        /** The app's intake, on the bridge's link and the sync's LIBRARY. */
        fun forApp(c: com.prism.music.AppContainer): PcLibraryResults = PcLibraryResults(
            c.pcBridge.link, c.pcLibrarySync.library, PcResultIntake(AppPcResultHost(c)), c.pcLibrarySync::resendLyrics, c.scope,
            log = { com.prism.music.playback.AudioDiagnostics.log("pclibrary", it) }, paused = c.pcLibrarySync.deliveryPaused,
        )
    }
}

/** [PcResultHost] on the app's enhancement store and lyrics. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AppPcResultHost(private val c: com.prism.music.AppContainer) : PcResultHost {
    private val store get() = c.enhanceStore
    override fun plan(songId: String, planHash: Long) = store.pcPlan(songId, planHash)
    override fun deletePlan(songId: String, planHash: Long) { store.deletePcPlan(songId, planHash) }
    override suspend fun song(songId: String): Song? = store.pcPlanSong(songId)?.takeIf { it.id == songId }
        ?: runCatching { c.db.songs().get(songId)?.toSong() }.getOrNull()
    override suspend fun source(song: Song): Lyrics? = c.lyrics.enhancementSource(song)
    override fun knownFingerprint(songId: String) = store.currentFingerprint(songId)
    override fun own(songId: String) = store.alignment(songId)
    override fun current(record: AlignmentRecord, song: Song, lyricsHash: String) = c.enhance.recordCurrent(record, song, lyricsHash)
    override fun listenerAsked(songId: String) = c.enhance.lyricsJobPending(songId)
    override fun settingsKey(language: String) = EnhanceKeys.settingsKey(c.settings.current.enhanceAlignWithVocals, language)
    override fun put(record: AlignmentRecord) = store.putAlignment(record)
    override fun overlayChanged() = c.lyrics.overlayChanged()
}
