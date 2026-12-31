package desktop.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.localDates
import com.prism.music.tr
import desktop.data.LibraryOrder
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The desktop New releases page: pure date/filter/sort/group/prefs helpers and the Compose page. */
class NewReleasesScreenTest {
    @get:Rule val rule = createComposeRule()

    private val utc: ZoneId = ZoneId.of("UTC")
    private val today: LocalDate = LocalDate.of(2026, 10, 20)

    private fun card(
        id: String,
        artistId: String = "a-$id",
        artistName: String = "Artist $id",
        title: String = "Title $id",
        kind: String = "Album",
        releaseDate: String? = null,
        firstSeenAt: Long = 0L,
        playlistId: String? = null,
    ) = ReleaseCard(id, artistId, artistName, title, kind, releaseDate, null, playlistId, firstSeenAt)

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitForTag(tag: String) = rule.waitUntil(5_000) { exists(tag) }

    // ------------------------------------------------------------------ Pure helpers

    @Test fun datesAndAgesPreferReleaseDateAndFallBackToFirstSeen() {
        val dated = card("r1", releaseDate = "2026-10-18")
        assertEquals(LocalDate.of(2026, 10, 18), releaseLocalDate(dated, utc))
        assertEquals(2L, releaseAgeDays(dated, today, utc))

        val seenAt = Instant.parse("2026-10-10T12:00:00Z").toEpochMilli()
        val seen = card("r2", firstSeenAt = seenAt)
        assertEquals(LocalDate.of(2026, 10, 10), releaseLocalDate(seen, utc))
        assertEquals(10L, releaseAgeDays(seen, today, utc))

        val bad = card("r3", releaseDate = "not-a-date", firstSeenAt = seenAt)
        assertEquals(LocalDate.of(2026, 10, 10), releaseLocalDate(bad, utc))
        assertEquals(10L, releaseAgeDays(bad, today, utc))

        val future = card("r4", releaseDate = "2026-10-22")
        assertEquals(-2L, releaseAgeDays(future, today, utc))
    }

    @Test fun dateTextMatchesPhoneWording() {
        Strings.withLanguage("en") {
            assertEquals(tr(R.string.today), releaseDateText(card("r0", releaseDate = "2026-10-20"), today, utc))
            assertEquals(tr(R.string.yesterday), releaseDateText(card("r1", releaseDate = "2026-10-19"), today, utc))
            val future = LocalDate.of(2026, 10, 22)
            assertEquals(
                tr(R.string.out, future.format(localDates("MMMEd"))),
                releaseDateText(card("r2", releaseDate = "2026-10-22"), today, utc),
            )
            val monthOld = LocalDate.of(2026, 10, 5)
            assertEquals(
                monthOld.format(localDates("MMMd")),
                releaseDateText(card("r3", releaseDate = "2026-10-05"), today, utc),
            )
            // Within the week (but not yesterday) reads as its weekday.
            val weekday = LocalDate.of(2026, 10, 18)
                .format(DateTimeFormatter.ofPattern("EEEE", Locale.getDefault()))
            assertEquals(weekday, releaseDateText(card("r4", releaseDate = "2026-10-18"), today, utc))
            assertTrue(weekday.isNotBlank())
        }
    }

