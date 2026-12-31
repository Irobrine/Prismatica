package desktop.ui.settings.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.prism.music.R
import com.prism.music.data.HistoryPause
import com.prism.music.data.PlayCount
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.trp
import desktop.ui.screens.SoundProofPage
import com.prism.music.ui.screens.settings.ChoiceRow
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.PickListRow
import com.prism.music.ui.screens.settings.SliderRow
import com.prism.music.ui.screens.settings.SwitchRow
import com.prism.music.ui.screens.worded
import desktop.ui.settings.DesktopWords
import desktop.ui.settings.Group
import desktop.ui.settings.PageContext
import desktop.ui.settings.PageSpec
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsPageFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs

/** A radio slider's place in words: "As it comes" in the middle, else the end it leans to and how far (the phone's). */
private fun tuneText(v: Float, low: String, high: String): String = when {
    abs(v) < 0.05f -> tr(R.string.tune_as_it_comes)
    v < 0 -> worded(low, -v)
    else -> worded(high, v)
}

/** Close to the middle is the middle. */
private fun tuneSnap(v: Float) = if (abs(v) < 0.05f) 0f else v

/** "Off", or "Paused until 3:05 PM" (the phone's pauseText). */
internal fun pauseText(until: Long, now: Long = System.currentTimeMillis()): String {
    if (!HistoryPause.isPaused(until, now)) return tr(R.string.off)
    if (until == HistoryPause.FOREVER) return tr(R.string.hist_paused_line, tr(R.string.hist_paused_until_on))
    val zone = java.time.ZoneId.systemDefault()
    val at = java.time.Instant.ofEpochMilli(until).atZone(zone)
    val sameDay = at.toLocalDate() == java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val format = if (sameDay) java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT)
    else java.time.format.DateTimeFormatter.ofPattern("EEE h:mm a")
    return tr(R.string.hist_paused_line, tr(R.string.hist_paused_until, at.format(format)))
}

/**
 * Settings → Recommendations & history, as on the phone: Made for you (Your artists, Genre playlists, releases,
 * Exclusions, SoundProof, swipe feed) · Tune radios · History · Replay. SoundProof's own rows live in SoundProofPage.kt
 * and are drawn inline here (or opened by a host route); they are listed in this page's keys so Reset this page and
 * Settings search reach them.
 */
object RecommendationsHistoryPage : PageSpec {
    override val keys = listOf(
        "swipe_feed", "release_notifications", "radio_tune_newness", "radio_tune_depth", "radio_tune_energy",
        "history_paused_until", "play_count_seconds", "play_count_account",
        "replay_hours", "replay_theme_colors", "replay_story_font", "replay_hide_milestones",
        "rewind_notification", "recap_notify", "milestone_notify", "finish_lyric",
        // SoundProof sub-page (SoundProofPage.kt; attached as an extra file in SettingsReachTest).
        "soundproof_enabled", "soundproof_cutoff", "soundproof_min_votes",
        "soundproof_block_autoplay", "soundproof_block_mixes", "soundproof_block_quick_picks", "soundproof_block_smart_downloads",
        "soundproof_show_badge",
    )

    override fun value(s: AppSettings): String =
        if (HistoryPause.isPaused(s.behavior.historyPausedUntil)) pauseText(s.behavior.historyPausedUntil) else PlayCount.label(s.behavior.playCountSeconds)

