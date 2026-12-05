using System.Globalization;
using System.Text;
using System.Text.Json;
using Microsoft.Data.Sqlite;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Library;

/// <summary>
/// What the decode check (<c>DecodeProbe</c>, before LIB_FILE_DONE) found for a whole form. Only a form that decodes and
/// whose frame 0 was placed may be copied by render streams (LIB_HAVE bit 0); the others are held but play inline.
/// </summary>
public enum DecodeCheck : byte
{
    /// <summary>The file is whole and checked by SHA-256, the decode check is still running (a crash here: sent again).</summary>
    Pending = 0,
    /// <summary>Decodes, and its offset (<see cref="StoredForm.DecoderOffset"/>) was found.</summary>
    OffsetFound = 1,
    /// <summary>Decodes but frame 0 couldn't be placed, or doesn't decode (<see cref="FormState.Undecodable"/>).</summary>
    NotPlaced = 2,
}

/// <summary>LIB_HAVE bits beyond <see cref="LibHaveFlags"/>'s (docs/pc-library-sync.md, "Protocol").</summary>
public static class LibraryInventoryFlags
{
    /// <summary>
    /// Bit 5: the PC holds the form's whole file (the phone needn't send it again), but it can't be copied by a render
    /// stream (it doesn't decode here, or its frame 0 couldn't be placed): bit 0 is never set with it.
    /// </summary>
    public const LibHaveFlags HeldNotPlayable = (LibHaveFlags)(1 << 5);
}

/// <summary>An album the library holds (songs grouped by album id), for the PC's player.</summary>
public sealed record LibraryAlbum(string AlbumId, string Title, string Artist, int SongCount);

/// <summary>An artist the library holds (by artist id, or by name when the phone has no id), for the PC's player.</summary>
public sealed record LibraryArtist(string ArtistId, string Name, int SongCount);

/// <summary>
/// What the PC's store offers beyond <see cref="ILibraryStore"/>: the state LIBRARY carries, browsing for the player
/// (all songs, a list's songs paged, albums, artists), the stems kept for Sing and the offline aligner (capped, least
/// recently used go first) and the removal grace by the clock.
/// </summary>
public interface ILibraryStoreExtras
{
    /// <summary>LIBRARY's state: <see cref="LibraryState.DiskFull"/> once a file didn't fit (until one does, the cap changes or a purge frees room).</summary>
    LibraryState State { get; }

    /// <summary>Songs held (removed ones never).</summary>
    int SongCount();

    /// <summary>Songs <paramref name="first"/>.. by title.</summary>
    IReadOnlyList<StoredSong> Songs(int first, int count);

    /// <summary>A list's songs <paramref name="first"/>.. in its order (removed songs and songs without details left out).</summary>
    IReadOnlyList<StoredSong> ListSongsPage(string listId, int first, int count);

    IReadOnlyList<LibraryAlbum> Albums();

    IReadOnlyList<StoredSong> AlbumSongs(string albumId);

    IReadOnlyList<LibraryArtist> Artists();

    /// <summary>Songs by an artist (<see cref="LibraryArtist.ArtistId"/>).</summary>
    IReadOnlyList<StoredSong> ArtistSongs(string artistId);

    /// <summary>Where a form's stems go (<c>.v.pcm</c> vocals, <c>.i.pcm</c> instrumental).</summary>
    string StemsPath(string formId, bool vocals);

    /// <summary>Records stems written for a form (both files, <paramref name="bytes"/> together).</summary>
    void SetStems(string formId, ulong bytes, DateTimeOffset now);

    bool HasStems(string formId);

    /// <summary>The stems were used now (they go last when the stems' cap is reached).</summary>
    void TouchStems(string formId, DateTimeOffset now);

    /// <summary>
    /// The stems a phone hasn't fetched yet (one entry per form, where a song in the library holds it), least recently
    /// used first, at most <paramref name="limit"/>.
    /// </summary>
    IReadOnlyList<StemToSend> StemsToSend(int limit);

    /// <summary>How many sets of stems are still to be sent (the window's Send button).</summary>
    uint StemsToSendCount();

    /// <summary>The stem went to a phone: it isn't offered again (a new separation writes it again, which makes it due).</summary>
    void StemSent(string formId, DateTimeOffset now);

    void RemoveStems(string formId);

    /// <summary>Deletes the least recently used stems until they take at most <paramref name="cap"/> bytes; returns how many forms' stems went.</summary>
    int EvictStems(ulong cap);

    /// <summary><see cref="ILibraryStore.PurgeRemoved"/> for songs removed more than <see cref="LibraryStore.RemovalGrace"/> before <paramref name="now"/>.</summary>
    int PurgeExpired(DateTimeOffset now);

    /// <summary>What the decode check found for a form (null: no such form, or still coming in).</summary>
    DecodeCheck? FormDecodeCheck(string formId);

    /// <summary>
    /// Whole forms that didn't play from this PC: <see cref="FormState.Undecodable"/>, or <see cref="FormState.Complete"/>
    /// with <see cref="DecodeCheck.NotPlaced"/>. Their check is run again with the current decoders.
    /// </summary>
    IReadOnlyList<StoredFormRecheck> FormsToRecheck();

    /// <summary>A render stream may copy the form: whole, decodable and its frame 0 placed (LIB_HAVE bit 0).</summary>
    bool IsCopyable(string formId);

    /// <summary>
    /// Keeps the PC's own final word timing (<c>AlignFinish.Serialize</c>) with the result for these keys; false when
    /// there's no such result (any more). Doesn't change the inventory.
    /// </summary>
    bool SetResultFinal(string songId, string lyricsHash, string audioKey, uint planHash, byte[] blob);

    /// <summary>The newest result's final word timing for a song (delivered or not), or null when none was kept.</summary>
    StoredResultFinal? ResultFinal(string songId);
}

/// <summary>A result's final word timing as the PC finished it (<c>align_results.final_blob</c>) and the keys it was made for.</summary>
public sealed record StoredResultFinal(string SongId, string LyricsHash, string AudioKey, uint PlanHash, ulong CreatedUnixMs, byte[] Blob);

/// <summary>
/// A whole form whose decode check is worth running again (the decoders changed since it was stored), and the song that
/// holds it ("" when no song does).
/// </summary>
public sealed record StoredFormRecheck(StoredForm Form, string SongId);

/// <summary>
/// The PC's copy of the phone's library (docs/pc-library-sync.md, package 1): SQLite in WAL mode under
/// <see cref="Root"/>, with the files beside it (<see cref="LibraryPaths"/>).
/// <para>
/// Thread safety: every operation opens its own pooled connection. Writes are serialized by one lock and run in one
/// transaction each (files it deletes go after the commit, still under the lock); reads run in a deferred transaction,
/// so they see one snapshot and, thanks to WAL, never wait for a writer. <see cref="Changed"/> is raised after the
/// lock is released.
/// </para>
/// </summary>
public sealed class LibraryStore : ILibraryStore, ILibraryStoreExtras
{
    /// <summary>How long a removed song's files are kept (they come back with it if it returns).</summary>
    public static readonly TimeSpan RemovalGrace = TimeSpan.FromDays(30);

    /// <summary>The stems' own cap (the design's 10 GB).</summary>
    public const ulong DefaultStemsCap = 10UL * 1024 * 1024 * 1024;

    /// <summary>The default cap: this share of the disk's free space when the library is created.</summary>
    public const double DefaultCapShare = 0.8;

    private static readonly byte[] NoSha = new byte[LibraryProtocol.Sha256Length];

    private const string SongColumns =
        "s.song_id, s.form_id, s.title, s.artists_json, s.album, s.album_id, s.duration_ms, s.flags, s.meta_rev, s.lufs, s.peak_db, s.loud_src, s.removed_at";

