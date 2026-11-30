package com.prism.music

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.data.db.toEntity
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupSettingsLogic
import com.prism.music.data.model.Song
import com.prism.music.data.model.songCount
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.playback.DedupScanService
import com.prism.music.download.LyricsService
import com.prism.music.ui.Routes
import com.prism.music.ui.screens.SettingsIndex
import com.prism.music.ui.screens.settings.SettingsMap
import com.prism.music.ui.screens.settings.SettingsPageId
import com.prism.music.ui.screens.settings.SettingsTags
import com.prism.music.ui.screens.settings.SettingsTarget
import com.prism.music.ui.screens.settings.lyricsPassText
import com.prism.music.ui.screens.settings.oldGroups
import com.prism.music.ui.screens.settings.scansValue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Settings → Scans, the page the owner approved after 1.8.4's map: every scan Prism makes over a set of songs, in six
 * groups within the budgets (Scan a set of songs, the sound analysis, loudness, missing lyrics, music videos, duplicate
 * songs). The walks moved here with their rows (their tests with them, from Sound & quality, Recommendations & history
 * and Downloads & data); "Measure songs now" stays with Normalize off and leads to Sound & quality instead; the
 * duplicate settings that were a sheet of Home & Library's are rows here, and store. The window is tall so that the
 * page's lazy list holds every group at once.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h4000dp-xhdpi", application = android.app.Application::class)
class ScansPageTest : ListeningPageHarness(SettingsPageId.SCANS) {
    private fun t(id: Int, vararg args: Any?) = if (args.isEmpty()) tr(id) else tr(id, *args)

    private val fullScan = t(R.string.full_scan)
    private val keepSets = t(R.string.keep_sets_scanned)
    private val background = t(R.string.analysis_background)
    private val charging = t(R.string.analysis_charging)
    private val tagger = t(R.string.analysis_tagger)
    private val vocals = t(R.string.analysis_vocals_count)
    private val analyseNow = t(R.string.analysis_now)
    private val sleepScores = t(R.string.sleep_scores)
    private val reviewTags = t(R.string.analysis_review_tags)
    private val measureSongs = t(R.string.measure_songs_now)
    private val lyrics = t(R.string.get_missing_lyrics)
    private val videos = t(R.string.update_music_videos)
    private val videoSongs = t(R.string.download_video_songs)
    private val findDuplicates = t(R.string.dedup_scan_now)
    private val hide = t(R.string.dedup_hide)
    private val perSection = t(R.string.scans_dedup_per_section)
    private val cellular = t(R.string.dedup_scan_cellular)
    private val seeDuplicates = t(R.string.scans_dedup_see)

    private val gEverything = t(R.string.scans_everything_at_once)
    private val gAnalysis = t(R.string.analysis_group)
    private val gLoudness = t(R.string.loudness)
    private val gLyrics = t(R.string.lyrics)
    private val gVideos = t(R.string.music_videos_label)
    private val gDuplicates = t(R.string.dedup_settings)

    private fun groupTitles() = compose.onAllNodes(hasTestTag(SettingsTags.GROUP)).fetchSemanticsNodes()
        .map { g -> g.children.first().config[SemanticsProperties.Text].first().text }

    @Test fun sixGroupsWithinTheBudgets() {
        show()
        assertBudgets("defaults")
        assertEquals(listOf(gEverything, gAnalysis, gLoudness, gLyrics, gVideos, gDuplicates), groupTitles())
        assertEquals(listOf(2, 7, 1, 1, 2, 5), groupSizes())
        assertEquals("nothing differs from how Prism comes", 0, changedRows())
        assertTrue(groupTitles().none { it == SettingsPageId.SCANS.title })
        val all = listOf(fullScan, keepSets, background, charging, tagger, vocals, analyseNow, sleepScores, reviewTags, measureSongs, lyrics, videos, videoSongs, findDuplicates, hide, perSection, cellular, seeDuplicates)
        for (title in all) assertTrue("the row \"$title\" is drawn", hasRow(title))
        for (g in groupTitles()) assertFalse("a group and a row are both \"$g\"", g in all)
        // Each row is the type it is, and the walks say nothing at rest.
        for (link in listOf(fullScan, analyseNow, sleepScores, reviewTags, measureSongs, lyrics, videos, findDuplicates, perSection, seeDuplicates)) {
            assertEquals(link, SettingsTags.ROW_LINK, typeOf(link))
        }
        for (switch in listOf(keepSets, background, charging, tagger, vocals, videoSongs, hide, cellular)) assertEquals(switch, SettingsTags.ROW_SWITCH, typeOf(switch))
        for (atRest in listOf(fullScan, analyseNow, measureSongs, lyrics, videos, findDuplicates)) assertEquals(atRest, "", valueOf(atRest))
        assertEquals(t(R.string.scans_dedup_per_section_none), valueOf(perSection))
        // Six groups: the jump chips are there.
        assertEquals(1, compose.onAllNodes(hasTestTag(SettingsTags.JUMP_CHIPS)).fetchSemanticsNodes().size)
    }