    @Test fun filtersCoverTimeKindSavedStarredAndArtist() {
        val releases = listOf(
            card("week", artistId = "a1", artistName = "Beta", kind = "Album", releaseDate = "2026-10-18", playlistId = "pl-week"),
            card("month", artistId = "a2", artistName = "Alpha", kind = "Single", releaseDate = "2026-09-30"),
            card("earlier", artistId = "a3", artistName = "Gamma", kind = "EP", releaseDate = "2026-08-01"),
            card("old", artistId = "a4", artistName = "Delta", kind = "Album", releaseDate = "2026-06-01"),
            card("future", artistId = "a2", artistName = "Alpha", kind = "Album", releaseDate = "2026-10-22"),
        )
        val all = ReleaseFilters(within = ReleaseWithin.QUARTER, kind = ReleaseKind.ALL)

        assertEquals(listOf("week", "month", "earlier", "future"), filterReleases(releases, all, today, utc).map { it.id })

        val week = filterReleases(releases, all.copy(within = ReleaseWithin.WEEK), today, utc).map { it.id }
        assertEquals(listOf("week", "future"), week)
        val month = filterReleases(releases, all.copy(within = ReleaseWithin.MONTH), today, utc).map { it.id }
        assertEquals(listOf("week", "month", "future"), month)

        assertTrue(ReleaseKind.ALL.accepts("EP"))
        assertTrue(ReleaseKind.ALBUMS.accepts("Album"))
        assertTrue(!ReleaseKind.ALBUMS.accepts("Single"))
        assertTrue(ReleaseKind.SINGLES.accepts("Single"))
        assertTrue(ReleaseKind.SINGLES.accepts("EP"))
        assertTrue(!ReleaseKind.SINGLES.accepts("Album"))
        assertEquals(
            listOf("week", "future"),
            filterReleases(releases, all.copy(kind = ReleaseKind.ALBUMS), today, utc).map { it.id },
        )
        assertEquals(
            listOf("month", "earlier"),
            filterReleases(releases, all.copy(kind = ReleaseKind.SINGLES), today, utc).map { it.id },
        )

        // Saved ids match the album id and its playlist id.
        assertEquals(
            listOf("month", "earlier", "future"),
            filterReleases(releases, all.copy(hideSaved = true), today, utc, savedIds = setOf("week")).map { it.id },
        )
        assertEquals(
            listOf("month", "earlier", "future"),
            filterReleases(releases, all.copy(hideSaved = true), today, utc, savedIds = setOf("pl-week")).map { it.id },
        )

        assertEquals(
            listOf("month", "future"),
            filterReleases(releases, all.copy(starredOnly = true), today, utc, starredIds = setOf("a2")).map { it.id },
        )
        assertEquals(
            emptyList<String>(),
            filterReleases(releases, all.copy(starredOnly = true), today, utc, starredIds = emptySet()).map { it.id },
        )
        assertEquals(
            listOf("month", "future"),
            filterReleases(releases, all, today, utc, oneArtist = "a2").map { it.id },
        )
    }

    @Test fun sortsAndGroupsNewestIntoWeekMonthEarlier() {
        val releases = listOf(
            card("week", artistName = "beta", title = "Zeta", releaseDate = "2026-10-18"),
            card("month", artistName = "Alpha", title = "Alpha", releaseDate = "2026-09-30"),
            card("earlier", artistName = "Gamma", title = "Mid", releaseDate = "2026-08-01"),
            card("future", artistName = "Alpha", title = "Beta", releaseDate = "2026-10-22"),
        )
        assertEquals(
            listOf("future", "week", "month", "earlier"),
            sortReleases(releases, ReleaseOrder.NEWEST, today, utc).map { it.id },
        )
        assertEquals(
            listOf("future", "month", "week", "earlier"),
            sortReleases(releases, ReleaseOrder.ARTIST, today, utc).map { it.id },
        )
        assertEquals(
            listOf("month", "future", "earlier", "week"),
            sortReleases(releases, ReleaseOrder.TITLE, today, utc).map { it.id },
        )

        // Group boundaries: 7 days still this week, 8 this month, 30 this month, 31 earlier.
        assertEquals(ReleaseGroup.WEEK, releaseGroupFor(-2))
        assertEquals(ReleaseGroup.WEEK, releaseGroupFor(7))
        assertEquals(ReleaseGroup.MONTH, releaseGroupFor(8))
        assertEquals(ReleaseGroup.MONTH, releaseGroupFor(30))
        assertEquals(ReleaseGroup.EARLIER, releaseGroupFor(31))

        val sorted = sortReleases(releases, ReleaseOrder.NEWEST, today, utc)
        val groups = groupReleasesNewest(sorted, today, utc)
        assertEquals(listOf("week", "month", "earlier"), groups.map { it.key })
        assertEquals(listOf("future", "week"), groups[0].cards.map { it.id })
        assertEquals(listOf("month"), groups[1].cards.map { it.id })
        assertEquals(listOf("earlier"), groups[2].cards.map { it.id })
        assertEquals(R.string.this_week, groups[0].titleId)
        assertEquals(R.string.this_month, groups[1].titleId)
        assertEquals(R.string.earlier, groups[2].titleId)

        // Empty groups are left out.
        val onlyWeek = groupReleasesNewest(sortReleases(listOf(releases[0]), ReleaseOrder.NEWEST, today, utc), today, utc)
        assertEquals(listOf("week"), onlyWeek.map { it.key })
    }

