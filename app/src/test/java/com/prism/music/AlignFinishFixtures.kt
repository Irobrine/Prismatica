package com.prism.music

import com.prism.music.bridge.BridgeProtocol
import com.prism.music.data.enhance.AlignLanguage
import com.prism.music.data.enhance.AlignUnit
import com.prism.music.data.enhance.ChunkPlanner
import com.prism.music.data.enhance.CreditLines
import com.prism.music.data.enhance.LyricsUnits
import com.prism.music.data.enhance.PcAlignFinish
import com.prism.music.data.enhance.PcAlignPlan
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.RubySpan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Golden fixtures for the PC's C# port of the phone's finishing tail (docs/pc-library-sync.md, "Lyrics timed on the
 * PC", package 6b): per case the inputs [PcAlignFinish.finish] takes (the plan, the answers by readings and as written,
 * the lyric lines, the 20 ms RMS envelope) and what it made of them (the units, their certainty, the averaged
 * confidence, the quality and the overlay lines). They live in `pc-bridge/tests/fixtures/align/` and are read by
 * `pc-bridge/tests/PrismaticaBridge.Tests/AlignFinishGoldenTests.cs`.
 *
 * Every run generates them twice (they must come out the same) and compares them with the files on disk, so they never
 * drift from the phone's code: a change to the tail fails here until they're written again with
 * `PRISM_WRITE_ALIGN_FIXTURES=1` (environment variable or system property).
 *
 * Inputs are made without any library maths that could differ between JVMs (java.util.Random and float arithmetic
 * only); the RMS envelope and the answers' confidence go as raw float bits, the certainty as the bytes the wire carries.
 */
class AlignFinishFixtures {