    /** Search finds every row on the group it is drawn in, and the page by its name and what it is for. */
    @Test fun searchFindsEveryRowInItsGroup() {
        show()
        val drawn = groupTitles().toSet()
        val mine = SettingsIndex.entries.filter { it.page == SettingsPageId.SCANS && !it.isPage }
        assertTrue("search lines in groups the page doesn't have: ${mine.filter { it.group !in drawn }.map { it.title }}", mine.all { it.group in drawn })
        for (r in rows()) {
            val title = r.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text ?: continue
            assertEquals("\"$title\" has one line in search", 1, mine.count { it.title == title })
        }
        assertEquals(SettingsPageId.SCANS, SettingsIndex.search("duplicates").first { it.isPage }.page)
        assertTrue(SettingsIndex.search("find duplicate songs").any { it.page == SettingsPageId.SCANS && it.title == findDuplicates })
        // Old links to where the scans were land here.
        assertEquals(SettingsTarget(SettingsPageId.SCANS, gEverything), SettingsMap.resolve("downloads", t(R.string.full_scan_group)))
        assertEquals(SettingsTarget(SettingsPageId.SCANS, gVideos), SettingsMap.resolve("downloads", t(R.string.music_videos)))
        assertEquals(SettingsTarget(SettingsPageId.SCANS, gAnalysis), SettingsMap.resolve("library", gAnalysis))
        assertEquals(gVideos, SettingsPageId.SCANS.oldGroups[t(R.string.music_videos)])
    }

    /** The root's line: the analysis' rule, and whether duplicates are hidden. */
    @Test fun theRootLineFollowsTheSettings() {
        val fresh = AppSettings()
        assertEquals(t(R.string.scans_root_background), scansValue(fresh, true))
        val off = fresh.copy(behavior = fresh.behavior.copy(analysis = fresh.behavior.analysis.copy(background = false), dedup = fresh.behavior.dedup.copy(enabled = true)))
        assertEquals(t(R.string.scans_root_by_hand) + " · " + t(R.string.scans_root_dedup), scansValue(off, true))
    }

    // ------------------------------------------------------------------ Sound analysis (from Recommendations & history)

    /** The analysis' switches store, and Reset this page puts them back through their setters. */
    @Test fun theAnalysisSwitchesStoreAndReset() {
        show()
        val d = AppSettings()
        tap(vocals)
        until("sleep_vocals_count") { !it.behavior.analysis.vocalsCount }
        tap(charging)
        until("analysis_charging") { !it.behavior.analysis.charging }
        tap(background)
        until("analysis_background") { !it.behavior.analysis.background }
        assertEquals(3, changedRows())
        val lines = resetLines(confirm = true)
        assertEquals(lines.joinToString("\n"), 3, lines.size)
        until("the reset") { it.behavior.analysis == d.behavior.analysis }
        assertEquals(0, changedRows())
    }