    @Composable
    override fun Content(ctx: PageContext) {
        val s = ctx.s
        val d = ctx.d
        val prefs = ctx.prefs
        val b = s.behavior
        val tune = b.radioTune
        var soundProofOpen by remember { mutableStateOf(false) }
        val soundProof = ctx.actions.soundProof
        if (soundProofOpen && soundProof != null) {
            SoundProofPage(
                repository = soundProof,
                prefs = prefs,
                onScheduleSync = ctx.actions.onSoundProofEnabled,
                onBack = { soundProofOpen = false },
                onMessage = { android.widget.ToastSink.post(it) },
            )
            return
        }
        SettingsPageFrame(SettingsPage.RECOMMENDATIONS_HISTORY, ctx, keys) {
            Group(tr(R.string.made_for_you)) {
                ctx.actions.openPickArtists?.let { open ->
                    LinkRow(tr(R.string.your_artists), info = tr(R.string.they_shape_your_mixes_and_release)) { open() }
                }
                ctx.actions.openGenrePlaylists?.let { open ->
                    val count = ctx.actions.genrePlaylistCount
                    LinkRow(
                        tr(R.string.genre_playlists_title),
                        value = if (count > 0) trp(R.plurals.genre_playlists_count, count) else null,
                        info = tr(R.string.genre_playlists_subtitle),
                    ) { open() }
                }
                SwitchRow(
                    DesktopWords.WINDOWS_NOTIFICATION, s.releaseNotifications,
                    info = tr(R.string.when_a_starred_artist_puts_out), changed = s.releaseNotifications != d.releaseNotifications,
                ) { prefs.setReleaseNotifications(it) }
                ctx.actions.openExclusions?.let { open ->
                    LinkRow(tr(R.string.exclusions), info = tr(R.string.artists_not_to_play_and_playlists)) { open() }
                }
                val soundProofRow = ctx.actions.openSoundProof != null || soundProof != null
                LinkRow(
                    tr(R.string.soundproof_title),
                    value = if (soundProofRow) null else tr(R.string.cn_not_set_up),
                    info = tr(R.string.soundproof_subtitle),
                    enabled = soundProofRow,
                ) {
                    val open = ctx.actions.openSoundProof
                    if (open != null) open() else soundProofOpen = true
                }
                // I335 / 1.9.0: the swipe feed, off as Prism comes; on, a card at the top of Explore opens it.
                SwitchRow(
                    tr(R.string.feed_setting_title), b.swipeFeed,
                    info = tr(R.string.feed_setting_info), changed = b.swipeFeed != d.behavior.swipeFeed,
                ) { prefs.setSwipeFeed(it) }
            }
            Group(tr(R.string.tune_radios), info = tr(R.string.d_override_tune_radios_info)) {
                val asItComes = d.behavior.radioTune
                SliderRow(
                    tr(R.string.tune_familiar_new), tune.newness, -1f..1f, { tuneText(it, tr(R.string.tune_familiar), tr(R.string.tune_new)) }, steps = 7,
                    info = tr(R.string.d_override_tune_familiar_new_info), changed = tune.newness != asItComes.newness,
                ) { prefs.setRadioTune(tune.copy(newness = tuneSnap(it))) }
                SliderRow(
                    tr(R.string.tune_hits_deep), tune.depth, -1f..1f, { tuneText(it, tr(R.string.tune_hits), tr(R.string.tune_deep)) }, steps = 7,
                    info = tr(R.string.tune_hits_deep_info), changed = tune.depth != asItComes.depth,
                ) { prefs.setRadioTune(tune.copy(depth = tuneSnap(it))) }
                SliderRow(
                    tr(R.string.tune_calm_energetic), tune.energy, -1f..1f, { tuneText(it, tr(R.string.tune_calm), tr(R.string.tune_energetic)) }, steps = 7,
                    info = tr(R.string.tune_calm_energetic_info), changed = tune.energy != asItComes.energy,
                ) { prefs.setRadioTune(tune.copy(energy = tuneSnap(it))) }
                val analysis = desktop.scan.analysis.LocalAnalysis.current
                val analysed by (analysis?.service?.analysedCount
                    ?: remember { MutableStateFlow(0) }).collectAsState()
                LaunchedEffect(analysis) { analysis?.store?.load() }
                LinkRow(
                    tr(R.string.analysis_group),
                    value = tr(R.string.analysis_count, analysed),
                ) { ctx.actions.openScans?.invoke(tr(R.string.analysis_group)) }
            }
            Group(tr(R.string.hist_title), info = tr(R.string.d_override_hist_info)) {
                val pauseChoice = HistoryPause.choiceOf(b.historyPausedUntil)
                PickListRow(
                    tr(R.string.hist_pause), HistoryPause.Choice.entries, pauseChoice, { it.label },
                    value = pauseText(b.historyPausedUntil), info = tr(R.string.hist_pause_info),
                    changed = HistoryPause.isPaused(b.historyPausedUntil),
                    onRepick = { prefs.setHistoryPausedUntil(HistoryPause.until(pauseChoice, System.currentTimeMillis())) },
                ) { prefs.setHistoryPausedUntil(HistoryPause.until(it, System.currentTimeMillis())) }
                ChoiceRow(
                    tr(R.string.hist_count_after), PlayCount.CHOICES, b.playCountSeconds, PlayCount::label,
                    info = tr(R.string.hist_count_after_info), changed = b.playCountSeconds != d.behavior.playCountSeconds,
                ) { prefs.setPlayCountSeconds(it) }
                if (s.isLoggedIn || ctx.actions.signedIn) SwitchRow(
                    tr(R.string.hist_count_account), b.playCountOnAccount,
                    info = tr(R.string.hist_count_account_info), changed = b.playCountOnAccount != d.behavior.playCountOnAccount,
                ) { prefs.setPlayCountOnAccount(it) }
            }
            Group(tr(R.string.replay_2)) {
                SwitchRow(
                    tr(R.string.show_time_in_hours), s.replayHours,
                    value = if (s.replayHours) tr(R.string.like_20h_4m) else tr(R.string.like_1_204_min), changed = s.replayHours != d.replayHours,
                ) { prefs.setReplayHours(it) }
                SwitchRow(
                    tr(R.string.use_theme_colors), s.replayThemeColors, info = tr(R.string.your_accent_instead_of_prism_s),
                    changed = s.replayThemeColors != d.replayThemeColors,
                ) { prefs.setReplayThemeColors(it) }
                ChoiceRow(
                    tr(R.string.replay_story_font), listOf(false, true), s.view.replayStoryFont,
                    { if (it) tr(R.string.replay_story_font_own) else tr(R.string.replay_story_font_poster) },
                    info = tr(R.string.replay_story_font_info), changed = s.view.replayStoryFont != d.view.replayStoryFont,
                ) { prefs.setReplayStoryFont(it) }
                SwitchRow(
                    tr(R.string.replay_show_title), !b.replayHidesMilestones,
                    value = if (b.replayHidesMilestones) tr(R.string.none) else tr(R.string.milestones),
                    changed = b.replayHidesMilestones != d.behavior.replayHidesMilestones,
                ) { prefs.setReplayHidesMilestones(!it) }
                // The phone keeps the three notices in one row's sheet; a window has the room for them side by side.
                SwitchRow(
                    tr(R.string.rewind_notification), s.rewindNotification, info = tr(R.string.on_december_1_when_your_year),
                    changed = s.rewindNotification != d.rewindNotification,
                ) { prefs.setRewindNotification(it) }
                SwitchRow(
                    tr(R.string.recap_notification), b.recapNotify, info = tr(R.string.recap_notification_info),
                    changed = b.recapNotify != d.behavior.recapNotify,
                ) { prefs.setRecapNotify(it) }
                SwitchRow(
                    tr(R.string.milestone_notification), b.milestoneNotify, info = tr(R.string.milestone_notification_info),
                    changed = b.milestoneNotify != d.behavior.milestoneNotify,
                ) { prefs.setMilestoneNotify(it) }
                SwitchRow(
                    tr(R.string.finish_lyric_title), b.finishLyric, info = tr(R.string.finish_lyric_info),
                    changed = b.finishLyric != d.behavior.finishLyric,
                ) { prefs.setFinishLyric(it) }
            }
        }
    }
}
