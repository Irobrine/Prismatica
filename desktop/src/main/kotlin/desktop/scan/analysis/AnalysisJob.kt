package desktop.scan.analysis

import com.prism.music.data.OfflineMode
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import desktop.data.DesktopDatabase
import desktop.services.BackgroundJobs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What one run of the daily analysis job did. */
sealed interface AnalysisJobResult {
    /** `analysis_background` is off. */
    data object Disabled : AnalysisJobResult
    /** Offline mode is on: no background analysis run (BackgroundJobs also skips jobs while offline). */
    data object Offline : AnalysisJobResult
    /** Music was playing/loading, or a manual "Analyse now" walk was running. */
    data object Busy : AnalysisJobResult
    /** Nothing was waiting for analysis. */
    data object Nothing : AnalysisJobResult
    /** [done] of [total] songs were analysed; [interrupted] when time ran out or the computer came into use. */
    data class Ran(val done: Int, val total: Int, val interrupted: Boolean) : AnalysisJobResult
}

/**
 * The desktop daily sound-analysis job (the phone's `AnalysisWorker`, run by [BackgroundJobs] while Prism is open or in
 * the tray rather than by Android WorkManager). Once a day it analyses songs kept on this computer (downloads, the
 * song cache, local files) that have no current analysis, most played and liked first, one song at a time, for at most
 * [MAX_MINUTES] minutes; the store keeps what's done, so the next run carries on.
 *
 * Desktop adaptations, documented:
 * - No charging/battery constraint: `analysis_charging` is a phone power rule (C on a computer); the job runs while
 *   Prism is open/tray, at most once a day, and stops while music is playing/loading.
 * - No WorkManager retry/backoff: work that ran out of time or was interrupted stays unanalysed in the database and is
 *   picked up at the next daily run (or by "Analyse now").
 * - Offline mode: the job skips (`BackgroundJobs.runDue` also skips all jobs); it only analyses files already on this
 *   computer (`network = false`, local/downloaded/cached candidates).
 */
class AnalysisJob(
    private val service: AnalysisScanService,
    private val analysis: AnalysisStore,
    private val settings: () -> AppSettings,
    /** Song ids to consider, in priority order (see [candidates]). */
    private val candidateIds: suspend () -> List<String>,
    private val formOf: (String) -> String = { it },
    /** The phone's playsAtOneLevel(): Normalize or Albums as they are is on. */
    private val playsAtOneLevel: () -> Boolean = { false },
    /** Whether [form] has a usable normalization figure ([SongScanner.normalizationReady]). */
    private val normalizationReady: (String) -> Boolean = { false },
    private val skipped: (String) -> Boolean = { false },
    /** Music playing or loading now. */
    private val playing: () -> Boolean = { false },
    /** Offline mode or otherwise no network for background work. */
    private val offline: () -> Boolean = { OfflineMode.active },
    private val now: () -> Long = System::currentTimeMillis,
    private val maxMs: Long = MAX_MINUTES * 60_000L,
) {
    /** Runs the job if it's on and the computer is free; does not throw for ordinary failures (the walk records them). */
    suspend fun runOnce(): AnalysisJobResult {
        if (!settings().behavior.analysis.background) return AnalysisJobResult.Disabled
        if (offline()) return AnalysisJobResult.Offline
        if (playing() || service.running.value) return AnalysisJobResult.Busy
        analysis.load()
        val oneLevel = playsAtOneLevel()
        fun needsWork(form: String, song: String): Boolean =
            analysis.needs(form) || analysis.needs(song) || (oneLevel && !normalizationReady(form))
        fun done(form: String, song: String): Boolean =
            !analysis.needs(form) && !analysis.needs(song) && (!oneLevel || normalizationReady(form))
        val ids = candidateIds().distinct()
        val pairs = ids.map { formOf(it) to it }
            .groupBy { it.first }
            .mapNotNull { (_, same) -> same.firstOrNull { needsWork(it.first, it.second) } ?: same.first() }
            .filter { (form, song) -> needsWork(form, song) && !skipped(form) && !skipped(song) }
        if (pairs.isEmpty()) return AnalysisJobResult.Nothing
        val started = now()
        var doneCount = 0
        var stopped = false
        for ((form, song) in pairs) {
            if (now() - started >= maxMs || playing() || service.running.value) {
                stopped = true
                break
            }
            runCatching { service.analyseOne(form, song, network = false) }
                .exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (done(form, song)) doneCount++
        }
        return AnalysisJobResult.Ran(doneCount, pairs.size, stopped)
    }

    /** Adds the daily job to [jobs] (call before [BackgroundJobs.start]). */
    fun register(jobs: BackgroundJobs) {
        jobs.daily(JOB_NAME) { runOnce() }
    }

    companion object {
        const val JOB_NAME = "sound_analysis"
        /** A run's length, as the phone's AnalysisWorker (9 minutes). */
        const val MAX_MINUTES = 9

        /**
         * The candidate song ids: played most in the last year, then liked, then downloaded, then local files, each
         * once; only what is on this computer (local ids, or [availableOffline], e.g. downloaded/cached) since the job
         * never uses the network.
         */
        suspend fun candidates(
            database: DesktopDatabase?,
            downloadedIds: () -> List<String> = { emptyList() },
            localIds: () -> List<String> = { emptyList() },
            availableOffline: (String) -> Boolean = { false },
            ensureLocal: suspend () -> Unit = {},
            now: Long = System.currentTimeMillis(),
        ): List<String> = withContext(Dispatchers.IO) {
            val since = now - 365L * 86_400_000L
            val played = runCatching { database?.read { db -> db.plays().mostPlayedIds(since, 5_000) } }.getOrNull().orEmpty()
            val liked = runCatching { database?.read { db -> db.songs().liked().map { it.id } } }.getOrNull().orEmpty()
            val downloaded = downloadedIds()
            // A job's run may be the only thing Prism is doing: the computer's own files aren't read until something asks.
            runCatching { ensureLocal() }.onFailure { if (it is CancellationException) throw it }
            val local = localIds()
            (played + liked + downloaded + local).distinct()
                .filter { it.startsWith(Song.LOCAL_PREFIX) || availableOffline(it) }
        }
    }
}
