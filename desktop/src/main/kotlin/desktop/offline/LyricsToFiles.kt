package desktop.offline

import com.prism.music.R
import com.prism.music.data.local.LyricsTags
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.lyrics.LyricsTranslator
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.trp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Saves lyrics into the listener's own music files on the desktop (the phone's data/local/LyricsToFiles): local files
 * in their folders, and the lossless files Prism plays in place of songs. Each file's best lyrics (saved, or found
 * now through the injectable provider) go into its tag with the shared [LyricsTags], written safely through
 * [FileLyrics] (temp file beside the song, audio verified, atomic replace; a failed write leaves the song untouched).
 * Only FLAC, MP3 and M4A files are targeted; formats Prism can't tag (Opus, WAV, Ogg) are never touched.
 */
class LyricsToFiles(
    /** Best lyrics for [song] (saved, or looked up when [online] is true and the provider fetches). Injectable for tests. */
    private val lyricsOf: suspend (Song, Boolean) -> Lyrics?,
    /** Whether this computer is online now; offline, only saved lyrics are used. */
    private val online: () -> Boolean = { true },
    /** Current settings: `lyrics.fileWords` / `lyrics.fileTranslation` / `lyrics.translateTo`. */
    private val settings: () -> AppSettings? = { null },
    /** Optional line translator (desktop LyricsTranslator); null leaves translated lines out. */
    private val translate: (suspend (List<String>, String) -> List<String?>?)? = null,
    /** Target language when `lyrics.translateTo` is blank. */
    private val defaultTranslateTarget: () -> String = { java.util.Locale.getDefault().language.ifBlank { "en" } },
    /** Most files prepared and written in one batch. */
    private val maxFiles: Int = MAX_FILES,
) {
    /** One writable file and the song it belongs to. */
    data class Target(val song: Song, val file: File, val kind: LyricsTags.Kind) {
        val path: String get() = file.absolutePath
    }

    /** One file ready to write, with the exact lyrics text for its tag. */
    data class Item(val target: Target, val text: String)

    /** What [prepare] found: files to write, and how many already hold those very lyrics. */
    class Ready(val items: List<Item>, val held: Int) {
        val total: Int get() = items.size + held
    }

    /**
     * What a save did: [written] files changed, [held] already had the lyrics, [failed] files whose write failed
     * (left untouched), and [skipped] targets with no lyrics or past the batch limit.
     */
    data class Result(val written: Int, val held: Int, val failed: Int, val skipped: Int) {
        /** Saved into the file, changed or already holding them (the phone's count). */
        val saved: Int get() = written + held
        /** The files that had lyrics to save (changed, held or failed). */
        val total: Int get() = written + held + failed
        val ok: Boolean get() = failed == 0
    }

    /**
     * Finds each target's lyrics text (with the settings' word timings and translation), skipping files whose lyrics
     * are already there (counted in [Ready.held]) and files with no lyrics. Stops at [max].
     */
    suspend fun prepare(targets: List<Target>, max: Int = maxFiles): Ready {
        val onlineNow = runCatching { online() }.getOrDefault(false)
        val s = settings()
        val words = s?.lyrics?.fileWords == true
        val translationWanted = s?.lyrics?.fileTranslation == true && translate != null
        val to = s?.lyrics?.translateTo?.takeIf { it.isNotBlank() } ?: defaultTranslateTarget()
        val items = ArrayList<Item>()
        var held = 0
        for (target in targets) {
            if (items.size >= max) break
            if (!target.file.isFile || !FileLyrics.canWrite(target.file, target.file.extension)) continue
            val lyrics = runCatching { lyricsOf(target.song, onlineNow) }.getOrNull()
                ?.takeIf { l -> l.lines.any { line -> !line.isGap && line.text.isNotBlank() } }
                ?: continue
            val translations = if (!translationWanted) null else runCatching {
                translate!!.invoke(lyrics.lines.map { if (it.isGap) "" else it.text }, to)
            }.getOrNull()
            val text = LyricsTags.text(lyrics, words = words, translations = translations)
            if (text.isBlank()) continue
            val already = runCatching { FileLyrics.read(target.file)?.trim(*EDGES) == text.trim(*EDGES) }.getOrDefault(false)
            if (already) held++ else if (items.size < max) items += Item(target, text)
        }
        return Ready(items, held)
    }

    /** Writes each item's text into its file safely through [FileLyrics]; how many files changed. */
    suspend fun write(items: List<Item>): Int = withContext(Dispatchers.IO) {
        items.count { item -> runCatching { FileLyrics.writeText(item.target.file, item.text) }.getOrDefault(false) }
    }

    /** Prepares and writes [targets] in one call, reporting how many changed, held, failed or were skipped. */
    suspend fun save(targets: List<Target>, max: Int = maxFiles): Result {
        val ready = prepare(targets, max)
        val written = write(ready.items)
        val failed = ready.items.size - written
        val skipped = (targets.size - ready.items.size - ready.held).coerceAtLeast(0)
        return Result(written, ready.held, failed, skipped)
    }

    /** Prepares and writes every local/lossless target the caller allows. */
    suspend fun save(songs: List<Song>?, local: LocalLibrary, losslessFileOf: (Song) -> File? = { null }, max: Int = maxFiles): Result =
        save(targets(songs, local, losslessFileOf), max)

    companion object {
        const val MAX_FILES = 1000
        private val EDGES = charArrayOf('\u0000', ' ', '\n', '\r', '\t', '\uFEFF')

        /**
         * The files [songs] play from that can take lyrics (FLAC, MP3 and M4A), from the local library and lossless
         * files matched by [losslessFileOf]. Only local files and the explicit lossless matches are ever targeted;
         * non-writable formats and files that aren't there are left out. Null [songs]: every local file in [local].
         */
        fun targets(songs: List<Song>?, local: LocalLibrary, losslessFileOf: (Song) -> File? = { null }): List<Target> {
            val localTracks = local.tracks.value.associateBy { it.id }
            fun fromFile(song: Song, file: File): Target? {
                if (!file.isFile) return null
                val kind = LyricsTags.kindOf("", file.name) ?: return null
                // Only local files and lossless files: an MP3 can't be a lossless match.
                if (kind == LyricsTags.Kind.MP3 && !song.isLocal) return null
                if (!FileLyrics.canWrite(file, file.extension)) return null
                return Target(song, file, kind)
            }
            val out = ArrayList<Target>()
            if (songs == null) {
                out += targetsForTracks(local.tracks.value)
                // Without a song list the lossless matches are only those the caller can name through the list below.
            } else {
                fun fromTrack(song: Song, t: LocalTrack): Target? {
                    val file = File(t.path)
                    if (!file.isFile) return null
                    val kind = LyricsTags.kindOf(t.mime, file.name) ?: return null
                    if (!FileLyrics.canWrite(file, t.mime)) return null
                    return Target(song, file, kind)
                }
                for (song in songs) {
                    if (song.isLocal) {
                        val track = localTracks[song.id] ?: continue
                        fromTrack(song, track)?.let(out::add)
                    } else {
                        val file = losslessFileOf(song) ?: continue
                        fromFile(song, file)?.let(out::add)
                    }
                }
            }
            return out.distinctBy { it.file.absoluteFile.normalize().path.lowercase() }
        }

        /** The writable local files among [tracks] (all of them, or only those in [songs] when given). */
        fun targetsForTracks(tracks: Iterable<LocalTrack>, songs: Collection<Song>? = null): List<Target> {
            val wanted = songs?.mapTo(HashSet()) { it.id }
            return tracks.asSequence()
                .filter { wanted == null || it.id in wanted }
                .mapNotNull { t ->
                    val file = File(t.path)
                    if (!file.isFile) return@mapNotNull null
                    val kind = LyricsTags.kindOf(t.mime, file.name) ?: return@mapNotNull null
                    if (!FileLyrics.canWrite(file, t.mime)) return@mapNotNull null
                    Target(t.song, file, kind)
                }
                .distinctBy { it.file.absoluteFile.normalize().path.lowercase() }
                .toList()
        }

        /** A lossless file matched for a streamed song, when its format takes lyrics (FLAC, M4A; never MP3). */
        fun losslessTarget(song: Song, file: File): Target? {
            if (song.isLocal) return null
            if (!file.isFile) return null
            val kind = LyricsTags.kindOf("", file.name) ?: return null
            if (kind == LyricsTags.Kind.MP3) return null
            if (!FileLyrics.canWrite(file, file.extension)) return null
            return Target(song, file, kind)
        }

        /** A batch [LyricsToFiles] over the app's LyricsRepository, settings, network check and optional translator. */
        fun create(
            repo: LyricsRepository,
            settings: () -> AppSettings?,
            online: () -> Boolean,
            translator: LyricsTranslator? = null,
        ): LyricsToFiles = LyricsToFiles(
            lyricsOf = { song, fetch -> runCatching { repo.best(song, fetch) }.getOrNull() },
            online = online,
            settings = settings,
            translate = translator?.let { tr ->
                { lines, to ->
                    runCatching { tr.translate(lines, to) }.getOrNull()
                        ?.takeUnless { it.sameLanguage }
                        ?.translations
                }
            },
        )

        /** The phone's wording for a save result ("Lyrics saved into 3 files", "Lyrics saved into 2 of 3 files"...). */
        fun notice(result: Result): String {
            val total = result.total
            return when {
                total == 0 -> tr(R.string.no_lyrics_found_for_these_songs)
                result.saved == total -> trp(R.plurals.lyrics_saved_into_n_files, result.saved, result.saved)
                result.saved == 0 -> tr(R.string.couldn_t_save_the_lyrics_into)
                else -> trp(R.plurals.lyrics_saved_n_of_files, total, result.saved, total)
            }
        }

        /** Wording before a batch starts (the phone's "Getting lyrics for n files…"). */
        fun preparing(targets: Int): String? =
            if (targets > 1) trp(R.plurals.getting_lyrics_for_n_files, targets, targets) else null

        /** Wording when none of the selected files are FLAC, MP3 or M4A. */
        fun noFiles(): String = tr(R.string.no_flac_mp3_or_m4a_files)
    }
}