    private readonly string _connectionString;
    private readonly Func<string, ulong?> _freeSpace;
    private readonly object _writeLock = new();
    private ulong _cap;
    private volatile bool _diskFull;
    private volatile bool _disposed;

    /// <summary>Test hook: called at named points inside a write's transaction (throw to simulate a crash there).</summary>
    internal Action<string>? Fault;

    /// <summary>
    /// Opens (or creates) the library in <paramref name="root"/> (null: <see cref="LibraryPaths.DefaultRoot"/>),
    /// migrating its database forward. <paramref name="freeSpace"/> gives a folder's free bytes (null: unknown); tests
    /// pass their own.
    /// </summary>
    public LibraryStore(string? root = null, Func<string, ulong?>? freeSpace = null)
    {
        Root = LibraryPaths.ResolveRoot(root);
        _freeSpace = freeSpace ?? DiskFreeSpace;
        Directory.CreateDirectory(Root);
        Directory.CreateDirectory(Path.Combine(Root, LibraryPaths.AudioFolder));
        Directory.CreateDirectory(Path.Combine(Root, LibraryPaths.ArtFolder));
        Directory.CreateDirectory(Path.Combine(Root, LibraryPaths.StemsFolder));
        _connectionString = new SqliteConnectionStringBuilder
        {
            DataSource = LibraryPaths.Database(Root),
            Mode = SqliteOpenMode.ReadWriteCreate,
            Pooling = true,
            DefaultTimeout = 30,
        }.ToString();

        Migrate();
        BackfillWordTiming();

        string? id = null;
        string? cap = null;
        Write(tx =>
        {
            tx.Changed = false;
            id = tx.Meta("library_id");
            if (string.IsNullOrEmpty(id))
            {
                id = Guid.NewGuid().ToString("D");
                tx.SetMeta("library_id", id);
            }
            cap = tx.Meta("cap");
            if (cap is null)
            {
                ulong? free = _freeSpace(Root);
                cap = (free is ulong f ? (ulong)(f * DefaultCapShare) : ulong.MaxValue).ToString(CultureInfo.InvariantCulture);
                tx.SetMeta("cap", cap);
            }
            return 0;
        });
        LibraryId = id!;
        _cap = ulong.Parse(cap!, CultureInfo.InvariantCulture);
    }

    public string LibraryId { get; }

    public string Root { get; }

    public event Action? Changed;

    public ulong Cap
    {
        get => Interlocked.Read(ref _cap);
        set => Write(tx =>
        {
            tx.SetMeta("cap", value.ToString(CultureInfo.InvariantCulture));
            Interlocked.Exchange(ref _cap, value);
            _diskFull = false;
            return 0;
        });
    }

    public LibraryState State => _diskFull ? LibraryState.DiskFull : LibraryState.Ready;

    // ---- Usage and room

    public LibraryUsage Usage() => Read(tx =>
    {
        using var cmd = tx.Command("""
            SELECT (SELECT COALESCE(SUM(CASE WHEN state = 0 THEN received ELSE size END), 0) FROM forms),
                   (SELECT COALESCE(SUM(size), 0) FROM art),
                   (SELECT COALESCE(SUM(size), 0) FROM stems),
                   (SELECT COUNT(*) FROM songs WHERE removed_at IS NULL),
                   (SELECT COUNT(*) FROM align_results WHERE delivered = 0)
            """);
        using var r = cmd.ExecuteReader();
        r.Read();
        ulong used = (ulong)r.GetInt64(0) + (ulong)r.GetInt64(1) + (ulong)r.GetInt64(2);
        return new LibraryUsage(used, _freeSpace(Root) ?? 0, Cap, (uint)r.GetInt64(3), tx.Revision(), (uint)r.GetInt64(4));
    });

    public bool HasRoomFor(ulong bytes)
    {
        LibraryUsage usage = Usage();
        ulong? free = _freeSpace(Root);
        bool fits = usage.BytesUsed <= Cap && bytes <= Cap - usage.BytesUsed && (free is not ulong f || bytes <= f);
        bool was = _diskFull;
        _diskFull = !fits;
        if (was != _diskFull) Changed?.Invoke();
        return fits;
    }

    // ---- Inventory

    public InventoryPage Inventory(uint first, int count) => Read(tx =>
    {
        uint revision = tx.Revision();
        uint total = (uint)tx.Long("SELECT COUNT(*) FROM songs WHERE removed_at IS NULL");
        var entries = new List<LibHaveEntry>();
        if (count > 0)
        {
            using var cmd = tx.Command("""
                SELECT s.song_id, s.form_id, f.sha256, f.state, s.meta_rev, l.lyrics_hash,
                       EXISTS(SELECT 1 FROM art a WHERE a.song_id = s.song_id),
                       EXISTS(SELECT 1 FROM align_results r WHERE r.song_id = s.song_id AND r.delivered = 0),
                       EXISTS(SELECT 1 FROM stems st WHERE st.form_id = s.form_id),
                       f.decode_check
                FROM songs s
                LEFT JOIN forms f ON f.form_id = s.form_id
                LEFT JOIN lyrics l ON l.song_id = s.song_id
                WHERE s.removed_at IS NULL
                ORDER BY s.song_id
                LIMIT $n OFFSET $first
                """, ("$n", count), ("$first", (long)first));
            using var r = cmd.ExecuteReader();
            while (r.Read())
            {
                var flags = LibHaveFlags.None;
                byte[] sha = NoSha;
                if (!r.IsDBNull(2))
                {
                    sha = (byte[])r[2];
                    flags |= HeldFlags((FormState)r.GetInt64(3), (DecodeCheck)r.GetInt64(9));
                }
                if (!r.IsDBNull(5)) flags |= LibHaveFlags.Lyrics;
                if (r.GetInt64(6) != 0) flags |= LibHaveFlags.Cover;
                if (r.GetInt64(7) != 0) flags |= LibHaveFlags.ResultWaiting;
                if (r.GetInt64(8) != 0) flags |= LibHaveFlags.Stems;
                entries.Add(new LibHaveEntry(r.GetString(0), r.GetString(1), sha, (uint)r.GetInt64(4), r.IsDBNull(5) ? "" : r.GetString(5), flags));
            }
        }
        return new InventoryPage(revision, total, first, entries);
    });

    // ---- Songs

    public void UpsertSong(LibSongMessage song) => Write(tx =>
    {
        string? oldForm = tx.String("SELECT form_id FROM songs WHERE song_id = $s", ("$s", song.SongId));
        long id = tx.Long("""
            INSERT INTO songs(song_id, form_id, title, artists_json, album, album_id, duration_ms, flags, meta_rev, lufs, peak_db, loud_src, removed_at)
            VALUES($s, $f, $t, $a, $al, $ai, $d, $fl, $r, $lu, $p, $ls, NULL)
            ON CONFLICT(song_id) DO UPDATE SET form_id = $f, title = $t, artists_json = $a, album = $al, album_id = $ai,
                duration_ms = $d, flags = $fl, meta_rev = $r, lufs = $lu, peak_db = $p, loud_src = $ls, removed_at = NULL
            RETURNING id
            """,
            ("$s", song.SongId), ("$f", song.FormId), ("$t", song.Title), ("$a", ArtistsJson(song.Artists)), ("$al", song.Album),
            ("$ai", song.AlbumId), ("$d", song.DurationMs), ("$fl", (long)song.Flags), ("$r", song.DetailsRevision),
            ("$lu", Real(song.Lufs)), ("$p", Real(song.PeakDb)), ("$ls", song.LoudnessSource));
        Fault?.Invoke("UpsertSong");
        tx.Exec("DELETE FROM fts_songs WHERE rowid = $id", ("$id", id));
        tx.Exec("INSERT INTO fts_songs(rowid, title, artists, album) VALUES($id, $t, $a, $al)",
            ("$id", id), ("$t", SearchText.Index(song.Title)),
            ("$a", SearchText.Index(string.Join(" ", (song.Artists ?? Array.Empty<LibArtist>()).Select(a => a.Name)))),
            ("$al", SearchText.Index(song.Album)));
        if (oldForm is not null && oldForm != song.FormId &&
            tx.Long("SELECT COUNT(*) FROM songs WHERE form_id = $f", ("$f", oldForm)) == 0)
            DeleteForm(tx, oldForm);
        tx.Bump = true;
        return 0;
    });

