package com.prism.music.data.enhance

import com.prism.music.data.lyrics.LyricPart
import com.prism.music.data.lyrics.LyricWord
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.Song
import com.prism.music.playback.sing.StemStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/** A record made by the PC's lyrics engine (docs/pc-bridge.md): its model version starts with this. */
internal const val PC_MODEL_PREFIX = "pc:"

/** Stems the PC's engine separated (BS-PolarFormer): their [com.prism.music.playback.sing.StemStore.Meta.method]. */
const val PC_SEPARATION_METHOD = "PC"

/** One word the aligner placed, exactly as it sits in the line (punctuation and spaces included). */
@Serializable
data class AlignedWord(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    /** Per-character runs for scripts the aligner times by character (CJK); empty when the word's own span is enough. */
    val parts: List<AlignedPart> = emptyList(),
) {
    fun toLyricWord() = LyricWord(startMs, endMs, text, parts.map { LyricPart(it.startMs, it.endMs, it.length) })
}

@Serializable
data class AlignedPart(val startMs: Long, val endMs: Long, val length: Int)

/**
 * A line's generated timings. Everything about the original line (its text, its own stamps, whether it's a gap) is kept
 * here too, so the overlay can only be applied to the lyrics it was made from.
 */
@Serializable
data class AlignedLine(
    val index: Int,
    val text: String,
    val timeMs: Long,
    val endMs: Long,
    val isGap: Boolean = false,
    val words: List<AlignedWord> = emptyList(),
)

/** What the quality check made of a result. Stored with it so a warning survives a restart. */
@Serializable
data class AlignmentQuality(
    val confidence: Float = 0f,
    val phonetic: Float = 1f,
    val monotonic: Float = 1f,
    val vocalActivity: Float = 1f,
    val score: Float = 0f,
    val reliable: Boolean = false,
    val reasons: List<String> = emptyList(),
)

/**
 * The generated word timings for one song and one exact version of its lyrics and audio. [lyricsHash], [audioKey],
 * [audioFingerprint] and [modelVersion] are the cache key: any of them changing makes this result stale and it is not
 * used again.
 */
@Serializable
data class AlignmentRecord(
    val songId: String,
    val lyricsHash: String,
    val audioKey: String,
    val audioFingerprint: String = "",
    val modelVersion: String,
    val settingsKey: String = "",
    val createdAt: Long,
    val language: String = "",
    val usedVocals: Boolean = false,
    val quality: AlignmentQuality = AlignmentQuality(),
    val lines: List<AlignedLine> = emptyList(),
)

/** Which audio the separator worked on, and what it made. */
@Serializable
data class SeparationRecord(
    val songId: String,
    val audioKey: String,
    val audioFingerprint: String = "",
    val modelVersion: String,
    val createdAt: Long,
    val rate: Int,
    val frames: Long,
    val vocalsFrames: Long,
    val instrumentalFrames: Long,
    val method: String = "MELBAND",
)

/** A listener's own instrumental: the file they picked is never touched; this is the decoded copy Prism plays. */
@Serializable
data class ExternalInstrumentalRecord(
    val songId: String,
    val name: String,
    val sourceKey: String,
    val sourceFingerprint: String,
    val importedAt: Long,
    val rate: Int,
    val frames: Long,
)

enum class InstrumentalKind { ORIGINAL, GENERATED, EXTERNAL }

/**
 * Where generated lyrics, vocals and instrumentals live. Kept apart from the lyrics database and from the song's own
 * files: an enhancement never overwrites or deletes the original lyrics, audio, or an external instrumental.
 *
 * Vocals and instrumentals use the same 16-bit stereo PCM format (and reader) as Sing's separated vocals, so the player's
 * processor can use either without a second audio path.
 */
class EnhanceStore(private val filesDir: File) {
    companion object {
        /** Plans kept per song for the PC's answers ([putPcPlan]). */
        const val MAX_PC_PLANS = 4
        /** A plan no PC answered in this long is dropped ([prunePcPlans]): one that answers later is stale anyway. */
        const val MAX_PC_PLAN_AGE_MS = 60L * 24 * 60 * 60 * 1000
    }

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val alignDir = File(filesDir, "lyrics-enhance").apply { mkdirs() }
    private val alignRecords = File(alignDir, "alignment").apply { mkdirs() }
    private val fingerprints = File(alignDir, "audio-fingerprints.json")
    /** Which songs show their generated words; absent is on. */
    private val overlayPrefs = File(alignDir, "lyrics-shown.json")

