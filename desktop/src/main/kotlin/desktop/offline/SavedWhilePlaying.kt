package desktop.offline

import com.prism.music.data.model.Song

/**
 * Library's "Saved while playing" (#159), adapted to the desktop's song cache: the songs that came to this computer
 * whole as they played (in [DesktopDownloads] as [KeptKind.CACHE] entries), so they play with no connection without
 * having been downloaded. The cache is cleared as room is needed ([SongCache] / [CacheRoom]).
 */
object SavedWhilePlaying {
    /**
     * Every key saved whole: the cache's finished entries whose file is still there (a length is known because the
     * desktop caches whole files only, never spans).
     */
    fun wholeKeys(downloads: DesktopDownloads): Set<String> =
        downloads.cached.value.filterTo(LinkedHashSet()) { downloads.hasFile(it) }

    /**
     * The songs that would play from [whole], given the picked versions ([picks]: song to the recording that plays in
     * its place). A song with a version picked counts by that version's bytes; files on this computer and feeds aren't
     * listed.
     */
    fun songIds(whole: Set<String>, picks: Map<String, String> = emptyMap()): Set<String> =
        (whole + picks.filterValues { it in whole }.keys)
            .filterTo(LinkedHashSet()) { (picks[it] ?: it) in whole && !it.startsWith(Song.LOCAL_PREFIX) && !it.startsWith(Song.RSS_PREFIX) }

    /** What of [ids] the page lists: not what Downloads lists already, nor songs marked Not for me (I402). */
    fun shown(ids: Set<String>, downloaded: (String) -> Boolean, notForMe: Set<String>): List<String> =
        ids.filterNot { downloaded(it) || it in notForMe }

    /** What [scan] finds; nothing when it fails. Leaving the page isn't failing: that says nothing yet. */
    suspend fun orNone(scan: suspend () -> List<Song>): List<Song> = try {
        scan()
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        emptyList()
    }

    /**
     * Lets go of [id]'s bytes so it's saved again only by playing again; a file the computer won't let go of stays.
     * Off the caller's thread.
     */
    fun remove(downloads: DesktopDownloads, id: String) {
        if (id in downloads.cached.value) downloads.removeCached(id)
    }

    /**
     * Most recently played first, without what Downloads lists already, songs marked Not for me, or what Prism has no
     * name for. Files from this computer and feed episodes aren't in the song cache.
     */
    fun list(downloads: DesktopDownloads, notForMe: Set<String> = emptySet(), picks: Map<String, String> = emptyMap()): List<Song> {
        val whole = wholeKeys(downloads)
        val ids = shown(songIds(whole, picks), downloads::isDownloaded, notForMe)
        val entries = downloads.cacheEntries().filter { it.song.id in ids }
        return entries
            .sortedWith(compareByDescending<DesktopDownloads.CachedSong> { it.lastPlayed }.thenBy { it.song.title.lowercase() })
            .map { it.song }
    }
}
