package desktop.foryou

import android.content.FilePrefsContext
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.db.ReleaseEntity
import com.prism.music.data.foryou.Exclusions
import com.prism.music.data.foryou.ForYou
import com.prism.music.data.foryou.MadeForYou
import com.prism.music.data.foryou.RecFeedback
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import desktop.data.DesktopDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters

/** Release Radar core: the phone's rules over the desktop database, prefs and injectable network callbacks. */
class ReleaseRadarTest {
    @get:Rule val tmp = TemporaryFolder()
    private val day = 86_400_000L
    private val zone: ZoneId = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 12, 7)
    private var clock = clockAt(today)

    @Before fun online() { OfflineMode.active = false; clock = clockAt(today) }
    @After fun clean() { OfflineMode.active = false }

    private fun clockAt(d: LocalDate): Long = d.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun withKit(block: suspend (DesktopDatabase, File) -> Unit) = runBlocking {
        val dir = tmp.newFolder()
        val db = DesktopDatabase.open(File(dir, "prism.db"))
        try {
            block(db, dir)
        } finally {
            db.close()
        }
    }

    private fun album(id: String, subtitle: String = "Single • 2026", title: String = "Title $id") =
        AlbumItem(id, title, subtitle, null)

    private fun page(name: String, vararg albums: AlbumItem) = ArtistPage(
        "UC-$name", name, null, null, null,
        listOf(Shelf("Albums", items = albums.toList())),
        null, null,
    )

    private fun radar(
        db: DesktopDatabase? = null,
        dir: File? = null,
        artistPage: suspend (String) -> ArtistPage? = { null },
        sent: MutableList<Triple<String, String, String>>? = null,
        starredIds: () -> Set<String> = { emptySet() },
        played: suspend () -> List<ReleaseRadar.FavoriteRef> = { emptyList() },
        library: suspend () -> List<ReleaseRadar.FavoriteRef> = { emptyList() },
        excluded: (ReleaseRadar.FavoriteRef) -> Boolean = { false },
        deezerArtistId: suspend (String) -> String? = { null },
        deezerReleases: suspend (String) -> Map<String, String> = { emptyMap() },
        album: suspend (String) -> CollectionPage? = { null },
        disliked: (String) -> Boolean = { false },
        longMixes: () -> Boolean = { false },
        online: () -> Boolean = { true },
        dataSaving: () -> Boolean = { false },
        forYou: ForYou? = null,
        pageGapMs: Long = 0,
    ) = ReleaseRadar(
        database = db,
        dataDir = dir,
        forYou = forYou,
        artistPage = artistPage,
        album = album,
        deezerArtistId = deezerArtistId,
        deezerReleases = deezerReleases,
        notify = { title, text, link -> sent?.add(Triple(title, text, link)); true },
        starredIds = starredIds,
        played = played,
        library = library,
        excluded = excluded,
        disliked = disliked,
        longMixes = longMixes,
        online = online,
        dataSaving = dataSaving,
        now = { clock },
        zone = { zone },
        pageGapMs = pageGapMs,
        deezerGapMs = 0,
    )

    // ------------------------------------------------------------------ pure helpers

    @Test fun watchListOrdersStarredPlayedThenRotatesTheRestAndHonoursExclusions() {
        fun refs(prefix: String, n: Int) = (1..n).map { ReleaseRadar.FavoriteRef("$prefix$it", "$prefix $it") }
        val played = refs("played", 30)
        val followed = refs("follow", 400)
        val library = refs("lib", 300)
        val list = ReleaseRadar.watchList(refs("star", 5), played, followed, library, turn = 0)
        assertTrue(list.map { it.id }.containsAll(played.map { it.id }))
        assertTrue(list.size <= ReleaseRadar.MAX_ARTISTS)
        val ids = list.map { it.id }
        assertTrue("starred lead", ids.indexOf("star1") < ids.indexOf("played1"))

        val seen = HashSet<String>()
        for (turn in 0 until 3) {
            seen += ReleaseRadar.watchList(refs("star", 5), refs("played", 30), followed, emptyList(), turn)
                .map { it.id }.filter { it.startsWith("follow") }
        }
        assertEquals(followed.map { it.id }.toSet(), seen)

        val excluded = ReleaseRadar.watchList(refs("star", 2), refs("played", 3), emptyList(), emptyList(), 0) { it.id == "played2" }
        assertEquals(listOf("star1", "star2", "played1", "played3"), excluded.map { it.id })
    }

    private fun release(id: String, artist: String, name: String = artist, date: String? = null, firstSeenAt: Long = 0) =
        ReleaseEntity(id, artist, name, "Title $id", "Single", 2026, date, null, null, firstSeenAt, false)

    @Test fun discographyKindsNormFavoritesPicksAndRecencyMatchThePhone() {
        val p = ArtistPage(
            "UC1", "Sabrina Carpenter", null, null, null,
            listOf(
                Shelf("Top songs", items = listOf(SongItem(Song("s1", "Espresso")))),
                Shelf("Alben", items = listOf(AlbumItem("MPREb_a", "Man's Best Friend", "2025", null), AlbumItem("MPREb_b", "Short n' Sweet", "2024", null))),
                Shelf("Singles", items = listOf(AlbumItem("MPREb_c", "Bring Your Love", "Single • 2026", null), AlbumItem("MPREb_d", "Espresso EP", "EP • 2024", null))),
            ),
            null, null,
        )
        val d = ReleaseRadar.discography(p)
        assertEquals(listOf("MPREb_a", "MPREb_b", "MPREb_c", "MPREb_d"), d.map { it.id })
        assertEquals("Album" to 2025, d[0].kind to d[0].year)
        assertEquals("Single" to 2026, d[2].kind to d[2].year)
        assertEquals("EP" to 2024, d[3].kind to d[3].year)
        assertEquals("Single" to 2026, ReleaseRadar.kindAndYear("Single • 2026"))
        assertEquals("Album" to 2024, ReleaseRadar.kindAndYear("2024"))
        assertEquals("EP" to 2025, ReleaseRadar.kindAndYear("EP · 2025"))

        assertEquals(ReleaseRadar.norm("Espresso"), ReleaseRadar.norm("Espresso EP"))
        assertEquals(ReleaseRadar.norm("Man’s Best Friend"), ReleaseRadar.norm("Man's Best Friend (Explicit)"))
        assertEquals(ReleaseRadar.norm("Bring Your Love"), ReleaseRadar.norm("Bring Your Love - Single"))
        assertFalse(ReleaseRadar.norm("Short n' Sweet") == ReleaseRadar.norm("Sweet"))

        val all = listOf(release("1", "a"), release("2", "b"), release("3", "a"))
        assertEquals(listOf("1", "3"), ReleaseRadar.fromFavorites(all, setOf("a")).map { it.id })
        assertTrue(ReleaseRadar.fromFavorites(all, emptySet()).isEmpty())
        val picks = ReleaseRadar.artistsToPick(
            listOf(release("1", "z", "Zed"), release("2", "b", "Bea"), release("3", "a", "Ana"), release("4", "b", "Bea")),
            mostPlayed = listOf("a"),
        )
        assertEquals(listOf("a" to "Ana", "b" to "Bea", "z" to "Zed"), picks)

        val day0 = LocalDate.of(2026, 10, 18)
        fun recent(date: String?, seenDaysAgo: Long) = release(
            "id", "a", date = date,
            firstSeenAt = day0.minusDays(seenDaysAgo).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(),
        )
        assertTrue(ReleaseRadar.isRecent(recent("2026-10-16", 100), day0, 14))
        assertFalse(ReleaseRadar.isRecent(recent("2026-09-01", 1), day0, 14))
        assertTrue(ReleaseRadar.isRecent(recent(null, 3), day0, 14))
        assertFalse(ReleaseRadar.isRecent(recent(null, 30), day0, 14))
        assertTrue(ReleaseRadar.isRecent(recent("2026-10-23", 0), day0, 14))
    }

    @Test fun deezerPureHelpersMatchExactTitlesAndPickTheEarliestLooseEdition() {
        val dates = ReleaseRadar.Deezer.releaseDatesFromJson(
            """{"data":[
                {"title":"Espresso","release_date":"2024-04-12"},
                {"title":"Espresso EP","release_date":"2024-01-01"},
                {"title":"Espresso (Acoustic)","release_date":"2024-06-01"}
            ]}""",
        )
        assertEquals("2024-04-12", ReleaseRadar.Deezer.dateFor(dates, "Espresso"))
        assertEquals("2024-01-01", ReleaseRadar.Deezer.dateFor(dates, "Espresso (Deluxe)"))
        val artist = ReleaseRadar.Deezer.artistIdFromJson(
            """{"data":[
                {"id":7,"name":"Other","nb_fan":999},
                {"id":42,"name":"Artist One","nb_fan":10},
                {"id":43,"name":"artist one","nb_fan":50}
            ]}""",
            "Artist One",
        )
        assertEquals("43", artist)
    }

    @Test fun radarSongsFiltersDislikedTakesAlbumTopThreeAllSinglesEpsAndLimits() = runBlocking {
        fun s(id: String, artist: String = "Artist") =
            Song(id, "Title $id", listOf(ArtistRef(artist, "UC-$artist")), durationSec = 200)
        fun rel(id: String, kind: String) =
            ReleaseEntity(id, "UC-$id", "Artist $id", "Title $id", kind, 2026, "2026-12-01", null, null, 1, false)
        val pages = mapOf(
            "al" to CollectionPage(
                "al", CollectionKind.ALBUM, "Al", "", thumbnail = null,
                songs = listOf(s("a"), s("b"), s("c"), s("d"), s("e")),
                trackPlays = mapOf("b" to 100L, "a" to 50L, "c" to 10L, "d" to 5L, "e" to 1L),
            ),
            "si" to CollectionPage("si", CollectionKind.ALBUM, "Si", "", thumbnail = null, songs = listOf(s("x"), s("y"), s("z"))),
            "ep" to CollectionPage("ep", CollectionKind.ALBUM, "Ep", "", thumbnail = null, songs = listOf(s("p"), s("q"), s("r"), s("t"))),
        )
        val songs = ReleaseRadar.radarSongs(
            listOf(rel("al", "Album"), rel("si", "Single"), rel("ep", "EP")),
            40,
            { it == "a" || it == "y" || it == "r" },
        ) { pages[it.id] }
        // Album: top 3 after disliking 'a' (b,c,d); Single: z kept, y disliked; EP: all not disliked.
        assertEquals(listOf("b", "c", "d", "x", "z", "p", "q", "t"), songs.map { it.id })

        suspend fun many(releases: Int, size: Int): Pair<List<Song>, Int> {
            var opened = 0
            val rows = (1..releases).map { i -> rel("r$i", if (i % 2 == 0) "Album" else "Single") }
            val picked = ReleaseRadar.radarSongs(rows, size, { false }) { r ->
                opened++
                CollectionPage(
                    r.id, CollectionKind.ALBUM, r.title, "", thumbnail = null,
                    songs = (1..4).map { j -> s("${r.id}-$j", r.artistName) },
                )
            }
            return picked to opened
        }
        val usual = many(100, 40)
        val long = many(100, 100)
        assertEquals(40, usual.first.size)
        assertEquals(usual.first, long.first.take(40))
        assertTrue("${long.second} albums against ${usual.second}", long.second <= 2 * usual.second)
        assertTrue(long.first.size > 70)
        assertEquals(long.first.size, long.first.map { it.id }.distinct().size)
    }

    // ------------------------------------------------------------------ refresh / database / notifications

    @Test fun firstLookIsQuietBaselineThenStarredNewReleaseAnnouncesOnceAndPersists() =
        Strings.withLanguage("en") { withKit { db, dir ->
            var albums = listOf(album("r1", "Album • 2019", "First Album"))
            val sent = ArrayList<Triple<String, String, String>>()
            val radar = radar(db, dir, artistPage = { page("Artist One", *albums.toTypedArray()) }, sent = sent, starredIds = { setOf("UC1") })
            assertTrue(radar.due())
            assertEquals(0, radar.refresh())
            assertTrue("first look never announces", sent.isEmpty())
            assertEquals(listOf("r1"), db.read { it.releases().idsFor("UC1") })
            assertTrue("back catalogue isn't new", radar.fresh().isEmpty())
            assertFalse(radar.due())

            clock += 3 * day + 1
            albums = albums + album("r2", "Single • ${today.year}", "New Single")
            assertEquals(1, radar.refresh())
            assertEquals(1, sent.size)
            assertEquals("prism://releases", sent[0].third)
            assertTrue(sent[0].first.startsWith("New from "))
            assertTrue(sent[0].second.contains("New Single (single)"))
            val fresh = radar.fresh()
            assertEquals(listOf("r2"), fresh.map { it.id })
            assertEquals("Artist One", fresh.single().artistName)

            val rows = db.read { it.releases().fresh(today.year - 1) }
            assertEquals(clock, rows.first { it.id == "r2" }.notifiedAt)
            assertFalse(rows.first { it.id == "r2" }.baseline)

            // The same look again: nothing new and nothing announced twice.
            assertEquals(0, radar.refresh())
            assertEquals(1, sent.size)

            // Kept between runs: a fresh instance reads the database and prefs.
            val again = radar(db, dir, artistPage = { page("Artist One", *albums.toTypedArray()) }, sent = sent, starredIds = { setOf("UC1") })
            assertEquals(listOf("r2"), again.fresh().map { it.id })
            assertFalse(again.due())
            assertTrue(File(dir, "prefs/release_radar.json").readText().contains("\"last_run\""))
        } }

    @Test fun firstLookRecentReleaseIsShownButNeverAnnounced() =
        Strings.withLanguage("en") { withKit { db, dir ->
            val recent = today.minusDays(2).toString()
            val sent = ArrayList<Triple<String, String, String>>()
            val radar = radar(
                db, dir,
                artistPage = {
                    page(
                        "Artist One",
                        album("r_old", "Album • 2019", "Old Album"),
                        album("r_new", "Single • ${today.year}", "Fresh Single"),
                    )
                },
                sent = sent,
                starredIds = { setOf("UC1") },
                deezerArtistId = { "42" },
                deezerReleases = { id ->
                    assertEquals("42", id)
                    ReleaseRadar.Deezer.releaseDatesFromJson("""{"data":[{"title":"Fresh Single","release_date":"$recent"}]}""")
                },
            )
            assertEquals(1, radar.refresh())
            assertTrue("first look never announces", sent.isEmpty())
            val fresh = radar.fresh()
            assertEquals(listOf("r_new"), fresh.map { it.id })
            assertFalse("recently out isn't back catalogue", fresh.single().baseline)
            assertEquals(clock, fresh.single().notifiedAt)
            val prefs = File(dir, "prefs/release_radar.json").readText()
            assertTrue("Deezer artist id kept in the phone's key", prefs.contains("\"dz:artistone\":\"42\""))
        } }

    @Test fun notificationNamesOnlyStarredArtistsAndMarksEveryPendingReleaseNotified() =
        Strings.withLanguage("en") { withKit { db, dir ->
            var starred = setOf("UC1")
            var pages = mapOf(
                "UC1" to page("Artist One", album("a1", "Album • 2020", "Old One")),
                "UC2" to page("Artist Two", album("b1", "Album • 2020", "Old Two")),
            )
            val sent = ArrayList<Triple<String, String, String>>()
            val radar = radar(
                db, dir,
                artistPage = { pages[it] },
                sent = sent,
                starredIds = { starred },
                library = { listOf(ReleaseRadar.FavoriteRef("UC2", "Artist Two")) },
            )
            assertEquals(0, radar.refresh())
            assertTrue(sent.isEmpty())

            clock += 3 * day + 1
            pages = mapOf(
                "UC1" to page("Artist One", album("a1", "Album • 2020", "Old One"), album("a2", "Single • ${today.year}", "Starred Single")),
                "UC2" to page("Artist Two", album("b1", "Album • 2020", "Old Two"), album("b2", "Single • ${today.year}", "Unstarred Single")),
            )
            assertEquals(2, radar.refresh())
            assertEquals(1, sent.size)
            assertTrue(sent[0].first.startsWith("New from Artist One"))
            assertTrue(sent[0].second.contains("Starred Single (single)"))
            assertFalse(sent[0].second.contains("Unstarred Single"))

            val rows = db.read { it.releases().fresh(today.year - 1) }
            assertEquals(clock, rows.first { it.id == "a2" }.notifiedAt)
            assertEquals("unstarred is marked notified too", clock, rows.first { it.id == "b2" }.notifiedAt)

            // Starring the other artist now doesn't announce its already-notified release.
            starred = setOf("UC1", "UC2")
            clock += 3 * day + 1
            assertEquals(0, radar.refresh())
            assertEquals(1, sent.size)
            assertTrue(radar.fresh().map { it.id }.containsAll(listOf("a2", "b2")))
        } }

    @Test fun oldFileMigratesSilentlyWithBaselineAndNotifiedFixups() =
        Strings.withLanguage("en") { withKit { db, dir ->
            val recent = today.minusDays(3).toString()
            File(dir, "release_radar.json").writeText(
                """{"releases":[
                    {"id":"old1","artistId":"UC1","artistName":"Artist One","title":"Old Release","kind":"Single","year":${today.year},"firstSeenAt":1000,"baseline":false},
                    {"id":"base1","artistId":"UC1","artistName":"Artist One","title":"Back Catalogue","kind":"Album","year":2020,"firstSeenAt":1000,"baseline":true},
                    {"id":"early1","artistId":"UC1","artistName":"Artist One","title":"Still News","kind":"Single","year":${today.year},"releaseDate":"$recent","firstSeenAt":1000,"baseline":true}
                ],"checked":["UC1"],"lastRun":5000,"schema":1}""",
            )
            val sent = ArrayList<Triple<String, String, String>>()
            val radar = radar(
                db, dir,
                artistPage = {
                    page(
                        "Artist One",
                        album("old1", "Single • ${today.year}", "Old Release"),
                        album("base1", "Album • 2020", "Back Catalogue"),
                        album("early1", "Single • ${today.year}", "Still News"),
                        album("new1", "Single • ${today.year}", "Brand New"),
                    )
                },
                sent = sent,
                starredIds = { setOf("UC1") },
            )
            radar.reload()
            val rows = db.read { it.releases().fresh(today.year - 1) }
            assertEquals(1000L, rows.first { it.id == "old1" }.notifiedAt)
            val early = rows.first { it.id == "early1" }
            assertFalse("a baseline that is out this month is still news", early.baseline)
            assertEquals(1000L, early.notifiedAt)
            assertTrue(db.read { it.releases().idsFor("UC1") }.contains("base1"))

            // The old checked list stays: only the new release is found and announced, never the migrated ones.
            assertEquals(1, radar.refresh())
            assertEquals(1, sent.size)
            assertTrue(sent[0].second.contains("Brand New"))
            assertFalse(sent[0].second.contains("Old Release"))
            assertFalse(sent[0].second.contains("Still News"))
            assertEquals(listOf("early1", "new1"), radar.fresh().map { it.id }.sorted())
        } }

    // ------------------------------------------------------------------ playlist

    @Test fun rebuildPlaylistSavesRadarMixOnceAWeekUnlessForced() =
        Strings.withLanguage("en") { withKit { db, dir ->
            db.write {
                it.releases().insertAll(
                    listOf(
                        ReleaseEntity("r_single", "UC1", "Artist", "Single One", "Single", today.year, today.toString(), null, null, clock, false),
                        ReleaseEntity("r_album", "UC1", "Artist", "Album One", "Album", today.year, today.minusDays(1).toString(), null, null, clock, false),
                    ),
                )
            }
            val ctx = FilePrefsContext(File(dir, "prefs"))
            val fy = ForYou(db, { error("no sources needed") }, ctx, RecFeedback(ctx), Exclusions(ctx), now = { clock }, zone = { zone })
            var opened = 0
            fun s(id: String) = Song(id, "Title $id", listOf(ArtistRef("Artist", "UC1")), durationSec = 200)
            val radar = radar(
                db, dir,
                forYou = fy,
                disliked = { it == "bad" },
                album = { id ->
                    opened++
                    when (id) {
                        "r_single" -> CollectionPage(id, CollectionKind.ALBUM, "", "", thumbnail = null, songs = listOf(s("s1"), s("bad")))
                        else -> CollectionPage(
                            id, CollectionKind.ALBUM, "", "", thumbnail = null,
                            songs = (1..5).map { s("a$it") },
                            trackPlays = mapOf("a1" to 10L, "a2" to 50L, "a3" to 30L, "a4" to 5L, "a5" to 1L),
                        )
                    }
                },
            )
            radar.rebuildPlaylist()
            val mix = fy.mix(MadeForYou.RADAR)!!
            assertEquals("Release Radar", mix.title)
            assertEquals(listOf("s1", "a2", "a3", "a1"), mix.songs.map { it.id })
            val week = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.FRIDAY)).toString()
            assertTrue(File(dir, "prefs/release_radar.json").readText().contains("\"playlist_week\":\"$week\""))

            val afterFirst = opened
            radar.rebuildPlaylist()
            assertEquals("same week: kept, nothing opened", afterFirst, opened)

            radar.rebuildPlaylist(force = true)
            assertTrue("forced: built again", opened > afterFirst)

            val afterForce = opened
            clock += 7 * day
            radar.rebuildPlaylist()
            assertTrue("new week: built again", opened > afterForce)
        } }

    // ------------------------------------------------------------------ due / offline / failure isolation

    @Test fun dueMinHoursOfflineAndFailureIsolation() = withKit { db, dir ->
        var online = true
        var calls = 0
        var pages = mapOf("good" to page("Good", album("g1", "Album • 2020", "First")))
        val sent = ArrayList<Triple<String, String, String>>()
        val radar = radar(
            db, dir,
            artistPage = { id ->
                calls++
                if (id == "bad") throw java.io.IOException("down")
                pages[id]
            },
            sent = sent,
            starredIds = { setOf("good") },
            library = {
                listOf(
                    ReleaseRadar.FavoriteRef("bad", "Bad"),
                    ReleaseRadar.FavoriteRef("good", "Good"),
                    ReleaseRadar.FavoriteRef("skip", "Skip"),
                )
            },
            excluded = { it.id == "skip" },
            online = { online },
        )
        assertTrue(radar.due())
        assertEquals(0L, radar.pageSeenAt)
        radar.pageSeen()
        assertEquals(clock, radar.pageSeenAt)

        // Offline: no look, stays due, no pages asked.
        online = false
        assertEquals(0, radar.refresh())
        assertTrue(radar.due())
        assertEquals(0, calls)
        online = true
        OfflineMode.active = true
        assertEquals(0, radar.refresh())
        assertTrue(radar.due())
        assertEquals(0, calls)
        OfflineMode.active = false

        // First look: one page fails, the other answers; the skip artist is never asked.
        assertEquals(0, radar.refresh())
        assertEquals(2, calls)
        assertFalse(radar.due())
        assertTrue(radar.fresh().isEmpty())
        assertTrue(sent.isEmpty())
        assertFalse(radar.running.value)

        // Less than minHours: nothing done.
        clock += 3_600_000L
        assertEquals(0, radar.refresh(minHours = 12))
        assertEquals(2, calls)

        // Three days on: the failing page doesn't stop the working one; its new single is found and announced.
        clock += 3 * day + 1
        pages = mapOf("good" to page("Good", album("g1", "Album • 2020", "First"), album("g2", "Single • ${today.year}", "Second")))
        assertEquals(1, radar.refresh())
        assertEquals(4, calls)
        assertEquals(listOf("g2"), radar.fresh().map { it.id })
        assertEquals(1, sent.size)
        assertTrue(sent[0].first.startsWith("New from Good"))
        assertFalse(radar.running.value)

        // No page answers at all: that was no look, so it stays due.
        pages = emptyMap()
        clock += 3 * day + 1
        assertTrue(radar.due())
        assertEquals(-1, radar.refresh())
        assertTrue(radar.due())
        assertEquals(1, sent.size)
        assertFalse(radar.running.value)
    }
}
