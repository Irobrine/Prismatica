package com.prism.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Text patterns this PC's Java knows and Android 8 and 9 don't: there the app stops the moment one is made. 1.9.2's check
 * found `\p{IsLatin}` that way, on Android TV 9 ([\p{script=Latin}] says the same and works everywhere).
 */
class OldAndroidRegexTest {
    private val newerOnly = Regex("""\\p\{(Is|java)\w+|UNICODE_CHARACTER_CLASS|\(\?U""", RegexOption.IGNORE_CASE)

    @Test fun noPatternNeedsANewerAndroid() {
        val sources = listOf("src/main/java", "../core/src/main").flatMap { d -> File(d).walkTopDown().filter { it.extension == "kt" }.toList() }
        assertTrue("the sources are there", sources.size > 500)
        val found = sources.flatMap { f -> f.readLines().mapIndexedNotNull { i, l -> newerOnly.find(l)?.let { "${f.name}:${i + 1} ${it.value}" } } }
        assertEquals(emptyList<String>(), found)
    }
}
