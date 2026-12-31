package desktop.app

import com.prism.music.data.model.NextResult
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.tr
import desktop.ui.state.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLEncoder
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

class LaunchLinksTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun parsesYouTubeAndYouTubeMusicLinks() {
        assertEquals(
            LaunchTarget.Song("abc123XYZ01"),
            LaunchLinks.parseLink("https://music.youtube.com/watch?v=abc123XYZ01&si=foo"),
        )
        assertEquals(
            LaunchTarget.Song("abc123XYZ01"),
            LaunchLinks.parseLink("https://www.youtube.com/watch?v=abc123XYZ01"),
        )
        assertEquals(
            LaunchTarget.Song("abc123XYZ01"),
            LaunchLinks.parseLink("https://youtu.be/abc123XYZ01"),
        )
        assertEquals(
            LaunchTarget.Song("short123456"),
            LaunchLinks.parseLink("https://youtube.com/shorts/short123456"),
        )
        for (path in listOf("live", "embed")) {
            assertEquals(LaunchTarget.Song("short123456"), LaunchLinks.parseLink("https://youtube.com/$path/short123456"))
        }
        assertEquals(
            LaunchTarget.Playlist("PLtest12345"),
            LaunchLinks.parseLink("https://music.youtube.com/playlist?list=PLtest12345"),
        )
        assertEquals(
            LaunchTarget.Playlist("PLweb98765"),
            LaunchLinks.parseLink("https://www.youtube.com/playlist?list=PLweb98765"),
        )
        assertEquals(
            LaunchTarget.Album("MPREb_album123"),
            LaunchLinks.parseLink("https://music.youtube.com/browse/MPREb_album123"),
        )
        assertEquals(
            LaunchTarget.Podcast("MPSP_pod123"),
            LaunchLinks.parseLink("https://music.youtube.com/browse/MPSP_pod123"),
        )
        assertEquals(
            LaunchTarget.Artist("UCartist12345678901234"),
            LaunchLinks.parseLink("https://music.youtube.com/channel/UCartist12345678901234"),
        )
        assertNull(LaunchLinks.parseLink("just a normal search query"))
        assertNull(LaunchLinks.parseLink("https://example.com/watch?v=abc123XYZ01"))
    }

    /** A party by link (#423): never its first song played at once, and one that can't be read is said to be one. */
    @Test
    fun aPartyLinkIsAParty() {
        val songs = listOf('a', 'b').map { com.prism.music.data.model.Song(it.toString().repeat(10) + "A", "Made-up $it", durationSec = 200) }
        val now = System.currentTimeMillis()
        val plan = com.prism.music.playback.together.PartyLink.pick(songs).plan(now)
        val link = com.prism.music.playback.together.PartyLink.of(plan)!!
        for (text in listOf(link, "Listen with me: $link", "\"$link\"")) assertEquals(text, plan, com.prism.music.playback.together.PartyLink.findIn((LaunchLinks.parseArgs(listOf(text)).single() as LaunchTarget.Party).text, now)!!.plan)
        assertTrue(LaunchLinks.parseLink(link.dropLast(4)) is LaunchTarget.Party)
        assertEquals(LaunchTarget.Song(songs[0].id), LaunchLinks.parseLink(link.substringBefore('#')))
    }

    @Test
    fun parsesPrismProtocolLinks() {
        assertEquals(
            LaunchTarget.PrismRoute(route = null, openPlayer = true),
            LaunchLinks.parseLink("prism://player"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.Search("ambient piano")),
            LaunchLinks.parseLink("prism://search?q=ambient+piano"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.PlaylistPage("LM")),
            LaunchLinks.parseLink("prism://liked"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.Replay, replayLink = "prism://rewind/2026"),
            LaunchLinks.parseLink("prism://rewind/2026"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.Settings("looks")),
            LaunchLinks.parseLink("prism://looks"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.Settings("playback")),
            LaunchLinks.parseLink("prism://settings/playback"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.Mix("daily:1")),
            LaunchLinks.parseLink("prism://mix/daily:1"),
        )
        assertEquals(
            LaunchTarget.Playlist("PLpinned1", autoPlay = true),
            LaunchLinks.parseLink("prism://play?list=PLpinned1"),
        )
    }

    @Test
    fun parsesWave5PrismRoutes() {
        assertEquals(
            LaunchTarget.PrismRoute(Route.NewReleases),
            LaunchLinks.parseLink("prism://releases"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.PrismAccount(onboarding = false)),
            LaunchLinks.parseLink("prism://account"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.Feed),
            LaunchLinks.parseLink("prism://feed"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.SavedWhilePlaying),
            LaunchLinks.parseLink("prism://saved"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.Moods),
            LaunchLinks.parseLink("prism://moods"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.GenrePlaylists("abc")),
            LaunchLinks.parseLink("prism://genre-playlists/abc"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.SoundProof),
            LaunchLinks.parseLink("prism://soundproof"),
        )
        assertEquals(
            LaunchTarget.PrismRoute(Route.Exclusions),
            LaunchLinks.parseLink("prism://exclusions"),
        )
    }

    @Test
    fun parsesNewPrismHostsSettingsAliasesFindAndLookFiles() {
        Strings.withLanguage("en") {
            assertEquals(LaunchTarget.PrismRoute(Route.Downloads), LaunchLinks.parseLink("prism://downloads"))
            assertEquals(LaunchTarget.PrismRoute(Route.Settings("accounts_sharing")), LaunchLinks.parseLink("prism://import"))
            assertEquals(LaunchTarget.PrismRoute(route = null, recognize = true), LaunchLinks.parseLink("prism://recognize"))
            assertEquals(LaunchTarget.PrismRoute(route = null, recognizeHistory = true), LaunchLinks.parseLink("prism://recognized"))
            assertEquals(LaunchTarget.PrismRoute(Route.Settings("speakers_tvs_browser")), LaunchLinks.parseLink("prism://pair"))
            // Old keys resolve to the desktop's page instead of falling back to Looks.
            assertEquals(LaunchTarget.PrismRoute(Route.Settings("downloads_data")), LaunchLinks.parseLink("prism://settings/downloads"))
            assertEquals(LaunchTarget.PrismRoute(Route.Settings("gestures_buttons")), LaunchLinks.parseLink("prism://settings/controls"))
            assertEquals(LaunchTarget.PrismRoute(Route.Settings("theme_colors")), LaunchLinks.parseLink("prism://settings/appearance"))
            assertEquals(LaunchTarget.PrismRoute(Route.Settings("theme_colors", tr(R.string.spectrum))), LaunchLinks.parseLink("prism://settings/color"))
            // ?find= group routing and old groups that moved pages (Downloads' Scans group now lives on Scans).
            assertEquals(
                LaunchTarget.PrismRoute(Route.Settings("scans", tr(R.string.full_scan_group))),
                LaunchLinks.parseLink("prism://settings/downloads?find=${tr(R.string.full_scan_group)}"),
            )
            // Hidden Car/devices links land on the speakers/TVs page (not a blank page).
            assertEquals(LaunchTarget.PrismRoute(Route.Settings("speakers_tvs_browser")), LaunchLinks.parseLink("prism://settings/car"))
            assertEquals(LaunchTarget.PrismRoute(Route.Settings("speakers_tvs_browser")), LaunchLinks.parseLink("prism://settings/devices"))
            // Unknown pages land on the Settings root with a notice, never silently on Looks.
            val unknown = LaunchLinks.parseLink("prism://settings/not_a_page") as LaunchTarget.PrismRoute
            assertEquals(Route.Settings(), unknown.route)
            assertNotNull(unknown.notice)
            // A .prismlook file is a Look target on CLI/drop; audio behavior is unchanged.
            val look = LaunchLinks.parseArgs(listOf("C:\\Music\\My Look.prismlook")).single()
            assertTrue(look is LaunchTarget.LookFile)
            assertEquals(listOf(Path.of("C:\\Music\\My Look.prismlook")), LaunchLinks.filterLookPaths(listOf(Path.of("C:\\Music\\My Look.prismlook"), Path.of("C:\\Music\\a.mp3"))))
        }
    }

    @Test
    fun settingsDeepLinksResolveMovedGroupsInAnyLanguageAndFindOnlyLinksToTheOwner() {
        fun enc(text: String) = URLEncoder.encode(text, "UTF-8")
        val frQuality = Strings.withLanguage("fr") { tr(R.string.quality) }
        val frAnalysis = Strings.withLanguage("fr") { tr(R.string.analysis_group) }
        val frSharing = Strings.withLanguage("fr") { tr(R.string.sharing_and_links) }
        // A link written by a French phone is understood on a German desktop; English group names work too.
        Strings.withLanguage("de") {
            assertEquals(
                LaunchTarget.PrismRoute(Route.Settings("sound_quality", frQuality)),
                LaunchLinks.parseLink("prism://settings/sound?find=${enc(frQuality)}"),
            )
            assertEquals(
                LaunchTarget.PrismRoute(Route.Settings("scans", frAnalysis)),
                LaunchLinks.parseLink("prism://settings/library?find=${enc(frAnalysis)}"),
            )
            assertEquals(
                LaunchTarget.PrismRoute(Route.Settings("accounts_sharing", frSharing)),
                LaunchLinks.parseLink("prism://settings/devices?find=${enc(frSharing)}"),
            )
            assertEquals(
                LaunchTarget.PrismRoute(Route.Settings("scans", "Sound analysis")),
                LaunchLinks.parseLink("prism://settings/library?find=${enc("Sound analysis")}"),
            )
            // A find-only link opens the owning page instead of landing on Looks.
            assertEquals(
                LaunchTarget.PrismRoute(Route.Settings("scans", "Sound analysis")),
                LaunchLinks.parseLink("prism://settings?find=${enc("Sound analysis")}"),
            )
            assertEquals(
                LaunchTarget.PrismRoute(Route.Settings("sound_quality", frQuality)),
                LaunchLinks.parseLink("prism://settings?find=${enc(frQuality)}"),
            )
            // A group the desktop doesn't know keeps the find on the root (not Looks).
            assertEquals(
                LaunchTarget.PrismRoute(Route.Settings(null, "Some other group")),
                LaunchLinks.parseLink("prism://settings?find=${enc("Some other group")}"),
            )
        }
        // Unknown pages: root + notice, never Looks.
        Strings.withLanguage("en") {
            val unknown = LaunchLinks.parseLink("prism://settings/no_such_page") as LaunchTarget.PrismRoute
            assertEquals(Route.Settings(), unknown.route)
            assertNotNull(unknown.notice)
        }
    }

    @Test
    fun parsesCliArgsGroupingAudioFilesAndSkippingNonAudio() {
        val targets = LaunchLinks.parseArgs(
            listOf(
                "--some-flag",
                "https://music.youtube.com/watch?v=songId12345",
                "C:\\Music\\track1.flac",
                "C:\\Music\\notes.txt",
                "C:\\Music\\track2.mp3",
            ),
        )
        assertEquals(2, targets.size)
        assertEquals(LaunchTarget.Song("songId12345"), targets[0])
        val files = targets[1] as LaunchTarget.Files
        assertEquals(listOf(Path.of("C:\\Music\\track1.flac"), Path.of("C:\\Music\\track2.mp3")), files.paths)
    }

    @Test
    fun singleInstanceHandoffPassesArgsToPrimary() {
        val dir = temp.newFolder("instance-handoff")
        val activated = CountDownLatch(1)
        val argsLatch = CountDownLatch(1)
        var receivedArgs: List<String> = emptyList()

        val primary = SingleInstance.acquire(
            dataDir = dir,
            args = emptyList(),
            onActivate = { activated.countDown() },
            onArgs = {
                receivedArgs = it
                argsLatch.countDown()
            },
        ) as SingleInstance.AcquireResult.Primary

        try {
            val handed = listOf("prism://replay", "C:\\Music\\Album Name\\01 Track.flac")
            val secondary = SingleInstance.acquire(
                dataDir = dir,
                args = handed,
                onActivate = {},
                onArgs = {},
            ) as SingleInstance.AcquireResult.Secondary

            assertTrue("Secondary should notify primary", secondary.notifiedPrimary)
            assertTrue("Primary should be activated", activated.await(3, TimeUnit.SECONDS))
            assertTrue("Primary should receive args", argsLatch.await(3, TimeUnit.SECONDS))
            assertEquals(handed, receivedArgs)
        } finally {
            primary.close()
        }
    }

    @Test
    fun installerStaysPerUserAndNeverTakesOverAMusicType() {
        val root = listOf(File("."), File("desktop")).firstOrNull { File(it, "build.gradle.kts").isFile }
            ?: error("desktop/build.gradle.kts not found")
        val gradleText = File(root, "build.gradle.kts").readText()
        assertTrue("Installer must stay per-user", gradleText.contains("perUserInstall = true"))
        // File types are never associated by the installer (that can make Prism a type's default); the installed app
        // only adds itself to "Open with" and registers prism:// (WindowsRegistrationTest).
        assertTrue("No installer file associations", !gradleText.contains("fileAssociation("))
        assertTrue("prism:// is registered by the app, not a WiX fragment jpackage never includes",
            !File(root, "installer/windows/prism-protocol.wxs").exists())
    }

    @Test
    fun aWatchLinkKeepsItsListAndAWatchVideosLinkItsSongs() {
        assertEquals(LaunchTarget.Song("abc123XYZ01", "PLmadeUp"), LaunchLinks.parseLink("https://music.youtube.com/watch?v=abc123XYZ01&list=PLmadeUp"))
        // A song's own radio is not a list to play through.
        assertEquals(LaunchTarget.Song("abc123XYZ01"), LaunchLinks.parseLink("https://music.youtube.com/watch?v=abc123XYZ01&list=RDAMVMabc123XYZ01"))
        assertEquals(LaunchTarget.Videos(listOf("abc123XYZ01", "def456XYZ02")),
            LaunchLinks.parseLink("https://www.youtube.com/watch_videos?video_ids=abc123XYZ01,def456XYZ02"))
    }

    @Test
    fun aWatchListStartsAtTheLinkedSongAndBringsTheRest() = runBlocking {
        fun songs(vararg ids: String) = ids.map { Song(it, "Made-up $it") }
        val next: suspend (String?, String?, String?) -> NextResult = { v, list, continuation ->
            when {
                continuation != null -> NextResult(songs("d"), null, null, emptyMap())
                list == null -> NextResult(songs(v!!), null, null, emptyMap())
                else -> NextResult(songs("a", "b", "c"), "more", null, emptyMap())
            }
        }
        val found = loadWatchList("b", "VLPLmadeUp", next)!!
        assertEquals(listOf("a", "b", "c"), found.songs.map { it.id })
        assertEquals(1, found.start)
        assertEquals(listOf("d"), found.rest().map { it.id })
        // Not on the list's first page: it plays first.
        val missing = loadWatchList("z", "PLmadeUp", next)!!
        assertEquals(listOf("z", "a", "b", "c"), missing.songs.map { it.id })
        assertEquals(0, missing.start)
    }

    @Test
    fun linksHandedInAreTakenOnce() = runBlocking {
        val inbox = LaunchInbox()
        inbox.offer(listOf("prism://replay"))
        assertEquals(listOf("prism://replay"), inbox.args.first())
        // A window opened again listens anew and must not get them again.
        assertNull(withTimeoutOrNull(200) { inbox.args.first() })
    }

    @Test
    fun filesOpenedOneByOneArriveAsOneQueue() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val opened = kotlinx.coroutines.channels.Channel<List<Path>>(8)
            val gather = FileGather(scope, quietMs = 300) { opened.trySend(it) }
            // Explorer starts one Prism per file, in no set order.
            gather.add(listOf(Path.of("B.mp3")))
            gather.add(listOf(Path.of("a.mp3")))
            val queue = withTimeoutOrNull(5_000) { opened.receive() }
            assertEquals(listOf(Path.of("a.mp3"), Path.of("B.mp3")), queue)
        } finally {
            scope.cancel()
        }
    }
}
