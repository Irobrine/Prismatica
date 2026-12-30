package com.prism.music.ui.screens

/** From how many entries a Library tab gets its search field (#357): a short list is read at a glance. */
internal const val LIBRARY_SEARCH_FROM = 8

/**
 * Whether what's typed is in these names, for filtering a Library tab as you type (#357): every word, anywhere, in any
 * order, without minding capitals or accents ("beyonce" finds "Beyoncé", "ac dc" finds "AC/DC"). A search of only
 * punctuation ("!!!" is a band) goes by the characters themselves. A name that writes letters as digits
 * ("SON6FORMYD3ATH", #835) is also found by the word it spells, when the name as written doesn't match.
 */
internal fun libraryMatches(query: String, vararg names: String): Boolean =
    libraryMatches(query, emptyMap(), names)

/**
 * [libraryMatches], with the names' Latin spellings (#363) read too: "tori no uta" (or "torinouta") finds "鳥の歌" once
 * [spellings] has it. Passed by the Library tabs, whose titles are spelled in the background as a search wants them.
 */
internal fun libraryMatches(query: String, spellings: Map<String, String>, names: Array<out String>): Boolean {
    val words = libraryWords(query)
    if (words.isEmpty()) {
        val plain = query.trim()
        return names.any { it.contains(plain, ignoreCase = true) || spellings[it]?.contains(plain, ignoreCase = true) == true }
    }
    // The names as written first: a Latin search of Latin names costs nothing extra (the Roman spellings are only read
    // when they're needed, which is where the work is).
    val normed = names.map(::phoneNorm)
    val direct = normed.joinToString(" ")
    if (words.all { it in direct }) return true
    val spelled = normed.mapNotNull(com.prism.music.data.LibrarySearch::lettered).joinToString(" ")
    if (spelled.isNotEmpty() && words.all { it in spelled || it in direct }) return true
    return words.all { it in libraryHaystack(names.asIterable(), spellings) }
}

/** What's typed, as the words [libraryMatches] looks for ("Beyonce", "ac dc"). Empty for punctuation only. */
internal fun libraryWords(query: String): List<String> = phoneNorm(query).split(' ').filter { it.isNotBlank() }

/**
 * The names as [libraryMatches] reads them, made once per entry where a list is filtered as the listener types:
 * normalizing every name of every song on each keystroke was the slow part of a Library search. A name in another
 * script also gets the phone's Latin tags (the same [com.prism.music.data.local.SearchTags] that Search → On this
 * phone and Local files read, so it works at once) and any [spellings] the background pass has worked out; both with
 * their spaces and without ("tori no uta", "torinouta").
 */
internal fun libraryHaystack(names: Iterable<String>, spellings: Map<String, String> = emptyMap()): String {
    val out = StringBuilder(64)
    fun addPart(s: String) {
        if (s.isEmpty()) return
        if (out.isNotEmpty()) out.append(' ')
        out.append(s)
    }
    for (name in names) {
        if (name.isEmpty()) continue
        val n = phoneNorm(name)
        addPart(n)
        com.prism.music.data.LibrarySearch.lettered(n)?.let(::addPart)
        spellings[name]?.let { spelled ->
            val sp = phoneNorm(spelled)
            if (sp.isNotEmpty()) {
                addPart(sp)
                if (' ' in sp) addPart(sp.replace(" ", ""))
            }
        }
        val tags = com.prism.music.data.local.SearchTags.forText(name)
        for (i in tags.indices) {
            addPart(phoneNorm(tags[i]))
        }
    }
    return out.toString()
}

/**
 * Incremental haystack cache for Library → Songs: keeps normalized/romanized haystacks per song id across
 * queries, sort changes, and background [com.prism.music.data.TitleSpellings] batches so only newly added,
 * edited, or newly spelled songs are recomputed.
 */
internal class SongHaystackCache {
    private class Entry(
        val title: String,
        val artist: String,
        val album: String,
        val hasForeign: Boolean,
        val readerVersion: Int,
        val titleSpelling: String?,
        val artistSpelling: String?,
        val albumSpelling: String?,
        val hay: String,
    )

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    fun update(
        songs: List<com.prism.music.data.model.Song>,
        spellings: Map<String, String>,
        readerVersion: Int = com.prism.music.data.local.SearchTags.readerVersion,
    ): Map<String, String> {
        val result = HashMap<String, String>(songs.size * 4 / 3 + 1)
        for (i in songs.indices) {
            val s = songs[i]
            val title = s.title
            val artist = s.artistText
            val album = s.album?.title.orEmpty()
            val existing = entries[s.id]
            if (existing != null &&
                existing.title == title &&
                existing.artist == artist &&
                existing.album == album &&
                (!existing.hasForeign || (
                    existing.readerVersion == readerVersion &&
                        existing.titleSpelling == spellings[title] &&
                        existing.artistSpelling == spellings[artist] &&
                        existing.albumSpelling == spellings[album]
                    ))
            ) {
                result[s.id] = existing.hay
                continue
            }
            val hasForeign = com.prism.music.data.lyrics.roman.Script.foreignIn(title).isNotEmpty() ||
                com.prism.music.data.lyrics.roman.Script.foreignIn(artist).isNotEmpty() ||
                com.prism.music.data.lyrics.roman.Script.foreignIn(album).isNotEmpty()
            val hay = libraryHaystack(listOf(title, artist, album), spellings)
            entries[s.id] = Entry(
                title = title,
                artist = artist,
                album = album,
                hasForeign = hasForeign,
                readerVersion = readerVersion,
                titleSpelling = if (hasForeign) spellings[title] else null,
                artistSpelling = if (hasForeign) spellings[artist] else null,
                albumSpelling = if (hasForeign) spellings[album] else null,
                hay = hay,
            )
            result[s.id] = hay
        }
        return result
    }
}