    public StoredSong? Song(string songId) => Read(tx =>
        tx.Songs($"SELECT {SongColumns} FROM songs s WHERE s.song_id = $s", ("$s", songId)).FirstOrDefault());

    public IReadOnlyList<StoredSong> Search(string query, int limit)
    {
        string match = SearchText.Query(query);
        if (match.Length == 0 || limit <= 0) return Array.Empty<StoredSong>();
        try
        {
            return Read(tx => tx.Songs($"""
                SELECT {SongColumns} FROM fts_songs JOIN songs s ON s.id = fts_songs.rowid
                WHERE fts_songs MATCH $q AND s.removed_at IS NULL
                ORDER BY bm25(fts_songs, 10.0, 5.0, 2.0), s.title COLLATE NOCASE, s.song_id
                LIMIT $n
                """, ("$q", match), ("$n", limit)));
        }
        catch (SqliteException)
        {
            // A query FTS5 can't parse finds nothing (the words are quoted, so this shouldn't happen).
            return Array.Empty<StoredSong>();
        }
    }

    // ---- Lists

    public void ReplaceLists(LibListsMessage lists) => Write(tx =>
    {
        var keep = new HashSet<string>();
        int ord = 0;
        foreach (LibListEntry l in lists.Lists ?? Array.Empty<LibListEntry>())
        {
            if (!keep.Add(l.ListId)) continue;
            tx.Exec("""
                INSERT INTO lists(list_id, kind, title, count, rev, ord) VALUES($l, $k, $t, $c, 0, $o)
                ON CONFLICT(list_id) DO UPDATE SET kind = $k, title = $t, count = $c, ord = $o
                """, ("$l", l.ListId), ("$k", (long)l.Kind), ("$t", l.Title), ("$c", l.Count), ("$o", ord++));
        }
        foreach (string gone in tx.Strings("SELECT list_id FROM lists"))
        {
            if (keep.Contains(gone)) continue;
            tx.Exec("DELETE FROM list_songs WHERE list_id = $l", ("$l", gone));
            tx.Exec("DELETE FROM lists WHERE list_id = $l", ("$l", gone));
        }
        tx.SetMeta("lists_rev", lists.Revision.ToString(CultureInfo.InvariantCulture));
        return 0;
    });

    public void ReplaceListSongs(string listId, uint revision, IReadOnlyList<string> songIds) => Write(tx =>
    {
        tx.Exec("DELETE FROM list_songs WHERE list_id = $l", ("$l", listId));
        Fault?.Invoke("ReplaceListSongs");
        using (var insert = tx.Command("INSERT OR REPLACE INTO list_songs(list_id, pos, song_id) VALUES($l, $p, $s)",
                   ("$l", listId), ("$p", 0), ("$s", "")))
        {
            for (int i = 0; i < songIds.Count; i++)
            {
                insert.Parameters["$p"].Value = i;
                insert.Parameters["$s"].Value = songIds[i];
                insert.ExecuteNonQuery();
            }
        }
        tx.Exec("UPDATE lists SET rev = $r WHERE list_id = $l", ("$r", revision), ("$l", listId));
        // A song in a list is back, whatever LIB_REMOVE said before.
        int back = tx.Exec("""
            UPDATE songs SET removed_at = NULL
            WHERE removed_at IS NOT NULL AND song_id IN (SELECT song_id FROM list_songs WHERE list_id = $l)
            """, ("$l", listId));
        if (back > 0) tx.Bump = true;
        return 0;
    });

    public IReadOnlyList<LibListEntry> Lists() => Read(tx =>
    {
        var lists = new List<LibListEntry>();
        using var cmd = tx.Command("SELECT list_id, kind, title, count FROM lists ORDER BY ord");
        using var r = cmd.ExecuteReader();
        while (r.Read())
            lists.Add(new LibListEntry(r.GetString(0), (LibListKind)r.GetInt64(1), r.GetString(2), (uint)r.GetInt64(3)));
        return lists;
    });

    public IReadOnlyList<string> ListSongs(string listId) => Read(tx => tx.Strings("""
        SELECT ls.song_id FROM list_songs ls JOIN songs s ON s.song_id = ls.song_id
        WHERE ls.list_id = $l AND s.removed_at IS NULL ORDER BY ls.pos
        """, ("$l", listId)));

    // ---- Removal

    public void MarkRemoved(IReadOnlyList<string> songIds, DateTimeOffset now) => Write(tx =>
    {
        int n = 0;
        foreach (string id in songIds)
            n += tx.Exec("UPDATE songs SET removed_at = $t WHERE song_id = $s AND removed_at IS NULL",
                ("$t", now.ToUnixTimeMilliseconds()), ("$s", id));
        tx.Bump = n > 0;
        tx.Changed = n > 0;
        return 0;
    });

    public int PurgeRemoved(DateTimeOffset olderThan)
    {
        int purged = Write(tx =>
        {
            var songs = new List<(long Id, string SongId, string FormId)>();
            using (var cmd = tx.Command("SELECT id, song_id, form_id FROM songs WHERE removed_at IS NOT NULL AND removed_at < $t",
                       ("$t", olderThan.ToUnixTimeMilliseconds())))
            using (var r = cmd.ExecuteReader())
                while (r.Read()) songs.Add((r.GetInt64(0), r.GetString(1), r.GetString(2)));
            foreach (var s in songs)
            {
                tx.Exec("DELETE FROM songs WHERE id = $id", ("$id", s.Id));
                tx.Exec("DELETE FROM fts_songs WHERE rowid = $id", ("$id", s.Id));
                tx.Exec("DELETE FROM lyrics WHERE song_id = $s", ("$s", s.SongId));
                tx.Exec("DELETE FROM align_results WHERE song_id = $s", ("$s", s.SongId));
                tx.Exec("DELETE FROM list_songs WHERE song_id = $s", ("$s", s.SongId));
                string? art = tx.String("SELECT path FROM art WHERE song_id = $s", ("$s", s.SongId));
                if (art is not null)
                {
                    tx.Exec("DELETE FROM art WHERE song_id = $s", ("$s", s.SongId));
                    tx.DeleteAfter(LibraryPaths.Resolve(Root, art));
                }
            }
            foreach (string form in songs.Select(s => s.FormId).Distinct())
                if (tx.Long("SELECT COUNT(*) FROM songs WHERE form_id = $f", ("$f", form)) == 0)
                    DeleteForm(tx, form);
            tx.Changed = songs.Count > 0;
            return songs.Count;
        });
        if (purged > 0) _diskFull = false;
        return purged;
    }

    public int PurgeExpired(DateTimeOffset now) => PurgeRemoved(now - RemovalGrace);

    // ---- Forms

    public StoredForm? Form(string formId) => Read(tx => ReadForm(tx, formId));

