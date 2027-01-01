package desktop.data.backup

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.prism.music.data.db.BlendEntity
import com.prism.music.data.db.CanvasClipEntity
import com.prism.music.data.db.SongTagEntity
import com.prism.music.data.db.TransitionEntity
import com.prism.music.data.db.VideoSongEntity
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import desktop.data.DesktopDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

/** Tags as a backup carries them (`files/library/tags.json`, the phone's TagsFile): each tag with its songs. */
@Serializable
data class TagsFile(val tags: List<TagEntry> = emptyList())

@Serializable
data class TagEntry(val tag: String, val songs: List<TaggedSong> = emptyList())

@Serializable
data class TaggedSong(val song: Song, val at: Long)

/** The playlists' transitions as a backup carries them (`files/library/transitions.json`, the phone's TransitionsFile). */
@Serializable
data class TransitionsFile(val rows: List<TransitionEntity> = emptyList())

/** The listener's saved Blends (`files/library/blends.json`, the phone's BlendsFile). */
@Serializable
data class BlendsFile(val rows: List<BlendEntity> = emptyList())

/** Everything the library part carries out of the database, as files of its own. */
data class LibraryData(
    val tags: TagsFile,
    val transitions: TransitionsFile,
    val blends: BlendsFile = BlendsFile(),
    val videoSongs: List<VideoSongEntity> = emptyList(),
    val vocabBookmarks: List<VocabBookmarkEntity> = emptyList(),
    val canvasClips: List<CanvasClipEntity> = emptyList(),
)

/**
 * The library's part of the database (tags, transitions, Blends and the music videos' matches), which the phone's
 * backups carry as files of their own so Library and Listening history can be restored apart. Read from and written
 * into a database file that nothing else has open (a snapshot, a staged restore), with Room, in one transaction.
 */
object BackupLibrary {
    const val TAGS_ENTRY = "files/library/tags.json"
    const val TRANSITIONS_ENTRY = "files/library/transitions.json"
    const val BLENDS_ENTRY = "files/library/blends.json"
    const val VIDEO_SONGS_ENTRY = "files/library/video_songs.json"
    const val VOCAB_BOOKMARKS_ENTRY = "files/library/vocab_bookmarks.json"
    const val CANVAS_CLIPS_ENTRY = "files/library/canvas_clips.json"
    private const val MAX_TAG = 40

    fun tagsJson(t: TagsFile): String = InnerTube.json.encodeToString(TagsFile.serializer(), t)
    fun transitionsJson(t: TransitionsFile): String = InnerTube.json.encodeToString(TransitionsFile.serializer(), t)
    fun blendsJson(b: BlendsFile): String = InnerTube.json.encodeToString(BlendsFile.serializer(), b)
    fun videoSongsJson(v: List<VideoSongEntity>): String = InnerTube.json.encodeToString(ListSerializer(VideoSongEntity.serializer()), v)
    fun vocabBookmarksJson(v: List<VocabBookmarkEntity>): String =
        InnerTube.json.encodeToString(ListSerializer(VocabBookmarkEntity.serializer()), v)
    fun canvasClipsJson(v: List<CanvasClipEntity>): String =
        InnerTube.json.encodeToString(ListSerializer(CanvasClipEntity.serializer()), v)
    fun tags(text: String): TagsFile = InnerTube.json.decodeFromString(TagsFile.serializer(), text)
    fun transitions(text: String): TransitionsFile = InnerTube.json.decodeFromString(TransitionsFile.serializer(), text)
    fun blends(text: String): BlendsFile = InnerTube.json.decodeFromString(BlendsFile.serializer(), text)
    fun videoSongs(text: String): List<VideoSongEntity> = InnerTube.json.decodeFromString(ListSerializer(VideoSongEntity.serializer()), text)
    fun vocabBookmarks(text: String): List<VocabBookmarkEntity> =
        InnerTube.json.decodeFromString(ListSerializer(VocabBookmarkEntity.serializer()), text)
    fun canvasClips(text: String): List<CanvasClipEntity> =
        InnerTube.json.decodeFromString(ListSerializer(CanvasClipEntity.serializer()), text)

    /** The tags and transitions in [db] (a file nothing else has open). */
    fun read(db: File): Pair<TagsFile, TransitionsFile> = readAll(db).let { it.tags to it.transitions }

