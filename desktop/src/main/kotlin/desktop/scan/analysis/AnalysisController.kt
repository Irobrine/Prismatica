package desktop.scan.analysis

import androidx.compose.runtime.staticCompositionLocalOf
import com.prism.music.R

/**
 * The sets "Analyse now" offers (the phone's `MeasureScope`: Library, Downloaded, On this computer, Liked songs), as
 * providers Main wires to the desktop's library, downloads, local files and likes. Tests hand in simple lambdas.
 */
class AnalysisScopes(
    val library: suspend () -> List<String> = { emptyList() },
    val downloaded: suspend () -> List<String> = { emptyList() },
    val local: suspend () -> List<String> = { emptyList() },
    val liked: suspend () -> List<String> = { emptyList() },
    /** Makes sure the local music folder index is read before [local] is asked (phone's ensureScanned). */
    val ensureLocal: suspend () -> Unit = {},
)

/** A set of songs an analysis walk can run over. */
enum class AnalysisScope(val titleRes: Int) {
    LIBRARY(R.string.library),
    DOWNLOADED(R.string.downloaded),
    LOCAL(R.string.d_analysis_on_this_computer),
    LIKED(R.string.liked_songs);

    suspend fun ids(scopes: AnalysisScopes): List<String> = when (this) {
        LIBRARY -> scopes.library()
        DOWNLOADED -> scopes.downloaded()
        LOCAL -> {
            scopes.ensureLocal()
            scopes.local()
        }
        LIKED -> scopes.liked()
    }
}

/**
 * What the Scans page's sound analysis group and the daily job share: the [store], the "Analyse now" [service], the
 * tagger model ([tagger], with its download/delete state), the song sets ([scopes]), and what the page notifies after a
 * switch changes ([onSettingsChanged], e.g. to let a scheduler update). Main provides one through [LocalAnalysis];
 * without one (no database, fake player) the group says so honestly.
 */
class AnalysisController(
    val store: AnalysisStore,
    val service: AnalysisScanService,
    val tagger: AnalysisTaggerModel,
    val scopes: AnalysisScopes = AnalysisScopes(),
    val onSettingsChanged: () -> Unit = {},
    /** A song's name for the couldn't-analyse list; the id when unknown. */
    val titleOf: suspend (String) -> String = { it },
)

/** Main provides the analysis runtime here; null means sound analysis isn't available this run. */
val LocalAnalysis = staticCompositionLocalOf<AnalysisController?> { null }
