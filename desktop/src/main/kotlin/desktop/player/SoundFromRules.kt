package desktop.player

import com.prism.music.data.model.Song
import com.prism.music.data.stream.StreamException
import desktop.offline.FetchRefusedException

/** A music video whose sound can play in a song's place (#93): its id and its length in seconds. */
data class SoundVideo(val id: String, val durationSec: Long)

/**
 * The phone's rule for a song YouTube won't play where the listener is, though its music video plays there (#93):
 * the video's sound takes the song's place, keeping its title, lyrics, likes and history. Ported from
 * PlaybackService's SOUND_FROM_SLACK_SEC / wontPlayHere, reusing the desktop's shared [unavailableHere].
 */
object SoundFromRules {
    /** How far a music video's length may be from its song's for its sound to play in the song's place. */
    const val SLACK_SEC = 8L

    private val NEEDS_MORE_THAN_A_VIDEO = listOf("age-restricted", "Premium", "limiting playback", "sign in to confirm")

    private fun Throwable.causes(): List<Throwable> = generateSequence(this) { it.cause }.take(10).toList()

    /**
     * Whether [error] is YouTube saying the song isn't available here (#93). Not age-restricted or Premium-only songs:
     * those need an account, not another recording.
     */
    fun unavailableHere(error: Throwable): Boolean = com.prism.music.playback.unavailableHere(error)

    /** Whether a 403/refusal came through the retries: the phone's `refused` argument for [wontPlayHere]. */
    fun refused(error: Throwable): Boolean {
        val chain = error.causes()
        if (chain.any { it is FetchRefusedException && it.code == 403 }) return true
        if (chain.any { it is StreamRefusedException && it.code == 403 }) return true
        return chain.any { it is StreamException && it.refused }
    }

    /**
     * Whether a song that failed may play from its music video's sound instead (#93, Reddit R2): YouTube says it isn't
     * available here, its stream couldn't be got, or its server kept turning it away ([refused], after the retries).
     * Never for age-restricted or Premium-only songs, or a blocked network: the video won't help there.
     */
    fun wontPlayHere(error: Throwable, refused: Boolean = false): Boolean {
        val chain = error.causes()
        if (chain.any { e ->
                e is org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException ||
                    e is org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException ||
                    e.message?.let { m -> NEEDS_MORE_THAN_A_VIDEO.any { m.contains(it, ignoreCase = true) } } == true
            }
        ) return false
        return unavailableHere(error) || refused || chain.any { it is StreamException }
    }

    /** The video runs as long as the song (within [SLACK_SEC]), so it's the same recording. */
    fun fits(songSec: Long, videoSec: Long): Boolean =
        videoSec > 0 && (songSec <= 0 || kotlin.math.abs(videoSec - songSec) <= SLACK_SEC)

    /** Whether [song] is the kind a music video's sound may stand in for (not a video, file, live, episode or feed). */
    fun eligible(song: Song): Boolean =
        !song.isVideo && !song.isLocal && !song.isLive && !song.isEpisode && !song.isRss
}
