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
        put("lyrics_level", null)
        put("stream_ways", null)
        put("kept_scans", null)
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
        put("scan_files.json", null)
        listOf("enhance-vocals", "enhance-instrumentals", "enhance-external").forEach { put(it, BackupPart.DOWNLOADS) }
        put("stems", null)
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

    fun prefsPart(name: String): BackupPart? = if (name in PREFS) PREFS[name] else BackupPart.SETTINGS
    fun filePart(top: String): BackupPart? = if (top in FILES) FILES[top] else BackupPart.SETTINGS

    /** The part of a phone-backup entry (`shared_prefs/x.xml`, `files/a/b`), or null when it never travels. */
    fun partOf(entry: String): BackupPart? = when {
        entry.startsWith(SHARED_PREFS) -> prefsPart(entry.removePrefix(SHARED_PREFS).removeSuffix(".xml"))
        entry.startsWith(FILES_DIR) -> filePart(entry.removePrefix(FILES_DIR).substringBefore('/'))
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
    val PREFS_DIRS = listOf("prefs", "looks")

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
    )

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
        "exclusions" to emptyMap(),
        "looks" to mapOf("seasons_ended" to AndroidPrefs.Kind.SET),
        "icon_style" to mapOf("like_star" to AndroidPrefs.Kind.BOOLEAN, "rounded" to AndroidPrefs.Kind.BOOLEAN),
        // The phone's HistoryImports and ImportReminders keys, each with its kind there.
        "imports" to IMPORT_KINDS,
        "song_versions" to emptyMap(),
        "best_part_mine" to mapOf(AndroidPrefs.ANY_KEY to AndroidPrefs.Kind.LONG),
    )

    /** The desktop's own files and folders (no phone counterpart) by part. */
    val OWN: Map<String, BackupPart> = mapOf(
        "backdrops" to BackupPart.SETTINGS,
        "headphone_eq.json" to BackupPart.SETTINGS,
        "loudness.properties" to BackupPart.HISTORY,
        // Own covers and artist photos (milestone 4, B12): the pictures and what each is for.
        "covers" to BackupPart.LIBRARY,
    )

    /** What came in phone backups that the desktop doesn't use yet, kept with the backup's own paths. */
    const val PHONE_DIR = "phone"
}
