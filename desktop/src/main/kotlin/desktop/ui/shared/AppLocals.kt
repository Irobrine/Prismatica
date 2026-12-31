package desktop.ui.shared

import androidx.compose.runtime.staticCompositionLocalOf
import com.prism.music.data.prefs.SettingsRepository
import desktop.data.HistoryData
import desktop.data.LibraryOrder

/**
 * App-wide pieces the shell provides when this run has them, and screens read with a null fallback (tests and a run
 * without a data folder keep working: LibraryOrder falls back to an in-memory order, HistoryData to the ListeningData
 * plays, and settings writes are skipped).
 *
 * None of these are provided by the shell yet: wiring them in Main/PrismDesktopShell is the follow-up (see
 * the Library UI report).
 */
val LocalSettingsRepository = staticCompositionLocalOf<SettingsRepository?> { null }

/** The Library's order and view choices (`prefs/library_order.json` on the desktop). */
val LocalLibraryOrder = staticCompositionLocalOf<LibraryOrder?> { null }

/** This computer's plays for Library → History (a database-backed [HistoryData] when there is a database). */
val LocalHistory = staticCompositionLocalOf<HistoryData?> { null }
