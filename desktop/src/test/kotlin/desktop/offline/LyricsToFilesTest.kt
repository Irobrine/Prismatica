package desktop.offline

import com.prism.music.data.local.LyricsTags
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.LyricWord
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LyricsSource
import desktop.player.TestMedia
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Desktop LyricsToFiles: local/lossless targets only, best-lyrics preparation (words/translations), safe writes
 * through FileLyrics, already-held counts and failures that leave the song untouched.
 */
class LyricsToFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tone(name: String, vararg codec: String) = TestMedia.file(
        name, "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=3", "-ac", "2",
        "-metadata", "title=Made-up Tune", *codec,
    ).copyTo(File(tmp.root, name), overwrite = true)

    private fun flac(name: String = "song.flac") = tone(name, "-c:a", "flac", "-sample_fmt", "s16")
    private fun mp3(name: String = "song.mp3") = tone(name, "-c:a", "libmp3lame", "-b:a", "128k")
    private fun opus(name: String = "song.opus") = tone(name, "-c:a", "libopus", "-b:a", "96k")

    private fun track(file: File, title: String, mime: String) = LocalTrack(
        path = file.path,
        size = file.length(),
        modified = file.lastModified(),
        title = title,
        artist = "Nobody Real",
        album = "Imaginary Album",
        durationMs = 3_000,
        mime = mime,
    )

    private fun lines(vararg text: String) = Lyrics(
        LyricsSource.LRCLIB,
        synced = true,
        lines = text.mapIndexed { i, t -> LyricLine(1_000L * (i + 1), t) },
    )

    @Test fun savesIntoWritableLocalFilesAndCountsHeldOnASecondRun() {
        val flacFile = flac()
        val mp3File = mp3()
        val opusFile = opus()
        val opusBytes = opusFile.readBytes()
        val tracks = listOf(
            track(flacFile, "Song A", "audio/flac"),
            track(mp3File, "Song B", "audio/mpeg"),
            track(opusFile, "Song C", "audio/ogg"),
        )
        val targets = LyricsToFiles.targetsForTracks(tracks)
        assertEquals(listOf("song.flac", "song.mp3"), targets.map { it.file.name }.sorted())
        assertTrue("Opus can't be tagged", targets.none { it.file.extension == "opus" })

        val saver = LyricsToFiles(
            lyricsOf = { song, _ -> if (song.title == "Song A" || song.title == "Song B") lines("First line", "Second line") else null },
            online = { false },
        )
        val first = runBlocking { saver.save(targets) }
        assertEquals(2, first.written)
        assertEquals(0, first.held)
        assertEquals(0, first.failed)
        assertEquals(0, first.skipped)
        assertEquals(2, first.saved)
        assertTrue(first.ok)
        assertTrue(FileLyrics.read(flacFile)!!.contains("[00:01.00]First line"))
        assertTrue(FileLyrics.read(mp3File)!!.contains("[00:02.00]Second line"))
        assertTrue("non-writable file untouched", opusBytes.contentEquals(opusFile.readBytes()))

        val second = runBlocking { saver.save(targets) }
        assertEquals(0, second.written)
        assertEquals(2, second.held)
        assertEquals(0, second.failed)
        assertEquals(2, second.saved)
        assertNotNull(FileLyrics.read(flacFile))
    }

    @Test fun wordTimingsAndTranslationsFollowTheSettings() {
        val file = flac("words.flac")
        val localTrack = track(file, "Words", "audio/flac")
        val lyrics = Lyrics(
            LyricsSource.LRCLIB,
            synced = true,
            lines = listOf(
                LyricLine(
                    1_000, "Hello world",
                    words = listOf(LyricWord(1_000, 1_500, "Hello "), LyricWord(1_500, 2_000, "world")),
                ),
            ),
        )
        var translatedTo: String? = null
        val settings = AppSettings().let { s ->
            s.copy(lyrics = s.lyrics.copy(fileWords = true, fileTranslation = true, translateTo = "es"))
        }
        val saver = LyricsToFiles(
            lyricsOf = { _, _ -> lyrics },
            online = { false },
            settings = { settings },
            translate = { texts, to ->
                translatedTo = to
                texts.map { "ES:$it" }
            },
        )
        val result = runBlocking { saver.save(LyricsToFiles.targetsForTracks(listOf(localTrack))) }
        assertEquals(1, result.written)
        assertEquals("es", translatedTo)
        val text = FileLyrics.read(file)!!
        assertTrue(text, text.contains("[00:01.00]<00:01.00>Hello <00:01.50>world"))
        assertTrue(text, text.contains("[00:01.00]ES:Hello world"))

        // Without the switches, no translation is asked for and line timings only are written.
        val plainFile = mp3("plain.mp3")
        var calls = 0
        val plainSaver = LyricsToFiles(
            lyricsOf = { _, _ -> lyrics.copy(synced = false, lines = listOf(LyricLine(1_000, "Hello world"))) },
            online = { false },
            settings = { AppSettings() },
            translate = { _, _ -> calls++; listOf("ES:Hello world") },
        )
        val plain = runBlocking { plainSaver.save(LyricsToFiles.targetsForTracks(listOf(track(plainFile, "Plain", "audio/mpeg")))) }
        assertEquals(1, plain.written)
        assertEquals(0, calls)
        assertEquals("Hello world", FileLyrics.read(plainFile))
    }

    @Test fun brokenFileIsLeftUntouchedAndReportedAsFailed() {
        val broken = File(tmp.root, "broken.mp3").apply { writeText("not an audio file") }
        val before = broken.readBytes()
        val localTrack = track(broken, "Broken", "audio/mpeg")
        val saver = LyricsToFiles(lyricsOf = { _, _ -> lines("Words") }, online = { false })
        val result = runBlocking { saver.save(LyricsToFiles.targetsForTracks(listOf(localTrack))) }
        assertEquals(0, result.written)
        assertEquals(0, result.held)
        assertEquals(1, result.failed)
        assertEquals(1, result.total)
        assertEquals(0, result.saved)
        assertFalse(result.ok)
        assertTrue(before.contentEquals(broken.readBytes()))
        assertEquals(com.prism.music.tr(com.prism.music.R.string.couldn_t_save_the_lyrics_into), LyricsToFiles.notice(result))
    }

    @Test fun localAndLosslessTargetsOnly() {
        val flacFile = flac("lossless.flac")
        val mp3File = mp3("lossy.mp3")
        val streamed = Song("ytMadeUp", "Made-up Tune")
        assertNotNull(LyricsToFiles.losslessTarget(streamed, flacFile))
        assertNull("a lossless match is never an MP3", LyricsToFiles.losslessTarget(streamed, mp3File))
        assertNull("a local song isn't a lossless match", LyricsToFiles.losslessTarget(Song("local:abc", "Local"), flacFile))

        val tracks = listOf(track(flacFile, "Local Flac", "audio/flac"), track(mp3File, "Local Mp3", "audio/mpeg"))
        val targets = LyricsToFiles.targetsForTracks(tracks)
        assertEquals(2, targets.size)
        assertTrue(targets.all { it.kind == LyricsTags.Kind.FLAC || it.kind == LyricsTags.Kind.MP3 })

        // A missing file is never targeted.
        val missing = tracks.first().copy(path = File(tmp.root, "gone.flac").path)
        assertEquals(1, LyricsToFiles.targetsForTracks(listOf(missing, tracks[1])).size)

        // No lyrics found for any target: skipped count, no writes, notice says no lyrics.
        val none = LyricsToFiles(lyricsOf = { _, _ -> null }, online = { false })
        val result = runBlocking { none.save(targets) }
        assertEquals(0, result.saved)
        assertEquals(2, result.skipped)
        assertEquals(com.prism.music.tr(com.prism.music.R.string.no_lyrics_found_for_these_songs), LyricsToFiles.notice(result))
        assertEquals(com.prism.music.tr(com.prism.music.R.string.no_flac_mp3_or_m4a_files), LyricsToFiles.noFiles())
    }
}
