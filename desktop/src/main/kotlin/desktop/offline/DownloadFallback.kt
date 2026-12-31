package desktop.offline

import com.prism.music.data.model.Song
import com.prism.music.data.stream.StreamException

/**
 * 1.8.7 (#408): a song download that failed may come down as its music video's sound instead, by playback's own rule
 * for playing it so (the phone's DownloadFallback, #93): the song is refused (403) through the retries, its stream
 * couldn't be gotten, or YouTube says it isn't available here, and the video runs as long as the song within
 * [SLACK_SEC]. Never for a video, a file, a live stream, an episode or a feed; never for age-restricted or Premium-only
 * songs or a blocked network.
 */
object DownloadFallback {
    /** Playback's slack between a song's length and its video's (PlaybackService's SOUND_FROM_SLACK_SEC). */
    const val SLACK_SEC = 8

    private val NEEDS_MORE_THAN_A_VIDEO = listOf("age-restricted", "Premium", "limiting playback", "sign in to confirm")
    private val UNAVAILABLE = listOf("not available", "unavailable", "isn't available", "in your country")

    /** Whether [song]'s download, failed with [error], may come down as its music video's sound; not when it's already */
    fun mayTry(song: Song, error: Throwable, already: Boolean): Boolean =
        !already && !song.isVideo && !song.isLocal && !song.isLive && !song.isEpisode && !song.isRss &&
            wontPlayHere(error, refused = refused(error))

    /** The video runs as long as the song (within [SLACK_SEC]), so it's the same recording. */
    fun sameLength(songSec: Long, videoSec: Long): Boolean =
        videoSec > 0 && (songSec <= 0 || kotlin.math.abs(videoSec - songSec) <= SLACK_SEC)

    /** 403 after the retries, or a resolver refusal for this song: `wontPlayHere`'s `refused` argument. */
    fun refused(error: Throwable): Boolean {
        val chain = generateSequence(error) { it.cause }.take(10).toList()
        if (chain.any { it is FetchRefusedException && it.code == 403 }) return true
        return chain.any { it is StreamException && it.refused }
    }

    /**
     * Whether [error] is YouTube saying the song isn't available here (#93). Not age-restricted or Premium-only songs:
     * those need an account, not another recording.
     */
    fun unavailableHere(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(10).any { e ->
            if (e is org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException ||
                e is org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException
            ) return@any false
            e is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException ||
                e.message?.let { m -> UNAVAILABLE.any { m.contains(it, ignoreCase = true) } } == true
        }

    /** Whether a song that failed may play from its music video's sound instead (#93, Reddit R2). */
    fun wontPlayHere(error: Throwable, refused: Boolean = false): Boolean {
        val chain = generateSequence(error) { it.cause }.take(10).toList()
        if (chain.any { e ->
                e is org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException ||
                    e is org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException ||
                    e.message?.let { m -> NEEDS_MORE_THAN_A_VIDEO.any { m.contains(it, ignoreCase = true) } } == true
            }
        ) return false
        return unavailableHere(error) || refused || chain.any { it is StreamException }
    }
}
