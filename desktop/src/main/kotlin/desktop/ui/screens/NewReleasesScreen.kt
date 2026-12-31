package desktop.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.localDates
import com.prism.music.tr
import com.prism.music.ui.theme.PrismIcons
import desktop.data.LibraryOrder
import desktop.ui.components.CoverArt
import desktop.ui.components.SecondaryActionButton
import desktop.ui.library.LibraryChip
import desktop.ui.shared.LocalLibraryOrder
import desktop.ui.theme.PrismDesktopTheme
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * A release as the New releases page shows it: self-contained, so the screen doesn't depend on the Release Radar
 * store's model. [releaseDate] is an ISO local date ("2026-10-16") when known; without it the day Prism first saw the
 * release ([firstSeenAt], epoch ms) stands in for age, date text and grouping.
 */
data class ReleaseCard(
    val id: String,
    val artistId: String,
    val artistName: String,
    val title: String,
    val kind: String,
    val releaseDate: String? = null,
    val thumbnail: String? = null,
    val playlistId: String? = null,
    val firstSeenAt: Long,
)

/** Keys the New releases page's filters are kept under (the phone's `releases:*` sort keys). */
object ReleaseFilterKeys {
    const val WITHIN = "releases:within"
    const val KIND = "releases:kind"
    const val ORDER = "releases:order"
    const val HIDE_SAVED = "releases:hide_saved"
    const val STARRED_ONLY = "releases:starred_only"
}

/**
 * Where the New releases page's filters are kept. The default is in memory; [LibraryOrderReleasePrefs] writes the
 * phone's `releases:within` / `releases:kind` / `releases:order` / `releases:hide_saved` / `releases:starred_only`
 * sort keys through [LibraryOrder].
 */
interface ReleasePrefs {
    fun sortOf(list: String): String?
    fun setSort(list: String, name: String?)
}

/** In-memory [ReleasePrefs] for tests and a run without a data folder. */
class InMemoryReleasePrefs : ReleasePrefs {
    private val values = HashMap<String, String>()
    override fun sortOf(list: String): String? = values[list]
    override fun setSort(list: String, name: String?) {
        if (name == null) values.remove(list) else values[list] = name
    }
}

/** Adapter to the Library's order/preferences store ([LibraryOrder.sortOf] / [LibraryOrder.setSort]). */
class LibraryOrderReleasePrefs(private val order: LibraryOrder) : ReleasePrefs {
    override fun sortOf(list: String): String? = order.sortOf(list)
    override fun setSort(list: String, name: String?) = order.setSort(list, name)
}

@Composable
fun rememberReleasePrefs(prefs: ReleasePrefs?): ReleasePrefs {
    val order = LocalLibraryOrder.current
    return prefs ?: remember(order) { order?.let(::LibraryOrderReleasePrefs) ?: InMemoryReleasePrefs() }
}

enum class ReleaseWithin(val labelId: Int, val days: Long) {
    WEEK(R.string.this_week, 7),
    MONTH(R.string.this_month, 30),
    QUARTER(R.string.t_3_months, 90);

    val label: String get() = tr(labelId)
}

enum class ReleaseKind(val labelId: Int) {
    ALL(R.string.all),
    ALBUMS(R.string.albums),
    SINGLES(R.string.singles_eps);

    val label: String get() = tr(labelId)

    /** Albums take only "Album"; singles & EPs take everything else ("Single", "EP"). */
    fun accepts(kind: String): Boolean = this == ALL || (this == ALBUMS) == (kind == "Album")
}

enum class ReleaseOrder(val labelId: Int) {
    NEWEST(R.string.newest),
    ARTIST(R.string.artist),
    TITLE(R.string.title);

    val label: String get() = tr(labelId)
}

/** All five New releases filters at once. */
data class ReleaseFilters(
    val within: ReleaseWithin = ReleaseWithin.QUARTER,
    val kind: ReleaseKind = ReleaseKind.ALL,
    val order: ReleaseOrder = ReleaseOrder.NEWEST,
    val hideSaved: Boolean = false,
    val starredOnly: Boolean = false,
)

