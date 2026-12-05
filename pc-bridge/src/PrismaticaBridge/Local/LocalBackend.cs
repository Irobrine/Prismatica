using System.Collections.Immutable;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Local;

/// <summary>
/// The PC's own library and player as an <see cref="IPlayerBackend"/> (docs/pc-library-sync.md, "The player on the PC"):
/// <c>library.db</c> read into the same <see cref="CatalogSnapshot"/>/<see cref="ListSnapshot"/> shapes the phone's
/// lists come in, so the window's tabs, pills, lists, filter and search work unchanged. Library's pills: Liked,
/// Downloads, Local files, Albums, Artists, Episodes (those with songs; Liked always); every synced playlist under
/// Playlists; an album or artist opens as a page. Search is the store's FTS5. Read-only: likes, playlists and the
/// phone's other song actions aren't available here (the window hides them in local mode; asked anyway, a notice says
/// so). A song whose audio isn't on this PC is listed but can't be played.
/// </summary>
internal sealed class LocalBackend : IPlayerBackend, IDisposable
{
    public const string LikedPill = "lib:liked";
    public const string DownloadsPill = "lib:downloads";
    public const string LocalPill = "lib:local";
    public const string AlbumsPill = "lib:albums";
    public const string ArtistsPill = "lib:artists";
    public const string EpisodesPill = "lib:episodes";
    public const string OpenId = ListCatalog.OpenListId;
    public const string SearchId = ListCatalog.SearchListId;

    /// <summary>The store's changes are taken at most this often while it keeps changing (a sync running).</summary>
    public const long RefreshMs = 2000;

    private const int SearchLimit = 200;

    private readonly LibraryStore _store;
    private readonly LocalPlayer _player;
    private readonly IBridgeLog _log;
    private readonly Func<long> _nowMs;
    private readonly object _lock = new();

    // Catalog (under _lock).
    private bool _dirty = true;
    private long _builtAtMs = long.MinValue / 2;
    private uint _version;
    private List<ListEntry> _entries = new();
    private readonly Dictionary<string, Row[]> _rows = new();
    private readonly HashSet<string> _wanted = new();
    private readonly Dictionary<string, string> _filters = new();
    private readonly Dictionary<string, bool> _playable = new();
    private readonly Dictionary<string, (float Lufs, float Peak)> _albums = new();
    private Row[] _openRows = Array.Empty<Row>();
    private string _openTitle = "";
    private int _openSerial;
    private string _query = "";
    private Row[] _searchRows = Array.Empty<Row>();
    private CatalogSnapshot? _catalog;

    // What's playing (under _lock).
    private readonly Dictionary<string, int> _offsets = new();
    private NowPlayingMessage? _np;
    private string _npKey = "";
    private QueueSnapshot? _queue;
    private uint _queueVersion = uint.MaxValue;
    private string _lyricsFor = "";
    private LyricsMessage? _lyrics;
    private LyricsExtraMessage? _extra;
    private CoverMessage? _cover;
    private NoticeSnapshot? _notice;

    public LocalBackend(LibraryStore store, LocalPlayer player, IBridgeLog? log = null, Func<long>? nowMs = null)
    {
        _store = store;
        _player = player;
        _log = log ?? NullBridgeLog.Instance;
        _nowMs = nowMs ?? (() => Environment.TickCount64);
        _store.Changed += OnStoreChanged;
        _player.Changed += OnPlayerChanged;
        _player.Notice += ShowNotice;
        _player.Sound = LocalSound.Parse(SafeSound());
    }

    /// <summary>
    /// The PC's own word timing for a song's lyrics (package 6b, <see cref="Core.Enhance.AlignFinish.FinalFor"/>), laid
    /// over the stored LYRICS by <see cref="LocalLyrics.Apply"/>; null (or a null answer): the stored LYRICS as they are
    /// (the phone's final words, once it sent them back, are in those already).
    /// </summary>
    public Func<string, Core.Enhance.AlignedLyrics?>? TimedLyrics { get; set; }