    /** Everything the library carries out of [db] (a file nothing else has open). */
    fun readAll(db: File): LibraryData = onFile(db) { r ->
        runBlocking {
            val dao = r.backup()
            val tags = dao.taggedSongs().groupBy { it.tag }.map { (tag, rows) -> TagEntry(tag, rows.map { TaggedSong(it.song.toSong(), it.addedAt) }) }
            val library = r.desktopLibrary()
            LibraryData(
                TagsFile(tags),
                TransitionsFile(dao.transitions()),
                BlendsFile(dao.blends()),
                dao.videoSongs(),
                library.vocabBookmarks(),
                library.canvasClips(),
            )
        }
    }

    /**
     * Every tag in [db] replaced by [tags] and every transition by [transitions] (null leaves that one as it is), in one
     * transaction: songs a tag names that the database doesn't have yet go in (one it has keeps what it knows), as the
     * phone's TagStore.replaceWith does. Tags are tidied the phone's way; podcast episodes aren't tagged. Blends, the
     * music videos' matches, vocabulary bookmarks and Canvas clips replace the database's when given.
     */
    fun replace(
        db: File,
        tags: TagsFile?,
        transitions: TransitionsFile?,
        blends: BlendsFile? = null,
        videoSongs: List<VideoSongEntity>? = null,
        vocabBookmarks: List<VocabBookmarkEntity>? = null,
        canvasClips: List<CanvasClipEntity>? = null,
    ) = onFile(db) { r ->
        runBlocking {
            r.useWriterConnection { t ->
                t.immediateTransaction {
                    val dao = r.backup()
                    if (tags != null) {
                        val entries = tags.tags.mapNotNull { e -> clean(e.tag)?.let { it to e.songs.filter { s -> !s.song.isRss } } }
                        val songs = entries.flatMap { (_, s) -> s.map { it.song } }.distinctBy { it.id }
                        songs.chunked(500).forEach { part ->
                            val have = r.songs().getAll(part.map { it.id }).associateBy { it.id }
                            r.songs().upsertAll(part.map { it.toEntity(have[it.id]) })
                        }
                        dao.clearTags()
                        entries.flatMap { (tag, s) -> s.map { SongTagEntity(tag, it.song.id, it.at) } }.distinctBy { it.tag to it.songId }
                            .chunked(500).forEach { dao.putTags(it) }
                    }
                    if (transitions != null) {
                        dao.clearTransitions()
                        transitions.rows.chunked(500).forEach { dao.putTransitions(it) }
                    }
                    if (blends != null) {
                        dao.clearBlends()
                        blends.rows.chunked(500).forEach { dao.putBlends(it) }
                    }
                    if (videoSongs != null) {
                        dao.clearVideoSongs()
                        videoSongs.chunked(500).forEach { dao.putVideoSongs(it) }
                    }
                    if (vocabBookmarks != null) {
                        r.desktopLibrary().clearVocabBookmarks()
                        vocabBookmarks.chunked(500).forEach { r.desktopLibrary().putVocabBookmarks(it) }
                    }
                    if (canvasClips != null) {
                        r.desktopLibrary().clearCanvasClips()
                        canvasClips.chunked(500).forEach { r.desktopLibrary().putCanvasClips(it) }
                    }
                }
            }
        }
    }

    /** A tag as typed, tidied (the phone's TagStore.clean): spaces trimmed and run together, at most 40 letters. */
    private fun clean(typed: String): String? = typed.trim().replace(Regex("\\s+"), " ").take(MAX_TAG).trim().takeIf { it.isNotEmpty() }

    /**
     * Runs [block] on [db] opened with Room (migrated if older), then closes it and folds its log back in, so the file is
     * one self-contained database again.
     */
    private fun <T> onFile(db: File, block: (com.prism.music.data.db.PrismDatabase) -> T): T {
        val room = DesktopDatabase.build(db)
        val result = try {
            DesktopDatabase.forceOpen(room)
            block(room)
        } finally {
            room.close()
        }
        DesktopDatabase.foldLog(db)
        DesktopDatabase.sidecar(db, "-shm").delete()
        DesktopDatabase.sidecar(db, "-journal").delete()
        return result
    }
}