    public StoredForm BeginForm(LibFileMessage file) => Write(tx =>
    {
        string relative = LibraryPaths.AudioRelative(file.FormId, file.Extension);
        string final = LibraryPaths.Resolve(Root, relative);
        string part = LibraryPaths.Part(final);
        byte[] sha = file.Sha256.ToArray();
        StoredForm? existing = ReadForm(tx, file.FormId);
        if (existing is not null)
        {
            bool sameSha = existing.Sha256.Span.SequenceEqual(sha);
            // A form whose decode check never finished (a crash during it) is taken again from the start.
            bool checkedWhole = existing.State != FormState.Partial &&
                tx.Long("SELECT decode_check FROM forms WHERE form_id = $f", ("$f", file.FormId)) != (long)DecodeCheck.Pending;
            if (checkedWhole && sameSha && File.Exists(existing.Path))
            {
                tx.Changed = false;
                return existing;
            }
            string existingFinal = existing.State == FormState.Partial ? existing.Path[..^LibraryPaths.PartSuffix.Length] : existing.Path;
            if (existing.State == FormState.Partial && sameSha && existingFinal == final && existing.Size == file.Size)
            {
                long length = File.Exists(part) ? new FileInfo(part).Length : 0;
                if ((ulong)length > file.Size)
                {
                    using (File.Create(part)) { }
                    length = 0;
                }
                tx.Exec("UPDATE forms SET received = $r WHERE form_id = $f", ("$r", length), ("$f", file.FormId));
                tx.Changed = (ulong)length != existing.Received;
                return existing with { Received = (ulong)length };
            }
            // Something else is coming for this form: start again.
            TryDelete(LibraryPaths.Part(existingFinal));
            if (existing.State != FormState.Partial) tx.DeleteAfter(existingFinal);
        }
        Directory.CreateDirectory(Path.GetDirectoryName(final)!);
        using (File.Create(part)) { }
        tx.Exec("""
            INSERT OR REPLACE INTO forms(form_id, path, mime, size, sha256, fingerprint, rate, channels, frames, decoder_offset, state, received, decode_check)
            VALUES($f, $p, $m, $z, $h, '', 0, 0, 0, 0, $st, 0, 0)
            """, ("$f", file.FormId), ("$p", relative), ("$m", file.Mime), ("$z", file.Size), ("$h", sha), ("$st", (long)FormState.Partial));
        tx.Bump = true;
        return new StoredForm(file.FormId, part, file.Mime, file.Size, sha, "", 0, 0, 0, 0, FormState.Partial, 0);
    });

    public void FormReceived(string formId, ulong received) => Write(tx =>
    {
        int n = tx.Exec("UPDATE forms SET received = $r WHERE form_id = $f AND state = $st",
            ("$r", received), ("$f", formId), ("$st", (long)FormState.Partial));
        tx.Changed = n > 0;
        return 0;
    });

    /// <summary>
    /// <see cref="ILibraryStore.CompleteForm"/> with what the decode check found: <see cref="FormState.Complete"/>
    /// counts as placed, <see cref="FormState.Undecodable"/> as not.
    /// </summary>
    public StoredForm CompleteForm(string formId, string fingerprint, uint sampleRate, byte channels, ulong frames, long decoderOffset, FormState state) =>
        CompleteForm(formId, fingerprint, sampleRate, channels, frames, decoderOffset, state,
            state == FormState.Complete ? DecodeCheck.OffsetFound : DecodeCheck.NotPlaced);

    /// <summary>
    /// The file is whole and its SHA-256 checked: renames the <c>.part</c> (when it's still there) and records what the
    /// decoder found. <paramref name="check"/>: <see cref="DecodeCheck.Pending"/> while the decode check runs (the form
    /// is held by no LIB_HAVE bit, and a LIB_FILE for it starts again), then the check's answer; an
    /// <see cref="FormState.Undecodable"/> form is never <see cref="DecodeCheck.OffsetFound"/>.
    /// </summary>
    public StoredForm CompleteForm(string formId, string fingerprint, uint sampleRate, byte channels, ulong frames, long decoderOffset, FormState state,
        DecodeCheck check) => Write(tx =>
    {
        if (state == FormState.Partial) throw new ArgumentException("a completed form can't be partial", nameof(state));
        if (state == FormState.Undecodable && check == DecodeCheck.OffsetFound) check = DecodeCheck.NotPlaced;
        string relative = tx.String("SELECT path FROM forms WHERE form_id = $f", ("$f", formId))
            ?? throw new InvalidOperationException($"no form {formId}");
        string final = LibraryPaths.Resolve(Root, relative);
        string part = LibraryPaths.Part(final);
        if (File.Exists(part)) File.Move(part, final, overwrite: true);
        else if (!File.Exists(final)) throw new FileNotFoundException("the form's file is missing", part);
        long size = new FileInfo(final).Length;
        tx.Exec("""
            UPDATE forms SET size = $z, received = $z, fingerprint = $fp, rate = $r, channels = $c, frames = $fr, decoder_offset = $o, state = $st,
                decode_check = $dc
            WHERE form_id = $f
            """, ("$z", size), ("$fp", fingerprint), ("$r", sampleRate), ("$c", channels), ("$fr", frames), ("$o", decoderOffset),
            ("$st", (long)state), ("$dc", (long)check), ("$f", formId));
        tx.Bump = true;
        return ReadForm(tx, formId)!;
    });

    public DecodeCheck? FormDecodeCheck(string formId) => Read(tx =>
    {
        using var cmd = tx.Command("SELECT state, decode_check FROM forms WHERE form_id = $f", ("$f", formId));
        using var r = cmd.ExecuteReader();
        if (!r.Read() || (FormState)r.GetInt64(0) == FormState.Partial) return (DecodeCheck?)null;
        return (DecodeCheck)r.GetInt64(1);
    });

    /// <summary>
    /// <see cref="ILibraryStore.SetDecodeCheck"/>: <see cref="DecodeCheck.OffsetFound"/> makes the form
    /// <see cref="FormState.Complete"/> with the decoder's figures; any other answer leaves its state as it was. Nothing is
    /// written (and the revision doesn't grow) when every value is already what was asked.
    /// </summary>
    public void SetDecodeCheck(string formId, DecodeCheck check, long decoderOffset, uint sampleRate, byte channels, ulong frames) => Write(tx =>
    {
        long state, existingCheck, existingOffset, existingRate, existingChannels, existingFrames;
        using (var cmd = tx.Command("""
            SELECT state, decode_check, decoder_offset, rate, channels, frames FROM forms WHERE form_id = $f
            """, ("$f", formId)))
        using (var r = cmd.ExecuteReader())
        {
            if (!r.Read() || (FormState)r.GetInt64(0) == FormState.Partial)
            {
                tx.Bump = false;
                tx.Changed = false;
                return 0;
            }
            state = r.GetInt64(0);
            existingCheck = r.GetInt64(1);
            existingOffset = r.GetInt64(2);
            existingRate = r.GetInt64(3);
            existingChannels = r.GetInt64(4);
            existingFrames = r.GetInt64(5);
        }
        long newState = check == DecodeCheck.OffsetFound ? (long)FormState.Complete : state;
        long newFrames = unchecked((long)frames);
        if (newState == state && (long)check == existingCheck && decoderOffset == existingOffset &&
            (long)sampleRate == existingRate && channels == existingChannels && newFrames == existingFrames)
        {
            tx.Bump = false;
            tx.Changed = false;
            return 0;
        }
        tx.Exec("""
            UPDATE forms SET state = $st, decode_check = $dc, decoder_offset = $o, rate = $r, channels = $c, frames = $fr
            WHERE form_id = $f
            """, ("$st", newState), ("$dc", (long)check), ("$o", decoderOffset), ("$r", (long)sampleRate),
            ("$c", (long)channels), ("$fr", newFrames), ("$f", formId));
        tx.Bump = true;
        tx.Changed = true;
        return 0;
    });

