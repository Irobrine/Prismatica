package desktop.data.backup

/**
 * Which part of a backup each of the phone's saved-preference files and `files/` folders belongs to: the phone's own
 * table (data/Backup.kt, PREFS_PARTS and FILE_PARTS), so a phone backup's pieces land in the parts the listener picked
 * and go out again in the same parts. Null: never in a backup. Anything not named is Settings, as on the phone.
 * BackupPartsTest reads the phone's Backup.kt and fails when the two tables differ.
 */
object PhoneParts {
    /** The phone's preference files (`shared_prefs/<name>.xml`) by part. */
    val PREFS: Map<String, BackupPart?> = buildMap {
        put("family_look", null)
        listOf(
            "artist_prefs", "artist_thumbs", "playlist_covers", "library_order", "blend", "liked_playlist", "recent_collections",
            "song_versions", "song_metadata", "playlist_added",
        ).forEach { put(it, BackupPart.LIBRARY) }
        listOf(
            "dislikes", "exclusions", "for_you", "for_you_feedback", "discover", "release_radar", "search", "episode_progress", "episode_played", "best_part_mine",
            "dj_quick", "loudness", "lyric_offsets", "lyrics_choice", "lyrics_search_as",
            "romanize_songs", "video_sync", "local_album_tags", "local_lengths", "local_no_art", "lyrics_word_shift",
            "imports", "youtube_live", "snoozed_tracks", "snooze_play_counts", "milestones", "recap", "rewind", "home_cards",
        ).forEach { put(it, BackupPart.HISTORY) }
        listOf(
            "canvas_saved", "download_failures", "download_auto_retry", "download_formats", "smart_downloads", "download_standins",
            "lossless_links", "lossless_misses", "lossless_hidden", "lossless_alac", "download_skips", "kept_playlists",
            "download_removed_by_you", "download_added_times", "sing_instrumental", "download_sound_from",
        ).forEach { put(it, BackupPart.DOWNLOADS) }
        // The scans' saved results (song scans, video matches and the kept scans): a part of their own.
        listOf(
            "mix_tempo", "song_loudness", "song_loudness_version", "song_peak", "song_key", "mix_skipped",
            "video_list_songs", "download_lyrics", "kept_scans",
        ).forEach { put(it, BackupPart.SCANS) }
        put("lyrics_level", null)
        put("stream_ways", null)
        put("lastfm", null)
        put("spotify", BackupPart.ACCOUNTS)
        put("spotify_auth", null)
        listOf("discord", "connect_remote", "connect_handoff").forEach { put(it, null) }
        put("sync_link_addresses", null)
        listOf("like_waiting", "sync_received_likes").forEach { put(it, null) }
        put("cache_formats", null)
        put("session_heard", null)
        put("video_prepare", null)
        put("install", null)
        put("crashlog", null)
        put("migrations", null)
        listOf(
            "playback_service", "updates", "sing_engine", "sing_pace", "lock_screen_gate",
            "widget_state", "widget_options", "replay_widget", "home_shelf_ids", "premium_quality", "uploads",
        ).forEach { put(it, null) }
    }

    /** The folders (and files) right under the phone's `files/` by part. */
    val FILES: Map<String, BackupPart?> = buildMap {
        listOf("library", "blends", "covers", "offline", "artwork").forEach { put(it, BackupPart.LIBRARY) }
        put("lyrics-enhance", BackupPart.LIBRARY)
        listOf("rewind", "waves", "queue.json", "queue-place.json", "imports", "user_lyrics").forEach { put(it, BackupPart.HISTORY) }
        put("account", BackupPart.ACCOUNTS)
        put("spotify", BackupPart.ACCOUNTS)
        listOf("downloads", "canvas_saved").forEach { put(it, BackupPart.DOWNLOADS) }
        put("scan_files.json", BackupPart.SCANS)
        listOf("enhance-vocals", "enhance-instrumentals", "enhance-external").forEach { put(it, BackupPart.DOWNLOADS) }
        put("stems", BackupPart.VOCAL_STEMS)
        listOf("restore_pending", "models", "stems-quick", "enhance-models", "restore_downloads.json", "restore_settings.json", "restore_data_downloads.json").forEach { put(it, null) }
        put("datastore", null)
        listOf("crashes", "diagnostics", "lyrics-tags", "canvas_clips", "canvas_index.json").forEach { put(it, null) }
        put("migrations", null)
        put("translations", null)
        put("songs_from", null)
        put("plays_as", null)
        put("sync", null)
        listOf("dedup", "scan_checkpoints", "pc-library", "home", "lyrics-tags", "seasonal", "autoeq", "karaoke", "spotify_canvas.json", "Prism").forEach { put(it, null) }
        listOf("looks", "fonts", "backdrops").forEach { put(it, BackupPart.SETTINGS) }
    }