fun ReleasePrefs.readReleaseFilters(): ReleaseFilters = ReleaseFilters(
    within = ReleaseWithin.entries.firstOrNull { it.name == sortOf(ReleaseFilterKeys.WITHIN) } ?: ReleaseWithin.QUARTER,
    kind = ReleaseKind.entries.firstOrNull { it.name == sortOf(ReleaseFilterKeys.KIND) } ?: ReleaseKind.ALL,
    order = ReleaseOrder.entries.firstOrNull { it.name == sortOf(ReleaseFilterKeys.ORDER) } ?: ReleaseOrder.NEWEST,
    hideSaved = sortOf(ReleaseFilterKeys.HIDE_SAVED) != null,
    starredOnly = sortOf(ReleaseFilterKeys.STARRED_ONLY) != null,
)

fun ReleasePrefs.writeWithin(value: ReleaseWithin) = setSort(ReleaseFilterKeys.WITHIN, value.name)

fun ReleasePrefs.writeKind(value: ReleaseKind) = setSort(ReleaseFilterKeys.KIND, value.name)

fun ReleasePrefs.writeOrder(value: ReleaseOrder) = setSort(ReleaseFilterKeys.ORDER, value.name)

fun ReleasePrefs.writeHideSaved(on: Boolean) = setSort(ReleaseFilterKeys.HIDE_SAVED, if (on) "on" else null)

fun ReleasePrefs.writeStarredOnly(on: Boolean) = setSort(ReleaseFilterKeys.STARRED_ONLY, if (on) "on" else null)