    /**
     * "Analyse now": the same walk and sheet as "Measure songs now" — the row says how far the walk is, a tap stops it,
     * and a tap again opens the sets it can run.
     */
    @Test fun analyseNowWalksASetAndStops() {
        // One song of the listener's, a file on the phone: the walk needs no network for it.
        val own = Song("${Song.LOCAL_PREFIX}9001", "Own song")
        runBlocking { container.db.songs().upsertAll(listOf(own.toEntity().copy(liked = true, likedAt = 1L))) }
        show()
        compose.waitUntil(5_000) { container.library.likedIds.value == setOf(own.id) }
        // Running: the row says how far; a tap stops the walk (and starts no sheet).
        container.analyseSongs.progress.value = 2 to 5
        container.analyseSongs.running.value = true
        compose.waitForIdle()
        assertEquals(t(R.string.analysing_n_of_n, 2, 5), valueOf(analyseNow))
        tap(analyseNow)
        assertEquals("tapping the row while it runs stops the walk", 0, sheets())
        container.analyseSongs.running.value = false
        compose.waitForIdle()
        assertEquals("a stopped walk keeps its count to carry on from", t(R.string.analysis_stopped_at, 2, 5), valueOf(analyseNow))
        tap(analyseNow)
        assertEquals("not the sheet", 0, sheets())
        compose.waitUntil(5_000) { valueOf(analyseNow) == "" }
        // Idle: the sets, each with what's left of it (nothing analysed yet, so the liked song is work).
        tap(analyseNow)
        assertEquals(1, sheets())
        assertEquals(songCount(1), valueOf(t(R.string.liked_songs)))
        compose.onNode(rowIs(t(R.string.downloaded))).assertIsNotEnabled()
    }

    // ------------------------------------------------------------------ Loudness (from Sound & quality)

    /**
     * 1.1.3: "Measure songs now" walks a set of the listener's songs through the whole-song scan, one at a time. A tap
     * opens the sheet of the four sets, each with how many songs of it are left; a pick starts the walk and the sheet goes;
     * while it runs the row says how far it is, and a tap stops it rather than opening the sheet — keeping its count, so
     * the tap after that carries on from it instead of starting the set over.
     */
    @Test fun measureSongsWalksASetAndStops() {
        // One of the listener's own songs, a file on the phone (its scan needs no network, so its walk is over at once): a
        // phone's liked songs are never empty, and a test's database starts as one.
        val own = Song("${Song.LOCAL_PREFIX}9001", "Own song")
        runBlocking { container.db.songs().upsertAll(listOf(own.toEntity().copy(liked = true, likedAt = 1L))) }
        show()
        // The liked set is the database's own list, kept by a flow: let it land before the sheet counts its songs.
        compose.waitUntil(5_000) { container.library.likedIds.value == setOf(own.id) }
        // While a walk runs the row says how far it is (as the scan does on a smart playlist), and a tap stops it instead.
        container.measureSongs.progress.value = 2 to 5
        container.measureSongs.running.value = true
        compose.waitForIdle()
        assertEquals(tr(R.string.measuring_n_of_n, 2, 5), valueOf(measureSongs))
        tap(measureSongs)
        assertEquals("tapping the row while it runs stops the walk", 0, sheets())
        container.measureSongs.running.value = false
        compose.waitForIdle()
        assertEquals("a stopped walk keeps its count for the row to carry on from", tr(R.string.measure_songs_stopped_at, 2, 5), valueOf(measureSongs))
        // And the tap after that carries on with it (the walk itself is MeasureSongsTest's; here its empty set means done).
        tap(measureSongs)
        assertEquals("not the sheet", 0, sheets())
        compose.waitUntil(5_000) { valueOf(measureSongs) == "" }

        tap(measureSongs)
        assertEquals(1, sheets())
        // The sets Prism has to hand say their counts at once; the sets with nothing left can't be picked.
        assertEquals(songCount(0), valueOf(t(R.string.downloaded)))
        assertEquals(songCount(0), valueOf(t(R.string.on_this_phone)))
        assertEquals(songCount(1), valueOf(t(R.string.liked_songs)))
        compose.onNode(rowIs(t(R.string.downloaded))).assertIsNotEnabled()
        // The liked set is picked, and the walk starts on its one song, measured as itself.
        tap(t(R.string.liked_songs))
        compose.waitUntil(5_000) { sheets() == 0 }
    }

