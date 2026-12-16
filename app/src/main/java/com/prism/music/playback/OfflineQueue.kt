package com.prism.music.playback

import com.prism.music.data.model.Song

/**
 * Where a queue starts when the phone is offline (#55, 1.8.9.5 C5: I124 #681, I177 #718, I238):
 * with no network, play, shuffle and skip pick only songs that play without one (a download,
 * a file on the phone, or a song cached whole).
 */
object OfflineQueue {
    /**
     * The place [songs] should start on, given the place asked for ([start]) and whether the queue plays shuffled.
     *
     * A tap keeps its own song when it plays offline; otherwise the next one after it that does, and if there's none,
     * the last one before it, so a queue whose on-phone songs are all earlier still starts. A shuffle picks among the
     * songs that play offline, so an offline shuffle of a mainly-streaming list still starts on the phone.
     *
     * [playable] is asked once per song, in order. [random] picks one of `0 until count` and exists for tests; the
     * default uses [kotlin.random.Random]. Null when not one song in the queue can play offline.
     */
    fun start(
        songs: List<Song>,
        start: Int,
        shuffle: Boolean,
        playable: (Song) -> Boolean,
        random: (Int) -> Int = { kotlin.random.Random.nextInt(it) },
    ): Int? {
        if (songs.isEmpty()) return null
        if (shuffle) {
            val here = songs.indices.filter { playable(songs[it]) }
            if (here.isEmpty()) return null
            return here[random(here.size).coerceIn(0, here.lastIndex)]
        }
        val from = start.coerceIn(0, songs.lastIndex)
        for (i in from..songs.lastIndex) if (playable(songs[i])) return i
        for (i in from - 1 downTo 0) if (playable(songs[i])) return i
        return null
    }

    /** [songs] with only those that play offline, in their own order (the notification card's shuffles use it). */
    fun onlyPlayable(songs: List<Song>, playable: (Song) -> Boolean): List<Song> =
        songs.filter(playable)

    /**
     * [songs] without the ones [available] says can't play, and where [startIndex] lands in what's left: the tapped
     * song when it is there, else the next one that is, else the last one before it. Null when none is left.
     */
    fun playable(songs: List<Song>, startIndex: Int, available: (Song) -> Boolean): Pair<List<Song>, Int>? {
        val keptAt = songs.indices.filter { available(songs[it]) }
        if (keptAt.isEmpty()) return null
        val from = startIndex.coerceIn(0, songs.lastIndex)
        // The tapped song or the next one that is here, else the last one before it.
        val at = keptAt.indexOfFirst { it >= from }.takeIf { it >= 0 } ?: keptAt.lastIndex
        return keptAt.map { songs[it] } to at
    }

    /**
     * I169: [songs] without the tracks YouTube greys out (`unavailable`), and where [startIndex] lands in what's left. The
     * song tapped to start ([startIndex], not when shuffling) stays even when greyed, as Prism's stream resolver can
     * often play it. A list that is all greyed, or has none, comes back as it is.
     */
    fun withoutGreyed(songs: List<Song>, startIndex: Int, shuffle: Boolean = false): Pair<List<Song>, Int>? {
        if (songs.none { it.unavailable } || songs.all { it.unavailable }) return songs to startIndex.coerceIn(0, (songs.size - 1).coerceAtLeast(0))
        val tappedId = if (shuffle) null else songs.getOrNull(startIndex)?.takeIf { it.unavailable }?.id
        return playable(songs, startIndex) { !it.unavailable || it.id == tappedId }
    }

    /**
     * From [from], steps with [step] (the player's next or previous window, in play order; a negative number ends it)
     * to the first place [ok] accepts. Null when there is none that way.
     */
    fun passOver(from: Int, step: (Int) -> Int, ok: (Int) -> Boolean): Int? {
        var i = step(from)
        while (i >= 0) {
            if (ok(i)) return i
            i = step(i)
        }
        return null
    }

    /** Offline-first on mobile data is effective only when the toggle is on, the phone is online, and the network is metered. */
    fun isOfflineFirst(offlineFirstMobile: Boolean, online: Boolean, metered: Boolean): Boolean =
        offlineFirstMobile && online && metered

    /**
     * Whether playback should skip a song because it's not on the phone:
     * true when offline or offline-first is effective, unless the song is live, following a host,
     * available offline, or explicitly allowed for a one-time play ([playOnceId]).
     */
    fun shouldSkipSong(
        online: Boolean,
        offlineFirst: Boolean,
        isLive: Boolean,
        followingHost: Boolean,
        availableOffline: Boolean,
        songId: String,
        playOnceId: String?,
    ): Boolean = (!online || offlineFirst) && !isLive && !followingHost && !availableOffline && songId != playOnceId
}
