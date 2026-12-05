namespace PrismaticaBridge.Core.Library;

/// <summary>
/// The library database's schema (docs/pc-library-sync.md, "Architecture"), kept as C# so it needs no build step.
/// <c>PRAGMA user_version</c> is the schema's version; <see cref="Migrations"/>[i] takes a database from version i to
/// i + 1, forward only, each in one transaction. A database newer than <see cref="Version"/> isn't opened.
/// </summary>
public static class LibrarySchema
{
    /// <summary>The version this build writes.</summary>
    public static int Version => Migrations.Count;

    /// <summary>Step i: version i → i + 1. Only ever append.</summary>
    public static readonly IReadOnlyList<string> Migrations = new[]
    {
        // 0 → 1: the first schema. IF NOT EXISTS, so a half-made version 0 file (a crash before the first commit
        // can't leave one, but an older experiment could) still migrates.
        """
        CREATE TABLE IF NOT EXISTS meta(
            key   TEXT PRIMARY KEY,
            value TEXT NOT NULL
        ) WITHOUT ROWID;

        -- id is the FTS row id: an INTEGER PRIMARY KEY keeps it across VACUUM.
        CREATE TABLE IF NOT EXISTS songs(
            id           INTEGER PRIMARY KEY,
            song_id      TEXT NOT NULL UNIQUE,
            form_id      TEXT NOT NULL,
            title        TEXT NOT NULL,
            artists_json TEXT NOT NULL,
            album        TEXT NOT NULL,
            album_id     TEXT NOT NULL,
            duration_ms  INTEGER NOT NULL,
            flags        INTEGER NOT NULL,
            meta_rev     INTEGER NOT NULL,
            lufs         REAL,
            peak_db      REAL,
            loud_src     INTEGER NOT NULL,
            removed_at   INTEGER
        );
        CREATE INDEX IF NOT EXISTS songs_form ON songs(form_id);
        CREATE INDEX IF NOT EXISTS songs_album ON songs(album_id);
        CREATE INDEX IF NOT EXISTS songs_removed ON songs(removed_at);

        CREATE TABLE IF NOT EXISTS forms(
            form_id        TEXT PRIMARY KEY,
            path           TEXT NOT NULL,
            mime           TEXT NOT NULL,
            size           INTEGER NOT NULL,
            sha256         BLOB NOT NULL,
            fingerprint    TEXT NOT NULL DEFAULT '',
            rate           INTEGER NOT NULL DEFAULT 0,
            channels       INTEGER NOT NULL DEFAULT 0,
            frames         INTEGER NOT NULL DEFAULT 0,
            decoder_offset INTEGER NOT NULL DEFAULT 0,
            state          INTEGER NOT NULL,
            received       INTEGER NOT NULL DEFAULT 0
        );

        CREATE TABLE IF NOT EXISTS lists(
            list_id TEXT PRIMARY KEY,
            kind    INTEGER NOT NULL,
            title   TEXT NOT NULL,
            count   INTEGER NOT NULL,
            rev     INTEGER NOT NULL DEFAULT 0,
            ord     INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS list_songs(
            list_id TEXT NOT NULL,
            pos     INTEGER NOT NULL,
            song_id TEXT NOT NULL,
            PRIMARY KEY(list_id, pos)
        ) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS list_songs_song ON list_songs(song_id);

        CREATE TABLE IF NOT EXISTS lyrics(
            song_id      TEXT PRIMARY KEY,
            lyrics_hash  TEXT NOT NULL,
            audio_key    TEXT NOT NULL,
            language     TEXT NOT NULL,
            display_blob BLOB NOT NULL,
            extra_blob   BLOB NOT NULL,
            plan_blob    BLOB NOT NULL,
            plan_hash    INTEGER NOT NULL,
            wants_align  INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS align_results(
            song_id      TEXT NOT NULL,
            lyrics_hash  TEXT NOT NULL,
            audio_key    TEXT NOT NULL,
            plan_hash    INTEGER NOT NULL,
            settings_key TEXT NOT NULL DEFAULT '',
            fingerprint  TEXT NOT NULL,
            aligner      TEXT NOT NULL,
            separator    TEXT NOT NULL,
            used_vocals  INTEGER NOT NULL,
            raw_blob     BLOB NOT NULL,
            rms_blob     BLOB NOT NULL,
            final_blob   BLOB,
            delivered    INTEGER NOT NULL DEFAULT 0,
            created_at   INTEGER NOT NULL,
            PRIMARY KEY(song_id, lyrics_hash, audio_key, plan_hash)
        );
        CREATE INDEX IF NOT EXISTS align_results_waiting ON align_results(delivered, created_at);

        CREATE TABLE IF NOT EXISTS sound(
            key   TEXT PRIMARY KEY,
            value TEXT NOT NULL
        ) WITHOUT ROWID;

        CREATE TABLE IF NOT EXISTS art(
            song_id TEXT PRIMARY KEY,
            path    TEXT NOT NULL,
            size    INTEGER NOT NULL
        ) WITHOUT ROWID;

        CREATE TABLE IF NOT EXISTS stems(
            form_id TEXT PRIMARY KEY,
            size    INTEGER NOT NULL,
            used_at INTEGER NOT NULL
        ) WITHOUT ROWID;

        -- Search: rowid = songs.id; kept by the store in the same transaction as the song (no triggers: the text is
        -- normalized in C#, CJK split into characters so any part of a title matches).
        CREATE VIRTUAL TABLE IF NOT EXISTS fts_songs USING fts5(title, artists, album, tokenize = 'unicode61 remove_diacritics 2');
        """,

        // 1 → 2: what the decode check found for a whole form (LibraryStore.DecodeCheck): 0 still checking, 1 frame 0
        // placed (render streams may copy it), 2 not placed or not decodable (held, but it plays inline). Forms stored
        // before were taken as placed.
        """
        ALTER TABLE forms ADD COLUMN decode_check INTEGER NOT NULL DEFAULT 1;
        """,

        // 2 → 3: when the stems went to a phone (0: not yet). New stems (INSERT OR REPLACE) go back to 0 and are offered.
        """
        ALTER TABLE stems ADD COLUMN sent_at INTEGER NOT NULL DEFAULT 0;
        """,
        // 3 → 4: the lyrics came word by word (kind 3), so timing them here is only wanted when they didn't. Rows
        // stored before this are read as not timed (the next LIB_LYRICS for a song sets it right).
        """
        ALTER TABLE lyrics ADD COLUMN word_timed INTEGER NOT NULL DEFAULT 0;
        """,
    };
}