    @Test fun artistsToPickLeadsWithMostPlayedThenNames() {
        val releases = listOf(
            card("1", artistId = "a1", artistName = "Zed", releaseDate = "2026-10-18"),
            card("2", artistId = "a2", artistName = "Amy", releaseDate = "2026-10-17"),
            card("3", artistId = "a3", artistName = "Mia", releaseDate = "2026-10-16"),
            card("4", artistId = "a1", artistName = "Zed", releaseDate = "2026-10-15"),
        )
        assertEquals(
            listOf("a2" to "Amy", "a3" to "Mia", "a1" to "Zed"),
            artistsToPick(releases, mostPlayed = emptyList()),
        )
        assertEquals(
            listOf("a3" to "Mia", "a2" to "Amy", "a1" to "Zed"),
            artistsToPick(releases, mostPlayed = listOf("a3")),
        )
        assertEquals(listOf("a3" to "Mia"), artistsToPick(releases, mostPlayed = listOf("a3"), max = 1))
    }

    @Test fun prefsRoundTripAndLibraryOrderAdapterUsesPhoneKeys() {
        val prefs = InMemoryReleasePrefs()
        assertEquals(ReleaseFilters(), prefs.readReleaseFilters())

        prefs.writeWithin(ReleaseWithin.MONTH)
        prefs.writeKind(ReleaseKind.ALBUMS)
        prefs.writeOrder(ReleaseOrder.TITLE)
        prefs.writeHideSaved(true)
        prefs.writeStarredOnly(true)
        assertEquals("MONTH", prefs.sortOf(ReleaseFilterKeys.WITHIN))
        assertEquals("ALBUMS", prefs.sortOf(ReleaseFilterKeys.KIND))
        assertEquals("TITLE", prefs.sortOf(ReleaseFilterKeys.ORDER))
        assertEquals("on", prefs.sortOf(ReleaseFilterKeys.HIDE_SAVED))
        assertEquals("on", prefs.sortOf(ReleaseFilterKeys.STARRED_ONLY))
        assertEquals(
            ReleaseFilters(ReleaseWithin.MONTH, ReleaseKind.ALBUMS, ReleaseOrder.TITLE, hideSaved = true, starredOnly = true),
            prefs.readReleaseFilters(),
        )

        prefs.writeHideSaved(false)
        prefs.writeStarredOnly(false)
        assertEquals(null, prefs.sortOf(ReleaseFilterKeys.HIDE_SAVED))
        assertEquals(null, prefs.sortOf(ReleaseFilterKeys.STARRED_ONLY))
        assertEquals(false, prefs.readReleaseFilters().hideSaved)

        val order = LibraryOrder.inMemory()
        val adapter = LibraryOrderReleasePrefs(order)
        adapter.writeWithin(ReleaseWithin.WEEK)
        adapter.writeKind(ReleaseKind.SINGLES)
        adapter.writeOrder(ReleaseOrder.ARTIST)
        adapter.writeHideSaved(true)
        adapter.writeStarredOnly(true)
        assertEquals("WEEK", order.sortOf("releases:within"))
        assertEquals("SINGLES", order.sortOf("releases:kind"))
        assertEquals("ARTIST", order.sortOf("releases:order"))
        assertEquals("on", order.sortOf("releases:hide_saved"))
        assertEquals("on", order.sortOf("releases:starred_only"))
        assertEquals(
            ReleaseFilters(ReleaseWithin.WEEK, ReleaseKind.SINGLES, ReleaseOrder.ARTIST, true, true),
            adapter.readReleaseFilters(),
        )
    }

