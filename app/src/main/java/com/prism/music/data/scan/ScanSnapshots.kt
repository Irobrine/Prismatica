package com.prism.music.data.scan

import com.prism.music.data.model.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The payloads the individual scan runners keep in their checkpoint. Completed work itself stays in its normal store. */
@Serializable
data class SongPairSnapshot(val form: String, val song: String)

@Serializable
data class SongsScanSnapshot(
    val pairs: List<SongPairSnapshot>,
    /** The listener's "use mobile data" choice, not whether this moment happens to be on Wi-Fi. */
    val cellular: Boolean,
    /** A keep-up's walk (Keep sets scanned): one song at a time, waiting while music plays. */
    val gentle: Boolean = false,
)

@Serializable
data class SmartMeasureSnapshot(val ids: List<String>, val cellular: Boolean)

@Serializable
data class VideoScanSnapshot(
    val targets: List<Song>,
    val done: Set<String>,
    val width: Int,
    val listener: Boolean,
    /** A keep-up's walk (Keep sets scanned): each video only matched to its song, waiting while music plays. */
    val gentle: Boolean = false,
)

@Serializable
data class DedupScanSnapshot(val fileKeys: Set<String>)

@Serializable
data class LyricsScanSnapshot(
    /** Songs the pass had not got to when it was interrupted. */
    val left: List<Song>,
    val total: Int,
    val skipWait: Boolean,
    /** A Scan a set of songs pass works over its chosen catalogue instead of the downloads and phone files. */
    val songs: List<Song>? = null,
    /** A keep-up's pass (Keep sets scanned): one song at a time, waiting while music plays. */
    val gentle: Boolean = false,
)

@Serializable
data class FullScanSnapshot(
    val scope: String,
    val steps: List<String>,
    val at: Int,
    /** The listener's mobile-data choice when this chain started; restored steps must not broaden it. */
    val cellular: Boolean = false,
    /** A keep-up (Keep sets scanned): the steps over [only], the songs that joined the set, gently. */
    val keepUp: Boolean = false,
    val only: List<String> = emptyList(),
    /** A whole scan's set as it started: what its end marks as scanned ([com.prism.music.data.KeptScans]). */
    val ids: List<String>? = null,
)

internal val scanJson = Json { ignoreUnknownKeys = true }