    /**
     * The parts the phone's scan results preferences had before Scan results was a part of its own ([BackupScans.PREFS_LEGACY]):
     * an older backup is read with the parts it was written with.
     */
    private val LEGACY: Map<String, BackupPart?> = mapOf(
        "mix_tempo" to BackupPart.HISTORY, "song_loudness" to BackupPart.HISTORY, "song_loudness_version" to BackupPart.HISTORY,
        "song_peak" to BackupPart.HISTORY, "song_key" to BackupPart.HISTORY, "mix_skipped" to BackupPart.SETTINGS,
        "video_list_songs" to BackupPart.SETTINGS, "download_lyrics" to BackupPart.DOWNLOADS,
    )

    fun prefsPart(name: String, split: Boolean = true): BackupPart? {
        if (!split) LEGACY[name]?.let { return it }
        return if (name in PREFS) PREFS[name] else BackupPart.SETTINGS
    }
    fun filePart(top: String, split: Boolean = true): BackupPart? {
        if (!split && top == "scan_files.json") return BackupPart.SETTINGS
        return if (top in FILES) FILES[top] else BackupPart.SETTINGS
    }

    /** The part of a phone-backup entry (`shared_prefs/x.xml`, `files/a/b`), or null when it never travels. */
    fun partOf(entry: String, split: Boolean = true): BackupPart? = when {
        entry.startsWith(SHARED_PREFS) -> prefsPart(entry.removePrefix(SHARED_PREFS).removeSuffix(".xml"), split)
        entry.startsWith(FILES_DIR) -> filePart(entry.removePrefix(FILES_DIR).substringBefore('/'), split)
        else -> null
    }

    const val SHARED_PREFS = "shared_prefs/"
    const val FILES_DIR = "files/"
}

/**
 * The desktop's own data and the part each piece belongs to. The phone's preference files the desktop keeps itself live
 * as JSON (android.content.FilePrefs) in [PREFS_DIRS]; everything else of a phone backup's that the desktop has no use
 * for yet is kept as it came in [PHONE_DIR], so phone to computer to phone loses nothing.
 */
object DesktopParts {
    /** Folders of preference files (`<name>.json`), each file in the part its phone name has ([PhoneParts.prefsPart]). */
    val PREFS_DIRS = listOf("prefs", "looks", "canvas")

    /** The canvas folders' own preference files (the rest of `canvas/` is saved data and caches, kept by [OWN]). */
    val CANVAS_PREFS: Set<String> = setOf("canvas_saved", "canvas_hidden")