    /** Separated vocals, generated instrumentals and imported instrumental copies, each in its own folder. */
    val vocals = StemStore(filesDir, "enhance-vocals")
    val generated = StemStore(filesDir, "enhance-instrumentals")
    val external = StemStore(filesDir, "enhance-external")

    private fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
    private fun alignmentFile(id: String) = File(alignRecords, "${safe(id)}.json")
    private fun recordFile(store: StemStore, id: String) = File(store.dir, "${safe(id)}.record.json")

    fun alignment(songId: String): AlignmentRecord? = read(alignmentFile(songId))
    fun putAlignment(r: AlignmentRecord) = write(alignmentFile(r.songId), r)

    /**
     * The plans the phone sent the PC to time while it's away (docs/pc-library-sync.md, "Lyrics timed on the PC"): one
     * small JSON file per song and [PcAlignFinish.planHash], `<song>-<hash as 8 hex digits>.json`.
     */
    private val pcPlans = File(alignDir, "pc-plans")
    private fun pcPlanFile(songId: String, planHash: Long) = File(pcPlans, "${safe(songId)}-${"%08x".format(planHash and 0xffffffffL)}.json")

    private fun pcPlanSongFile(songId: String) = File(pcPlans, "${safe(songId)}.song.json")

    /**
     * Keeps [plan] for [songId] (and [song], which the PC's answer is checked against when it comes); returns its hash,
     * the key it's read back by. A song keeps its [MAX_PC_PLANS] newest plans: an older one's answer may still be on its
     * way (the readings changed, not the lyrics), but not forever.
     */
    fun putPcPlan(songId: String, plan: PcAlignPlan, song: Song? = null): Long {
        val hash = PcAlignFinish.planHash(plan)
        val file = pcPlanFile(songId, hash)
        write(file, plan)
        file.setLastModified(System.currentTimeMillis())
        if (song != null) write(pcPlanSongFile(songId), song)
        val prefix = "${safe(songId)}-"
        pcPlans.listFiles { f -> f.name.startsWith(prefix) && f.name.length == prefix.length + 13 && f.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }?.drop(MAX_PC_PLANS)?.forEach { if (it != file) it.delete() }
        return hash
    }

    /** The song [putPcPlan] was last given for [songId]. */
    fun pcPlanSong(songId: String): Song? = read(pcPlanSongFile(songId))

    /** The plan kept for [songId] under [planHash]; null when there's none, or what's there isn't that plan any more. */
    fun pcPlan(songId: String, planHash: Long): PcAlignPlan? =
        read<PcAlignPlan>(pcPlanFile(songId, planHash))?.takeIf { PcAlignFinish.planHash(it) == planHash }

    fun deletePcPlan(songId: String, planHash: Long): Boolean = pcPlanFile(songId, planHash).delete()

    /**
     * Plans (and the songs kept beside them) older than [ageMs] go: a PC that hasn't answered one in that long won't
     * (another library, another phone), and a result that does come is stale anyway. Returns how many went.
     */
    fun prunePcPlans(ageMs: Long = MAX_PC_PLAN_AGE_MS, now: Long = System.currentTimeMillis()): Int {
        val cutoff = now - ageMs
        val files = pcPlans.listFiles() ?: return 0
        var gone = 0
        for (f in files) {
            if (f.isFile && f.lastModified() < cutoff && f.delete()) gone++
        }
        return gone
    }

    /**
     * Whether the generated words are shown for this song: on until the listener turns them off, and the record is kept
     * either way (turning them back on is instant, and a new alignment starts on).
     */
    fun lyricsEnabled(songId: String): Boolean = read<Map<String, String>>(overlayPrefs)?.get(safe(songId)) != "0"

    fun setLyricsEnabled(songId: String, on: Boolean) {
        val map = LinkedHashMap(read<Map<String, String>>(overlayPrefs).orEmpty())
        map[safe(songId)] = if (on) "1" else "0"
        write(overlayPrefs, map)
    }

