package desktop.replay

import android.content.FilePrefs
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.MilestoneWatch
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import desktop.data.DesktopDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File

/**
 * The data folder as the shared code's Context: its SharedPreferences are files under `<data>/prefs` (`<name>.json`),
 * the desktop's preference folder (the phone's `shared_prefs`), kept across runs.
 */
private class FileContext(dir: File) : android.content.Context(dir) {
    private val prefs = java.util.concurrent.ConcurrentHashMap<String, FilePrefs>()
    private val prefsDir = File(dir, "prefs").apply { mkdirs() }
    override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
        prefs.getOrPut(name) { FilePrefs(File(prefsDir, "$name.json")) }
}

/** Puts Replay together for the window (desktop.app.Main): what it counts, kept Rewinds, milestones and notices. */
object ReplaySetup {
    fun create(
        database: DesktopDatabase,
        dataDir: File,
        settings: () -> AppSettings,
        lyrics: () -> LyricsRepository,
        genresOf: suspend (List<Song>) -> Map<String, String>,
        /** Plays a list of songs from [index] (Replay's Play and Shuffle, Finish the lyric's round). */
        play: (songs: List<Song>, index: Int, shuffle: Boolean) -> Unit,
        notices: ReplayNotices,
        scope: CoroutineScope,
        /** The imported sources counted besides this computer's plays ("Count history from"). */
        counted: () -> Set<com.prism.music.data.imports.ImportSource> = { emptySet() },
        /** The story's own sound and main-player pause/resume hooks; null keeps the story silent. */
        storyAudio: desktop.replay.ui.StoryAudioFactory? = null,
    ): Replay {
        val stats = DatabaseReplay(database, counted)
        val container = AppContainer(
            lyrics = lyrics,
            imports = AppContainer.Imports { stats },
            app = FileContext(dataDir),
            scope = scope,
        ).also { c -> c.player.queuePlayer = { songs, i, _, shuffle -> play(songs, i, shuffle) } }
        // Milestones moved from the data folder's root into prefs/ (the phone's shared_prefs/milestones.xml): an older
        // computer's file is carried over once.
        val prefsDir = File(dataDir, "prefs")
        val milestonesFile = File(prefsDir, "milestones.json")
        val legacyMilestones = File(dataDir, "milestones.json")
        if (!milestonesFile.isFile && legacyMilestones.isFile) {
            prefsDir.mkdirs()
            if (!legacyMilestones.renameTo(milestonesFile)) {
                runCatching { legacyMilestones.copyTo(milestonesFile, overwrite = true); legacyMilestones.delete() }
            }
        }
        val milestones = MilestoneWatch(
            stats = { stats },
            prefsOf = { FilePrefs(milestonesFile) },
            on = { settings().behavior.milestoneNotify },
            notify = { text -> notices.post(tr(R.string.ms_new), text, ReplayLinks.REPLAY) },
            scope = scope,
        )
        val replay = Replay(stats, container, File(dataDir, "rewind"), genresOf, milestones, storyAudio = storyAudio)
        val clock = ReplayNoticeClock(replay, settings, notices, FilePrefs(File(dataDir, "replay_notices.json")))
        clock.start(scope)
        // Each play saved (the newest play changes) is the milestone notice's moment to look.
        scope.launch(Dispatchers.IO) {
            database.live { it.plays().historyFlow(1, 0) }.distinctUntilChanged { a, b -> a.firstOrNull()?.eventId == b.firstOrNull()?.eventId }
                .drop(1).collect { clock.onPlaySaved() }
        }
        return replay
    }
}