    public string Name => "On this PC";

    public bool IsLocal => true;

    public event Action? Changed;

    public LocalPlayer Player => _player;

    private void OnStoreChanged()
    {
        lock (_lock)
        {
            _dirty = true;
            _lyricsFor = ""; // lyrics or a cover may have come
        }
        _player.Sound = LocalSound.Parse(SafeSound());
        Changed?.Invoke();
    }

    private void OnPlayerChanged() => Changed?.Invoke();

    private string? SafeSound()
    {
        try { return _store.Sound(); }
        catch (Exception e) when (e is not OutOfMemoryException) { return null; }
    }

    private void ShowNotice(string text)
    {
        lock (_lock) _notice = new NoticeSnapshot(text, (_notice?.Serial ?? 0) + 1);
        Changed?.Invoke();
    }

    // ---------------------------------------------------------------- Rows

    /// <summary>A row of a list: a song (with its details) or a page (an album or artist, by id).</summary>
    private sealed record Row(ListItem Item, StoredSong? Song, PageKind Page = PageKind.None, string PageId = "");

    private Row SongRow(StoredSong s)
    {
        var flags = ListItemFlags.None;
        if ((s.Flags & LibSongFlags.Explicit) != 0) flags |= ListItemFlags.Explicit;
        // "On this PC": its audio is here and plays (the download mark).
        if (Playable(s.FormId)) flags |= ListItemFlags.Downloaded;
        return new Row(new ListItem(s.SongId, s.Title, Artists(s), s.DurationMs, flags), s);
    }

    private static string Artists(StoredSong s) => string.Join(", ", s.Artists.Select(a => a.Name).Where(n => n.Length > 0));

    private bool Playable(string formId)
    {
        if (_playable.TryGetValue(formId, out bool p)) return p;
        try { p = _store.IsCopyable(formId); }
        catch (Exception e) when (e is not OutOfMemoryException) { p = false; }
        _playable[formId] = p;
        return p;
    }

    private string? StoreListId(LibListKind kind) => SafeLists().FirstOrDefault(l => l.Kind == kind).ListId;

    private IReadOnlyList<LibListEntry> SafeLists()
    {
        try { return _store.Lists(); }
        catch (Exception e) when (e is not OutOfMemoryException) { return Array.Empty<LibListEntry>(); }
    }

    private Row[] BuildRows(string id)
    {
        try
        {
            switch (id)
            {
                case LikedPill: return ListRows(StoreListId(LibListKind.Liked));
                case DownloadsPill: return ListRows(StoreListId(LibListKind.Downloads));
                case LocalPill: return ListRows(StoreListId(LibListKind.Local));
                case AlbumsPill:
                    return _store.Albums().Select(a => new Row(
                        new ListItem(a.AlbumId, a.Title, a.Artist, 0, ListItem.PageFlags(PageKind.Album)), null, PageKind.Album, a.AlbumId)).ToArray();
                case ArtistsPill:
                    return _store.Artists().Select(a => new Row(
                        new ListItem(a.ArtistId, a.Name, a.SongCount == 1 ? "1 song" : $"{a.SongCount:N0} songs", 0, ListItem.PageFlags(PageKind.Artist)),
                        null, PageKind.Artist, a.ArtistId)).ToArray();
                case EpisodesPill:
                    return _store.Songs(0, _store.SongCount()).Where(s => (s.Flags & LibSongFlags.Episode) != 0).Select(SongRow).ToArray();
                case OpenId: return _openRows;
                case SearchId: return _searchRows;
                default: return ListRows(id);
            }
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            _log.Warn($"local library: reading \"{id}\" failed: {e.Message}");
            return Array.Empty<Row>();
        }
    }

    private Row[] ListRows(string? storeListId) =>
        storeListId is null ? Array.Empty<Row>() : _store.ListSongsPage(storeListId, 0, int.MaxValue).Select(SongRow).ToArray();

    private Row[] RowsOf(string id)
    {
        if (!_rows.TryGetValue(id, out var rows)) _rows[id] = rows = BuildRows(id);
        return rows;
    }