    /** A song measured with the current scan is left out of the count (and so of the walk): nothing to do is said as 0. */
    @Test fun alreadyMeasuredSongsAreCountedOut() {
        val id = "${Song.LOCAL_PREFIX}9002"
        runBlocking { container.db.songs().upsertAll(listOf(Song(id, "Measured already").toEntity().copy(liked = true, likedAt = 1L))) }
        RuntimeEnvironment.getApplication().getSharedPreferences("song_loudness_version", android.content.Context.MODE_PRIVATE)
            .edit().putInt(id, com.prism.music.playback.MixTempo.LUFS_VERSION).commit()
        show()
        compose.waitUntil(5_000) { container.library.likedIds.value == setOf(id) }
        assertEquals("measured, so it has no work left", 0, container.measureSongs.pending(listOf(id)).size)
        tap(measureSongs)
        assertEquals(songCount(0), valueOf(t(R.string.liked_songs)))
        compose.onNode(rowIs(t(R.string.liked_songs))).assertIsNotEnabled()
    }

    /**
     * A song a walk walked but couldn't measure (a stream that can't play, say) is said in the row and the sheet, with its
     * title; it can be kept from being scanned — which takes it out of the count — or tried again, and "Scan again" puts
     * a kept song back in the work.
     */
    @Test fun aSongThatCantBeMeasuredIsSaidAndCanBeKeptFromBeingScanned() {
        val id = "${Song.LOCAL_PREFIX}9003"
        runBlocking { container.db.songs().upsertAll(listOf(Song(id, "Own song").toEntity().copy(liked = true, likedAt = 1L))) }
        show()
        compose.waitUntil(5_000) { container.library.likedIds.value == setOf(id) }
        container.measureSongs.couldnt.value = listOf(id to id)
        compose.waitForIdle()
        assertEquals("the row says it couldn't measure it", tr(R.string.measure_songs_couldnt_measure, songCount(1)), valueOf(measureSongs))
        tap(measureSongs)
        assertEquals(1, sheets())
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Own song")).fetchSemanticsNodes().isNotEmpty() }
        // Kept from being scanned: out of the work and the report, and the sheet offers to scan it again.
        compose.onNodeWithText(tr(R.string.measure_songs_dont_scan)).performClick()
        compose.waitUntil(5_000) { container.measureSongs.pending(listOf(id)).isEmpty() }
        assertTrue("kept from being scanned", container.mixTempo.skipped(id))
        assertNull(container.measureSongs.couldnt.value)
        assertEquals("", valueOf(measureSongs))
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(tr(R.string.measure_songs_not_scanned, songCount(1)))).fetchSemanticsNodes().isNotEmpty()
        }
        // Let back: the work returns.
        compose.onNodeWithText(tr(R.string.measure_songs_scan_again)).performClick()
        compose.waitUntil(5_000) { container.measureSongs.pending(listOf(id)).size == 1 }
        assertFalse(container.mixTempo.skipped(id))
    }

    /**
     * The owner's choice: with Normalize off the row stays, says so, and a tap opens Sound & quality at Sound (where
     * Normalize is turned on) instead of a walk that would be of no use.
     */
    @Test fun withNormalizeOffMeasureSongsLeadsToSoundAndQuality() {
        container.settings.setNormalize(false)
        until("normalize off") { !it.normalize }
        show()
        assertBudgets("Normalize off")
        assertEquals(SettingsTags.ROW_LINK, typeOf(measureSongs))
        assertEquals(t(R.string.scans_measure_normalize_off), valueOf(measureSongs))
        tap(measureSongs)
        assertEquals("not the walk's sheet", 0, sheets())
        compose.waitUntil(5_000) { openedSettings() != null }
        assertEquals(SettingsPageId.SOUND_QUALITY.key to t(R.string.sound), openedSettings())
        // And the link lands: Sound & quality draws a group of that name.
        assertEquals(SettingsTarget(SettingsPageId.SOUND_QUALITY, t(R.string.sound)), SettingsMap.resolve(SettingsPageId.SOUND_QUALITY.key, t(R.string.sound)))
    }

    // ------------------------------------------------------------------ Lyrics

    /** "Get missing lyrics" says how far the pass is; a tap at rest starts the pass in its foreground service. */
    @Test fun getMissingLyricsStartsThePass() {
        assertNull(lyricsPassText(running = false, paused = false, pass = null))
        assertEquals(t(R.string.scans_lyrics_starting), lyricsPassText(running = true, paused = false, pass = null))
        assertEquals(t(R.string.scans_lyrics_running, 3, 8), lyricsPassText(running = true, paused = false, pass = 3 to 8))
        assertEquals(t(R.string.scans_lyrics_stopped, 3, 8), lyricsPassText(running = false, paused = true, pass = 3 to 8))
        show()
        val app = shadowOf(RuntimeEnvironment.getApplication())
        while (app.nextStartedService != null) Unit
        tap(lyrics)
        compose.waitUntil(5_000) { app.peekNextStartedService() != null }
        assertEquals(LyricsService::class.java.name, app.nextStartedService.component?.className)
    }

    /**
     * "Keep sets scanned", beside Scan a set of songs: off as Prism comes, it stores, and Reset this page puts it back.
     * (What it keeps up is KeptScansTest's.)
     */
    @Test fun keepSetsScannedStoresAndResets() {
        show()
        assertFalse(stored.behavior.keepSetsScanned)
        tap(keepSets)
        until("keep_sets_scanned") { it.behavior.keepSetsScanned }
        assertEquals(1, changedRows())
        val lines = resetLines(confirm = true)
        assertEquals(lines.joinToString("\n"), 1, lines.size)
        until("the reset") { !it.behavior.keepSetsScanned }
        assertEquals(0, changedRows())
        assertTrue(SettingsIndex.search("keep sets scanned").any { it.page == SettingsPageId.SCANS && it.title == keepSets && it.group == gEverything })
    }

    // ------------------------------------------------------------------ Music videos (from Downloads & data)

    /**
     * "Update music videos" asks which catalogue first, as "Measure songs now" does: a tap opens the sheet of the four
     * sets, each with how many music videos it holds.
     */
    @Test fun theVideoWalkAsksForACatalogue() {
        val video = Song("tst_video_walk", "A music video", isVideo = true)
        runBlocking { container.db.songs().upsertAll(listOf(video.toEntity().copy(liked = true, likedAt = 1L))) }
        compose.waitUntil(5_000) { container.library.likedIds.value == setOf(video.id) }
        show()
        tap(videos)
        // The row counts the catalogues first (so the sheet opens with its sets ready), then the sheet shows.
        compose.waitUntil(5_000) { sheets() == 1 }
        compose.waitUntil(5_000) { valueOf(t(R.string.liked_songs)).isNotBlank() && valueOf(t(R.string.library)).isNotBlank() }
        assertEquals(trp(R.plurals.n_videos_short, 1, 1), valueOf(t(R.string.liked_songs)))
        assertEquals(trp(R.plurals.n_videos_short, 1, 1), valueOf(t(R.string.library)))
        assertEquals(trp(R.plurals.n_videos_short, 0, 0), valueOf(t(R.string.downloaded)))
        assertEquals(trp(R.plurals.n_videos_short, 0, 0), valueOf(t(R.string.on_this_phone)))
    }

    /**
     * "Also download each music video's song": off as Prism comes, it stores, and Reset this page puts it back. (What it
     * downloads is VideoSongDownloadTest's.)
     */
    @Test fun alsoDownloadVideoSongsStoresAndResets() {
        show()
        assertFalse(stored.behavior.downloadVideoSongs)
        tap(videoSongs)
        until("download_video_songs") { it.behavior.downloadVideoSongs }
        assertEquals(1, changedRows())
        val lines = resetLines(confirm = true)
        assertEquals(lines.joinToString("\n"), 1, lines.size)
        until("the reset") { !it.behavior.downloadVideoSongs }
        assertEquals(0, changedRows())
    }

    // ------------------------------------------------------------------ Duplicate songs (from Home & Library's sheet)

    /** Hide duplicates, each section's own choice and the scan's mobile data store; Reset this page puts them back. */
    @Test fun theDuplicateSettingsStore() {
        show()
        tap(hide)
        until("dedup_enabled") { it.behavior.dedup.enabled }
        tap(cellular)
        until("dedup_scan_cellular") { it.behavior.dedup.cellular }
        // Per section: a sheet of one choice a section, following Hide duplicates as Prism comes.
        tap(perSection)
        assertEquals(1, sheets())
        val songs = t(R.string.dedup_scope_songs)
        val inSheet = rowIs(songs) and hasAnyAncestor(hasTestTag(SettingsTags.SHEET))
        assertEquals(t(R.string.dedup_inherit), compose.onNode(inSheet).fetchSemanticsNode().config[com.prism.music.ui.screens.settings.SettingsRowValue])
        compose.onNode(hasText(t(R.string.dedup_off)) and hasAnyAncestor(inSheet)).performClick()
        until("dedup_overrides") { DedupSettingsLogic.override(DedupScope.SONGS, DedupSettingsLogic.parse(it.behavior.dedup.overrides)) == false }
        compose.onNode(hasText(t(R.string.dedup_inherit)) and hasAnyAncestor(inSheet)).performClick()
        until("dedup_overrides back to inherit") { it.behavior.dedup.overrides.isBlank() }
        compose.onNode(hasText(t(R.string.dedup_on)) and hasAnyAncestor(inSheet)).performClick()
        until("dedup_overrides on") { DedupSettingsLogic.override(DedupScope.SONGS, DedupSettingsLogic.parse(it.behavior.dedup.overrides)) == true }
        swipeSheetAway()
        assertEquals(t(R.string.scans_dedup_per_section_some, 1, DedupScope.entries.size), valueOf(perSection))
        assertEquals(3, changedRows())
        assertEquals(t(R.string.scans_root_background) + " · " + t(R.string.scans_root_dedup), scansValue(stored, true))
        val lines = resetLines(confirm = true)
        assertEquals(lines.joinToString("\n"), 3, lines.size)
        val d = AppSettings()
        until("the reset") { it.behavior.dedup == d.behavior.dedup }
        assertEquals(0, changedRows())
    }

    /** "Find duplicate songs now" starts the scan in its service, says how far it is, and a tap while it runs stops it. */
    @Test fun findDuplicateSongsStartsAndStops() {
        show()
        val scanner = container.dedup.scanner
        scanner.running.value = true
        scanner.progress.value = 3 to 10
        compose.waitForIdle()
        assertEquals(t(R.string.dedup_scan_progress, 3, 10), valueOf(findDuplicates))
        tap(findDuplicates)
        compose.waitUntil(5_000) { !scanner.running.value }
        scanner.progress.value = null
        compose.waitForIdle()
        val app = shadowOf(RuntimeEnvironment.getApplication())
        while (app.nextStartedService != null) Unit
        tap(findDuplicates)
        compose.waitUntil(5_000) { app.peekNextStartedService() != null }
        assertEquals(DedupScanService::class.java.name, app.nextStartedService.component?.className)
        compose.runOnIdle { scanner.stop() }
    }

    /** "See duplicate songs" opens the Duplicates sheet (its own route, as the scan's notification does). */
    @Test fun seeDuplicateSongsOpensTheSheet() {
        show()
        tap(seeDuplicates)
        compose.waitUntil(5_000) { navController!!.currentDestination?.route == Routes.DEDUP }
    }

    // ------------------------------------------------------------------ Drawn

    @Test fun atLargeTextNothingIsCutOff() {
        show(fontScale = 1.5f)
        assertBudgets("large text")
        assertNoTextCutOff("font scale 1.5")
    }

    private fun drawn(name: String, glass: Boolean, over: (AppSettings) -> AppSettings) {
        show(glass = glass, over = over)
        val file = save("scans", name)
        assertTrue(file.path, file.length() > 10_000)
        assertBudgets(name)
        assertNoTextCutOff(name)
    }

    @Test @Config(qualifiers = "w360dp-h2400dp-xxhdpi") fun drawnLight() = drawn("scans-light", true) { it.copy(themeMode = ThemeMode.LIGHT) }
    @Test @Config(qualifiers = "w360dp-h2400dp-xxhdpi") fun drawnDark() = drawn("scans-dark", true) { it.copy(themeMode = ThemeMode.DARK) }
    @Test @Config(qualifiers = "w360dp-h2400dp-xxhdpi") fun drawnPerformance() = drawn("scans-performance", false) { it.copy(themeMode = ThemeMode.DARK, performanceMode = true) }
}
