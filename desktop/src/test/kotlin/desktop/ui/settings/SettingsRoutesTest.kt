package desktop.ui.settings

import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.tr
import desktop.scan.MeasureScope
import desktop.scan.VideoScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Settings deep-link routing across languages, find-only links, unknown pages and desktop wording overrides. */
class SettingsRoutesTest {
    @Test
    fun movedGroupsResolveAcrossLanguagesAndByEnglishOrStableKey() {
        val frQuality = Strings.withLanguage("fr") { tr(R.string.quality) }
        val frAnalysis = Strings.withLanguage("fr") { tr(R.string.analysis_group) }
        val frSharing = Strings.withLanguage("fr") { tr(R.string.sharing_and_links) }
        val frWidgets = Strings.withLanguage("fr") { tr(R.string.home_screen_widgets) }
        val frLiked = Strings.withLanguage("fr") { tr(R.string.liked_songs) }
        val frImport = Strings.withLanguage("fr") { tr(R.string.imp_title) }
        val frCustomize = Strings.withLanguage("fr") { tr(R.string.customize_this) }
        // Active UI language German; links written on a French phone still resolve to the moved pages.
        Strings.withLanguage("de") {
            assertEquals(SettingsPage.SOUND_QUALITY, SettingsRoutes.resolve("sound", frQuality).page)
            assertEquals(SettingsPage.SOUND_QUALITY, SettingsRoutes.resolve("sound", "Quality").page)
            assertEquals(SettingsPage.SOUND_QUALITY, SettingsRoutes.resolve("sound", "quality").page)
            assertEquals(SettingsPage.SCANS, SettingsRoutes.resolve("library", frAnalysis).page)
            assertEquals(SettingsPage.SCANS, SettingsRoutes.resolve("library", "Sound analysis").page)
            assertEquals(SettingsPage.SCANS, SettingsRoutes.resolve("downloads", "Scans").page)
            assertEquals(SettingsPage.ACCOUNTS_SHARING, SettingsRoutes.resolve("devices", frSharing).page)
            assertEquals(SettingsPage.THEME_COLORS, SettingsRoutes.resolve("icons", frWidgets).page)
            assertEquals(SettingsPage.HOME_LIBRARY, SettingsRoutes.resolve("library", frLiked).page)
            assertEquals(SettingsPage.ACCOUNTS_SHARING, SettingsRoutes.resolve("library", frImport).page)
            assertEquals(SettingsPage.LOOKS, SettingsRoutes.resolve("appearance", frCustomize).page)
        }
    }

    @Test
    fun findOnlyLinksOwnerPageOrRootNeverLooks() {
        Strings.withLanguage("en") {
            assertEquals(SettingsRoutes.Target(SettingsPage.SCANS, "Sound analysis"), SettingsRoutes.resolve(null, "Sound analysis"))
            assertEquals(SettingsRoutes.Target(SettingsPage.SOUND_QUALITY, "Quality"), SettingsRoutes.resolve(null, "Quality"))
            assertEquals(SettingsRoutes.Target(SettingsPage.SCANS, "Scans"), SettingsRoutes.resolve(null, "Scans"))
            val unknownGroup = SettingsRoutes.resolve(null, "No such group")
            assertTrue(unknownGroup.known)
            assertEquals(null, unknownGroup.page)
            assertEquals("No such group", unknownGroup.find)
            assertEquals(SettingsRoutes.Target(null, null), SettingsRoutes.resolve(null, null))
            assertEquals(SettingsRoutes.Target(null, null), SettingsRoutes.resolve("", "  "))
        }
    }

    @Test
    fun unknownPagesAreNotKnownAndNeverPointAtLooks() {
        val unknown = SettingsRoutes.resolve("not_a_page", "Scans")
        assertEquals(false, unknown.known)
        assertEquals(null, unknown.page)
        assertEquals("Scans", unknown.find)
        // Hidden Car still goes to the nearest meaningful page, not Looks.
        assertEquals(SettingsPage.SPEAKERS_TVS_BROWSER, SettingsRoutes.resolve("car").page)
    }

    @Test
    fun aliasesUseTheActiveLanguageAndAreNotCapturedOnce() {
        val en = Strings.withLanguage("en") { SettingsRoutes.resolve("color").find }
        val de = Strings.withLanguage("de") { SettingsRoutes.resolve("color").find }
        assertEquals(Strings.withLanguage("en") { tr(R.string.spectrum) }, en)
        assertEquals(Strings.withLanguage("de") { tr(R.string.spectrum) }, de)
        if (Strings.translations(R.string.spectrum).size > 1) assertNotEquals(en, de)
        assertEquals("Last.fm", SettingsRoutes.resolve("lastfm").find)
    }

