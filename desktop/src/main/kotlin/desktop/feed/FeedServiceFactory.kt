package desktop.feed

import com.prism.music.data.foryou.Discover
import com.prism.music.data.foryou.Exclusions
import com.prism.music.data.foryou.Heard
import com.prism.music.data.foryou.RecFeedback
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.model.Shelf
import com.prism.music.data.prefs.ExplicitContent
import desktop.data.DesktopDatabase
import desktop.data.MusicSource
import desktop.foryou.ForYouHome
import desktop.foryou.RadioSource
import desktop.player.AudioOutput
import desktop.player.TrackOpener
import desktop.player.defaultAudioOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Wiring helpers that keep [DesktopFeedSongs], [DesktopFeed] and [DefaultFeedAudio] free of app-wide singletons. Every
 * collaborator is passed as a lambda/interface, so another agent's unfinished pieces (dislikes, changed ForYouService,
 * radio) are wired at the call site without this package importing them.
 */
object FeedServiceFactory {
    /**
     * The feed's song source over this computer's database, ForYou (New to you + mixes), radio lambda, exclusions,
     * feedback, own playlists and YouTube Music's Home/charts (the phone's FeedSongs rules). Every part is optional:
     * nothing here throws when a source is missing or offline; the rules simply produce fewer cards.
     */
    fun songs(
        database: DesktopDatabase? = null,
        forYou: ForYouHome? = null,
        radio: suspend (Song) -> List<Song> = { emptyList() },
        recFeedback: RecFeedback? = null,
        exclusions: Exclusions? = null,
        likedIds: () -> Set<String> = { emptySet() },
        dislikedIds: () -> Set<String> = { emptySet() },
        musicSource: MusicSource? = null,
        ownPlaylists: suspend () -> List<List<Song>> = { emptyList() },
        /** Extra heard songs beyond the database (downloads, local files; the phone's Heard.of includes them). */
        extraHeard: suspend () -> List<Song> = { emptyList() },
        explicit: () -> ExplicitContent = { ExplicitContent.SHOW },
        onLog: (String) -> Unit = { System.err.println("PrismFeed: $it") },
    ): DesktopFeedSongs {
        suspend fun likedSeedSongs(): List<Song> {
            val db = database ?: return emptyList()
            return withContext(Dispatchers.IO) {
                db.read { q -> q.songs().liked().map { it.toSong() } }
            }
        }

        suspend fun playedSeedSongs(): List<Song> {
            val db = database ?: return emptyList()
            return withContext(Dispatchers.IO) {
                db.read { q ->
                    val ids = q.discover().playedIds().shuffled().take(DesktopFeedSongs.HEARD_SEEDS)
                    ids.chunked(500).flatMap { q.songs().getAll(it) }.map { it.toSong() }
                }
            }
        }

        suspend fun heardPredicate(): (Song) -> Boolean {
            val extra = try {
                extraHeard()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val db = database
            val fromDb: Pair<Set<String>, List<Pair<String, String>>>? = if (db == null) null else withContext(Dispatchers.IO) {
                db.read { q ->
                    val d = q.discover()
                    val rows = d.heardSongs()
                    val imported = d.importedSongs()
                    val ids = (d.playedIds() + rows.map { it.id } + imported.mapNotNull { it.matchedId }).toSet()
                    val names = rows.map { it.title to it.primaryArtist.ifBlank { it.artistName } } +
                        imported.map { it.title to it.artist }
                    ids to names
                }
            }
            val ids = fromDb?.first.orEmpty() + extra.map { it.id }
            val names = fromDb?.second.orEmpty() + extra.map { it.title to it.primaryArtist }
            val heard = Heard.of(ids, names)
            return { song -> heard.has(song) }
        }

        return DesktopFeedSongs(
            newToYou = { forYou?.mix(Discover.NEW)?.songs },
            mixes = { forYou?.mixes?.value.orEmpty().flatMap { it.songs } },
            likedSeeds = { likedSeedSongs() },
            playedSeeds = { playedSeedSongs() },
            playlists = ownPlaylists,
            radio = radio,
            startingSongs = {
                val src = musicSource
                if (src == null) emptyList()
                else {
                    fun songsOf(shelves: List<Shelf>) =
                        shelves.flatMap { it.items }.filterIsInstance<SongItem>().map { it.song }.sortedBy { it.isVideo }
                    val home = try {
                        songsOf(src.home())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val charts = try {
                        songsOf(src.charts().shelves)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                    listOf(home, charts).filter { it.isNotEmpty() }
                }
            },
            heard = { heardPredicate() },
            refused = { s ->
                s.id in likedIds() || s.id in dislikedIds() ||
                    exclusions?.blocks(s) == true || exclusions?.isSongExcluded(s.id) == true ||
                    recFeedback?.turnedDown(s.id, known = false) == true
            },
            explicit = explicit,
            seedUsable = { s -> exclusions?.outOfTaste(s, null) != true },
            onLog = onLog,
        )
    }

    /** YouTube Music's radio of a song (through [RadioSource]), as [DesktopFeedSongs] asks for it. */
    fun radioFrom(source: RadioSource): suspend (Song) -> List<Song> = { song ->
        source.radio(song.id, "RDAMVM${song.id}", null, false).songs
    }

    /** Timed lyrics only, as the feed's chorus pick needs them. */
    fun chorusFrom(lyrics: suspend (Song) -> Lyrics?): suspend (Song) -> List<LyricLine>? = { song ->
        lyrics(song)?.takeIf { it.synced }?.lines
    }

    /** The real clip audio over the desktop player's opener and a fresh sound output per card. */
    fun audio(
        opener: TrackOpener,
        output: () -> AudioOutput = { defaultAudioOutput() },
        volume: () -> Float = { 1f },
        clipMs: Long = FeedStart.CLIP_MS,
        loopClip: Boolean = true,
        rampMs: Long = DefaultFeedAudio.RAMP_MS,
        onFailed: (String) -> Unit = {},
        onPlaying: (Boolean) -> Unit = {},
    ): DefaultFeedAudio = DefaultFeedAudio(
        opener = opener,
        output = output,
        volume = volume,
        clipMs = clipMs,
        loopClip = loopClip,
        rampMs = rampMs,
        onFailed = onFailed,
        onPlaying = onPlaying,
    )
}