    /// <summary>A list's rows as shown: within its filter (title, artist or album containing every word).</summary>
    private Row[] ShownRows(string id)
    {
        var rows = RowsOf(id);
        if (!_filters.TryGetValue(id, out string? filter) || filter.Length == 0) return rows;
        var words = filter.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
        return rows.Where(r => words.All(w =>
            r.Item.Title.Contains(w, StringComparison.CurrentCultureIgnoreCase) ||
            r.Item.Artist.Contains(w, StringComparison.CurrentCultureIgnoreCase) ||
            (r.Song?.Album.Contains(w, StringComparison.CurrentCultureIgnoreCase) ?? false))).ToArray();
    }

    // ---------------------------------------------------------------- Catalog

    private void RebuildIfDue()
    {
        long now = _nowMs();
        if (!_dirty || now - _builtAtMs < RefreshMs && _catalog is not null) return;
        _dirty = false;
        _builtAtMs = now;
        _rows.Clear();
        _playable.Clear();
        _albums.Clear();
        _catalog = null;
        var entries = new List<ListEntry>();
        var lists = SafeLists();
        uint Count(LibListKind kind) => lists.FirstOrDefault(l => l.Kind == kind) is { ListId: not null } l ? l.Count : 0;
        entries.Add(new ListEntry(LikedPill, ListKind.LibraryPill, "Liked", Count(LibListKind.Liked)));
        if (lists.Any(l => l.Kind == LibListKind.Downloads))
            entries.Add(new ListEntry(DownloadsPill, ListKind.LibraryPill, "Downloads", Count(LibListKind.Downloads)));
        if (lists.Any(l => l.Kind == LibListKind.Local))
            entries.Add(new ListEntry(LocalPill, ListKind.LibraryPill, "Local files", Count(LibListKind.Local)));
        try
        {
            int albums = _store.Albums().Count;
            if (albums > 0) entries.Add(new ListEntry(AlbumsPill, ListKind.LibraryPill, "Albums", (uint)albums));
            int artists = _store.Artists().Count;
            if (artists > 0) entries.Add(new ListEntry(ArtistsPill, ListKind.LibraryPill, "Artists", (uint)artists));
            int episodes = RowsOf(EpisodesPill).Length;
            if (episodes > 0) entries.Add(new ListEntry(EpisodesPill, ListKind.LibraryPill, "Episodes", (uint)episodes));
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            _log.Warn($"local library: reading the albums and artists failed: {e.Message}");
        }
        foreach (var l in lists.Where(l => l.Kind == LibListKind.Playlist))
            entries.Add(new ListEntry(l.ListId, ListKind.Playlist, l.Title, l.Count));
        if (_openTitle.Length > 0) entries.Add(new ListEntry(OpenId, ListKind.OpenedPage, _openTitle, (uint)_openRows.Length));
        _entries = entries;
        // The search's and the opened page's rows are kept as they were found; their songs' details are re-read.
        if (_query.Length > 0) _searchRows = SearchRows(_query);
        _version++;
    }

    private void Touch()
    {
        _catalog = null;
        _version++;
    }

    private CatalogSnapshot Catalog()
    {
        RebuildIfDue();
        if (_catalog is not null) return _catalog;
        var data = ImmutableDictionary.CreateBuilder<string, ListSnapshot>();
        foreach (string id in _wanted.Append(SearchId).Distinct())
        {
            var rows = ShownRows(id);
            var items = ImmutableDictionary.CreateRange(rows.Select((r, i) => new KeyValuePair<int, ListItem>(i, r.Item)));
            _filters.TryGetValue(id, out string? filter);
            data[id] = new ListSnapshot(id, true, _version, rows.Length, items, _version) { Filter = filter ?? "" };
        }
        var status = _query.Length == 0 ? SearchStatus.None : SearchStatus.Answered;
        _catalog = new CatalogSnapshot(_version, _entries, data.ToImmutable(), new SearchSnapshot(_query, status))
        {
            OpenSerial = _openSerial,
            LibraryStart = LikedPill,
        };
        return _catalog;
    }