    // ------------------------------------------------------------------ Compose page

    private fun cardsForUi() = listOf(
        card("r1", artistId = "a1", artistName = "Beta", title = "Week Album", kind = "Album", releaseDate = "2026-10-18"),
        card("r2", artistId = "a2", artistName = "Alpha", title = "Month Single", kind = "Single", releaseDate = "2026-09-30"),
        card("r3", artistId = "a3", artistName = "Gamma", title = "Old EP", kind = "EP", releaseDate = "2026-08-01"),
    )

    @Test fun filtersSortGroupsAndRowActions() {
        Strings.withLanguage("en") {
            val prefs = InMemoryReleasePrefs()
            var opened: ReleaseCard? = null
            var backs = 0
            rule.setContent {
                PrismDesktopTheme {
                    NewReleasesScreen(
                        releases = cardsForUi(),
                        running = false,
                        starredIds = setOf("a1"),
                        savedIds = setOf("r2"),
                        prefs = prefs,
                        mostPlayedArtistIds = listOf("a3"),
                        onOpenAlbum = { opened = it },
                        onBack = { backs++ },
                        today = today,
                    )
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag(NewReleasesTags.SCREEN).assertIsDisplayed()
            rule.onNodeWithTag(NewReleasesTags.row("r1")).assertIsDisplayed()
            rule.onNodeWithTag(NewReleasesTags.row("r2")).assertIsDisplayed()
            rule.onNodeWithTag(NewReleasesTags.row("r3")).assertIsDisplayed()
            assertTrue(exists(NewReleasesTags.group("week")))
            assertTrue(exists(NewReleasesTags.group("month")))
            assertTrue(exists(NewReleasesTags.group("earlier")))

            rule.onNodeWithTag(NewReleasesTags.row("r1")).performClick()
            assertEquals("r1", opened?.id)
            rule.onNodeWithTag(NewReleasesTags.BACK).performClick()
            assertEquals(1, backs)

            // Time filter persists and hides older rows.
            rule.onNodeWithTag(NewReleasesTags.within(ReleaseWithin.WEEK)).performClick()
            rule.waitUntil(5_000) { prefs.sortOf(ReleaseFilterKeys.WITHIN) == "WEEK" }
            rule.waitUntil(5_000) { !exists(NewReleasesTags.row("r2")) && !exists(NewReleasesTags.row("r3")) }
            assertTrue(exists(NewReleasesTags.row("r1")))

            rule.onNodeWithTag(NewReleasesTags.within(ReleaseWithin.MONTH)).performClick()
            rule.waitUntil(5_000) { prefs.sortOf(ReleaseFilterKeys.WITHIN) == "MONTH" }
            rule.waitUntil(5_000) { exists(NewReleasesTags.row("r2")) }
            assertTrue(!exists(NewReleasesTags.row("r3")))

            // Kind filter.
            rule.onNodeWithTag(NewReleasesTags.kind(ReleaseKind.ALBUMS)).performClick()
            rule.waitUntil(5_000) { prefs.sortOf(ReleaseFilterKeys.KIND) == "ALBUMS" }
            rule.waitUntil(5_000) { !exists(NewReleasesTags.row("r2")) }
            assertTrue(exists(NewReleasesTags.row("r1")))
            rule.onNodeWithTag(NewReleasesTags.kind(ReleaseKind.ALL)).performClick()
            rule.waitUntil(5_000) { exists(NewReleasesTags.row("r2")) }

            // Hide saved (r2 is in savedIds).
            rule.onNodeWithTag(NewReleasesTags.HIDE_SAVED).performClick()
            rule.waitUntil(5_000) { prefs.sortOf(ReleaseFilterKeys.HIDE_SAVED) != null }
            rule.waitUntil(5_000) { !exists(NewReleasesTags.row("r2")) }
            rule.onNodeWithTag(NewReleasesTags.HIDE_SAVED).performClick()
            rule.waitUntil(5_000) { exists(NewReleasesTags.row("r2")) }

            // Starred artists only (a1 -> r1).
            rule.onNodeWithTag(NewReleasesTags.STARRED_ONLY).performClick()
            rule.waitUntil(5_000) { prefs.sortOf(ReleaseFilterKeys.STARRED_ONLY) != null }
            rule.waitUntil(5_000) { !exists(NewReleasesTags.row("r2")) && exists(NewReleasesTags.row("r1")) }
            rule.onNodeWithTag(NewReleasesTags.STARRED_ONLY).performClick()
            rule.waitUntil(5_000) { exists(NewReleasesTags.row("r2")) }

            // One artist at a time and back to every artist.
            rule.onNodeWithTag(NewReleasesTags.artist("a2")).performClick()
            rule.waitUntil(5_000) { !exists(NewReleasesTags.row("r1")) && exists(NewReleasesTags.row("r2")) }
            rule.onNodeWithTag(NewReleasesTags.ARTIST_ALL).performClick()
            rule.waitUntil(5_000) { exists(NewReleasesTags.row("r1")) }

            // Flat sorts drop the week/month/earlier headings and persist.
            rule.onNodeWithTag(NewReleasesTags.order(ReleaseOrder.TITLE)).performClick()
            rule.waitUntil(5_000) { prefs.sortOf(ReleaseFilterKeys.ORDER) == "TITLE" }
            rule.waitUntil(5_000) { !exists(NewReleasesTags.group("week")) }
            rule.onNodeWithTag(NewReleasesTags.order(ReleaseOrder.ARTIST)).performClick()
            rule.waitUntil(5_000) { prefs.sortOf(ReleaseFilterKeys.ORDER) == "ARTIST" }
            rule.waitUntil(5_000) { !exists(NewReleasesTags.group("week")) }
        }
    }

    @Test fun runningShowsSpinnerAndDisablesRefresh() {
        Strings.withLanguage("en") {
            var refreshes = 0
            rule.setContent {
                PrismDesktopTheme {
                    NewReleasesScreen(
                        releases = cardsForUi(),
                        running = true,
                        onRefresh = { refreshes++ },
                        today = today,
                    )
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag(NewReleasesTags.RUNNING).assertIsDisplayed()
            rule.onNodeWithTag(NewReleasesTags.SPINNER).assertIsDisplayed()
            rule.onNodeWithTag(NewReleasesTags.REFRESH).assertIsDisplayed()
            assertEquals(0, refreshes)
        }
    }

    @Test fun emptyAndStarredWithoutFavoritesMessages() {
        Strings.withLanguage("en") {
            val emptyPrefs = InMemoryReleasePrefs()
            rule.setContent {
                PrismDesktopTheme {
                    NewReleasesScreen(releases = emptyList(), prefs = emptyPrefs, today = today)
                }
            }
            rule.waitForIdle()
            assertTrue(exists(NewReleasesTags.EMPTY))
            assertTrue(!exists(NewReleasesTags.FILTERED_EMPTY))
            assertTrue(!exists(NewReleasesTags.NO_FAVORITES))
        }
    }

    @Test fun starredOnlyWithoutStarredArtistsShowsGuidanceAndFilteredEmpty() {
        Strings.withLanguage("en") {
            val prefs = InMemoryReleasePrefs().apply { writeStarredOnly(true) }
            rule.setContent {
                PrismDesktopTheme {
                    NewReleasesScreen(
                        releases = cardsForUi(),
                        starredIds = emptySet(),
                        prefs = prefs,
                        today = today,
                    )
                }
            }
            rule.waitForIdle()
            assertTrue(exists(NewReleasesTags.NO_FAVORITES))
            assertTrue(exists(NewReleasesTags.FILTERED_EMPTY))
            assertTrue(!exists(NewReleasesTags.row("r1")))
        }
    }
}