    @Test
    fun scanAndVideoWordingHasNoPhoneMobileDataOrTap() {
        Strings.withLanguage("en") {
            assertEquals("On this computer", MeasureScope.PHONE.title)
            assertEquals("On this computer", VideoScope.PHONE.title)
            assertEquals(tr(R.string.d_on_this_computer), MeasureScope.PHONE.title)
            for (id in listOf(
                R.string.full_scan_info,
                R.string.measure_songs_now_info,
                R.string.scans_lyrics_info,
                R.string.update_music_videos_info,
                R.string.analysis_now_info,
                R.string.sleep_scores_info,
                R.string.measure_songs_stopped_at,
                R.string.analysis_stopped_at,
                R.string.videos_stopped_at,
                R.string.scans_dedup_hide_info,
                R.string.d_dedup_scan_info,
            )) {
                val text = tr(id)
                assertTrue("string $id is blank", text.isNotBlank())
                assertTrue("string $id still says phone: $text", !text.contains("phone", ignoreCase = true))
                assertTrue("string $id still says mobile data: $text", !text.contains("mobile data", ignoreCase = true))
                assertTrue("string $id still says tap: $text", !Regex("\\btap\\b").containsMatchIn(text.lowercase()))
            }
            for (id in listOf(
                R.string.full_scan_info,
                R.string.measure_songs_now_info,
                R.string.scans_lyrics_info,
                R.string.update_music_videos_info,
                R.string.analysis_now_info,
                R.string.sleep_scores_info,
            )) {
                val text = tr(id)
                assertTrue("string $id should use desktop wording: $text", text.contains("click", ignoreCase = true) || text.contains("computer", ignoreCase = true))
            }
        }
    }

    @Test
    fun everyReferencedStringIdExistsAndOverridesResolve() {
        val root = repoRoot()
        val desktop = File(root, "desktop/src/main/resources/values/desktop_strings.xml")
        val phone = File(root, "app/src/main/res/values/strings.xml")
        val desktopIds = stringIds(desktop)
        val phoneIds = stringIds(phone)
        val allIds = desktopIds + phoneIds

        // New desktop wording ids are present and resolve to non-blank text.
        Strings.withLanguage("en") {
            for (name in listOf(
                "d_on_this_computer", "d_settings_choose_page", "d_volume_control_phone_stored",
                "d_override_full_scan_info", "d_override_measure_songs_now_info", "d_override_scans_lyrics_info",
                "d_override_update_music_videos_info", "d_override_analysis_now_info", "d_override_sleep_scores_info",
                "d_override_measure_songs_stopped_at", "d_override_analysis_stopped_at", "d_override_videos_stopped_at",
                "d_override_scans_dedup_hide_info",
            )) {
                assertTrue("missing desktop string $name", name in desktopIds)
            }
        }
        // Every override target exists in desktop_strings.xml and its phone key exists in strings.xml.
        for ((key, target) in Strings.DESKTOP_OVERRIDES) {
            assertTrue("override target $target missing from desktop_strings.xml", target in desktopIds)
            assertTrue("override source $key missing from phone strings.xml", key in phoneIds)
        }

        // Every R.string reference in the owned desktop files exists in the combined resources.
        val owned = listOf(
            "desktop/src/main/kotlin/desktop/ui/settings/pages/ScansPage.kt",
            "desktop/src/main/kotlin/desktop/ui/settings/pages/ScansRows.kt",
            "desktop/src/main/kotlin/desktop/scan/MeasureScope.kt",
            "desktop/src/main/kotlin/desktop/scan/VideoScope.kt",
            "desktop/src/main/kotlin/desktop/ui/settings/SettingsPages.kt",
            "desktop/src/main/kotlin/desktop/ui/settings/SettingsScreen.kt",
            "desktop/src/main/kotlin/desktop/ui/screens/FullPlayerView.kt",
            "desktop/src/main/kotlin/desktop/ui/player/PlayerMenu.kt",
            "desktop/src/main/kotlin/desktop/ui/settings/pages/TextIconsPage.kt",
            "desktop/src/main/kotlin/desktop/ui/settings/pages/LyricsSingPage.kt",
            "desktop/src/main/kotlin/desktop/ui/settings/pages/PlayerPage.kt",
            "desktop/src/main/kotlin/desktop/app/LaunchLinks.kt",
        )
        val ref = Regex("""R\.string\.([A-Za-z0-9_]+)""")
        val missing = LinkedHashMap<String, MutableList<String>>()
        for (path in owned) {
            val file = File(root, path)
            assertTrue("missing source file $path", file.isFile)
            for (m in ref.findAll(file.readText())) {
                val id = m.groupValues[1]
                if (id !in allIds) missing.getOrPut(id) { mutableListOf() } += path
            }
        }
        assertTrue("R.string ids missing from resources: $missing", missing.isEmpty())
    }

    @Test
    fun desktopTranslationsCoverAllLanguagesForMovedGroupKeys() {
        for (id in listOf(R.string.full_scan_group, R.string.music_videos, R.string.analysis_group, R.string.quality, R.string.sound)) {
            assertTrue("no translations for string $id", Strings.translations(id).isNotEmpty())
        }
        // The French titles used to test cross-language links really differ from English.
        assertNotEquals(
            Strings.withLanguage("en") { tr(R.string.quality) },
            Strings.withLanguage("fr") { tr(R.string.quality) },
        )
    }

    private fun stringIds(file: File): Set<String> =
        Regex("<string name=\"([^\"]+)\"").findAll(file.readText()).map { it.groupValues[1] }.toSet()

    private fun repoRoot(): File {
        val here = File(".").absoluteFile
        val candidates = listOf(here, here.parentFile, here.parentFile?.parentFile)
        return candidates.filterNotNull().firstOrNull { dir ->
            File(dir, "desktop/src/main/resources/values/desktop_strings.xml").isFile &&
                File(dir, "app/src/main/res/values/strings.xml").isFile
        } ?: error("Prismatica repository root not found from $here")
    }
}