    /** The last fingerprint Prism measured for a song, when it last enhanced it (null before any). */
    fun currentFingerprint(songId: String): String? = read<Map<String, String>>(fingerprints)?.get(safe(songId))

    fun putCurrentFingerprint(songId: String, fingerprint: String) {
        if (fingerprint.isEmpty()) return
        val map = LinkedHashMap(read<Map<String, String>>(fingerprints).orEmpty())
        map[safe(songId)] = fingerprint
        write(fingerprints, map)
    }

    fun separation(songId: String): SeparationRecord? = read(recordFile(vocals, songId))
    fun putSeparation(r: SeparationRecord) = write(recordFile(vocals, r.songId), r)

    fun generatedInstrumental(songId: String): SeparationRecord? = read(recordFile(generated, songId))
    fun putGeneratedInstrumental(r: SeparationRecord) = write(recordFile(generated, r.songId), r)

    fun externalInstrumental(songId: String): ExternalInstrumentalRecord? = read(recordFile(external, songId))
    fun putExternalInstrumental(r: ExternalInstrumentalRecord) = write(recordFile(external, r.songId), r)

    fun hasVocals(songId: String) = vocals.complete(songId)
    fun hasGeneratedInstrumental(songId: String) = generated.complete(songId)
    fun hasExternalInstrumental(songId: String) = external.complete(songId)

    fun instrumentalKind(songId: String): InstrumentalKind = when {
        hasGeneratedInstrumental(songId) -> InstrumentalKind.GENERATED
        hasExternalInstrumental(songId) -> InstrumentalKind.EXTERNAL
        else -> InstrumentalKind.ORIGINAL
    }