/** The release's date: its [ReleaseCard.releaseDate] when it parses, else the day [ReleaseCard.firstSeenAt] fell on. */
fun releaseLocalDate(card: ReleaseCard, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
    card.releaseDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        ?: Instant.ofEpochMilli(card.firstSeenAt).atZone(zone).toLocalDate()

/** Days from the release (or first sight) to [today]; negative for a release dated ahead. */
fun releaseAgeDays(card: ReleaseCard, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long =
    ChronoUnit.DAYS.between(releaseLocalDate(card, zone), today)

/** Out date, Today, Yesterday, the weekday this week, else the month and day (the phone's ReleaseEntity.dateText). */
fun releaseDateText(card: ReleaseCard, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): String {
    val date = releaseLocalDate(card, zone)
    val days = ChronoUnit.DAYS.between(date, today)
    return when {
        days < 0 -> tr(R.string.out, date.format(localDates("MMMEd")))
        days == 0L -> tr(R.string.today)
        days == 1L -> tr(R.string.yesterday)
        days < 7 -> date.format(DateTimeFormatter.ofPattern("EEEE", Locale.getDefault()))
        else -> date.format(localDates("MMMd"))
    }
}

/** Releases matching [filters] (and optionally one artist). Saved ids hold both album ids and playlist ids. */
fun filterReleases(
    releases: List<ReleaseCard>,
    filters: ReleaseFilters,
    today: LocalDate,
    zone: ZoneId = ZoneId.systemDefault(),
    savedIds: Set<String> = emptySet(),
    starredIds: Set<String> = emptySet(),
    oneArtist: String? = null,
): List<ReleaseCard> = releases
    .filter { releaseAgeDays(it, today, zone) <= filters.within.days }
    .filter { filters.kind.accepts(it.kind) }
    .filter { !filters.hideSaved || (it.id !in savedIds && (it.playlistId == null || it.playlistId !in savedIds)) }
    .filter { !filters.starredOnly || it.artistId in starredIds }
    .filter { oneArtist == null || it.artistId == oneArtist }

/** Newest first, or flat by artist then age, or by title (the phone's three orders). */
fun sortReleases(
    releases: List<ReleaseCard>,
    order: ReleaseOrder,
    today: LocalDate,
    zone: ZoneId = ZoneId.systemDefault(),
): List<ReleaseCard> = when (order) {
    ReleaseOrder.NEWEST -> releases.sortedWith(
        compareBy<ReleaseCard> { releaseAgeDays(it, today, zone) }
            .thenByDescending { it.firstSeenAt }
            .thenBy { it.title.lowercase() },
    )
    ReleaseOrder.ARTIST -> releases.sortedWith(
        compareBy<ReleaseCard> { it.artistName.lowercase() }
            .thenBy { releaseAgeDays(it, today, zone) }
            .thenBy { it.title.lowercase() },
    )
    ReleaseOrder.TITLE -> releases.sortedWith(
        compareBy<ReleaseCard> { it.title.lowercase() }
            .thenBy { it.artistName.lowercase() },
    )
}

/** The New releases page's three newest-first groups. */
enum class ReleaseGroup(val key: String, val titleId: Int, val ageRange: LongRange) {
    WEEK("week", R.string.this_week, Long.MIN_VALUE..7L),
    MONTH("month", R.string.this_month, 8L..30L),
    EARLIER("earlier", R.string.earlier, 31L..Long.MAX_VALUE);

    val title: String get() = tr(titleId)
}

fun releaseGroupFor(ageDays: Long): ReleaseGroup = ReleaseGroup.entries.first { ageDays in it.ageRange }

/** One group of the newest-first list. */
data class ReleaseSection(val key: String, val titleId: Int, val cards: List<ReleaseCard>)

/** Splits an already newest-first list into week, month and earlier, leaving out empty groups. */
fun groupReleasesNewest(
    sorted: List<ReleaseCard>,
    today: LocalDate,
    zone: ZoneId = ZoneId.systemDefault(),
): List<ReleaseSection> = ReleaseGroup.entries.mapNotNull { group ->
    val cards = sorted.filter { releaseGroupFor(releaseAgeDays(it, today, zone)) == group }
    if (cards.isEmpty()) null else ReleaseSection(group.key, group.titleId, cards)
}

/** One-artist chips: the artists with releases, those played most ([mostPlayed], ids) first, up to [max]. */
fun artistsToPick(releases: List<ReleaseCard>, mostPlayed: List<String> = emptyList(), max: Int = 12): List<Pair<String, String>> {
    val rank = mostPlayed.withIndex().associate { (i, id) -> id to i }
    return releases.distinctBy { it.artistId }
        .sortedWith(compareBy<ReleaseCard> { rank[it.artistId] ?: Int.MAX_VALUE }.thenBy { it.artistName.lowercase() })
        .take(max)
        .map { it.artistId to it.artistName }
}

/** Test tags for the desktop New releases page. */
object NewReleasesTags {
    const val SCREEN = "new_releases"
    const val BACK = "new_releases_back"
    const val REFRESH = "new_releases_refresh"
    const val RUNNING = "new_releases_running"
    const val SPINNER = "new_releases_spinner"
    const val FILTERS = "new_releases_filters"
    const val LIST = "new_releases_list"
    const val HIDE_SAVED = "new_releases_hide_saved"
    const val STARRED_ONLY = "new_releases_starred_only"
    const val ARTIST_ALL = "new_releases_artist_all"
    const val NO_FAVORITES = "new_releases_no_favorites"
    const val FILTERED_EMPTY = "new_releases_filtered_empty"
    const val EMPTY = "new_releases_empty"

    fun within(value: ReleaseWithin) = "new_releases_within_${value.name.lowercase()}"
    fun kind(value: ReleaseKind) = "new_releases_kind_${value.name.lowercase()}"
    fun order(value: ReleaseOrder) = "new_releases_order_${value.name.lowercase()}"
    fun artist(id: String) = "new_releases_artist_$id"
    fun group(key: String) = "new_releases_group_$key"
    fun row(id: String) = "new_releases_row_$id"
}

/**
 * Release Radar's desk page (the phone's NewReleasesScreen): new albums, singles and EPs from the listener's artists,
 * by week/month/earlier or flat by artist/title, with time, kind, saved-library, starred-artist and one-artist filters
 * kept through [ReleasePrefs]. Self-contained over [ReleaseCard]; [onRefresh] starts the look round and [running] shows
 * it. [savedIds] holds both album and playlist ids already in the library; [starredIds] are the listener's starred
 * artists; [mostPlayedArtistIds] leads the one-artist chips (most played lately first).
 */
@Composable
fun NewReleasesScreen(
    releases: List<ReleaseCard> = emptyList(),
    running: Boolean = false,
    starredIds: Set<String> = emptySet(),
    savedIds: Set<String> = emptySet(),
    prefs: ReleasePrefs? = null,
    mostPlayedArtistIds: List<String> = emptyList(),
    onRefresh: () -> Unit = {},
    onOpenAlbum: (ReleaseCard) -> Unit = {},
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    today: LocalDate? = null,
) {
    val colors = PrismDesktopTheme.colors
    val filterPrefs = rememberReleasePrefs(prefs)
    val initial = remember(filterPrefs) { filterPrefs.readReleaseFilters() }
    var within by remember(filterPrefs) { mutableStateOf(initial.within) }
    var kind by remember(filterPrefs) { mutableStateOf(initial.kind) }
    var order by remember(filterPrefs) { mutableStateOf(initial.order) }
    var hideSaved by remember(filterPrefs) { mutableStateOf(initial.hideSaved) }
    var starredOnly by remember(filterPrefs) { mutableStateOf(initial.starredOnly) }
    var oneArtist by remember { mutableStateOf<String?>(null) }

    val rememberedToday = remember { LocalDate.now() }
    val day = today ?: rememberedToday
    val zone = remember { ZoneId.systemDefault() }
    val currentFilters = remember(within, kind, order, hideSaved, starredOnly) {
        ReleaseFilters(within, kind, order, hideSaved, starredOnly)
    }

    val filtered = remember(releases, currentFilters, day, savedIds, starredIds) {
        filterReleases(releases, currentFilters, day, zone, savedIds, starredIds, oneArtist = null)
    }
    val visible = remember(filtered, oneArtist) {
        if (oneArtist == null) filtered else filtered.filter { it.artistId == oneArtist }
    }
    val artists = remember(filtered, mostPlayedArtistIds) { artistsToPick(filtered, mostPlayedArtistIds) }
    val sorted = remember(visible, order, day) { sortReleases(visible, order, day, zone) }
    val sections = remember(sorted, order, day) {
        if (order == ReleaseOrder.NEWEST) groupReleasesNewest(sorted, day, zone) else emptyList()
    }

    Column(modifier.fillMaxSize().testTag(NewReleasesTags.SCREEN)) {
        Row(
            Modifier.fillMaxWidth().padding(
                start = if (onBack != null) 24.dp else 24.dp,
                end = 24.dp,
                top = 16.dp,
                bottom = 8.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag(NewReleasesTags.BACK),
                ) {
                    Icon(PrismIcons.ArrowBack, tr(R.string.back), Modifier.size(20.dp))
                }
                Spacer(Modifier.width(4.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    tr(R.string.section_new_from_your_artists),
                    style = MaterialTheme.typography.headlineSmall,
                    color = colors.material.onSurface,
                )
                Text(
                    tr(R.string.new_albums_singles_and_eps_from),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.material.onSurfaceVariant,
                )
            }
            SecondaryActionButton(
                label = tr(R.string.look_now),
                icon = PrismIcons.Refresh,
                onClick = onRefresh,
                tag = NewReleasesTags.REFRESH,
                enabled = !running,
            )
        }

        if (running) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)
                    .testTag(NewReleasesTags.RUNNING),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    Modifier.size(18.dp).testTag(NewReleasesTags.SPINNER),
                    strokeWidth = 2.dp,
                    color = colors.material.primary,
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    tr(R.string.looking_round_your_artists),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.material.onSurfaceVariant,
                )
            }
        }

        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp).testTag(NewReleasesTags.FILTERS),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ReleaseWithin.entries.forEach { value ->
                    LibraryChip(
                        label = value.label,
                        active = within == value,
                        onClick = { within = value; filterPrefs.writeWithin(value) },
                        tag = NewReleasesTags.within(value),
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ReleaseKind.entries.forEach { value ->
                    LibraryChip(
                        label = value.label,
                        active = kind == value,
                        onClick = { kind = value; filterPrefs.writeKind(value) },
                        tag = NewReleasesTags.kind(value),
                    )
                }
                LibraryChip(
                    label = tr(R.string.not_in_my_library),
                    active = hideSaved,
                    onClick = {
                        val next = !hideSaved
                        hideSaved = next
                        filterPrefs.writeHideSaved(next)
                    },
                    tag = NewReleasesTags.HIDE_SAVED,
                    icon = if (hideSaved) PrismIcons.Check else null,
                )
                LibraryChip(
                    label = tr(R.string.favorite_artists_only),
                    active = starredOnly,
                    onClick = {
                        val next = !starredOnly
                        starredOnly = next
                        oneArtist = null
                        filterPrefs.writeStarredOnly(next)
                    },
                    tag = NewReleasesTags.STARRED_ONLY,
                    icon = if (starredOnly) PrismIcons.Check else PrismIcons.named("Star"),
                )
            }
            if (artists.size > 1) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LibraryChip(
                        label = tr(R.string.every_artist),
                        active = oneArtist == null,
                        onClick = { oneArtist = null },
                        tag = NewReleasesTags.ARTIST_ALL,
                    )
                    artists.forEach { (id, name) ->
                        LibraryChip(
                            label = name,
                            active = oneArtist == id,
                            onClick = { oneArtist = if (oneArtist == id) null else id },
                            tag = NewReleasesTags.artist(id),
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    tr(R.string.sort_by),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.material.onSurfaceVariant,
                )
                ReleaseOrder.entries.forEach { value ->
                    LibraryChip(
                        label = value.label,
                        active = order == value,
                        onClick = { order = value; filterPrefs.writeOrder(value) },
                        tag = NewReleasesTags.order(value),
                    )
                }
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().testTag(NewReleasesTags.LIST),
            contentPadding = PaddingValues(bottom = 32.dp),
        ) {
            if (starredOnly && starredIds.isEmpty()) {
                item(key = "msg_no_favorites") {
                    ReleaseMessage(tr(R.string.no_favorite_artists_yet), NewReleasesTags.NO_FAVORITES)
                }
            }
            if (releases.isNotEmpty() && visible.isEmpty()) {
                item(key = "msg_filtered_empty") {
                    ReleaseMessage(tr(R.string.nothing_matches_these_filters_try_a), NewReleasesTags.FILTERED_EMPTY)
                }
            }
            if (releases.isEmpty() && !running) {
                item(key = "msg_empty") {
                    ReleaseMessage(tr(R.string.nothing_new_from_your_artists_in_all), NewReleasesTags.EMPTY)
                }
            }
            if (order == ReleaseOrder.NEWEST) {
                sections.forEach { section ->
                    item(key = "group_${section.key}") {
                        Text(
                            tr(section.titleId),
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.material.onSurface,
                            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 6.dp)
                                .testTag(NewReleasesTags.group(section.key)),
                        )
                    }
                    items(section.cards, key = { "release_${it.id}" }) { card ->
                        ReleaseRow(card, day, zone, onOpenAlbum)
                    }
                }
            } else {
                items(sorted, key = { "release_${it.id}" }) { card ->
                    ReleaseRow(card, day, zone, onOpenAlbum)
                }
            }
        }
    }
}

@Composable
private fun ReleaseMessage(text: String, tag: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = PrismDesktopTheme.colors.material.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp).testTag(tag),
    )
}

@Composable
private fun ReleaseRow(
    card: ReleaseCard,
    today: LocalDate,
    zone: ZoneId,
    onOpenAlbum: (ReleaseCard) -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Row(
        Modifier.fillMaxWidth().clickable { onOpenAlbum(card) }
            .padding(horizontal = 24.dp, vertical = 8.dp)
            .testTag(NewReleasesTags.row(card.id)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverArt(
            thumbnail = card.thumbnail,
            seedKey = card.id.ifBlank { card.title },
            shape = shapes.smallArt,
            modifier = Modifier.size(60.dp),
            contentDescription = card.title,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                card.title,
                style = MaterialTheme.typography.titleMedium,
                color = colors.material.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${card.kind} · ${card.artistName}",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.material.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        Text(
            releaseDateText(card, today, zone),
            style = MaterialTheme.typography.labelMedium,
            color = colors.material.onSurfaceVariant,
            maxLines = 1,
        )
    }
}