    private Row[] SearchRows(string query)
    {
        try { return _store.Search(query, SearchLimit).Select(SongRow).ToArray(); }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            _log.Warn($"local library: searching failed: {e.Message}");
            return Array.Empty<Row>();
        }
    }

    // ---------------------------------------------------------------- Snapshot

    public BridgeSnapshot GetSnapshot()
    {
        var state = _player.State();
        lock (_lock)
        {
            var catalog = Catalog();
            var queue = QueueOf(state);
            string songId = state.CurrentEntry?.Track.SongId ?? "";
            if (songId != _lyricsFor) LoadSongExtras(songId);
            var np = NowPlayingOf(state);
            var lyrics = _lyrics is null ? null : _offsets.TryGetValue(songId, out int off) ? _lyrics with { OffsetMs = off } : _lyrics;
            return new BridgeSnapshot(true, Name, null, null, 0, Array.Empty<Core.Streams.StreamSnapshot>(),
                np, queue, catalog, lyrics, _extra, _cover, null, _notice);
        }
    }

    private QueueSnapshot QueueOf(LocalPlayerState state)
    {
        if (_queue is not null && _queueVersion == state.QueueVersion) return _queue;
        _queueVersion = state.QueueVersion;
        var items = ImmutableDictionary.CreateRange(state.Queue.Select((e, i) => new KeyValuePair<int, QueueItem>(i,
            new QueueItem(e.Uid, (uint)i, e.Track.Title, e.Track.Artist, e.Track.DurationMs))));
        _queue = new QueueSnapshot(state.QueueVersion, state.Queue.Count, state.Current, items, state.QueueVersion);
        return _queue;
    }

    private NowPlayingSnapshot? NowPlayingOf(LocalPlayerState state)
    {
        if (state.CurrentEntry is not { } e) return null;
        var t = e.Track;
        _offsets.TryGetValue(t.SongId, out int offset);
        if (_lyrics is not null && !_offsets.ContainsKey(t.SongId) && _lyricsFor == t.SongId) offset = _lyrics.OffsetMs;
        var flags = NowPlayingFlags.HasPrevious;
        if (state.Playing) flags |= NowPlayingFlags.Playing;
        if (state.Shuffle) flags |= NowPlayingFlags.Shuffle;
        if (state.HasNext) flags |= NowPlayingFlags.HasNext;
        var songFlags = SongFlags.None;
        if (state.SingOn) songFlags |= SongFlags.SingOn;
        if (state.SingAvailable) songFlags |= SongFlags.SingAvailable;
        string key = $"{e.Uid}|{flags}|{state.Repeat}|{songFlags}|{state.SingLevel}|{state.SingKey}|{offset}";
        // One message while nothing but the position changes (the window redraws the card when the message changes).
        if (_np is null || key != _npKey || Math.Abs(state.PositionMs - Expected(state)) > 1500)
        {
            _npKey = key;
            _np = new NowPlayingMessage(t.Title, t.Artist, t.Album, flags, state.Repeat, t.DurationMs, (uint)Math.Max(0, state.PositionMs), t.SongId,
                new NowPlayingExtra(songFlags, (byte)Math.Clamp(state.SingLevel, 0, 100), (sbyte)Math.Clamp(state.SingKey, -6, 6), offset));
            _npAtMs = _nowMs();
            _npPlaying = state.Advancing;
        }
        return new NowPlayingSnapshot(_np, state.PositionMs, state.Advancing);
    }

    private long _npAtMs;
    private bool _npPlaying;

    /// <summary>Where the last message's position would be by now (a jump away from it is a seek: a new message).</summary>
    private long Expected(LocalPlayerState state) =>
        _np is null ? state.PositionMs : _np.PositionMs + (_npPlaying ? _nowMs() - _npAtMs : 0);

    private void LoadSongExtras(string songId)
    {
        _lyricsFor = songId;
        _lyrics = null;
        _extra = null;
        _cover = null;
        if (songId.Length == 0) return;
        try
        {
            if (_store.Lyrics(songId) is { } stored)
            {
                if (stored.DisplayBody.Length > 0 && MessageCodec.Decode((byte)MessageType.Lyrics, stored.DisplayBody) is LyricsMessage l)
                    _lyrics = l with { SongId = songId };
                if (stored.ExtraBody.Length > 0 && MessageCodec.Decode((byte)MessageType.LyricsExtra, stored.ExtraBody) is LyricsExtraMessage x)
                    _extra = x with { SongId = songId };
            }
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            _log.Warn($"local library: the lyrics of \"{songId}\" don't read: {e.Message}");
        }
        // The PC's own word timing, when it has one (package 6b), over the stored lyrics.
        try
        {
            if (_lyrics is not null && TimedLyrics?.Invoke(songId) is { } timed) _lyrics = LocalLyrics.Apply(_lyrics, timed);
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            _log.Warn($"local library: the PC's word timing of \"{songId}\" failed: {e.Message}");
        }
        try
        {
            if (_store.ArtPath(songId) is { } art && File.Exists(art)) _cover = new CoverMessage(songId, File.ReadAllBytes(art));
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            _log.Warn($"local library: the cover of \"{songId}\" doesn't read: {e.Message}");
        }
    }

    // ---------------------------------------------------------------- Tracks

    private LocalTrack TrackOf(StoredSong s)
    {
        var (albumLufs, albumPeak) = (float.NaN, float.NaN);
        if (s.AlbumId.Length > 0)
        {
            if (!_albums.TryGetValue(s.AlbumId, out var album))
            {
                try { album = LocalLoudness.Album(_store.AlbumSongs(s.AlbumId).Select(x => (x.Lufs, x.PeakDb))); }
                catch (Exception e) when (e is not OutOfMemoryException) { album = (float.NaN, float.NaN); }
                _albums[s.AlbumId] = album;
            }
            (albumLufs, albumPeak) = album;
        }
        bool trims = (s.Flags & (LibSongFlags.Episode | LibSongFlags.Video)) == 0;
        return new LocalTrack(s.SongId, s.FormId, s.Title, Artists(s), s.Album, s.AlbumId, s.DurationMs, s.Lufs, s.PeakDb, albumLufs, albumPeak, trims);
    }

    /// <summary>The row at <paramref name="position"/> of a list as shown, or the row with <paramref name="key"/> when it moved.</summary>
    private (Row? Row, Row[] Rows) Find(string listId, int position, string key)
    {
        var rows = ShownRows(listId);
        if (position >= 0 && position < rows.Length && (key.Length == 0 || rows[position].Item.Key == key)) return (rows[position], rows);
        var found = key.Length == 0 ? null : rows.FirstOrDefault(r => r.Item.Key == key);
        return (found, rows);
    }

    private bool CantPlay(StoredSong s)
    {
        ShowNotice($"\"{s.Title}\" isn't on this PC yet: sync it from the phone");
        return false;
    }

    // ---------------------------------------------------------------- Commands

    public bool SendCommand(BridgeCommand command, long argument = 0, string uid = "", long targetIndex = 0, string targetUid = "")
    {
        switch (command)
        {
            case BridgeCommand.PlayPause: return _player.PlayPause();
            case BridgeCommand.Play: return _player.Play();
            case BridgeCommand.Pause: return _player.Pause();
            case BridgeCommand.Next: return _player.Next();
            case BridgeCommand.Previous: return _player.Previous();
            case BridgeCommand.Shuffle: return _player.ToggleShuffle();
            case BridgeCommand.Repeat: return _player.CycleRepeat();
            case BridgeCommand.SeekTo: return _player.SeekTo(argument);
            case BridgeCommand.SeekBy: return _player.SeekBy(argument);
            case BridgeCommand.PlayQueued: return _player.PlayQueued(uid, (int)argument);
            case BridgeCommand.MoveQueued: return _player.MoveQueued((int)argument, (int)targetIndex);
            case BridgeCommand.RemoveQueued: return _player.RemoveQueued(uid);
            case BridgeCommand.ClearQueue: return _player.ClearQueue();
            case BridgeCommand.Sing: return _player.SetSing(argument != 0);
            case BridgeCommand.SingLevel: return _player.SetSingLevel((int)argument);
            case BridgeCommand.SingKey: return _player.SetSingKey((int)argument);
            case BridgeCommand.LyricsOffset:
                if (_player.State().CurrentEntry is not { } e) return false;
                lock (_lock) _offsets[e.Track.SongId] = (int)Math.Clamp(argument, -120_000, 120_000);
                Changed?.Invoke();
                return true;
            default:
                // Like and Not for me change the phone's library: read-only here.
                ShowNotice("Likes are kept on the phone: connect it to change them");
                return false;
        }
    }

    public bool RequestList(string listId, int first, int count)
    {
        lock (_lock)
            if (_wanted.Add(listId)) Touch();
        return true;
    }

    public bool RequestQueue(int first, int count) => true; // the whole queue is always in the snapshot

    public bool SetListFilter(string listId, string filter)
    {
        filter = filter.Trim();
        lock (_lock)
        {
            _filters.TryGetValue(listId, out string? old);
            if ((old ?? "") == filter) return true;
            _filters[listId] = filter;
            Touch();
        }
        Changed?.Invoke();
        return true;
    }

    public bool Search(string query, string? pill = null)
    {
        query = query.Trim();
        lock (_lock)
        {
            _query = query;
            _searchRows = query.Length == 0 ? Array.Empty<Row>() : SearchRows(query);
            Touch();
        }
        Changed?.Invoke();
        return true;
    }

    public bool OpenPage(string listId, int position, string key)
    {
        lock (_lock)
        {
            var (row, _) = Find(listId, position, key);
            if (row is null || row.Page == PageKind.None) return false;
            if (!OpenLocked(row.Page, row.PageId, row.Item.Title)) return false;
        }
        Changed?.Invoke();
        return true;
    }

    /// <summary>An album's or artist's songs as the opened page.</summary>
    private bool OpenLocked(PageKind kind, string id, string title)
    {
        try
        {
            var songs = kind == PageKind.Album ? _store.AlbumSongs(id) : _store.ArtistSongs(id);
            if (songs.Count == 0) return false;
            _openRows = songs.Select(SongRow).ToArray();
            _openTitle = title.Length > 0 ? title : kind == PageKind.Album ? "Album" : "Artist";
            _openSerial++;
            _wanted.Add(OpenId);
            _rows.Remove(OpenId);
            _filters.Remove(OpenId);
            _dirty = true;
            _builtAtMs = long.MinValue / 2; // the tab appears now
            return true;
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            _log.Warn($"local library: opening {kind} \"{id}\" failed: {e.Message}");
            return false;
        }
    }

    public bool PlayFromList(string listId, int position, string key, PlayHow how)
    {
        IReadOnlyList<LocalTrack> tracks;
        int start = 0;
        lock (_lock)
        {
            var (row, rows) = Find(listId, position, key);
            if (how == PlayHow.ShuffleList)
            {
                tracks = rows.Where(r => r.Song is { } s && Playable(s.FormId)).Select(r => TrackOf(r.Song!)).ToList();
                if (tracks.Count == 0)
                {
                    ShowNoticeLocked("None of these songs is on this PC yet");
                    return false;
                }
            }
            else
            {
                if (row is null) return false;
                if (row.Page != PageKind.None) return OpenLocked(row.Page, row.PageId, row.Item.Title) && Notify();
                var song = row.Song!;
                if (!Playable(song.FormId)) return CantPlay(song);
                if (how is PlayHow.PlayNext or PlayHow.AddToQueue) tracks = new[] { TrackOf(song) };
                else
                {
                    var playable = rows.Where(r => r.Song is { } s && Playable(s.FormId)).ToList();
                    start = playable.IndexOf(row);
                    tracks = playable.Select(r => TrackOf(r.Song!)).ToList();
                }
            }
        }
        return how switch
        {
            PlayHow.ShuffleList => _player.ShuffleTracks(tracks),
            PlayHow.PlayNext => _player.PlayNext(tracks),
            PlayHow.AddToQueue => _player.AddToQueue(tracks),
            _ => _player.PlayTracks(tracks, Math.Max(0, start)),
        };
    }

    private bool Notify()
    {
        Changed?.Invoke();
        return true;
    }

    private void ShowNoticeLocked(string text) => _notice = new NoticeSnapshot(text, (_notice?.Serial ?? 0) + 1);

    public bool PlayQueued(uint queueIndex, string uid, int position = -1) => _player.PlayQueued(uid, position >= 0 ? position : (int)queueIndex);

    public bool MoveQueued(int from, int to) => _player.MoveQueued(from, to);

    public bool RemoveQueued(uint queueIndex, string uid) => _player.RemoveQueued(uid);

    public bool SongAction(string listId, int position, string key, SongAction action, string argument = "")
    {
        StoredSong? song = SongFor(listId, position, key);
        if (song is null) return false;
        lock (_lock)
        {
            bool opened = action switch
            {
                Core.Protocol.SongAction.GoToAlbum or Core.Protocol.SongAction.MoreFromAlbum when song.AlbumId.Length > 0 =>
                    OpenLocked(PageKind.Album, song.AlbumId, song.Album),
                Core.Protocol.SongAction.GoToArtist or Core.Protocol.SongAction.MoreFromArtist when song.Artists.Count > 0 =>
                    OpenLocked(PageKind.Artist, ArtistKey(song.Artists[0]), song.Artists[0].Name),
                _ => false,
            };
            if (!opened) ShowNoticeLocked("Not available on this PC: connect the phone for it");
        }
        Changed?.Invoke();
        return true;
    }

    private static string ArtistKey(LibArtist a) => a.Id.Length > 0 ? a.Id : "name:" + a.Name;

    /// <summary>The song a menu is for: a list's row, a queued song ("queue": key its uid) or the one playing ("now").</summary>
    private StoredSong? SongFor(string listId, int position, string key)
    {
        string? songId = null;
        if (listId == SongActionMessage.NowListId) songId = _player.State().CurrentEntry?.Track.SongId;
        else if (listId == SongActionMessage.QueueListId) songId = _player.State().Queue.FirstOrDefault(e => e.Uid == key)?.Track.SongId;
        else
        {
            lock (_lock) return Find(listId, position, key).Row?.Song;
        }
        if (songId is null) return null;
        try { return _store.Song(songId); }
        catch (Exception e) when (e is not OutOfMemoryException) { return null; }
    }

    public bool SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs)
    {
        if (action == Core.Protocol.SongAction.RemoveFromQueue && listId == SongActionMessage.QueueListId)
        {
            bool any = false;
            foreach (var s in songs) any |= _player.RemoveQueued(s.Key);
            return any;
        }
        if (action is Core.Protocol.SongAction.PlayNext or Core.Protocol.SongAction.AddToQueue)
        {
            var tracks = new List<LocalTrack>();
            foreach (var r in songs)
            {
                var s = SongFor(listId, (int)r.Position, r.Key);
                lock (_lock)
                    if (s is not null && Playable(s.FormId)) tracks.Add(TrackOf(s));
            }
            if (tracks.Count == 0)
            {
                ShowNotice("None of these songs is on this PC yet");
                return false;
            }
            return action == Core.Protocol.SongAction.PlayNext ? _player.PlayNext(tracks) : _player.AddToQueue(tracks);
        }
        ShowNotice("Not available on this PC: connect the phone for it");
        return false;
    }

    public bool RequestLyrics(string songId) => true; // always in the snapshot

    public bool StopLyrics() => true;

    public void Dispose()
    {
        _store.Changed -= OnStoreChanged;
        _player.Changed -= OnPlayerChanged;
        _player.Notice -= ShowNotice;
    }
}