    /**
     * Takes the PC's whole stem [part] as [songId]'s vocals (docs/pc-library-sync.md, "Delivery to the phone"): 16-bit
     * stereo at [rate], [totalFrames] long. It is moved in one step (a failure leaves the old vocals in place) and its
     * meta written as the phone's own separations write it ([PC_SEPARATION_METHOD]). False when the part isn't the size
     * the frames ask for, or can't be moved.
     */
    fun adoptPcStem(songId: String, rate: Int, totalFrames: Long, part: File): Boolean {
        if (rate <= 0 || totalFrames <= 0 || !part.isFile || part.length() != totalFrames * StemStore.BYTES_PER_FRAME) return false
        return try {
            java.nio.file.Files.move(part.toPath(), vocals.pcm(songId).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            vocals.writeMeta(songId, StemStore.Meta(rate, totalFrames, complete = true, method = PC_SEPARATION_METHOD))
            true
        } catch (e: Throwable) {
            false
        }
    }

    /** Forgets this song's generated vocals and instrumental; an imported instrumental is kept. */
    fun deleteGeneratedAudio(songId: String) {
        vocals.delete(songId); generated.delete(songId)
        recordFile(vocals, songId).delete(); recordFile(generated, songId).delete()
    }

    /** How much room the generated audio takes, for Settings. */
    fun bytes(): Long = vocals.bytes() + generated.bytes() + external.bytes()

    /** Clears generated vocals and instrumentals. Imported instrumentals are the listener's, so they stay. */
    fun clearAudio() { vocals.clear(); generated.clear() }

    /**
     * Trims generated audio to [limit], keeping the playing and queued songs (and every imported instrumental). 0 (or
     * less) is no limit. Each store gets the share of the room its size had, so work that only fills one of them isn't
     * cut to half the room the listener chose.
     */
    fun trim(limit: Long, keep: Set<String>) {
        if (limit <= 0) return
        val total = bytes()
        if (total <= limit) return
        for (store in listOf(vocals, generated)) {
            store.trim((limit.toDouble() * store.bytes() / total).toLong(), keep)
        }
    }

    /**
     * The separated vocals as a WAV in [out], for the sheet's own preview (the store's PCM has no header, so no player
     * could open it). Null when there are no vocals.
     */
    fun vocalsWav(songId: String, out: File): File? {
        val meta = vocals.meta(songId) ?: return null
        val reader = vocals.reader(songId) ?: return null
        val frames = meta.totalFrames
        return try {
            java.io.BufferedOutputStream(out.outputStream(), 1 shl 16).use { sink ->
                val data = frames * 4
                val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray())
                header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2)
                header.putInt(meta.rate).putInt(meta.rate * 4).putShort(4).putShort(16)
                header.put("data".toByteArray()).putInt(data.toInt())
                sink.write(header.array())
                val samples = FloatArray(24_000 * 2)
                val bytes = java.nio.ByteBuffer.allocate(samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                var at = 0L
                while (at < frames) {
                    val n = minOf(24_000L, frames - at).toInt()
                    reader.read(at, n, samples)
                    bytes.clear()
                    for (i in 0 until n * 2) bytes.putShort((samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                    sink.write(bytes.array(), 0, n * 4)
                    at += n
                }
            }
            out
        } catch (e: Throwable) {
            null
        } finally {
            runCatching { reader.close() }
        }
    }

    /** The overlay on [lyrics]: the generated words applied to the original lines, or [lyrics] when they don't fit. */
    fun apply(lyrics: Lyrics, record: AlignmentRecord): Lyrics {
        if (record.lines.isEmpty()) return lyrics
        val byIndex = record.lines.associateBy { it.index }
        var applied = 0
        var mismatched = 0
        val out = lyrics.lines.mapIndexed { i, line ->
            val gen = byIndex[i] ?: return@mapIndexed line
            if (line.isGap != gen.isGap || line.text != gen.text) { mismatched++; return@mapIndexed line }
            // Line-synced lyrics keep their own line stamps; a plain line takes the generated span. The PC's words are
            // trusted to widen a line: sung before the source's stamp (Apple's line times ran half a second late on a
            // real song, so its first words were squeezed after it and tapping the line skipped them), the line opens at
            // its first word; held past the source's end, it closes at its last.
            val fromPc = record.modelVersion.startsWith(PC_MODEL_PREFIX)
            val firstWord = gen.words.firstOrNull()?.startMs
            val lastWord = gen.words.lastOrNull()?.endMs
            val time = when {
                line.timeMs < 0 -> gen.timeMs.coerceAtLeast(0)
                fromPc && firstWord != null && firstWord in 0 until line.timeMs -> firstWord
                else -> line.timeMs
            }
            var end = when {
                line.endMs <= line.timeMs -> gen.endMs.coerceAtLeast(time)
                fromPc && lastWord != null && lastWord > line.endMs -> lastWord
                else -> line.endMs
            }
            // An unreliable alignment can leave a line with no span at all (every word at one instant, and a source
            // with start times only taking that instant as its own). The room up to the next line is used instead —
            // decided *before* the words are fitted, or every word clamps to that one instant and none of them moves.
            if (end <= time) {
                // The source may have no stamps at all (plain lyrics): the next *generated* line is what follows it.
                val next = record.lines.filter { it.index > i && !it.isGap }.map { it.timeMs }.filter { it > time }.minOrNull()
                end = (next ?: (time + 4_000L)).coerceAtLeast(time + 400L)
            }
            val words = fitWords(gen.words, line.text, time, end)
            if (words.isEmpty()) return@mapIndexed line
            applied++
            // Generated words are a change to the words only; every other field (background vocals, alignment side,
            // source readings, the line's own text and stamps) stays exactly as the source had it.
            line.copy(timeMs = time, endMs = end, words = words)
        }
        if (applied == 0) return lyrics
        // A line the record doesn't know stays as it was; a different text for the same index is a stale result.
        if (mismatched > maxOf(2, lyrics.lines.size / 10)) return lyrics
        return if (lyrics.synced) lyrics.copy(lines = out) else lyrics.copy(synced = true, lines = out)
    }

    /**
     * Keeps the original line's characters: word texts are the record's, and anything the generated words don't cover
     * (an unusual symbol at an edge) is attached to the word beside it so the line still reads exactly as written.
     */
    private fun fitWords(words: List<AlignedWord>, text: String, lineStart: Long, lineEnd: Long): List<LyricWord> {
        if (words.isEmpty()) return emptyList()
        // The generated words were built from this same line, so their texts normally add up to it. When they don't
        // (a source with odd spacing), only the words that are found in order are used.
        val joined = words.joinToString("") { it.text }
        if (joined != text && joined.trim() != text.trim()) {
            val found = ArrayList<LyricWord>()
            var at = 0
            for (w in words) {
                val i = text.indexOf(w.text.trim(), at)
                if (i < 0) continue
                found += w.toLyricWord()
                at = i + w.text.trim().length
            }
            return if (found.isEmpty()) emptyList() else repairInstants(found, lineEnd)
        }
        // Timings never leave their line: a generated word two seconds outside it is clamped, and the quality check has
        // already flagged the result. The line's own stamp stays the source's.
        val fitted = words.map { w ->
            val s = w.startMs.coerceIn(lineStart, lineEnd.coerceAtLeast(lineStart))
            val e = w.endMs.coerceIn(s, lineEnd.coerceAtLeast(s))
            w.copy(startMs = s, endMs = e).toLyricWord()
        }
        // A line that opens with words the model couldn't time is filled up to the first word it could: the timed ones
        // keep their stamps, and the untimed run before them is placed backwards from that stamp at a natural pace, so
        // the line doesn't light its opening all at once. Nothing the model timed is rewritten.
        val repaired = repairInstants(fitted, lineEnd)
        // …unless the model's answer for the line is simply broken: a few words squeezed into an instant while one
        // swallows the rest, words out of order, or one left at a single point. Then its start and end are worth keeping
        // and its spacing is not, so the line is shared out between them by text length. That is what "ここにはボクが"
        // in 160 ms and "いて" over 1.76 s comes to.
        return if (brokenSpacing(repaired)) spreadBetween(repaired) else repaired
    }

    /** Whether the line's word timings can't be a real answer: out of order, an instant word, or one taking all of it. */
    private fun brokenSpacing(words: List<LyricWord>): Boolean {
        if (words.size < 2) return words.any { it.endMs <= it.startMs }
        if (words.zipWithNext().any { (a, b) -> b.startMs < a.startMs }) return true
        if (words.any { it.endMs <= it.startMs }) return true
        if (words.size < 3) return false
        val spans = words.map { it.endMs - it.startMs }.sorted()
        if (spans.first() >= 60) return false
        return spans.last() > spans[spans.size / 2].coerceAtLeast(1) * 3
    }

    /** The words shared out by text length between the line's own first and last word, so both ends stay where they were. */
    private fun spreadBetween(words: List<LyricWord>): List<LyricWord> {
        val from = words.first().startMs
        val to = words.last().endMs
        if (to <= from) return words
        val letters = words.sumOf { maxOf(1, it.text.trimEnd().length) }
        var at = from
        return words.map { w ->
            val share = (to - from) * maxOf(1, w.text.trimEnd().length) / letters
            w.copy(startMs = at, endMs = (at + share).coerceAtLeast(at + 1)).also { at += share }
        }
    }

    /** Roughly how long a character takes to sing, when a word's own time has to be guessed. */
    private val perCharacterMs = 130L

    /**
     * A word the model gave no duration to (its start and end are the same instant) is given a time that respects every
     * stamp around it: a run at the start of a line ends where the first timed word starts and is packed backwards at
     * [perCharacterMs] a character (never before the line's start); a run at the end starts where the last timed word
     * ended; a run in the middle fills the gap between them by text length. The record itself is left as the model
     * answered (its quality line already says the timings are doubtful).
     */
    private fun repairInstants(words: List<LyricWord>, lineEnd: Long): List<LyricWord> {
        if (words.none { it.endMs <= it.startMs }) return words
        val out = words.toMutableList()
        var i = 0
        while (i < out.size) {
            val first = out[i]
            if (first.endMs > first.startMs) { i++; continue }
            var last = i
            while (last + 1 < out.size && out[last + 1].endMs <= out[last + 1].startMs) last++
            val nextStart = (last + 1 until out.size).firstOrNull { out[it].endMs > out[it].startMs }?.let { out[it].startMs }
            val run = i..last
            val letters = run.sumOf { maxOf(1, out[it].text.trimEnd().length) }
            val natural = perCharacterMs * letters
            val previousEnd = if (i > 0) out[i - 1].endMs else first.startMs
            val from: Long
            val to: Long
            when {
                nextStart == null -> {
                    from = maxOf(first.startMs, previousEnd)
                    to = from + minOf(natural, (lineEnd - from).coerceAtLeast(0))
                }
                i == 0 -> {
                    to = nextStart
                    from = to - minOf(natural, (to - first.startMs).coerceAtLeast(0))
                }
                else -> {
                    from = maxOf(first.startMs, previousEnd)
                    to = nextStart
                }
            }
            if (to <= from) { i = last + 1; continue }
            var at = from
            for (k in run) {
                val share = (to - from) * maxOf(1, out[k].text.trimEnd().length) / letters
                out[k] = out[k].copy(startMs = at, endMs = (at + share).coerceAtLeast(at + 1))
                at += share
            }
            i = last + 1
        }
        return out
    }

    private inline fun <reified T> read(f: File): T? = runCatching { json.decodeFromString<T>(f.readText()) }.getOrNull()

    private fun write(f: File, value: Any) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        val text = when (value) {
            is AlignmentRecord -> json.encodeToString(AlignmentRecord.serializer(), value)
            is SeparationRecord -> json.encodeToString(SeparationRecord.serializer(), value)
            is ExternalInstrumentalRecord -> json.encodeToString(ExternalInstrumentalRecord.serializer(), value)
            is PcAlignPlan -> PcAlignFinish.canonicalJson(value)
            is Song -> json.encodeToString(Song.serializer(), value)
            is Map<*, *> -> json.encodeToString(
                kotlinx.serialization.builtins.MapSerializer(String.serializer(), String.serializer()),
                @Suppress("UNCHECKED_CAST") (value as Map<String, String>),
            )
            else -> error("unknown record")
        }
        tmp.writeText(text)
        if (!tmp.renameTo(f)) { f.delete(); tmp.copyTo(f, overwrite = true); tmp.delete() }
    }
}

/** Stable keys for caching: the lyrics' exact text and timings, and the song's audio identity. */
object EnhanceKeys {
    /** Everything about [lyrics] that the generated words depend on, including the source's own line stamps. */
    fun lyricsHash(lyrics: Lyrics): String {
        val sb = StringBuilder()
        sb.append(lyrics.synced).append('\u0001')
        for (line in lyrics.lines) {
            // The source's own word timings don't change what the aligner is asked to time: the line's text and stamps
            // do. Including them would make a word-timed source and the same source stripped for alignment look like two
            // different lyrics versions, and a fresh alignment would never be shown on the word-timed copy.
            sb.append(line.timeMs).append('\u0002').append(line.endMs).append('\u0002')
                .append(line.isGap).append('\u0002').append(line.text).append('\u0003')
        }
        return sha256(sb.toString().toByteArray())
    }