    /// <summary>
    /// <see cref="ILibraryStoreExtras.FormsToRecheck"/>: whole forms that don't play from this PC (undecodable, or placed
    /// check not found), with the song that holds each. Partial forms and forms already placed are left out.
    /// </summary>
    public IReadOnlyList<StoredFormRecheck> FormsToRecheck() => Read(tx =>
    {
        var list = new List<StoredFormRecheck>();
        using var cmd = tx.Command("""
            SELECT f.form_id, f.path, f.mime, f.size, f.sha256, f.fingerprint, f.rate, f.channels, f.frames, f.decoder_offset,
                   f.state, f.received,
                   (SELECT s.song_id FROM songs s WHERE s.form_id = f.form_id ORDER BY s.song_id LIMIT 1)
            FROM forms f
            WHERE f.state = $undecodable OR (f.state = $complete AND f.decode_check = $notPlaced)
            ORDER BY f.form_id
            """, ("$undecodable", (long)FormState.Undecodable), ("$complete", (long)FormState.Complete),
            ("$notPlaced", (long)DecodeCheck.NotPlaced));
        using var r = cmd.ExecuteReader();
        while (r.Read())
        {
            string formId = r.GetString(0);
            var state = (FormState)r.GetInt64(10);
            string path = LibraryPaths.Resolve(Root, r.GetString(1));
            if (state == FormState.Partial) path = LibraryPaths.Part(path);
            var form = new StoredForm(formId, path, r.GetString(2), (ulong)r.GetInt64(3), (byte[])r[4], r.GetString(5),
                (uint)r.GetInt64(6), (byte)r.GetInt64(7), (ulong)r.GetInt64(8), r.GetInt64(9), state, (ulong)r.GetInt64(11));
            list.Add(new StoredFormRecheck(form, r.IsDBNull(12) ? "" : r.GetString(12)));
        }
        return list;
    });

    public bool IsCopyable(string formId) => Read(tx =>
        tx.Long("SELECT COUNT(*) FROM forms WHERE form_id = $f AND state = $st AND decode_check = $dc",
            ("$f", formId), ("$st", (long)FormState.Complete), ("$dc", (long)DecodeCheck.OffsetFound)) > 0);

    /// <summary>LIB_HAVE's bits for a form's file: bit 0 only when copyable, bit 5 when held but not.</summary>
    internal static LibHaveFlags HeldFlags(FormState state, DecodeCheck check) => state switch
    {
        FormState.Partial => LibHaveFlags.None,
        _ when check == DecodeCheck.Pending => LibHaveFlags.None,
        FormState.Complete when check == DecodeCheck.OffsetFound => LibHaveFlags.AudioComplete,
        _ => LibraryInventoryFlags.HeldNotPlayable,
    };

    public void DropPartial(string formId) => Write(tx =>
    {
        string? relative = tx.String("SELECT path FROM forms WHERE form_id = $f AND state = $st", ("$f", formId), ("$st", (long)FormState.Partial));
        if (relative is null)
        {
            tx.Changed = false;
            return 0;
        }
        tx.Exec("DELETE FROM forms WHERE form_id = $f", ("$f", formId));
        tx.DeleteAfter(LibraryPaths.Part(LibraryPaths.Resolve(Root, relative)));
        tx.Bump = true;
        return 0;
    });

    // ---- Art

    public void SetArt(string songId, ReadOnlyMemory<byte> jpeg) => Write(tx =>
    {
        string relative = LibraryPaths.ArtRelative(songId);
        string path = LibraryPaths.Resolve(Root, relative);
        if (jpeg.IsEmpty)
        {
            int n = tx.Exec("DELETE FROM art WHERE song_id = $s", ("$s", songId));
            tx.DeleteAfter(path);
            tx.Bump = n > 0;
            tx.Changed = n > 0;
            return 0;
        }
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        string temp = path + ".tmp";
        File.WriteAllBytes(temp, jpeg.ToArray());
        File.Move(temp, path, overwrite: true);
        tx.Exec("INSERT OR REPLACE INTO art(song_id, path, size) VALUES($s, $p, $z)", ("$s", songId), ("$p", relative), ("$z", jpeg.Length));
        tx.Bump = true;
        return 0;
    });

    public string? ArtPath(string songId)
    {
        string? relative = Read(tx => tx.String("SELECT path FROM art WHERE song_id = $s", ("$s", songId)));
        return relative is null ? null : LibraryPaths.Resolve(Root, relative);
    }

    // ---- Lyrics

    public void UpsertLyrics(LibLyricsMessage lyrics) => Write(tx =>
    {
        // The plan is kept as a LIB_LYRICS of its own without the bodies: the codec reads it back exactly.
        byte[] plan = MessageCodec.Encode(lyrics with { LyricsBody = ReadOnlyMemory<byte>.Empty, ExtraBody = ReadOnlyMemory<byte>.Empty });
        // Word by word already ("only songs without word-by-word lyrics" leaves these out).
        bool byWord = Enhance.AlignFinish.DisplayOf(lyrics.LyricsBody)?.Kind == LyricsKind.SyncedByWord;
        tx.Exec("""
            INSERT OR REPLACE INTO lyrics(song_id, lyrics_hash, audio_key, language, display_blob, extra_blob, plan_blob, plan_hash, wants_align, word_timed)
            VALUES($s, $h, $k, $l, $d, $e, $p, $ph, $w, $wt)
            """, ("$s", lyrics.SongId), ("$h", lyrics.LyricsHash), ("$k", lyrics.AudioKey), ("$l", lyrics.Language),
            ("$d", lyrics.LyricsBody.ToArray()), ("$e", lyrics.ExtraBody.ToArray()), ("$p", plan), ("$ph", lyrics.PlanHash),
            ("$w", (long)lyrics.Wants), ("$wt", byWord ? 1L : 0L));
        tx.Bump = true;
        return 0;
    });

    public StoredLyrics? Lyrics(string songId) => Read(tx =>
    {
        using var cmd = tx.Command("""
            SELECT lyrics_hash, audio_key, language, display_blob, extra_blob, plan_blob, plan_hash, wants_align FROM lyrics WHERE song_id = $s
            """, ("$s", songId));
        using var r = cmd.ExecuteReader();
        if (!r.Read()) return null;
        var plan = (LibLyricsMessage)Decode((byte[])r[5]);
        return new StoredLyrics(songId, r.GetString(0), r.GetString(1), r.GetString(2), (byte[])r[3], (byte[])r[4],
            (uint)r.GetInt64(6), plan.Pieces, (LibAlignWants)r.GetInt64(7));
    });

    /// <summary>
    /// Sets <c>lyrics.word_timed</c> for rows stored before the column existed, by reading each display body (kind 3 is
    /// word by word). Once per library: the meta key says it's done, so a later open does no work. Cheap: a few
    /// thousand small decodes.
    /// </summary>
    private void BackfillWordTiming()
    {
        const string done = "lyrics_word_timed_v1";
        try
        {
            if (Read(tx => tx.Meta(done)) is not null) return;
            var rows = Read(tx =>
            {
                var list = new List<(string SongId, byte[] Body)>();
                using var cmd = tx.Command("SELECT song_id, display_blob FROM lyrics WHERE word_timed = 0 AND length(display_blob) > 0");
                using var r = cmd.ExecuteReader();
                while (r.Read()) list.Add((r.GetString(0), r.GetFieldValue<byte[]>(1)));
                return list;
            });
            var byWord = new List<string>();
            foreach (var (songId, body) in rows)
            {
                try
                {
                    if (Enhance.AlignFinish.DisplayOf(body)?.Kind == LyricsKind.SyncedByWord) byWord.Add(songId);
                }
                catch (Exception e) when (e is not OutOfMemoryException)
                {
                    // A body that won't read stays "not timed": timing it again does no harm.
                }
            }
            Write(tx =>
            {
                tx.Changed = false;
                foreach (string songId in byWord)
                    tx.Exec("UPDATE lyrics SET word_timed = 1 WHERE song_id = $s", ("$s", songId));
                tx.SetMeta(done, "1");
                return 0;
            });
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            // Never stop the library opening for this: the counts are only a convenience.
        }
    }

