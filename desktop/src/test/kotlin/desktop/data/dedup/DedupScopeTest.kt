package desktop.data.dedup

import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupSettingsLogic
import desktop.test.TestSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The replacement for the desktop's old wrong DedupScope stand-in: the phone's exact enum names/settings and the
 * override parsing shared by `dedup_overrides`. Also checks the shared Settings.kt write path stores phone keys.
 */
class DedupScopeTest {
    @Test
    fun theEnumMatchesThePhonesNamesAndSettingStrings() {
        val phone = File("../app/src/main/java/com/prism/music/data/dedup/DedupViews.kt").readText()
        val body = Regex("""enum class DedupScope\(val setting: String\)\s*\{([^}]*)}""", RegexOption.DOT_MATCHES_ALL)
            .find(phone)?.groupValues?.get(1) ?: error("DedupScope not found in phone source")
        val entries = Regex("""([A-Z][A-Z0-9_]*)\("([^"]+)"\)""").findAll(body)
            .map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals(entries, DedupScope.entries.map { it.name to it.setting })
        assertEquals(
            listOf(
                "SONGS" to "songs",
                "ALBUMS" to "albums",
                "PLAYLISTS" to "playlists",
                "LOCAL_FILES" to "local_files",
                "DOWNLOADS" to "downloads",
            ),
            DedupScope.entries.map { it.name to it.setting },
        )
    }

    @Test
    fun overrideStringParsingMatchesThePhoneFormat() {
        assertEquals(
            mapOf("songs" to true, "local_files" to false),
            DedupSettingsLogic.parse("songs:true,local_files:false"),
        )
        assertTrue(DedupSettingsLogic.parse("").isEmpty())
        assertTrue(DedupSettingsLogic.parse("junk").isEmpty())
        // The phone compares the value to "true"; anything else is false (including a trailing segment).
        assertEquals(mapOf("albums" to false), DedupSettingsLogic.parse("albums:false:extra"))
        assertEquals(mapOf("songs" to true), DedupSettingsLogic.parse("songs:true,"))
    }

    @Test
    fun inheritOverrideAndGlobalDefaultBehaveAsOnThePhone() {
        val overrides = mapOf(DedupScope.SONGS.setting to false)
        assertFalse(DedupSettingsLogic.enabled(DedupScope.SONGS, true, overrides))
        assertTrue(DedupSettingsLogic.enabled(DedupScope.PLAYLISTS, true, overrides))
        assertEquals(false, DedupSettingsLogic.override(DedupScope.SONGS, overrides))
        assertNull(DedupSettingsLogic.override(DedupScope.ALBUMS, overrides))
        val inherit = DedupSettingsLogic.withOverride(DedupScope.SONGS, overrides, null)
        assertFalse(inherit.containsKey(DedupScope.SONGS.setting))
        assertTrue(DedupSettingsLogic.enabled(DedupScope.SONGS, true, inherit))
        val set = DedupSettingsLogic.withOverride(DedupScope.ALBUMS, overrides, true)
        assertEquals(mapOf("songs" to false, "albums" to true), set)
    }

    @Test
    fun sharedSettingsRepositoryWritesPhoneOverrideKeys() {
        runBlocking {
            val repo = TestSettings.fresh()
            repo.setDedupEnabled(true)
            repo.setDedupOverride(DedupScope.LOCAL_FILES, false)
            repo.setDedupOverride(DedupScope.SONGS, true)
            repo.editNow { }
            val deadline = System.currentTimeMillis() + 3_000
            while ((!repo.current.behavior.dedup.enabled || "local_files" !in repo.current.behavior.dedup.overrides) &&
                System.currentTimeMillis() < deadline
            ) Thread.sleep(20)
            assertTrue(repo.current.behavior.dedup.enabled)
            val raw = repo.current.behavior.dedup.overrides
            assertTrue("expected phone scope keys, was '$raw'", raw.contains("local_files:false"))
            assertTrue("expected phone scope keys, was '$raw'", raw.contains("songs:true"))
            val parsed = DedupSettingsLogic.parse(raw)
            assertFalse(parsed.getValue("local_files"))
            assertTrue(parsed.getValue("songs"))
            assertTrue("old stand-in key leaked: $raw", !raw.contains("local:") && !raw.contains("all:") && !raw.contains("liked:"))

            repo.setDedupOverride(DedupScope.LOCAL_FILES, null)
            repo.editNow { }
            val deadline2 = System.currentTimeMillis() + 3_000
            while ("local_files" in repo.current.behavior.dedup.overrides && System.currentTimeMillis() < deadline2) Thread.sleep(20)
            assertTrue("local_files:false" !in repo.current.behavior.dedup.overrides)
            assertTrue("songs:true" in repo.current.behavior.dedup.overrides)
        }
    }
}