    /** A song's identity as the enhancement features see it: which recording, and how long it is. */
    fun audioKey(song: Song): String = buildString {
        append(song.id).append('|').append(song.isLocal).append('|').append(song.durationSec)
        if (song.isLocal) append('|').append(song.title)
    }

    fun settingsKey(usedVocals: Boolean, language: String): String = "$usedVocals|$language|v1"

    /**
     * A cheap fingerprint of the audio on the phone: its length and SHA-256 over the first and last 128 KB (and from
     * the middle of files over 1 MB). Two different masters of a song almost always differ in length or at an edge; a
     * full hash would read gigabytes on the main path. Null when the audio isn't on the phone.
     */
    fun fingerprint(file: File): String? {
        if (!file.isFile) return null
        val md = MessageDigest.getInstance("SHA-256")
        val len = file.length()
        md.update(longBytes(len))
        file.inputStream().buffered().use { input ->
            val head = ByteArray(minOf(128 * 1024L, len).toInt())
            var got = 0
            while (got < head.size) { val n = input.read(head, got, head.size - got); if (n < 0) break; got += n }
            md.update(head, 0, got)
        }
        if (len > 1024 * 1024) {
            java.io.RandomAccessFile(file, "r").use { raf ->
                for (at in longArrayOf(len / 2 - 64 * 1024, len - 128 * 1024)) {
                    val n = 128 * 1024
                    val b = ByteArray(n)
                    raf.seek(at.coerceAtLeast(0))
                    var got = 0
                    while (got < n) { val r = raf.read(b, got, n - got); if (r < 0) break; got += r }
                    md.update(b, 0, got)
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun longBytes(v: Long) = ByteArray(8) { i -> (v ushr (8 * i)).toByte() }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