    public IReadOnlyList<string> SongsToAlign(int limit, bool onlyWithoutWordTiming = false) => limit <= 0
        ? Array.Empty<string>()
        : Read(tx => tx.Strings("""
            SELECT l.song_id FROM lyrics l
            JOIN songs s ON s.song_id = l.song_id
            JOIN forms f ON f.form_id = s.form_id
            WHERE l.wants_align > 0 AND s.removed_at IS NULL AND f.state = 1
              AND ($only = 0 OR l.word_timed = 0)
              AND NOT EXISTS (SELECT 1 FROM align_results r WHERE r.song_id = l.song_id AND r.lyrics_hash = l.lyrics_hash
                              AND r.audio_key = l.audio_key AND r.plan_hash = l.plan_hash)
            ORDER BY s.id
            LIMIT $n
            """, ("$n", limit), ("$only", onlyWithoutWordTiming ? 1L : 0L)));

    // ---- Sound

    public void SetSound(string json) => Write(tx =>
    {
        tx.Exec("INSERT OR REPLACE INTO sound(key, value) VALUES('settings', $v)", ("$v", json));
        return 0;
    });

    public string? Sound() => Read(tx => tx.String("SELECT value FROM sound WHERE key = 'settings'"));

    // ---- Results

    public void AddResult(LibResultMessage result) => Write(tx =>
    {
        // One result waits per song: a newer one replaces any still waiting.
        tx.Exec("DELETE FROM align_results WHERE song_id = $s AND delivered = 0", ("$s", result.SongId));
        var rms = new byte[(result.Rms?.Count ?? 0) * 4];
        for (int i = 0; i < rms.Length / 4; i++)
            System.Buffers.Binary.BinaryPrimitives.WriteSingleLittleEndian(rms.AsSpan(i * 4), result.Rms![i]);
        tx.Exec("""
            INSERT OR REPLACE INTO align_results(song_id, lyrics_hash, audio_key, plan_hash, settings_key, fingerprint, aligner, separator,
                used_vocals, raw_blob, rms_blob, final_blob, delivered, created_at)
            VALUES($s, $h, $k, $ph, '', $fp, $a, $sep, $v, $raw, $rms, NULL, 0, $c)
            """, ("$s", result.SongId), ("$h", result.LyricsHash), ("$k", result.AudioKey), ("$ph", result.PlanHash),
            ("$fp", result.Fingerprint), ("$a", result.Aligner), ("$sep", result.Separator), ("$v", result.UsedVocals ? 1 : 0),
            ("$raw", MessageCodec.Encode(result)), ("$rms", rms), ("$c", (long)result.CreatedUnixMs));
        tx.Bump = true;
        return 0;
    });

    public LibResultMessage? WaitingResult(string songId) => Read(tx =>
    {
        object? raw = songId.Length == 0
            ? tx.Scalar("SELECT raw_blob FROM align_results WHERE delivered = 0 ORDER BY created_at, song_id LIMIT 1")
            : tx.Scalar("SELECT raw_blob FROM align_results WHERE song_id = $s AND delivered = 0 ORDER BY created_at DESC LIMIT 1", ("$s", songId));
        return raw is byte[] bytes ? (LibResultMessage)Decode(bytes) : null;
    });

    public void ResultDelivered(string songId, LibResultAckResult answer) => Write(tx =>
    {
        // Whatever the phone did, these keys are done: SongsToAlign won't queue them again.
        int n = tx.Exec("UPDATE align_results SET delivered = 1 WHERE song_id = $s AND delivered = 0", ("$s", songId));
        tx.Bump = n > 0;
        tx.Changed = n > 0;
        return 0;
    });

    public bool SetResultFinal(string songId, string lyricsHash, string audioKey, uint planHash, byte[] blob) => Write(tx =>
    {
        int n = tx.Exec("""
            UPDATE align_results SET final_blob = $b
            WHERE song_id = $s AND lyrics_hash = $h AND audio_key = $k AND plan_hash = $ph
            """, ("$b", blob), ("$s", songId), ("$h", lyricsHash), ("$k", audioKey), ("$ph", planHash));
        tx.Changed = n > 0; // the window's lyrics may show it; the phone's inventory doesn't change
        return n > 0;
    });

    public StoredResultFinal? ResultFinal(string songId) => Read(tx =>
    {
        using var cmd = tx.Command("""
            SELECT lyrics_hash, audio_key, plan_hash, created_at, final_blob FROM align_results
            WHERE song_id = $s AND final_blob IS NOT NULL ORDER BY created_at DESC LIMIT 1
            """, ("$s", songId));
        using var r = cmd.ExecuteReader();
        if (!r.Read()) return null;
        return new StoredResultFinal(songId, r.GetString(0), r.GetString(1), (uint)r.GetInt64(2), (ulong)r.GetInt64(3), (byte[])r[4]);
    });

    // ---- Browsing (extras)

    public int SongCount() => Read(tx => (int)tx.Long("SELECT COUNT(*) FROM songs WHERE removed_at IS NULL"));

    public IReadOnlyList<StoredSong> Songs(int first, int count) => count <= 0 ? Array.Empty<StoredSong>() : Read(tx => tx.Songs($"""
        SELECT {SongColumns} FROM songs s WHERE s.removed_at IS NULL
        ORDER BY s.title COLLATE NOCASE, s.song_id LIMIT $n OFFSET $first
        """, ("$n", count), ("$first", Math.Max(0, first))));

    public IReadOnlyList<StoredSong> ListSongsPage(string listId, int first, int count) => count <= 0 ? Array.Empty<StoredSong>() : Read(tx => tx.Songs($"""
        SELECT {SongColumns} FROM list_songs ls JOIN songs s ON s.song_id = ls.song_id
        WHERE ls.list_id = $l AND s.removed_at IS NULL ORDER BY ls.pos LIMIT $n OFFSET $first
        """, ("$l", listId), ("$n", count), ("$first", Math.Max(0, first))));

    public IReadOnlyList<LibraryAlbum> Albums() => Read(tx =>
    {
        var albums = new List<LibraryAlbum>();
        using var cmd = tx.Command("""
            SELECT album_id, MIN(album), MIN(artists_json), COUNT(*) FROM songs
            WHERE removed_at IS NULL AND album_id <> '' GROUP BY album_id ORDER BY MIN(album) COLLATE NOCASE, album_id
            """);
        using var r = cmd.ExecuteReader();
        while (r.Read())
            albums.Add(new LibraryAlbum(r.GetString(0), r.GetString(1), ParseArtists(r.GetString(2)).FirstOrDefault().Name ?? "", (int)r.GetInt64(3)));
        return albums;
    });

    public IReadOnlyList<StoredSong> AlbumSongs(string albumId) => Read(tx => tx.Songs($"""
        SELECT {SongColumns} FROM songs s WHERE s.album_id = $a AND s.removed_at IS NULL ORDER BY s.id
        """, ("$a", albumId)));

    public IReadOnlyList<LibraryArtist> Artists()
    {
        var counts = new Dictionary<string, (string Name, int Count)>();
        foreach (StoredSong song in AllSongs())
            foreach (string key in song.Artists.Select(ArtistKey).Distinct())
            {
                LibArtist artist = song.Artists.First(a => ArtistKey(a) == key);
                counts[key] = counts.TryGetValue(key, out var c) ? (c.Name, c.Count + 1) : (artist.Name, 1);
            }
        return counts.Select(kv => new LibraryArtist(kv.Key, kv.Value.Name, kv.Value.Count))
            .OrderBy(a => a.Name, StringComparer.CurrentCultureIgnoreCase).ThenBy(a => a.ArtistId, StringComparer.Ordinal).ToList();
    }

    public IReadOnlyList<StoredSong> ArtistSongs(string artistId) =>
        AllSongs().Where(s => s.Artists.Any(a => ArtistKey(a) == artistId)).ToList();

