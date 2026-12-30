package com.prism.music

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.prism.music.data.foryou.SongLanguage
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** A song's language told from its lyrics, on the phone itself: Android 8 and 9 have fewer text patterns than the PC the unit tests run on. */
@RunWith(AndroidJUnit4::class)
class SongLanguageAppTest {
    @Test fun lyricsInLatinLettersAreToldApart() {
        val german = "ich will nicht mehr warten und du bist nicht hier\n".repeat(5)
        assertEquals(setOf("de"), SongLanguage.guess("Warten", "Somebody", german))
    }
}