    @Test
    fun fixturesMatchTheFinish() {
        val first = generate()
        val second = generate()
        assertEquals("the same files both times", first, second)
        val dir = fixtureDir()
        val write = System.getenv(WRITE_FLAG) == "1" || System.getProperty(WRITE_FLAG) == "1"
        if (write) {
            dir.mkdirs()
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") && it.name !in first }?.forEach { it.delete() }
            for ((name, text) in first) File(dir, name).writeText(text, Charsets.UTF_8)
            println("AlignFinishFixtures: wrote ${first.size} files to $dir")
            return
        }
        val problems = ArrayList<String>()
        for ((name, text) in first) {
            val f = File(dir, name)
            when {
                !f.exists() -> problems += "$name is missing"
                f.readText(Charsets.UTF_8).replace("\r\n", "\n") != text -> problems += "$name differs from what finish() makes now"
            }
        }
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") && it.name !in first }?.forEach {
            problems += "${it.name} is on disk but no case makes it"
        }
        if (problems.isNotEmpty()) fail("align fixtures in $dir are out of date (regenerate with $WRITE_FLAG=1):\n  " + problems.joinToString("\n  "))
    }

    /** `pc-bridge/tests/fixtures/align` under the repository root (the app module's tests run in `app/`). */
    private fun fixtureDir(): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            if (File(d, "settings.gradle.kts").exists() && File(d, "pc-bridge").isDirectory) return File(d, "pc-bridge/tests/fixtures/align")
            d = d.parentFile
        }
        error("repository root not found from ${File("").absolutePath}")
    }

    // ------------------------------------------------------------------ Cases

    /** What the model gets wrong in a case's answers. */
    private class Faults(
        /** This line sung [lateMs] after where the answer's other lines put it (the whole line late). */
        val lateLine: Int = -1,
        val lateMs: Long = 650,
        /** Units 2–4 of this line piled onto the one before. */
        val piledLine: Int = -1,
        /** This line's first unit left with the line before, across the break. */
        val leftBehindLine: Int = -1,
        /** One unit in this many has no length (0: none). */
        val noLengthEvery: Int = 7,
        /** The model guessing about this line (a reading that isn't what's sung). */
        val doubtLine: Int = -1,
        /** The model sure of this line (as written). */
        val sureLine: Int = -1,
        /** The model guessing about every unit. */
        val allDoubtful: Boolean = false,
    )

    private class Case(
        val name: String,
        val description: String,
        val lines: List<LyricLine>,
        val language: AlignLanguage,
        val ruby: List<List<RubySpan>>?,
        val durationMs: Long,
        /** Where each line is really sung (null: not sung): what the answers and the voice follow. */
        val sung: List<LongRange?>,
        /** Null: the plan as PcAlignFinish.plan makes it (the whole song in one piece); else pieces this long. */
        val chunkMs: Long? = null,
        val asWritten: Boolean = false,
        val certainty: Boolean = true,
        val readingFaults: Faults = Faults(),
        val writtenFaults: Faults = Faults(),
        /** The envelope's frames (null: the whole song). */
        val rmsFrames: Int? = null,
        val seed: Long,
    )

    private val japanese = listOf(
        LyricLine(0, "作詞：やなぎなぎ", 900),
        LyricLine(1_000, "春風が吹いて", 4_000),
        LyricLine(5_000, "君の声を聴いた", 9_000),
        LyricLine(9_000, "", 12_000, isGap = true),
        LyricLine(12_000, "夜空に光る星", 16_000),
        LyricLine(16_500, "ありがとう", 19_000),
    )

    private val japaneseRuby = listOf(
        emptyList(),
        listOf(RubySpan(0, 2, "しゅんぷう"), RubySpan(3, 4, "ふ")),
        listOf(RubySpan(0, 1, "きみ"), RubySpan(2, 3, "こえ"), RubySpan(4, 5, "き")),
        emptyList(),
        listOf(RubySpan(0, 2, "よぞら"), RubySpan(3, 4, "ひか"), RubySpan(5, 6, "ほし")),
        emptyList(),
    )

    private val japaneseSung = listOf(null, 1_100L..3_900L, 5_050L..8_950L, null, 12_300L..15_800L, 16_600L..18_700L)

    private val latin = listOf(
        LyricLine(2_000, "Hello, darling — can you hear me?", 5_500),
        LyricLine(6_000, "I've been waiting all night long", 9_500),
        LyricLine(10_000, "", 12_500, isGap = true),
        LyricLine(12_800, "Running through the city lights (oh!)", 16_000),
        LyricLine(16_400, "Don't let go", 18_500),
    )

    private val latinSung = listOf(2_100L..5_300L, 6_100L..9_300L, null, 12_900L..15_800L, 16_500L..18_300L)

    private fun cases(): List<Case> = listOf(
        Case(
            "ja_readings_and_written", "Japanese with readings, both answers with certainty: line 1's reading isn't what's sung " +
                "(taken as written), line 2 piled up, line 4's first unit left across the break, line 5 late; a credit line on top",
            japanese, AlignLanguage.JAPANESE, japaneseRuby, 20_000, japaneseSung,
            asWritten = true,
            readingFaults = Faults(lateLine = 5, piledLine = 2, leftBehindLine = 4, doubtLine = 1),
            writtenFaults = Faults(lateLine = 5, piledLine = 2, leftBehindLine = 4, sureLine = 1),
            seed = 1,
        ),
        Case(
            "ja_pieces_no_certainty", "Japanese with readings in 8 s pieces, readings only, from a PC that doesn't say how sure " +
                "it was (the pieces' confidence averaged by units)",
            japanese, AlignLanguage.JAPANESE, japaneseRuby, 20_000, japaneseSung, chunkMs = 8_000, certainty = false,
            readingFaults = Faults(lateLine = 5, piledLine = 2), seed = 3,
        ),
        Case(
            "latin", "English, punctuation and a dash, readings only with certainty; line 3 piled up, words with no length",
            latin, AlignLanguage.ENGLISH, null, 20_000, latinSung,
            readingFaults = Faults(piledLine = 3, noLengthEvery = 4), seed = 5,
        ),
        Case(
            "credits_plain", "Plain lyrics (no stamps) with credit lines at both ends and a gap in the middle",
            listOf(
                LyricLine(-1, "作詞・作曲：kz"),
                LyricLine(-1, "Lyrics by Someone"),
                LyricLine(-1, "風が吹いている"),
                LyricLine(-1, "遠くの空へ"),
                LyricLine(-1, "", isGap = true),
                LyricLine(-1, "ずっと待ってる"),
                LyricLine(-1, "また明日"),
                LyricLine(-1, "℗ 2024 Example Records"),
                LyricLine(-1, "https://example.com/song"),
            ),
            AlignLanguage.JAPANESE, null, 16_000,
            listOf(null, null, 1_000L..3_400L, 3_800L..6_000L, null, 8_500L..11_000L, 11_400L..13_200L, null, null),
            seed = 7,
        ),
        Case(
            "late_lines", "Line times about 1.6 s early against the recording (another master), line 1 sung 1.1 s later still and " +
                "line 3's first word left across the break: the lines are anchored onto their own times plus the song's offset",
            latin, AlignLanguage.ENGLISH, null, 22_000,
            listOf(3_600L..6_800L, 8_700L..10_900L, null, 14_300L..17_400L, 17_900L..19_900L),
            readingFaults = Faults(leftBehindLine = 3, noLengthEvery = 0), seed = 11,
        ),
        Case(
            "low_certainty", "Japanese, the model guessing about every unit: each line shared out along the voice",
            japanese, AlignLanguage.JAPANESE, japaneseRuby, 20_000, japaneseSung,
            readingFaults = Faults(allDoubtful = true, noLengthEvery = 3), seed = 13,
        ),
        Case(
            "missing_words", "English with half the words given no length and piles in two lines: the onsets and the " +
                "carried ends set their lengths",
            latin, AlignLanguage.ENGLISH, null, 20_000, latinSung,
            readingFaults = Faults(piledLine = 0, lateLine = 4, lateMs = 400, noLengthEvery = 2), seed = 17,
        ),
        Case(
            "short_audio", "Japanese whose envelope covers only the first 8 s (the rest of the words have no voice under them)",
            japanese, AlignLanguage.JAPANESE, japaneseRuby, 20_000, japaneseSung, asWritten = true,
            readingFaults = Faults(piledLine = 4), writtenFaults = Faults(piledLine = 4), rmsFrames = 400, seed = 19,
        ),
        Case(
            "no_audio", "English with an empty envelope (no voice known at all)",
            latin, AlignLanguage.ENGLISH, null, 20_000, latinSung, readingFaults = Faults(piledLine = 1), rmsFrames = 0, seed = 23,
        ),
    )

    // ------------------------------------------------------------------ Inputs

    private fun planOf(c: Case): PcAlignPlan {
        if (c.chunkMs == null) return PcAlignFinish.plan(c.lines, c.durationMs, c.language, c.ruby)!!
        val source = CreditLines.strip(c.lines)
        val sent: List<Pair<ChunkPlanner.Plan, List<AlignUnit>>> = ChunkPlanner.plans(source, c.durationMs, c.language, c.chunkMs, c.ruby, maxUnits = 4000)
            .map { p -> p to LyricsUnits.perCharacter(p.units, c.language).filter { it.spoken.isNotBlank() } }
            .filter { it.second.isNotEmpty() }
        return PcAlignPlan.of(sent)
    }

    /** One answer as the wire carries it: times, the confidence, certainty as bytes (null: not sent). */
    private class Answer(val confidence: Float, val starts: LongArray, val ends: LongArray, val certainty: IntArray?) {
        fun piece() = BridgeProtocol.AlignedPiece(confidence, starts, ends, certainty?.let { b -> FloatArray(b.size) { (b[it] and 0xFF) / 255f } })
    }

    private fun answer(c: Case, plan: PcAlignPlan, f: Faults, seed: Long): List<Answer> {
        val r = Random(seed)
        return plan.pieces.map { p ->
            val n = p.units.size
            val starts = LongArray(n)
            val ends = LongArray(n)
            val certainty = IntArray(n)
            for ((i, u) in p.units.withIndex()) {
                val span = c.sung.getOrNull(u.line) ?: (0L..1_000L)
                val inLine = p.units.filter { it.line == u.line }
                val k = inLine.indexOf(u)
                val shift = if (u.line == f.lateLine) f.lateMs else 0L
                val per = ((span.last - span.first - 300) / inLine.size).coerceAtLeast(20)
                var s = span.first + 100 + per * k + shift + r.nextInt(80) - 40
                var e = s + per - r.nextInt(per.coerceAtMost(120).toInt())
                if (f.noLengthEvery > 0 && r.nextInt(f.noLengthEvery) == 0) e = s
                if (u.line == f.leftBehindLine && k == 0) {
                    val before = c.sung.subList(0, u.line).lastOrNull { it != null }
                    if (before != null) { s = before.last - 250; e = s }
                }
                if (u.line == f.piledLine && k in 2..4 && i > 0) { s = starts[i - 1] + 20; e = s + 10 }
                starts[i] = max(0, s); ends[i] = max(0, e)
                val sure = when {
                    f.allDoubtful -> 0.02f + r.nextFloat() * 0.08f
                    u.line == f.sureLine -> 0.5f + r.nextFloat() * 0.2f
                    u.line == f.doubtLine -> 0.05f + r.nextFloat() * 0.06f
                    r.nextInt(9) == 0 -> 0.08f
                    else -> 0.15f + r.nextFloat() * 0.6f
                }
                certainty[i] = (sure * 255f).roundToInt().coerceIn(0, 255)
            }
            Answer(0.2f + r.nextFloat() * 0.3f, starts, ends, if (c.certainty) certainty else null)
        }
    }

    /** Voice (with a breath now and then) where lines are sung, a hum and short clicks elsewhere. */
    private fun rms(c: Case): FloatArray {
        val r = Random(c.seed * 31 + 5)
        val frames = c.rmsFrames ?: (c.durationMs / 20).toInt()
        return FloatArray(frames) { f ->
            val ms = f * 20L
            val sung = c.sung.any { it != null && ms in it }
            when {
                sung && f % 37 in 0..1 -> 0.01f + 0.01f * r.nextFloat() // a breath
                sung -> 0.1f + 0.08f * r.nextFloat()
                f % 115 == 0 -> 0.15f // a click: under three frames
                else -> 0.002f * r.nextFloat()
            }
        }
    }

    // ------------------------------------------------------------------ JSON

    private val json = Json { prettyPrint = true }

    private fun bits(v: Float) = JsonPrimitive(v.toRawBits())

    private fun answersJson(answers: List<Answer>?): JsonElement = answers?.let { list ->
        buildJsonArray {
            for (a in list) add(buildJsonObject {
                put("confidenceBits", bits(a.confidence))
                put("confidence", a.confidence)
                put("starts", JsonArray(a.starts.map { JsonPrimitive(it) }))
                put("ends", JsonArray(a.ends.map { JsonPrimitive(it) }))
                put("certainty", a.certainty?.let { b -> JsonArray(b.map { JsonPrimitive(it) }) } ?: JsonNull)
            })
        }
    } ?: JsonNull

    private fun generate(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (c in cases()) {
            val plan = planOf(c)
            val readings = answer(c, plan, c.readingFaults, c.seed)
            val written = if (c.asWritten) answer(c, plan, c.writtenFaults, c.seed + 1000) else null
            if (c.asWritten) assertTrue("${c.name}: as written only goes with readings", plan.readings)
            val rms = rms(c)
            val done = PcAlignFinish.finish(plan, readings.map { it.piece() }, written?.map { it.piece() }, c.lines, rms)
            val doc = buildJsonObject {
                put("name", c.name)
                put("description", c.description)
                put("minConfidence", PcAlignFinish.MIN_CONFIDENCE)
                put("input", buildJsonObject {
                    put("plan", buildJsonArray {
                        for (p in plan.pieces) add(buildJsonObject {
                            put("fromMs", p.fromMs); put("toMs", p.toMs)
                            put("units", buildJsonArray {
                                for (u in p.units) add(buildJsonObject {
                                    put("spoken", u.spoken); put("clean", u.clean); put("line", u.line)
                                    put("start", u.start); put("end", u.end); put("group", u.group)
                                })
                            })
                        })
                    })
                    put("readings", answersJson(readings))
                    put("asWritten", answersJson(written))
                    put("lines", buildJsonArray {
                        for (l in c.lines) add(buildJsonObject {
                            put("timeMs", l.timeMs); put("text", l.text); put("endMs", l.endMs); put("isGap", l.isGap)
                        })
                    })
                    put("rmsBits", JsonArray(rms.map { bits(it) }))
                })
                put("output", buildJsonObject {
                    put("units", buildJsonArray {
                        for (u in done.units) add(buildJsonObject {
                            put("clean", u.clean); put("start", u.start); put("end", u.end); put("group", u.group)
                            put("startMs", u.startMs); put("endMs", u.endMs); put("line", u.line)
                        })
                    })
                    put("certainty", JsonArray(done.certainty.map { JsonPrimitive(it) }))
                    put("averageConfidence", done.averageConfidence)
                    put("quality", buildJsonObject {
                        val q = done.quality
                        put("confidence", q.confidence); put("phonetic", q.phonetic); put("monotonic", q.monotonic)
                        put("vocalActivity", q.vocalActivity); put("score", q.score); put("reliable", q.reliable)
                        put("reasons", JsonArray(q.reasons.map { JsonPrimitive(it) }))
                    })
                    put("lines", buildJsonArray {
                        for (l in done.lines) add(buildJsonObject {
                            put("index", l.index); put("text", l.text); put("timeMs", l.timeMs); put("endMs", l.endMs); put("isGap", l.isGap)
                            put("words", buildJsonArray {
                                for (w in l.words) add(buildJsonObject {
                                    put("startMs", w.startMs); put("endMs", w.endMs); put("text", w.text)
                                    put("parts", buildJsonArray {
                                        for (p in w.parts) add(buildJsonObject { put("startMs", p.startMs); put("endMs", p.endMs); put("length", p.length) })
                                    })
                                })
                            })
                        })
                    })
                })
            }
            out["${c.name}.json"] = json.encodeToString(JsonElement.serializer(), doc) + "\n"
        }
        return out
    }

    private companion object {
        const val WRITE_FLAG = "PRISM_WRITE_ALIGN_FIXTURES"
    }
}