    private IReadOnlyList<StoredSong> AllSongs() => Read(tx => tx.Songs($"SELECT {SongColumns} FROM songs s WHERE s.removed_at IS NULL ORDER BY s.id"));

    private static string ArtistKey(LibArtist a) => a.Id.Length > 0 ? a.Id : "name:" + a.Name;

    // ---- Stems (extras)

    public string StemsPath(string formId, bool vocals) => LibraryPaths.Stems(Root, formId, vocals);

    public void SetStems(string formId, ulong bytes, DateTimeOffset now) => Write(tx =>
    {
        tx.Exec("INSERT OR REPLACE INTO stems(form_id, size, used_at) VALUES($f, $z, $t)",
            ("$f", formId), ("$z", bytes), ("$t", now.ToUnixTimeMilliseconds()));
        tx.Bump = true;
        return 0;
    });

    public bool HasStems(string formId) => Read(tx => tx.Long("SELECT COUNT(*) FROM stems WHERE form_id = $f", ("$f", formId)) > 0);

    public IReadOnlyList<StemToSend> StemsToSend(int limit)
    {
        if (limit <= 0) return Array.Empty<StemToSend>();
        return Read(tx =>
        {
            var list = new List<StemToSend>();
            using var cmd = tx.Command("""
                SELECT MIN(s.song_id), st.form_id, COALESCE(f.rate, 0), st.size
                FROM stems st
                JOIN songs s ON s.form_id = st.form_id AND s.removed_at IS NULL
                LEFT JOIN forms f ON f.form_id = st.form_id
                WHERE st.sent_at = 0
                GROUP BY st.form_id
                ORDER BY MIN(st.used_at), st.form_id
                LIMIT $n
                """, ("$n", limit));
            using var r = cmd.ExecuteReader();
            while (r.Read())
            {
                string formId = r.GetString(1);
                ulong bytes = (ulong)r.GetInt64(3);
                list.Add(new StemToSend(r.GetString(0), formId, (uint)r.GetInt64(2), 2, bytes / 4, bytes, StemsPath(formId, vocals: true)));
            }
            return list;
        });
    }

    public uint StemsToSendCount() => Read(tx => (uint)tx.Long("""
        SELECT COUNT(*) FROM stems st
        WHERE st.sent_at = 0 AND EXISTS(SELECT 1 FROM songs s WHERE s.form_id = st.form_id AND s.removed_at IS NULL)
        """));

    public void StemSent(string formId, DateTimeOffset now) => Write(tx =>
    {
        int n = tx.Exec("UPDATE stems SET sent_at = $t WHERE form_id = $f AND sent_at = 0", ("$t", now.ToUnixTimeMilliseconds()), ("$f", formId));
        tx.Changed = n > 0; // the window's delivery line; the inventory doesn't change
        return 0;
    });

    public void TouchStems(string formId, DateTimeOffset now) => Write(tx =>
    {
        tx.Changed = false;
        tx.Exec("UPDATE stems SET used_at = $t WHERE form_id = $f", ("$t", now.ToUnixTimeMilliseconds()), ("$f", formId));
        return 0;
    });

    public void RemoveStems(string formId) => Write(tx =>
    {
        int n = RemoveStemsRow(tx, formId);
        tx.Bump = n > 0;
        tx.Changed = n > 0;
        return 0;
    });

    public int EvictStems(ulong cap) => Write(tx =>
    {
        var all = new List<(string FormId, ulong Size)>();
        using (var cmd = tx.Command("SELECT form_id, size FROM stems ORDER BY used_at, form_id"))
        using (var r = cmd.ExecuteReader())
            while (r.Read()) all.Add((r.GetString(0), (ulong)r.GetInt64(1)));
        ulong total = 0;
        foreach (var s in all) total += s.Size;
        int evicted = 0;
        foreach (var s in all)
        {
            if (total <= cap) break;
            RemoveStemsRow(tx, s.FormId);
            total -= s.Size;
            evicted++;
        }
        tx.Bump = evicted > 0;
        tx.Changed = evicted > 0;
        return evicted;
    });

    private int RemoveStemsRow(Tx tx, string formId)
    {
        int n = tx.Exec("DELETE FROM stems WHERE form_id = $f", ("$f", formId));
        tx.DeleteAfter(StemsPath(formId, vocals: true));
        tx.DeleteAfter(StemsPath(formId, vocals: false));
        return n;
    }

    // ---- Lifetime

    public void Dispose()
    {
        if (_disposed) return;
        lock (_writeLock)
        {
            _disposed = true;
            using var c = new SqliteConnection(_connectionString);
            SqliteConnection.ClearPool(c);
        }
    }

    // ---- Internals

    private void Migrate()
    {
        using var c = OpenConnection();
        Exec(c, null, "PRAGMA journal_mode = WAL;");
        long version = Convert.ToInt64(Scalar(c, null, "PRAGMA user_version"), CultureInfo.InvariantCulture);
        if (version > LibrarySchema.Version)
            throw new InvalidOperationException($"the library at {Root} is of schema {version}, newer than this bridge's {LibrarySchema.Version}");
        for (long v = version; v < LibrarySchema.Version; v++)
        {
            using var t = c.BeginTransaction();
            Exec(c, t, LibrarySchema.Migrations[(int)v]);
            Fault?.Invoke("Migrate");
            Exec(c, t, $"PRAGMA user_version = {v + 1}");
            t.Commit();
        }
    }

    private SqliteConnection OpenConnection()
    {
        var c = new SqliteConnection(_connectionString);
        c.Open();
        Exec(c, null, "PRAGMA synchronous = NORMAL; PRAGMA busy_timeout = 30000;");
        return c;
    }

    private T Write<T>(Func<Tx, T> work)
    {
        T result;
        bool changed;
        lock (_writeLock)
        {
            ObjectDisposedException.ThrowIf(_disposed, this);
            using var c = OpenConnection();
            using var t = c.BeginTransaction();
            var tx = new Tx(c, t);
            result = work(tx);
            if (tx.Bump) tx.SetMeta("revision", unchecked(tx.Revision() + 1).ToString(CultureInfo.InvariantCulture));
            t.Commit();
            foreach (string path in tx.FilesToDelete) TryDelete(path);
            changed = tx.Changed;
        }
        if (changed) Changed?.Invoke();
        return result;
    }