/** The names of an album's subtitle, without the kind it starts with ("Album • An artist • 2024": searching "album" shouldn't find them all). */
internal fun albumNames(subtitle: String, single: String): List<String> =
    subtitle.split(" • ").filter { it != "Album" && it != "Single" && it != "EP" && it != single }

/** What the slider's bubble says for a name: its first letter (a whole character, whatever the script). */
internal fun scrollLetter(name: String): String? {
    val t = name.trim()
    if (t.isEmpty()) return null
    return String(Character.toChars(t.codePointAt(0))).uppercase()
}

/**
 * What the slider's bubble says for each row, by the row's key: the first letter of the [name] the list goes by, or how far
 * down the list it is when it has none (not going by a name, or that row has no album, say).
 */
internal fun <T> scrollMarks(list: List<T>, key: (T) -> String, name: (T) -> String?): Map<String, String> =
    list.withIndex().associate { (i, t) -> key(t) to (name(t)?.let(::scrollLetter) ?: "${i + 1}") }

/**
 * The part of an artist's name that A–Z sort goes by (#703): leading whitespace, invisible characters and symbols
 * ("*NSYNC", " Mavuthela", "\u200BMavuthela") are skipped when a letter or digit follows, and a leading "The " is
 * dropped (not "The" alone). A name of only symbols ("!!!") stays as trimmed so it doesn't vanish.
 */
internal fun artistSortKey(name: String): String {
    val trimmed = name.trim()
    val start = trimmed.indexOfFirst { it.isLetterOrDigit() }
    val core = if (start >= 0) trimmed.substring(start) else trimmed
    return if (core.length > 4 && core.startsWith("the ", ignoreCase = true)) {
        val rest = core.substring(4).trimStart()
        val restStart = rest.indexOfFirst { it.isLetterOrDigit() }
        if (restStart >= 0) rest.substring(restStart) else rest.ifEmpty { core }
    } else core
}

/** Letters first (primary), then accents and case (tertiary), in [locale]'s order. */
private fun collators(locale: java.util.Locale): Pair<java.text.Collator, java.text.Collator> =
    java.text.Collator.getInstance(locale).apply { strength = java.text.Collator.PRIMARY } to
        java.text.Collator.getInstance(locale).apply { strength = java.text.Collator.TERTIARY }

/**
 * Library → Artists by Name (#703): favorites first, then locale-aware A–Z by [artistSortKey] (primary strength so
 * case and accents sort together, tertiary tie-breaker for stability).
 */
internal fun <T> sortArtistsByName(
    artists: List<T>,
    isFavorite: (T) -> Boolean,
    title: (T) -> String,
    locale: java.util.Locale = java.util.Locale.getDefault(),
): List<T> {
    val (primary, tertiary) = collators(locale)
    return artists.sortedWith(
        compareByDescending<T> { isFavorite(it) }
            .then { a, b -> primary.compare(artistSortKey(title(a)), artistSortKey(title(b))) }
            .then { a, b -> tertiary.compare(title(a).trim(), title(b).trim()) },
    )
}

/** What A to Z goes by for a name (#736): trimmed, leading emoji, symbols and spaces skipped when a letter or digit follows. */
internal fun nameSortKey(s: String): String {
    val t = s.trim()
    val i = t.indexOfFirst { it.isLetterOrDigit() }
    return if (i >= 0) t.substring(i) else t
}

/** A–Z sort for playlist pickers (#736), skipping leading emoji/symbols/spaces when a letter or digit follows. */
internal fun <T> sortByNameAZ(
    items: List<T>,
    title: (T) -> String,
    locale: java.util.Locale = java.util.Locale.getDefault(),
): List<T> {
    val (primary, tertiary) = collators(locale)
    return items.sortedWith(
        Comparator<T> { a, b -> primary.compare(nameSortKey(title(a)), nameSortKey(title(b))) }
            .then { a, b -> tertiary.compare(title(a).trim(), title(b).trim()) },
    )
}