    /**
     * The preference files the desktop keeps, by name, and the folder each lives in. A phone backup's file of one of
     * these names is read into it; any other is kept in [PHONE_DIR].
     */
    val PREFS_HOME: Map<String, String> = mapOf(
        "for_you_feedback" to "prefs", "exclusions" to "prefs", "for_you" to "prefs", "discover" to "prefs",
        "looks" to "looks", "icon_style" to "looks",
        // Bring your history's choices and last imports (desktop.data.imports.DesktopImports).
        "imports" to "prefs",
        // Song extras (milestone 4, B12): versions picked to play in a song's place, and the listener's own best parts.
        "song_versions" to "prefs", "best_part_mine" to "prefs",
        // The rest the desktop's shared modules keep in its prefs folder: recent searches, dislikes, podcasts,
        // lyrics, playlists, scans and the player's extra figures.
        "search" to "prefs", "dislikes" to "prefs", "episode_progress" to "prefs", "episode_played" to "prefs",
        "lyric_offsets" to "prefs", "lyrics_choice" to "prefs", "lyrics_search_as" to "prefs", "lyrics_word_shift" to "prefs",
        "romanize_songs" to "prefs", "video_sync" to "prefs", "local_album_tags" to "prefs", "local_lengths" to "prefs",
        "local_no_art" to "prefs", "youtube_live" to "prefs", "snoozed_tracks" to "prefs", "snooze_play_counts" to "prefs",
        "home_cards" to "prefs", "milestones" to "prefs", "blend" to "prefs", "song_metadata" to "prefs", "playlist_added" to "prefs",
        "library_order" to "prefs", "liked_playlist" to "prefs", "recent_collections" to "prefs",
        // Scan results (SCANS): the desktop's own song scan reads the same prefs names; YouTube figures and the kept
        // playlists' read records are kept here too.
        "mix_tempo" to "prefs", "song_loudness" to "prefs", "song_loudness_version" to "prefs", "song_peak" to "prefs",
        "song_key" to "prefs", "mix_skipped" to "prefs", "video_list_songs" to "prefs", "download_lyrics" to "prefs",
        "kept_scans" to "prefs", "loudness" to "prefs", "offline_mode" to "prefs", "eq_presets" to "prefs",
        // Downloads' listener memory (phone XML ↔ desktop JSON) and the sleep timer's saved choices.
        "kept_playlists" to "prefs", "download_skips" to "prefs", "download_auto_retry" to "prefs",
        "sleep_timer" to "prefs",
        // Wave 5 stores kept in the phone's preference names: artist choices, library order/search, genre playlists
        // and catalogue, SoundProof overrides/meta, download stand-ins/removed/sound-from, lossless matching, and
        // smart downloads' last-run times.
        "artist_prefs" to "prefs", "language" to "prefs",
        "custom_genre_playlists" to "prefs", "genre_catalog" to "prefs",
        "soundproof_local" to "prefs", "soundproof_meta" to "prefs",
        // Release Radar's phone-keyed scheduler/cache state (legacy root release_radar.json stays in OWN).
        "release_radar" to "prefs",
        "download_standins" to "prefs", "download_removed_by_you" to "prefs", "download_sound_from" to "prefs",
        "lossless_links" to "prefs", "lossless_misses" to "prefs", "lossless_hidden" to "prefs",
        "smart_downloads" to "prefs",
        // Canvas hides/blocks and saved covers, kept in `<data>/canvas` beside its data.
        "canvas_saved" to "canvas", "canvas_hidden" to "canvas",
    )

    /** Desktop preference files whose values have mixed phone kinds (a long per read key, a set per deleted key). */
    val MIXED_PHONE_PREFS: Set<String> = setOf("kept_playlists")

    /** The phone's HistoryImports and ImportReminders keys, each with its kind there (declared before [PHONE_KINDS] uses it). */
    private val IMPORT_KINDS: Map<String, AndroidPrefs.Kind> = buildMap {
        listOf("teach", "teach_set", "match_on_mobile", "like_on_account", "lastfm_unfinished").forEach { put(it, AndroidPrefs.Kind.BOOLEAN) }
        put("kept_likes", AndroidPrefs.Kind.SET)
        put("remind_months", AndroidPrefs.Kind.INT)
        com.prism.music.data.imports.ImportSource.entries.forEach { s ->
            put("count_${s.key}", AndroidPrefs.Kind.BOOLEAN)
            put("last_import_${s.key}", AndroidPrefs.Kind.LONG)
            put("reminded_${s.key}", AndroidPrefs.Kind.LONG)
        }
    }