    private T Read<T>(Func<Tx, T> work)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        using var c = OpenConnection();
        using var t = c.BeginTransaction(deferred: true);
        return work(new Tx(c, t));
    }

    private StoredForm? ReadForm(Tx tx, string formId)
    {
        using var cmd = tx.Command("""
            SELECT path, mime, size, sha256, fingerprint, rate, channels, frames, decoder_offset, state, received FROM forms WHERE form_id = $f
            """, ("$f", formId));
        using var r = cmd.ExecuteReader();
        if (!r.Read()) return null;
        var state = (FormState)r.GetInt64(9);
        string path = LibraryPaths.Resolve(Root, r.GetString(0));
        if (state == FormState.Partial) path = LibraryPaths.Part(path);
        return new StoredForm(formId, path, r.GetString(1), (ulong)r.GetInt64(2), (byte[])r[3], r.GetString(4), (uint)r.GetInt64(5),
            (byte)r.GetInt64(6), (ulong)r.GetInt64(7), r.GetInt64(8), state, (ulong)r.GetInt64(10));
    }

    /// <summary>Deletes a form's row and stems now, and its files after the commit.</summary>
    private void DeleteForm(Tx tx, string formId)
    {
        string? relative = tx.String("SELECT path FROM forms WHERE form_id = $f", ("$f", formId));
        if (relative is not null)
        {
            string final = LibraryPaths.Resolve(Root, relative);
            tx.Exec("DELETE FROM forms WHERE form_id = $f", ("$f", formId));
            tx.DeleteAfter(final);
            tx.DeleteAfter(LibraryPaths.Part(final));
        }
        RemoveStemsRow(tx, formId);
    }

    private static BridgeMessage Decode(byte[] encoded) =>
        MessageCodec.Decode(encoded[0], encoded.AsMemory(ProtocolConstants.HeaderSize));

    private static object Real(float value) => float.IsNaN(value) ? DBNull.Value : (double)value;

    private static string ArtistsJson(IReadOnlyList<LibArtist>? artists) =>
        JsonSerializer.Serialize((artists ?? Array.Empty<LibArtist>()).Select(a => new[] { a.Name, a.Id }).ToArray());

    private static IReadOnlyList<LibArtist> ParseArtists(string json)
    {
        try
        {
            string[][]? pairs = JsonSerializer.Deserialize<string[][]>(json);
            return pairs?.Where(p => p.Length >= 2).Select(p => new LibArtist(p[0] ?? "", p[1] ?? "")).ToList() ?? new List<LibArtist>();
        }
        catch (JsonException)
        {
            return Array.Empty<LibArtist>();
        }
    }

    private static void TryDelete(string path)
    {
        try
        {
            if (File.Exists(path)) File.Delete(path);
        }
        catch (IOException)
        {
            // In use (a player has it open): a later purge or a restart's start-again takes it.
        }
        catch (UnauthorizedAccessException)
        {
        }
    }

    private static ulong? DiskFreeSpace(string folder)
    {
        try
        {
            string? root = Path.GetPathRoot(Path.GetFullPath(folder));
            return root is null ? null : (ulong)new DriveInfo(root).AvailableFreeSpace;
        }
        catch (Exception e) when (e is IOException or ArgumentException or UnauthorizedAccessException)
        {
            return null;
        }
    }

    private static SqliteCommand NewCommand(SqliteConnection c, SqliteTransaction? t, string sql, (string Name, object? Value)[] args)
    {
        var cmd = c.CreateCommand();
        cmd.Transaction = t;
        cmd.CommandText = sql;
        foreach (var (name, value) in args)
            cmd.Parameters.AddWithValue(name, value switch
            {
                null => DBNull.Value,
                ulong u => unchecked((long)u),
                uint u => (long)u,
                _ => value,
            });
        return cmd;
    }

    private static int Exec(SqliteConnection c, SqliteTransaction? t, string sql, params (string, object?)[] args)
    {
        using var cmd = NewCommand(c, t, sql, args);
        return cmd.ExecuteNonQuery();
    }

    private static object? Scalar(SqliteConnection c, SqliteTransaction? t, string sql, params (string, object?)[] args)
    {
        using var cmd = NewCommand(c, t, sql, args);
        return cmd.ExecuteScalar();
    }

    /// <summary>One operation's connection and transaction, and what to do once it commits.</summary>
    private sealed class Tx(SqliteConnection connection, SqliteTransaction transaction)
    {
        /// <summary>The inventory's revision grows (a change LIB_HAVE shows).</summary>
        public bool Bump;

        /// <summary><see cref="Changed"/> is raised after the commit.</summary>
        public bool Changed = true;

        public readonly List<string> FilesToDelete = new();

        public void DeleteAfter(string path) => FilesToDelete.Add(path);

        public SqliteCommand Command(string sql, params (string, object?)[] args) => NewCommand(connection, transaction, sql, args);

        public int Exec(string sql, params (string, object?)[] args) => LibraryStore.Exec(connection, transaction, sql, args);

        public object? Scalar(string sql, params (string, object?)[] args)
        {
            object? value = LibraryStore.Scalar(connection, transaction, sql, args);
            return value is DBNull ? null : value;
        }

        public long Long(string sql, params (string, object?)[] args) =>
            Convert.ToInt64(Scalar(sql, args) ?? 0L, CultureInfo.InvariantCulture);

        public string? String(string sql, params (string, object?)[] args) => Scalar(sql, args) as string;

        public List<string> Strings(string sql, params (string, object?)[] args)
        {
            var list = new List<string>();
            using var cmd = Command(sql, args);
            using var r = cmd.ExecuteReader();
            while (r.Read()) list.Add(r.GetString(0));
            return list;
        }

        public List<StoredSong> Songs(string sql, params (string, object?)[] args)
        {
            var list = new List<StoredSong>();
            using var cmd = Command(sql, args);
            using var r = cmd.ExecuteReader();
            while (r.Read())
                list.Add(new StoredSong(r.GetString(0), r.GetString(1), r.GetString(2), ParseArtists(r.GetString(3)), r.GetString(4),
                    r.GetString(5), (uint)r.GetInt64(6), (LibSongFlags)r.GetInt64(7), (uint)r.GetInt64(8),
                    r.IsDBNull(9) ? float.NaN : (float)r.GetDouble(9), r.IsDBNull(10) ? float.NaN : (float)r.GetDouble(10),
                    (byte)r.GetInt64(11), r.IsDBNull(12) ? null : DateTimeOffset.FromUnixTimeMilliseconds(r.GetInt64(12))));
            return list;
        }

        public string? Meta(string key) => String("SELECT value FROM meta WHERE key = $k", ("$k", key));

        public void SetMeta(string key, string value) =>
            Exec("INSERT OR REPLACE INTO meta(key, value) VALUES($k, $v)", ("$k", key), ("$v", value));

        public uint Revision() => uint.TryParse(Meta("revision"), NumberStyles.None, CultureInfo.InvariantCulture, out uint r) ? r : 0;
    }
}

/// <summary>
/// Text for the search index and queries: NFKC (half-width kana, full-width Latin), and every CJK character (Han, kana,
/// Hangul) a token of its own, so any run of them inside a title matches; FTS5's unicode61 folds case and diacritics.
/// </summary>
internal static class SearchText
{
    public static string Index(string? text)
    {
        if (string.IsNullOrEmpty(text)) return "";
        var sb = new StringBuilder(text.Length * 2);
        foreach (Rune rune in text.Normalize(NormalizationForm.FormKC).EnumerateRunes())
        {
            if (IsCjk(rune.Value)) sb.Append(' ').Append(rune.ToString()).Append(' ');
            else sb.Append(rune.ToString());
        }
        return sb.ToString();
    }

    /// <summary>
    /// An FTS5 query: every word must match, each as a quoted phrase whose last token is a prefix
    /// (<c>"tok yo" *</c>). Empty when nothing searchable is left.
    /// </summary>
    public static string Query(string? query)
    {
        if (string.IsNullOrWhiteSpace(query)) return "";
        var parts = new List<string>();
        foreach (string word in query.Normalize(NormalizationForm.FormKC).Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries))
        {
            var sb = new StringBuilder();
            bool any = false;
            foreach (Rune rune in Index(word).EnumerateRunes())
            {
                if (Rune.IsLetterOrDigit(rune) || IsCjk(rune.Value)) { sb.Append(rune.ToString()); any = true; }
                else sb.Append(' ');
            }
            string phrase = string.Join(' ', sb.ToString().Split(' ', StringSplitOptions.RemoveEmptyEntries));
            if (any && phrase.Length > 0) parts.Add("\"" + phrase + "\" *");
        }
        return string.Join(" AND ", parts);
    }

    private static bool IsCjk(int c) =>
        c is >= 0x4E00 and <= 0x9FFF or >= 0x3400 and <= 0x4DBF or >= 0x20000 and <= 0x2FFFF or >= 0xF900 and <= 0xFAFF
            or >= 0x3040 and <= 0x309F or >= 0x30A0 and <= 0x30FF or >= 0x31F0 and <= 0x31FF
            or >= 0xAC00 and <= 0xD7AF or >= 0x1100 and <= 0x11FF or >= 0x3130 and <= 0x318F;
}
