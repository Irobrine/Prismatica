package desktop.foryou

import com.prism.music.data.db.ReleaseEntity
import com.prism.music.data.foryou.Mix
import com.prism.music.data.seasonal.HolidayMixes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * What Home's newer sections need beyond YouTube's shelves and this computer's plays: the holiday mixes ([holidays])
 * and "New from your artists" ([newReleases]). Either may be missing (tests, a run without a data folder): its section
 * then shows nothing, as an empty section does on the phone.
 */
class HomeExtras(
    val holidays: HolidayMixesStore? = null,
    val newReleases: NewReleases? = null,
    private val scope: CoroutineScope? = null,
    /** Release Radar's database-backed store: preferred for Home once it has rows. */
    val radar: ReleaseRadar? = null,
) {
    /** Legacy New releases to show (none without a [newReleases]). */
    val releases: StateFlow<List<NewReleases.Release>> = newReleases?.fresh ?: MutableStateFlow(emptyList())

    /** Release Radar rows for Home (empty without [radar] or before its first read). */
    val radarReleases: StateFlow<List<ReleaseEntity>> = radar?.freshReleases ?: MutableStateFlow(emptyList())

    /** Home came into view with New from your artists on it: a look round when one is due, in the background. */
    fun lookForReleases(artists: suspend () -> List<NewReleases.Artist>) {
        val s = scope ?: return
        val r = radar
        if (r != null) {
            if (!r.due()) return
            s.launch(Dispatchers.Default) {
                runCatching { r.refresh(minHours = 12) }.onFailure { System.err.println("new releases: $it") }
                runCatching { r.reload() }.onFailure { System.err.println("new releases: $it") }
            }
            return
        }
        val legacy = newReleases ?: return
        if (!legacy.due()) return
        s.launch(Dispatchers.Default) { runCatching { legacy.refresh(artists()) }.onFailure { System.err.println("new releases: $it") } }
    }

    companion object { val None = HomeExtras() }
}

/** Made for you's mixes, with Prism's holiday mixes by their ids too (their pages are mix pages, as on the phone). */
fun ForYouHome.withHolidays(holidays: HolidayMixesStore?): ForYouHome = if (holidays == null) this else object : ForYouHome by this {
    override suspend fun mix(id: String): Mix? = if (HolidayMixes.isId(id)) holidays.mix(id) else this@withHolidays.mix(id)
}