    /**
     * The kinds of the values in the desktop's preference files that also go out as the phone's (`shared_prefs/<name>.xml`),
     * so the phone reads each with its own kind: the key named here is that kind, every other key text. Files not named
     * here go out only for the desktop (`desktop/`): their kinds on the phone aren't all text.
     */
    val PHONE_KINDS: Map<String, Map<String, AndroidPrefs.Kind>> = mapOf(
        "for_you_feedback" to emptyMap(),
        "for_you" to emptyMap(),
        "exclusions" to emptyMap(),
        // Discover's weekly mixes/offers are text; which songs were tried are epoch milliseconds.
        "discover" to mapOf(
            "week:*" to AndroidPrefs.Kind.STRING,
            "offered:*" to AndroidPrefs.Kind.STRING,
            "tried:*" to AndroidPrefs.Kind.LONG,
        ),
        "looks" to mapOf("seasons_ended" to AndroidPrefs.Kind.SET),
        "icon_style" to mapOf("like_star" to AndroidPrefs.Kind.BOOLEAN, "rounded" to AndroidPrefs.Kind.BOOLEAN),
        // The phone's HistoryImports and ImportReminders keys, each with its kind there.
        "imports" to IMPORT_KINDS,
        "song_versions" to emptyMap(),
        "best_part_mine" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        "dislikes" to mapOf("ids" to AndroidPrefs.Kind.SET),
        "episode_progress" to emptyMap(),
        "episode_played" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        "lyric_offsets" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        "lyrics_choice" to emptyMap(),
        "lyrics_search_as" to emptyMap(),
        "lyrics_word_shift" to emptyMap(),
        "romanize_songs" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.BOOLEAN),
        "video_sync" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        "local_album_tags" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.BOOLEAN),
        "local_lengths" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        // Local files' "no art" keys are booleans, and "<id>@" stamps are text (the suffix rule wins over ANY_KEY).
        "local_no_art" to mapOf(
            AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.BOOLEAN,
            "*@" to AndroidPrefs.Kind.STRING,
        ),
        "youtube_live" to mapOf(
            "on" to AndroidPrefs.Kind.BOOLEAN,
            "snapshot" to AndroidPrefs.Kind.STRING,
            "sent" to AndroidPrefs.Kind.SET,
            "guard_failures" to AndroidPrefs.Kind.INT,
            "guard_paused_until" to AndroidPrefs.Kind.LONG,
        ),
        "snoozed_tracks" to emptyMap(),
        "snooze_play_counts" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.INT),
        "home_cards" to emptyMap(),
        "blend" to mapOf(
            "who" to AndroidPrefs.Kind.STRING,
            "name" to AndroidPrefs.Kind.STRING,
            "both:*" to AndroidPrefs.Kind.BOOLEAN,
        ),
        "song_metadata" to emptyMap(),
        "playlist_added" to emptyMap(),
        "liked_playlist" to mapOf(
            "id" to AndroidPrefs.Kind.STRING,
            "title" to AndroidPrefs.Kind.STRING,
            "synced_at" to AndroidPrefs.Kind.LONG,
            "ids" to AndroidPrefs.Kind.SET,
        ),
        "recent_collections" to emptyMap(),
        // Milestones: when first looked at, seen milestone keys, last look and the day of it.
        "milestones" to mapOf(
            "since" to AndroidPrefs.Kind.LONG,
            "seen" to AndroidPrefs.Kind.SET,
            "looked" to AndroidPrefs.Kind.LONG,
            "looked_day" to AndroidPrefs.Kind.LONG,
        ),
        "song_loudness" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.FLOAT),
        "song_peak" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.FLOAT),
        "song_loudness_version" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.INT),
        "mix_skipped" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.BOOLEAN),
        "mix_tempo" to emptyMap(),
        "song_key" to emptyMap(),
        "video_list_songs" to emptyMap(),
        // The phone keeps epoch milliseconds here (`Downloads.kt`: `getLong`/`putLong`).
        "download_lyrics" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        // Kept scans: `marked_<SET>` booleans and `ids_<SET>` string sets (the suffix rule keeps "true"/"false" booleans).
        "kept_scans" to mapOf(
            "marked_*" to AndroidPrefs.Kind.BOOLEAN,
            "ids_*" to AndroidPrefs.Kind.SET,
        ),
        // Sleep timer choices (data/prefs/SleepTimerPrefs.kt): the phone's keys and kinds.
        "sleep_timer" to mapOf(
            "minutes" to AndroidPrefs.Kind.INT,
            "max_bpm" to AndroidPrefs.Kind.INT,
            "finish_song" to AndroidPrefs.Kind.BOOLEAN,
            "volume" to AndroidPrefs.Kind.FLOAT,
            "after_song" to AndroidPrefs.Kind.STRING,
            "fade_in" to AndroidPrefs.Kind.INT,
            "loop_after" to AndroidPrefs.Kind.BOOLEAN,
            "min_sleep_score" to AndroidPrefs.Kind.INT,
        ),
        "loudness" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.FLOAT),
        "download_skips" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.BOOLEAN),
        "download_auto_retry" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        "offline_mode" to mapOf("on" to AndroidPrefs.Kind.BOOLEAN),
        "eq_presets" to emptyMap(),
        // Library order, recent searches and the desktop's language pick (its restart time is epoch milliseconds).
        "library_order" to emptyMap(),
        "search" to emptyMap(),
        "language" to mapOf("restart_at" to AndroidPrefs.Kind.LONG),
        // Artist choices: favorites JSON text, signatures text, page colours ints, the one-time repair boolean.
        "artist_prefs" to mapOf(
            "favorites" to AndroidPrefs.Kind.STRING,
            "sig:*" to AndroidPrefs.Kind.STRING,
            "col:*" to AndroidPrefs.Kind.INT,
            "stars_repaired_182" to AndroidPrefs.Kind.BOOLEAN,
            AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.STRING,
        ),
        // Custom genre playlists and the MusicBrainz catalogue cache.
        "custom_genre_playlists" to mapOf("list" to AndroidPrefs.Kind.STRING),
        "genre_catalog" to mapOf(
            "mb_genres_v1" to AndroidPrefs.Kind.STRING,
            "mb_genres_fetched_at" to AndroidPrefs.Kind.LONG,
        ),
        // SoundProof overrides (white/black text) and sync metadata.
        "soundproof_local" to emptyMap(),
        "soundproof_meta" to mapOf(
            "last_sync_ms" to AndroidPrefs.Kind.LONG,
            "last_full_sync_ms" to AndroidPrefs.Kind.LONG,
            "artist_count" to AndroidPrefs.Kind.INT,
        ),
        // Release Radar's phone preference keys: scheduler times/turn, checked artists (JSON set), week and Deezer cache.
        "release_radar" to mapOf(
            "last_run" to AndroidPrefs.Kind.LONG,
            "checked" to AndroidPrefs.Kind.SET,
            "playlist_week" to AndroidPrefs.Kind.STRING,
            "turn" to AndroidPrefs.Kind.INT,
            "page_seen" to AndroidPrefs.Kind.LONG,
            "dz:*" to AndroidPrefs.Kind.STRING,
            "dz_at:*" to AndroidPrefs.Kind.LONG,
        ),
        // Downloads wave 5: stand-ins, removed-by-you booleans, the video sound map, lossless matching and misses.
        "download_standins" to emptyMap(),
        "download_removed_by_you" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.BOOLEAN),
        "download_sound_from" to emptyMap(),
        "lossless_links" to emptyMap(),
        "lossless_misses" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        "lossless_hidden" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.BOOLEAN),
        "smart_downloads" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
        // Canvas preferences: song/album/download ids as string sets (phone Canvas.kt).
        "canvas_saved" to mapOf(
            "ids" to AndroidPrefs.Kind.SET,
            "albums" to AndroidPrefs.Kind.SET,
            "downloads" to AndroidPrefs.Kind.SET,
        ),
        "canvas_hidden" to mapOf(
            "ids" to AndroidPrefs.Kind.SET,
            "loops" to AndroidPrefs.Kind.SET,
            "spotify" to AndroidPrefs.Kind.SET,
        ),
    )

    /** Desktop folders/files a phone backup's `files/...` entries restore into, by their phone prefix (dataDir relative). */
    val PHONE_LIVE: Map<String, String> = mapOf(
        "files/library/prism.json" to "library/prism.json",
        "files/waves" to "waves",
        "files/user_lyrics" to "user_lyrics",
        "files/rewind" to "rewind",
        "files/stems" to "sing/stems",
        "files/looks" to "looks",
        "files/fonts" to "fonts",
        "files/backdrops" to "backdrops",
        "files/offline" to "offline",
        // The phone's imports folder, RSS feeds and playlist mirrors the desktop keeps at the same names under library/.
        "files/imports" to "imports",
        "files/library/rss-shows.json" to "library/rss-shows.json",
        "files/library/playlist-mirrors.json" to "library/playlist-mirrors.json",
        // SoundProof's dump index and cache.
        "files/soundproof" to "soundproof",
        // Prism Account: the phone's files/account/profile.json + picture.jpg (the rest of Accounts stays refused).
        "files/account" to "account",
    )

    /** Live folders whose whole contents a restore replaces (the rest are moved in file by file). */
    val LIVE_REPLACE_DIRS = setOf("waves", "user_lyrics", "rewind", "fonts", "backdrops", "offline", "sing/stems", "account")

    /** The desktop's own files and folders (no phone counterpart) by part. */
    val OWN: Map<String, BackupPart> = mapOf(
        "backdrops" to BackupPart.SETTINGS,
        "headphone_eq.json" to BackupPart.SETTINGS,
        "loudness.properties" to BackupPart.HISTORY,
        // Own covers and artist photos (milestone 4, B12): the pictures and what each is for.
        "covers" to BackupPart.LIBRARY,
        // Prism Account (profile.json + picture.jpg): also written as the phone's files/account in a backup.
        "account" to BackupPart.ACCOUNTS,
        // The player's saved queue (desktop QueueStore v3 JSON; never the phone's queue.json format).
        "queue.json" to BackupPart.HISTORY,
        // Release Radar's own state on this computer (NewReleases' release_radar.json).
        "release_radar.json" to BackupPart.HISTORY,
        // Saved animated covers and clips with downloads (DesktopCanvasStore / DesktopClips).
        "canvas/saved" to BackupPart.DOWNLOADS,
        "canvas/saved_covers.json" to BackupPart.DOWNLOADS,
        "canvas/clips_saved" to BackupPart.DOWNLOADS,
        "canvas/clips_downloads.json" to BackupPart.DOWNLOADS,
        // Desktop downloads: the audio files and their index, plus saved offline videos.
        "downloads" to BackupPart.DOWNLOADS,
        "downloads.json" to BackupPart.DOWNLOADS,
        "video" to BackupPart.DOWNLOADS,
        // Bring your history's own state (desktop imports/library.json and spotify-library.json).
        "imports" to BackupPart.HISTORY,
        // Replay's notice clock state (desktop only; phone recap/rewind prefs stay under phone/).
        "replay_notices.json" to BackupPart.HISTORY,
        // SoundProof's dump index and cache.
        "soundproof" to BackupPart.SETTINGS,
        // Your files' index and covers, uploads' kept lists, and prefs/uploads.json (phone name "uploads" never
        // travels; handled as the desktop's own file instead of changing PhoneParts).
        "local_files.json" to BackupPart.LIBRARY,
        "local_art" to BackupPart.LIBRARY,
        "uploads.json" to BackupPart.LIBRARY,
        "prefs/uploads.json" to BackupPart.LIBRARY,
        // Spotify playlists mirrored into the desktop's shelf.
        "spotify/shelf.json" to BackupPart.LIBRARY,
    )

    /** What came in phone backups that the desktop doesn't use yet, kept with the backup's own paths. */
    const val PHONE_DIR = "phone"
}
