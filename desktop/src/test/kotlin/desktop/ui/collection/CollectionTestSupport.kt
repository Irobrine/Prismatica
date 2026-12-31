package desktop.ui.collection

import com.prism.music.data.ArtistBio
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.Relation
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import desktop.data.EmptyMusicSource
import desktop.data.ListeningData
import desktop.data.MusicSource
import desktop.data.Played
import desktop.scan.dedup.DedupController
import desktop.scan.dedup.DedupFileInfo
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

internal fun testSong(
    id: String,
    title: String = "Made-up $id",
    artist: String = "Made-up Artist",
    album: String? = null,
    albumId: String? = null,
    durationSec: Int = 180,
    isVideo: Boolean = false,
    explicit: Boolean = false,
    thumbnail: String? = null,
) = Song(
    id = id,
    title = title,
    artists = listOf(ArtistRef(artist, null)),
    album = album?.let { com.prism.music.data.model.AlbumRef(it, albumId) },
    durationSec = durationSec,
    thumbnail = thumbnail,
    isVideo = isVideo,
    explicit = explicit,
)

internal class TestListening(
    var genreMap: Map<String, String> = emptyMap(),
) : ListeningData {
    override suspend fun plays(since: Long): List<Played> = emptyList()
    override suspend fun liked(): List<Song> = emptyList()
    override suspend fun genres(songs: List<Song>, onBatch: (Map<String, String>) -> Unit) {
        onBatch(genreMap.filterKeys { id -> songs.any { it.id == id } })
    }
    override suspend fun bio(page: ArtistPage, locale: Locale): ArtistBio? = null
}

internal class TestMusicSource(
    var onPlaylist: (String) -> com.prism.music.data.model.CollectionPage = { id ->
        com.prism.music.data.model.CollectionPage(
            id, com.prism.music.data.model.CollectionKind.PLAYLIST, "", "", thumbnail = null, songs = emptyList(),
        )
    },
    var onAlbum: (String) -> com.prism.music.data.model.CollectionPage = { id ->
        com.prism.music.data.model.CollectionPage(
            id, com.prism.music.data.model.CollectionKind.ALBUM, "", "", thumbnail = null, songs = emptyList(),
        )
    },
) : MusicSource by EmptyMusicSource {
    override suspend fun playlist(id: String) = onPlaylist(id)
    override suspend fun album(id: String) = onAlbum(id)
}

internal class TestDedupController(
    var isEnabled: Boolean = true,
    initialGroups: List<Grouping.Group> = emptyList(),
    var outdated: Boolean = false,
) : DedupController {
    override val groups = MutableStateFlow(initialGroups)
    override val suggestions = MutableStateFlow<List<Relation>>(emptyList())
    override val pins = MutableStateFlow<Set<String>>(emptySet())
    override val relations = MutableStateFlow<List<Relation>>(emptyList())
    override val exclusions = MutableStateFlow<Set<String>>(emptySet())
    override val running = MutableStateFlow(false)
    override val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    override val indexOutdated = MutableStateFlow(outdated)
    override val failedCount = MutableStateFlow(0)
    val overrideCalls = ArrayList<Pair<DedupScope, Boolean?>>()

    override fun start(owner: String?, runId: String?) {}
    override fun stop(expectedRunId: String?, requireMatch: Boolean) {}
    override fun restoreInterrupted(expectedOwner: String?, expectedRunId: String?): Boolean = false
    override suspend fun refresh() {}
    override suspend fun confirm(a: String, b: String) {}
    override suspend fun addManual(a: String, b: String) {}
    override suspend fun separate(a: String, b: String) {}
    override suspend fun undoSeparation(a: String, b: String) {}
    override suspend fun removeMembership(a: String, b: String) {}
    override suspend fun mergeGroups(a: Collection<String>, b: Collection<String>) {}
    override suspend fun move(id: String, from: Collection<String>, to: Collection<String>) {}
    override suspend fun setPin(songId: String, on: Boolean) {}
    override suspend fun setExclusion(key: String, on: Boolean) {}
    override fun enabled(scope: DedupScope): Boolean = isEnabled
    override fun setOverride(scope: DedupScope, value: Boolean?) {
        overrideCalls += scope to value
        isEnabled = value ?: isEnabled
    }
    override fun views(scope: DedupScope, candidates: List<Candidate>): DedupViews =
        DedupViews(groups.value, candidates, isEnabled)
    override fun candidates(songs: List<Song>): List<Candidate> = songs.map { Candidate(it.id, it.isVideo) }
    override fun candidatesFor(ids: Collection<String>): List<Candidate> = ids.map { Candidate(it, false) }
    override fun representative(members: Set<String>): String? =
        if (members.isEmpty()) null else Representative.select(candidatesFor(members), members)
    override fun knownSongs(): Map<String, Song> = emptyMap()
    override suspend fun songsById(ids: List<String>): Map<String, Song> = emptyMap()
    override fun fileInfo(id: String): DedupFileInfo? = null
    override fun fileKey(songId: String): String? = null
    override fun qualityOf(id: String): Quality = Quality()
    override fun comparePair(a: Song, b: Song): Boolean = false
    override fun close() {}
}
