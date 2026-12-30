package com.prism.music.data.lyrics

import com.prism.music.R
import com.prism.music.tr
import android.os.Build
import com.prism.music.data.ModelStore
import com.prism.music.data.db.RomanizedDao
import com.prism.music.data.db.RomanizedEntity
import com.prism.music.data.lyrics.roman.Cyrillic
import com.prism.music.data.lyrics.roman.Greek
import com.prism.music.data.lyrics.roman.Hangul
import com.prism.music.data.lyrics.roman.Japanese
import com.prism.music.data.lyrics.roman.JapaneseEngine
import com.prism.music.data.lyrics.roman.JapaneseKanji
import com.prism.music.data.lyrics.roman.JapaneseReader
import com.prism.music.data.lyrics.roman.Kana
import com.prism.music.data.lyrics.roman.Script
import com.prism.music.data.lyrics.roman.SudachiJapanese
import com.prism.music.data.lyrics.roman.plainLatin
import com.prism.music.data.lyrics.RubySpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Lyrics in Latin letters, so a song in a script the listener can't read can still be sung along to.
 *
 * Each line goes to the best engine for its script: on the phone for Korean (Revised Romanization), Japanese (Kuromoji's
 * or Sudachi's readings, whichever dictionary is downloaded and chosen; kana alone without one), Cyrillic and Greek, which
 * keep a karaoke line's word timings; Google Translate's romanization (the endpoint [LyricsTranslator] uses) for Chinese
 * (pinyin), Arabic, Hebrew, the Indian scripts and the rest, spread over the line's timing; and Android's own
 * transliterator when that can't be reached. Results are kept per song, so they work offline after the first time.
 *
 * Google's romanization is line-level and has no ruby, so a line the local reader can read uses that reader for both
 * the romanization and the furigana. Google stays the fallback when no local dictionary can read the line.
 */
class Romanizer(
    private val http: OkHttpClient,
    private val dao: RomanizedDao,
    private val models: ModelStore,
    private val scope: CoroutineScope,
    /** Songs the listener turned romanization on (true) or off (false) for, from the player's ⋯ menu. */
    private val songPrefs: android.content.SharedPreferences? = null,
    /** The Japanese reader to use without the downloaded dictionary (tests read from Kuromoji's own). */
    private val japaneseForTests: Japanese? = null,
    /** Furigana's number+counter setting: true puts the number and the counter on their own spans/readings. */
    private val furiganaParts: () -> Boolean = { false },
) {
    private val _overrides = MutableStateFlow(
        songPrefs?.all?.filterKeys { !it.startsWith(READ_AS_PREFIX) }?.mapNotNull { (k, v) -> (v as? Boolean)?.let { k to it } }?.toMap().orEmpty()
    )

    /**
     * Songs the listener said are Japanese (true) or not (false), whatever their letters suggest (6.3): kept, so the
     * choice sticks over every later look-up and lyric source.
     */
    private val readAs = HashMap<String, Boolean>().apply {
        songPrefs?.all?.forEach { (k, v) -> if (k.startsWith(READ_AS_PREFIX) && v is Boolean) put(k.removePrefix(READ_AS_PREFIX), v) }
    }

    /** Sets (null: clears) whether [songId]'s lyrics are read as Japanese. */
    fun setJapanese(songId: String, japanese: Boolean?) {
        synchronized(readAs) { if (japanese == null) readAs.remove(songId) else readAs[songId] = japanese }
        songPrefs?.edit()?.apply { if (japanese == null) remove(READ_AS_PREFIX + songId) else putBoolean(READ_AS_PREFIX + songId, japanese) }?.apply()
    }

    /** The listener's own word on whether [songId] is Japanese, if they gave it. */
    fun japaneseChoice(songId: String): Boolean? = synchronized(readAs) { readAs[songId] }

    /**
     * Whether a song is Japanese: the listener's word for it, else any kana in its lyrics, title, artist or album
     * (6.3: a song of only kanji by "ヨルシカ" or on an album with kana was read as Chinese).
     */
    fun isJapanese(songId: String, lines: List<LyricLine>, title: String = "", artist: String = "", album: String = ""): Boolean =
        japaneseChoice(songId) ?: (listOf(title, artist, album).any { Script.KANA in Script.foreignIn(it) } ||
            lines.any { Script.KANA in Script.foreignIn(it.text) })
    /** Per-song choices: song id → romanized (even in the phone's own script) or not. */
    val overrides: StateFlow<Map<String, Boolean>> = _overrides

    fun setOverride(songId: String, on: Boolean?) {
        songPrefs?.edit()?.apply { if (on == null) remove(songId) else putBoolean(songId, on) }?.apply()
        _overrides.value = if (on == null) _overrides.value - songId else _overrides.value + (songId to on)
    }

    /**
     * A title in Latin letters, for finding it by typing (1.8.3, #363: "tori no uta" finds とりのうた): the phone's own
     * engines only (kana, Hangul, Cyrillic, Greek; kanji only once the Japanese dictionary is downloaded), never the
     * network. Null when it needs none, or no engine here can spell all of it.
     */
    suspend fun spellTitle(text: String): String? = withContext(Dispatchers.Default) {
        val scripts = Script.foreignIn(text)
        if (scripts.isEmpty()) return@withContext null
        val japanese = Script.KANA in scripts || (Script.HAN in scripts && japaneseReady)
        runCatching { localSpelling(LyricLine(0, text), scripts, japanese) }.getOrNull()?.first?.takeIf { it.isNotBlank() && it != text }
    }

    /**
     * A song's lyric lines in Latin letters, for lyrics mode's search ("saranghae" finds 사랑해): the phone's own engines
     * only, never the network, as [spellTitle]. A line in Latin letters, or one no engine here can spell, is null. A
     * Japanese song's kanji wait for its dictionary rather than being read as Chinese.
     */
    suspend fun spellLyricsForSearch(songId: String, lines: List<String>): List<String?> = withContext(Dispatchers.Default) {
        val japaneseSong = lines.any { Script.KANA in Script.foreignIn(it) }
        // What the player showed for the song (Google's spelling, when the phone couldn't read a line itself), so what's
        // typed from the romanized lyrics on screen is found.
        val saved = runCatching { shownSpellings(songId, lines) }.getOrNull()
        val shown = saved?.first
        lines.mapIndexed { i, text ->
            val scripts = Script.foreignIn(text)
            if (scripts.isEmpty()) return@mapIndexed null
            shown?.get(i)?.let { return@mapIndexed it }
            val local = runCatching { localSpelling(LyricLine(0, text), scripts, japaneseSong) }.getOrNull()?.first
                ?.takeIf { it.isNotBlank() && it != text }
            when {
                local != null -> local
                // A Japanese song's kanji wait for the dictionary (never read as Chinese), but its kana are spelled now:
                // the line's other words are found by them.
                japaneseSong -> Kana.romanize(text).takeIf { it != text }
                else -> com.prism.music.data.local.SearchTags.forText(text).firstOrNull()
            }
        } + saved?.second.orEmpty()
    }

    /**
     * The song's lyrics as the player last romanized them: lined up with [lines] (the lines in another script, in
     * order, are the lines it spelled) when they line up; when they don't (the player showed another source's lyrics,
     * with more or fewer lines), its spelled lines as they are, the second part, to be found by and shown themselves.
     */
    private suspend fun shownSpellings(songId: String, lines: List<String>): Pair<List<String?>?, List<String>>? {
        // What the player showed, line by line with the line it spells: found by the line's text, whichever lyrics.
        runCatching { dao.get(shownKey(songId)) }.getOrNull()?.let { e ->
            val pairs = runCatching { json.decodeFromString<List<List<String>>>(e.content) }.getOrNull().orEmpty().filter { it.size == 2 }
            if (pairs.isNotEmpty()) {
                fun key(s: String) = com.prism.music.data.LibrarySearch.norm(s).replace(" ", "")
                val byText = pairs.associate { key(it[0]) to it[1] }
                val used = HashSet<String>()
                val out = lines.map { l -> key(l).let { k -> byText[k]?.also { used += k } } }
                val rest = pairs.filter { key(it[0]) !in used }.map { it[1] }.distinct()
                return out to rest
            }
        }
        val saved = dao.inRange("$songId|", "$songId}", 4).filter { it.key.startsWith("$songId|") }
        val foreign = lines.indices.filter { Script.foreignIn(lines[it]).isNotEmpty() }
        val decoded = saved.mapNotNull { e ->
            runCatching { json.decodeFromString<List<Stored?>>(e.content) }.getOrNull()?.filterNotNull()?.map { it.t }
        }
        for (spelled in decoded) {
            if (spelled.size != foreign.size) continue
            val out = arrayOfNulls<String>(lines.size)
            foreign.forEachIndexed { k, i -> out[i] = spelled[k].takeIf { it.isNotBlank() && it != lines[i] } }
            return out.toList() to emptyList()
        }
        val unaligned = decoded.firstOrNull()?.map { it.replace('\n', ' ').trim() }
            ?.filter { it.isNotBlank() && Script.foreignIn(it).isEmpty() }?.distinct().orEmpty()
        return if (unaligned.isEmpty()) null else null to unaligned
    }

    private fun shownKey(songId: String) = "shown:$songId"

    /** Told the id of a song whose lyrics the player has just shown romanized (lyrics mode spells it again). */
    @Volatile var onShown: ((String) -> Unit)? = null
    private val shownSaved = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Keeps what the player shows for [songId], each line it spelled with the line itself, whether or not every line
     * could be spelled (the full entry is saved only then, so a song with a line Google didn't answer was shown
     * romanized and never kept): lyrics mode finds the song by what's on screen. Merged with what was kept before.
     */
    private fun keepShown(songId: String, lines: List<LyricLine>, result: List<LyricLine?>) {
        val pairs = ArrayList<List<String>>()
        lines.forEachIndexed { i, l ->
            val r = result.getOrNull(i) ?: return@forEachIndexed
            if (r.text.isNotBlank() && r.text != l.text && Script.foreignIn(r.text).isEmpty()) pairs += listOf(l.text.trim(), r.text.trim())
            val bg = l.backgroundLine?.text
            val rbg = r.backgroundLine?.text
            if (bg != null && rbg != null && rbg.isNotBlank() && rbg != bg && Script.foreignIn(rbg).isEmpty()) pairs += listOf(bg.trim(), rbg.trim())
        }
        if (pairs.isEmpty()) return
        val hash = pairs.hashCode()
        if (shownSaved.put(songId, hash) == hash) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val before = dao.get(shownKey(songId))?.let { json.decodeFromString<List<List<String>>>(it.content) }.orEmpty()
                val merged = LinkedHashMap<String, String>()
                (before + pairs).filter { it.size == 2 }.forEach { merged[it[0]] = it[1] }
                if (merged.size == before.size && before.all { merged[it.getOrNull(0)] == it.getOrNull(1) }) return@runCatching
                dao.put(RomanizedEntity(shownKey(songId), json.encodeToString(merged.map { listOf(it.key, it.value) }), System.currentTimeMillis()))
                onShown?.invoke(songId)
            }
        }
    }

    /** The dictionary that reads Japanese now: Sudachi whenever it's on the phone, else IPADIC. */
    private fun localEngine(): JapaneseEngine? = when {
        japaneseForTests != null -> null
        models.ready(ModelStore.Model.SUDACHI) -> JapaneseEngine.SUDACHI
        models.ready(ModelStore.Model.JAPANESE) -> JapaneseEngine.IPADIC
        else -> null
    }

    /** The engine and its dictionary's version, for caches: a new download reads the songs again. */
    val readingKey: String
        get() = localEngine()?.let { "${it.name}:${it.model.sha256}" } ?: if (japaneseForTests != null) "test" else "none"

    /** Whether kanji can be read on the phone (Sudachi or IPADIC is downloaded). */
    val japaneseReady: Boolean get() = japaneseForTests != null || localEngine() != null

    /** Furigana uses the same reader as the romanization, so the two always agree. */
    val furiganaReady: Boolean get() = japaneseReady

    @Serializable
    internal data class Stored(val t: String, val w: List<String>? = null, val b: String? = null, val bw: List<String>? = null)

    private val json = Json { ignoreUnknownKeys = true }
    private val memory = object : LinkedHashMap<String, List<LyricLine?>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<LyricLine?>>?) = size > 24
    }

    private val _needsJapanese = MutableStateFlow(false)
    /** A Japanese song was shown without the reading data: kanji were spelled out by Google instead (less well). */
    val needsJapanese: StateFlow<Boolean> = _needsJapanese

    // Kuromoji takes tens of MB, Sudachi maps 330 MB of dictionary: loaded when a Japanese song needs it, let go a few
    // minutes after the last (Sudachi's is closed then, not just dropped).
    private val jaLock = Mutex()
    @Volatile private var japanese: Pair<JapaneseEngine, JapaneseReader>? = null
    private var releaseJob: Job? = null

    private suspend fun japaneseReader(): JapaneseReader? {
        japaneseForTests?.let { return it }
        val engine = localEngine() ?: return null
        val reader = jaLock.withLock {
            val held = japanese
            if (held?.first == engine) held.second
            else {
                // Another dictionary than the one loaded (the listener switched): let that one go first.
                held?.second?.let { runCatching { it.close() } }
                runCatching { withContext(Dispatchers.Default) { loadJapanese(engine) } }
                    .onFailure { android.util.Log.w("PrismRoman", "Couldn't load the Japanese dictionary: $it") }
                    .getOrNull()?.also { japanese = engine to it }
            }
        }
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(RELEASE_AFTER_MS)
            jaLock.withLock {
                japanese?.second?.let { runCatching { it.close() } }
                japanese = null
            }
        }
        return reader
    }

    /** Opens the chosen dictionary, unpacked by [ModelStore]. */
    private fun loadJapanese(engine: JapaneseEngine): JapaneseReader = when (engine) {
        JapaneseEngine.IPADIC -> Japanese.load(models.dir(engine.model))
        JapaneseEngine.SUDACHI -> SudachiJapanese.load(models.dir(engine.model))
    }

    /**
     * [lines] in Latin letters, line for line (null where a line needs none: it's already Latin, or in one of [skip],
     * the scripts the listener reads). Word-timed lines come back word-timed. [network] allows Google's romanization.
     *
     * Whether it's Japanese is decided for the whole song ([isJapanese]): the listener's word, else any kana in its
     * lyrics, [title], [artist] or [album]. A line of only kanji looks Chinese on its own (#370).
     */
    suspend fun romanize(
        songId: String, lines: List<LyricLine>, skip: Set<Script>, network: Boolean = true,
        title: String = "", artist: String = "", album: String = "",
    ): List<LyricLine?> =
        withContext(Dispatchers.Default) {
            val japaneseSong = isJapanese(songId, lines, title, artist, album)
            val jaReady = japaneseReady
            val key = savedKey(songId, lines, skip, japaneseSong)
            synchronized(memory) { memory[key] }?.let { keepShown(songId, lines, it); return@withContext it }
            runCatching { dao.get(key) }.getOrNull()?.let { saved ->
                runCatching { json.decodeFromString<List<Stored?>>(saved.content) }.getOrNull()?.takeIf { it.size == lines.size }?.let { stored ->
                    val rebuilt = lines.mapIndexed { i, l -> stored[i]?.let { rebuild(l, it) } }
                    synchronized(memory) { memory[key] = rebuilt }
                    keepShown(songId, lines, rebuilt)
                    return@withContext rebuilt
                }
            }

            fun wanted(text: String) = (Script.foreignIn(text) - skip)
            val out = arrayOfNulls<Stored>(lines.size)
            val online = ArrayList<Int>() // lines (or their background) for Google
            var complete = true
            var usedGoogleForJapanese = false
            for ((i, line) in lines.withIndex()) {
                if (line.isGap) continue
                val bg = line.backgroundLine
                val main = wanted(line.text)
                val back = bg?.let { wanted(it.text) }.orEmpty()
                if (main.isEmpty() && back.isEmpty()) continue
                val localMain = if (main.isEmpty()) null else localPieces(line, main, japaneseSong, network)
                val localBack = if (back.isEmpty() || bg == null) null else localPieces(bg, back, japaneseSong, network)
                if ((main.isEmpty() || localMain != null) && (back.isEmpty() || localBack != null)) {
                    out[i] = Stored(
                        t = localMain?.first ?: line.text, w = localMain?.second,
                        b = localBack?.first ?: bg?.text, bw = localBack?.second,
                    )
                    // Shown with the kanji the phone couldn't read, but not kept that way: Google may spell them later.
                    if (japaneseSong && !network && (unread(localMain?.first) || unread(localBack?.first))) complete = false
                } else {
                    online += i
                    if (japaneseSong && (Script.HAN in main || Script.HAN in back)) usedGoogleForJapanese = true
                }
            }
            if (usedGoogleForJapanese && !jaReady) _needsJapanese.value = true

            if (online.isNotEmpty()) {
                val texts = online.flatMap { i -> listOf(lines[i].text, lines[i].backgroundLine?.text.orEmpty()) }
                val answer = if (network) runCatching { google(texts, japaneseSong) }.onFailure {
                    if (it is CancellationException) throw it
                    android.util.Log.w("PrismRoman", "Google's romanization failed: $it")
                }.getOrNull() else null
                val fromGoogle = answer?.lines
                // Android's own transliterator for what Google didn't spell out, but never in a Japanese song: it reads kanji
                // as Chinese and leaves kana as they are (#256, "jūn の zhōng" under a RADWIMPS song). Such a line stays as
                // it is and is asked for again next time.
                val romanized = texts.mapIndexed { k, t ->
                    fromGoogle?.getOrNull(k)?.takeIf { it.isNotBlank() } ?: if (t.isBlank() || japaneseSong) "" else device(t)
                }
                for ((k, i) in online.withIndex()) {
                    val main = romanized.getOrNull(2 * k)?.takeIf { it.isNotBlank() }
                    val back = romanized.getOrNull(2 * k + 1)?.takeIf { it.isNotBlank() }
                    if (main == null && wanted(lines[i].text).isNotEmpty()) { complete = false; continue }
                    // The phone's own spelling, only because Google couldn't be asked: shown, and asked for again next time.
                    if (answer?.reached != true && (2 * k..2 * k + 1).any { texts[it].isNotBlank() && fromGoogle?.getOrNull(it).isNullOrBlank() }) complete = false
                    out[i] = Stored(t = main ?: lines[i].text, b = back ?: lines[i].backgroundLine?.text)
                }
            }

            val result = lines.mapIndexed { i, l -> out[i]?.let { rebuild(l, it) } }
            // Only a whole answer is remembered: a try that failed (offline a moment, Google resting) kept the song
            // without romaji for the rest of the session (#613).
            if (complete) synchronized(memory) { memory[key] = result }
            keepShown(songId, lines, result)
            // Saved only when every line got its spelling (a failed request is tried again next time).
            if (complete) runCatching {
                dao.put(RomanizedEntity(key, json.encodeToString(out.toList()), System.currentTimeMillis()))
            }
            result
        }

    private fun japaneseSong(lines: List<LyricLine>, title: String) =
        Script.KANA in Script.foreignIn(title) || lines.any { Script.KANA in Script.foreignIn(it.text) }

    /** Where [romanize] keeps a song's romanized lines: by the engines, the settings that change them, and the lines. */
    private fun savedKey(songId: String, lines: List<LyricLine>, skip: Set<Script>, japaneseSong: Boolean): String =
        "$songId|$VERSION|$readingKey|${if (furiganaParts()) "parts" else "whole"}|${if (japaneseSong) "j" else ""}|${skip.sorted().joinToString(",")}|" +
            lines.joinToString("\n") { it.text + "|" + it.backgroundLine?.text.orEmpty() }.hashCode()

    /**
     * Whether [romanize] has yet to keep [lines] romanized (Downloads' "Get missing lyrics" works them out ahead, so they
     * show offline): false when no line needs it, or when every line's spelling is kept already.
     */
    suspend fun unsaved(
        songId: String, lines: List<LyricLine>, skip: Set<Script>, title: String,
        artist: String = "", album: String = "",
    ): Boolean {
        if (lines.none { !it.isGap && (Script.foreignIn(it.text) - skip).isNotEmpty() }) return false
        val key = savedKey(songId, lines, skip, isJapanese(songId, lines, title, artist, album))
        return withContext(Dispatchers.IO) { runCatching { dao.get(key) }.getOrNull() } == null
    }

    /** A line's romanization pieces and its furigana, worked out by the same reader and split setting. */
    private data class LineReading(val pieces: List<String>, val spans: List<RubySpan>)

    private val readingMemory = object : LinkedHashMap<String, LineReading>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LineReading>?) = size > 128
    }

    /**
     * Each line's kanji with the hiragana above it ([RubySpan]), line for line; null while no Japanese dictionary is on
     * the phone. A number+counter run is read even in a line with no kanji, so 20分 shows にじゅっぷん in both views.
     */
    suspend fun furigana(lines: List<LyricLine>): List<List<RubySpan>>? {
        if (lines.none { hasKanji(it.text) || it.text.any { c -> c.isDigit() } }) return emptyList()
        val reader = japaneseReader() ?: return null
        val split = furiganaParts()
        return withContext(Dispatchers.Default) {
            lines.map { line ->
                // Raw lines (from other callers) still carry their readings in parentheses; the player passes cleaned
                // lines with [LyricLine.sourceRuby] instead.
                val raw = if (line.sourceRuby.isEmpty()) SourceFurigana.of(line.text) else null
                if (raw != null) {
                    raw.merge(reader.furigana(JapaneseKanji.fromChinese(raw.clean), split))
                } else {
                    readingOf(line, reader, split).spans
                }
            }
        }
    }

    /**
     * Extracts minable Japanese words for each lyric line using the loaded SudachiDict or Kuromoji IPADIC reader
     * (falling back to script-boundary segmentation when neither dictionary is downloaded yet).
     */
    suspend fun mineWords(lines: List<LyricLine>): List<List<com.prism.music.data.lyrics.vocab.MinableWord>> {
        val reader = japaneseReader()
        return withContext(Dispatchers.Default) {
            lines.map { line ->
                if (line.text.isBlank()) emptyList()
                else {
                    val normalized = JapaneseKanji.fromChinese(line.text)
                    val morphemes = reader?.tokenizeForMining(normalized).orEmpty()
                    com.prism.music.data.lyrics.vocab.JapaneseWordMiner.mine(line.text, morphemes, line.sourceRuby)
                }
            }
        }
    }

    /**
     * A line's pieces and furigana, from the same [reader] and split setting, kept by dictionary version and the
     * source's own readings. The romanization and the furigana of one line can't then drift apart.
     */
    private fun readingOf(line: LyricLine, reader: JapaneseReader, splitCounters: Boolean): LineReading {
        val key = "$readingKey|${if (splitCounters) "parts" else "whole"}|${line.text}|" +
            line.sourceRuby.joinToString(";") { "${it.start}-${it.end}:${it.reading}" }
        synchronized(readingMemory) { readingMemory[key] }?.let { return it }
        val text = JapaneseKanji.fromChinese(line.text)
        val pieces = reader.pieces(text, splitCounters).toMutableList()
        val dictionary = reader.furigana(text, splitCounters)
        val spans = if (line.sourceRuby.isEmpty()) dictionary else mergeFurigana(line.sourceRuby, dictionary)
        if (line.sourceRuby.isNotEmpty()) applySourceRuby(pieces, line.sourceRuby, dictionary)
        val reading = LineReading(pieces, spans)
        synchronized(readingMemory) { readingMemory[key] = reading }
        return reading
    }

    /**
     * Source readings win over the dictionary's: the romanization of the kanji run is replaced by the source's reading,
     * keeping the okurigana the dictionary read around it (食べる with 食(しょく) becomes shokuberu, not taberu).
     */
    private fun applySourceRuby(pieces: MutableList<String>, source: List<RubySpan>, dictionary: List<RubySpan>) {
        for (s in source) {
            val to = Kana.romanize(s.reading).lowercase()
            if (to.isEmpty() || pieces.isEmpty()) continue
            val d = dictionary.firstOrNull { it.start == s.start && it.end == s.end }
                ?: dictionary.firstOrNull { it.start < s.end && s.start < it.end }
            val from = d?.reading?.let { Kana.romanize(it).lowercase() }
            var i = s.start.coerceIn(0, pieces.lastIndex)
            while (i >= 0 && pieces[i].isEmpty()) i--
            if (i < 0) i = s.start.coerceIn(0, pieces.lastIndex)
            val piece = pieces[i]
            pieces[i] = if (from != null && from.isNotEmpty() && from in piece) piece.replaceFirst(from, to) else to
        }
    }

    /**
     * The line spelled out on the phone, if every script it needs has an engine here: its text, and each word's
     * spelling (lined up with [LyricLine.words]) for a word-timed line.
     */
    private suspend fun localPieces(line: LyricLine, scripts: Set<Script>, japaneseSong: Boolean, network: Boolean): Pair<String, List<String>?>? {
        val spelled = localSpelling(line, scripts, japaneseSong) ?: return null
        // A word the Japanese dictionary doesn't know keeps its kanji (#256: 臓 on its own): Google spells that line out
        // whole when it can be asked.
        if (network && japaneseSong && unread(spelled.first)) return null
        return spelled
    }

    /** Whether a spelling still has Japanese letters in it. */
    private fun unread(spelled: String?): Boolean = spelled != null && Script.foreignIn(spelled).let { Script.HAN in it || Script.KANA in it }

    private suspend fun localSpelling(line: LyricLine, scripts: Set<Script>, japaneseSong: Boolean): Pair<String, List<String>?>? {
        // Google's romanization endpoint returns no ruby, so it can't be preferred for both views without making them
        // disagree. The local reader (Sudachi, else IPADIC) reads both whenever it can; Google stays the fallback.
        val japanese = if (japaneseSong && (Script.KANA in scripts || Script.HAN in scripts)) japaneseReader() else null
        val split = furiganaParts()
        val engine: ((String) -> List<String>)? = when {
            // The same reading gives the furigana, so a source's own reading is spelled here too.
            japanese != null && scripts.all { it == Script.KANA || it == Script.HAN } -> { text ->
                val readingLine = if (text == line.text) line else line.copy(text = text)
                readingOf(readingLine, japanese, split).pieces
            }
            Script.HAN in scripts -> null
            scripts.all { it == Script.KANA } -> Kana::pieces
            scripts.all { it == Script.HANGUL } -> Hangul::pieces
            scripts.all { it == Script.CYRILLIC } -> Cyrillic::pieces
            scripts.all { it == Script.GREEK } -> Greek::pieces
            else -> null
        }
        engine ?: return null
        // A Japanese song's kanji in their Chinese forms (#370) are read as the Japanese ones.
        fun read(text: String) = engine(if (japaneseSong) JapaneseKanji.fromChinese(text) else text)
        if (line.words.isEmpty()) return read(line.text).joinToString("").trim().squeeze() to null
        val joined = line.words.joinToString("") { it.text }
        val pieces = read(joined)
        val words = ArrayList<String>(line.words.size)
        var at = 0
        for (w in line.words) {
            words += pieces.subList(at, (at + w.text.length).coerceAtMost(pieces.size)).joinToString("")
            at += w.text.length
        }
        // A word whose spelling starts with the space that separates it from the one before: the space goes on that one.
        for (k in 1 until words.size) if (words[k].startsWith(" ")) {
            words[k] = words[k].trimStart()
            if (!words[k - 1].endsWith(" ")) words[k - 1] = words[k - 1] + " "
        }
        return words.joinToString("").trim().squeeze() to words
    }

    /** Builds the romanized line from what's stored, with the original's timings. */
    internal fun rebuild(line: LyricLine, s: Stored): LyricLine {
        // Word by word only when the line it romanizes moves word by word: a line timed as a whole (or whose words carry
        // no time) gets no invented timings here, so the romaji stays line by line with it instead of sweeping alone.
        val moves = line.movesByWord
        val words = when {
            !moves -> emptyList()
            s.w != null && s.w.size == line.words.size -> line.words.mapIndexed { k, w -> w.copy(text = s.w[k]) }.filter { it.text.isNotEmpty() }
            else -> spread(s.t, line.words)
        }
        val bgWords = when {
            line.background.isEmpty() || s.b == null -> emptyList()
            s.bw != null && s.bw.size == line.background.size -> line.background.mapIndexed { k, w -> w.copy(text = s.bw[k]) }.filter { it.text.isNotEmpty() }
            else -> spread(s.b, line.background)
        }
        return line.copy(text = s.t, words = words, background = bgWords)
    }

    /** Google's spellings, line for line; [reached] false when some weren't answered for (offline, or Google resting). */
    private class Answer(val lines: List<String>, val reached: Boolean)

    /** Google answered, but not with a romanization of what was sent: asking for less at a time may help. */
    private class NoAnswer(message: String) : IOException(message)

    /**
     * Google's romanization of [texts] (blank ones stay blank), in as few requests as it takes. In a [japaneseSong] the
     * kana and kanji lines go together as Japanese: left to itself, Google takes a line of only kanji for Chinese (#370).
     */
    private suspend fun google(texts: List<String>, japaneseSong: Boolean): Answer = withContext(Dispatchers.IO) {
        // Each text in runs: the words already in Latin letters stay as they're written, only the rest is asked for
        // (#613: Google spelled a Japanese song's English the Japanese way, "you fīru", "tiru the end").
        val runs = texts.map { if (it.isBlank()) emptyList() else runsOf(it) }
        class Ask(val text: Int, val run: Int)
        val asks = runs.flatMapIndexed { i, rs -> rs.mapIndexedNotNull { k, r -> if (r.latin || r.text.isBlank()) null else Ask(i, k) } }
        val spelled = HashMap<Long, String>()
        fun at(a: Ask) = a.text.toLong() shl 32 or a.run.toLong()
        // One request per script: Google detects one language per request, and a Hindi line sent with Chinese ones
        // came back in a scholarly spelling.
        val groups = asks.groupBy { a ->
            Script.foreignIn(texts[a.text]).minOrNull().let { if (japaneseSong && it == Script.HAN) Script.KANA else it }
        }
        var single = 0
        var reached = true
        for ((script, wanted) in groups) {
            val japanese = japaneseSong && script == Script.KANA
            val asked = wanted.map { a -> runs[a.text][a.run].text.trim().let { if (japanese) JapaneseKanji.fromChinese(it) else it } }
            val language = if (japanese) "ja" else "auto"
            val batched = try {
                requestAll(asked, language, japanese)
            } catch (_: NoAnswer) {
                null
            } catch (e: Exception) {
                // No connection, or Google resting: a request per line would only fail as often as there are lines.
                ensureActive()
                android.util.Log.w("PrismRoman", "Google's romanization failed: $e")
                reached = false
                continue
            }
            if (batched != null) {
                wanted.forEachIndexed { k, a -> spelled[at(a)] = batched[k] }
            } else {
                // The lines came back run together either way: one at a time instead.
                var failed = 0
                for ((k, a) in wanted.withIndex()) {
                    if (single++ >= MAX_SINGLE) break
                    ensureActive()
                    // One line refused (Google resting after many requests, or no romanization in its answer) no longer
                    // sinks the whole song (#256): that line is left for next time.
                    try {
                        spelled[at(a)] = request(asked[k], language).replace('\n', ' ')
                        failed = 0
                    } catch (_: NoAnswer) {
                        failed = 0
                    } catch (_: Exception) {
                        reached = false
                        if (++failed >= MAX_FAILED) break
                    }
                }
            }
        }
        Answer(texts.mapIndexed text@{ i, t ->
            if (t.isBlank()) return@text ""
            val parts = runs[i].mapIndexed { k, r ->
                if (r.latin || r.text.isBlank()) r.text
                // A part not spelled out leaves the line for next time.
                else spelled[at(Ask(i, k))]?.takeIf { it.isNotBlank() } ?: return@text ""
            }
            // Runs written together ("なれるならdo it all") get a space between their spellings.
            val joined = StringBuilder()
            for (p in parts) {
                if (joined.isNotEmpty() && !joined.last().isWhitespace() && p.isNotEmpty() && !p.first().isWhitespace()) joined.append(' ')
                joined.append(p)
            }
            clean(t, joined.toString())
        }, reached)
    }

    /**
     * [texts] spelled out in one request when Google keeps them apart, else null. Google keeps lines apart by their
     * line breaks for most scripts, but runs Japanese lines together (2026-11): a "|" line between them survives.
     */
    private fun requestAll(texts: List<String>, language: String, japanese: Boolean): List<String>? {
        fun byLines() = request(texts.joinToString("\n"), language).trimEnd('\n').split("\n").takeIf { it.size == texts.size }
        fun byBars() = if (texts.any { '|' in it }) null
            else request(texts.joinToString("\n|\n"), language).split('|').map { it.trim() }.takeIf { it.size == texts.size }
        return if (japanese) byBars() ?: byLines() else byLines() ?: byBars()
    }

    private fun request(text: String, language: String): String {
        val req = Request.Builder()
            // With a translation asked for too, Google spells Hindi and the like the everyday way ("mere sapnon ki
            // rani"); asked for the romanization alone, it gives the scholarly one ("mērē sapanōṁ kī rānī").
            .url("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$language&tl=en&dt=t&dt=rm")
            .post(FormBody.Builder().add("q", text).build())
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val message = tr(R.string.translate_returned_http, resp.code)
                // Refused for what was sent (too much of it, mostly), not because Google is resting.
                throw if (resp.code == 400 || resp.code == 413 || resp.code == 414) NoAnswer(message) else IOException(message)
            }
            val root = Json.parseToJsonElement(resp.body.string()).jsonArray
            // The romanization of what was sent is the 4th field of an entry with no translation in it.
            val roman = (root.getOrNull(0) as? JsonArray).orEmpty().mapNotNull { seg ->
                (seg as? JsonArray)?.takeIf { it.getOrNull(0) !is JsonPrimitive || (it[0] as JsonPrimitive).contentOrNull == null }
                    ?.getOrNull(3)?.let { (it as? JsonPrimitive)?.contentOrNull }
            }.joinToString("")
            if (roman.isBlank()) throw NoAnswer(tr(R.string.no_romanization_in_the_answer))
            return roman
        }
    }

    /** Google's spelling, tidied: Thai's ISO marks taken off (they make it unreadable), spaces evened out. */
    private fun clean(original: String, roman: String): String {
        val thai = Script.THAI in Script.foreignIn(original)
        return (if (thai) plainLatin(roman) else roman).trim().squeeze()
    }

    /** Android's own transliterator (Android 10+), for when Google can't be reached. Empty when there's none. */
    private fun device(text: String): String {
        if (Build.VERSION.SDK_INT < 29) return ""
        val han = Script.HAN in Script.foreignIn(text)
        return runCatching {
            // Pinyin keeps its tone marks; the scholarly marks of the other scripts come off.
            val id = if (han) "Han-Latin" else "Any-Latin; Latin-ASCII"
            android.icu.text.Transliterator.getInstance(id).transliterate(text)
        }.getOrDefault("").trim().squeeze()
    }

    private fun String.squeeze() = replace(SPACES, " ")

    companion object {
        /** Bumped when an engine changes, so songs romanized the old way are romanized again. */
        // 3 (1.7.9.1, #256): Japanese songs spelled by Android's transliterator as Chinese are spelled again.
        // 4 (1.8.2.1, #370): Japanese songs with kanji read as Chinese are spelled again.
        // 5: Arabic numbers are read as Japanese numerals, so counters and dates come out right (2人 is ふたり, 4月 is
        // しがつ): those songs are spelled again.
        // 6: counters change with the number before them (20分 is にじゅっぷん, 3本 さんぼん) and the romanization spells
        // the whole number and counter (futari, not "2futari"): those songs are spelled again.
        // 7: Sudachi reads both romanization and furigana when it's on the phone, source ruby reaches both, and the
        // number+counter setting changes their pieces: those songs are spelled again.
        private const val VERSION = 7

        /** A stretch of a line: in Latin letters (kept as written) or not (spelled out). Spaces and marks go with it. */
        class Run(val text: String, val latin: Boolean)

        /** [text] cut where it changes between Latin letters and another script: "傀儡が哭く you feel?" → two runs. */
        fun runsOf(text: String): List<Run> {
            val out = ArrayList<Run>()
            val current = StringBuilder()
            var latin: Boolean? = null
            for (ch in text) {
                val script = Script.of(ch)
                val isLatin = script?.let { it == Script.LATIN }
                if (isLatin != null && latin != null && isLatin != latin) {
                    out += Run(current.toString(), latin)
                    current.clear()
                }
                if (isLatin != null) latin = isLatin
                current.append(ch)
            }
            if (current.isNotEmpty()) out += Run(current.toString(), latin ?: true)
            return out
        }
        private const val RELEASE_AFTER_MS = 3 * 60_000L
        /** [songPrefs] keys for the listener's "this song is Japanese" word (beside the plain song-id romanize switches). */
        private const val READ_AS_PREFIX = "ja-read:"
        /** Line-by-line requests are only made for this many lines (a long song's worth). */
        private const val MAX_SINGLE = 80
        /** Line-by-line requests that fail in a row before Google is left alone. */
        private const val MAX_FAILED = 3
        private val SPACES = Regex("\\s{2,}")

        /**
         * Spreads a romanized line ([text], from Google) over [words]' timing: each romanized word is sung at the same
         * share of the line as the letters it came from.
         */
        fun spread(text: String, words: List<LyricWord>): List<LyricWord> {
            val tokens = text.split(' ').filter { it.isNotEmpty() }
            if (tokens.isEmpty() || words.isEmpty()) return emptyList()
            val total = words.sumOf { it.text.length }.coerceAtLeast(1)
            fun timeAt(fraction: Double): Long {
                var pos = fraction * total
                for (w in words) {
                    val len = w.text.length
                    if (pos <= len || w === words.last()) {
                        val f = if (len == 0) 0.0 else (pos / len).coerceIn(0.0, 1.0)
                        return w.startMs + ((w.endMs - w.startMs) * f).toLong()
                    }
                    pos -= len
                }
                return words.last().endMs
            }
            // Letters plus the spaces between words.
            val romanTotal = (tokens.sumOf { it.length } + tokens.size - 1).toDouble().coerceAtLeast(1.0)
            var at = 0.0
            return tokens.mapIndexed { k, t ->
                val start = timeAt(at / romanTotal)
                at += t.length
                val end = timeAt(at / romanTotal)
                at += 1
                LyricWord(start, end, if (k < tokens.lastIndex) "$t " else t)
            }
        }
    }
}
