using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Render;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Local;

namespace PrismaticaBridge.Tests;

public sealed class LocalBackendTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "prism-local-" + Guid.NewGuid().ToString("N"));
    private readonly LibraryStore _store;
    private readonly MemoryDecoderFactory _files = new();
    private readonly LocalPlayer _player;
    private long _now = 1_000_000;

    public LocalBackendTests()
    {
        _store = new LibraryStore(_root, _ => 100UL * 1024 * 1024 * 1024);
        _player = new LocalPlayer(new LibraryFormSource(_store), _files, new FakeAudio(),
            options: new LocalPlayerOptions { StartThread = false, Random = new Random(2) });
    }

    public void Dispose()
    {
        _player.Dispose();
        _store.Dispose();
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    private void Song(string id, string title, string artist, string album, string albumId, LibSongFlags flags = LibSongFlags.None, bool audio = true)
    {
        _store.UpsertSong(new LibSongMessage(id, "f-" + id, 1, title, new[] { new LibArtist(artist, "ar-" + artist) }, album, albumId, 2000, flags,
            -12f, -1f, 1));
        if (!audio) return;
        var part = _store.BeginForm(new LibFileMessage(1, id, "f-" + id, "audio/flac", "flac", 4, new byte[32], 2000, Array.Empty<float>()));
        File.WriteAllBytes(part.Path, new byte[] { 1, 2, 3, 4 });
        var form = _store.CompleteForm("f-" + id, "fp", 48000, 2, 96000, 0, FormState.Complete);
        _files.Files[form.Path] = new float[96000 * 2];
    }

    private LocalBackend Library()
    {
        Song("s1", "Alpha", "Ann", "First", "al1");
        Song("s2", "Bravo", "Ben", "First", "al1");
        Song("s3", "Charlie", "Ann", "Second", "al2", audio: false);
        Song("e1", "Episode one", "Show", "", "", LibSongFlags.Episode);
        _store.ReplaceLists(new LibListsMessage(1, new[]
        {
            new LibListEntry("songs", LibListKind.Liked, "Liked songs", 3),
            new LibListEntry("downloads", LibListKind.Downloads, "Downloads", 1),
            new LibListEntry("pl:mix", LibListKind.Playlist, "My mix", 2),
        }));
        _store.ReplaceListSongs("songs", 1, new[] { "s2", "s1", "s3" });
        _store.ReplaceListSongs("downloads", 1, new[] { "s1" });
        _store.ReplaceListSongs("pl:mix", 1, new[] { "s3", "s2" });
        return new LocalBackend(_store, _player, nowMs: () => _now);
    }

    private static ListSnapshot Data(BridgeSnapshot s, string id) => s.Lists!.DataOf(id) ?? throw new Xunit.Sdk.XunitException($"no data for {id}");

    [Fact]
    public void The_catalog_has_librarys_pills_and_the_playlists()
    {
        using var backend = Library();
        Assert.True(backend.IsLocal);
        Assert.Equal("On this PC", backend.Name);
        var snap = backend.GetSnapshot();
        Assert.True(snap.Connected);
        var lists = snap.Lists!.Lists;
        Assert.Equal(new[] { LocalBackend.LikedPill, LocalBackend.DownloadsPill, LocalBackend.AlbumsPill, LocalBackend.ArtistsPill, LocalBackend.EpisodesPill },
            lists.Where(l => l.Kind == ListKind.LibraryPill).Select(l => l.Id));
        Assert.Contains(lists, l => l is { Id: "pl:mix", Kind: ListKind.Playlist, Title: "My mix" });
        Assert.Equal(LocalBackend.LikedPill, snap.Lists.LibraryStart);
        Assert.DoesNotContain(lists, l => l.Id == LocalBackend.LocalPill); // no local files synced
    }

    [Fact]
    public void A_list_asked_for_comes_whole_in_its_order_and_filters()
    {
        using var backend = Library();
        Assert.True(backend.RequestList(LocalBackend.LikedPill, 0, 50));
        var liked = Data(backend.GetSnapshot(), LocalBackend.LikedPill);
        Assert.True(liked.Known);
        Assert.Equal(3, liked.Count);
        Assert.Equal(new[] { "Bravo", "Alpha", "Charlie" }, Enumerable.Range(0, 3).Select(i => liked.ItemAt(i)!.Value.Title));
        Assert.Equal("Ben", liked.ItemAt(0)!.Value.Artist);
        // The download mark: its audio is on this PC.
        Assert.True((liked.ItemAt(0)!.Value.Flags & ListItemFlags.Downloaded) != 0);
        Assert.True((liked.ItemAt(2)!.Value.Flags & ListItemFlags.Downloaded) == 0);

        backend.SetListFilter(LocalBackend.LikedPill, "ann");
        var filtered = Data(backend.GetSnapshot(), LocalBackend.LikedPill);
        Assert.Equal("ann", filtered.Filter);
        Assert.Equal(new[] { "Alpha", "Charlie" }, Enumerable.Range(0, filtered.Count).Select(i => filtered.ItemAt(i)!.Value.Title));

        backend.RequestList(LocalBackend.EpisodesPill, 0, 10);
        var episodes = Data(backend.GetSnapshot(), LocalBackend.EpisodesPill);
        Assert.Equal(1, episodes.Count);
        Assert.Equal("Episode one", episodes.ItemAt(0)!.Value.Title);
    }

    [Fact]
    public void Search_uses_the_stores_index()
    {
        using var backend = Library();
        backend.Search("brav");
        var snap = backend.GetSnapshot();
        Assert.Equal(SearchStatus.Answered, snap.Lists!.Search.Status);
        var results = Data(snap, LocalBackend.SearchId);
        Assert.Equal(1, results.Count);
        Assert.Equal("s2", results.ItemAt(0)!.Value.Key);
        backend.Search("");
        Assert.Equal(SearchStatus.None, backend.GetSnapshot().Lists!.Search.Status);
    }

    [Fact]
    public void Albums_and_artists_open_as_pages()
    {
        using var backend = Library();
        backend.RequestList(LocalBackend.AlbumsPill, 0, 50);
        var albums = Data(backend.GetSnapshot(), LocalBackend.AlbumsPill);
        Assert.Equal(2, albums.Count);
        var first = albums.ItemAt(0)!.Value;
        Assert.Equal(PageKind.Album, first.PageKind);
        Assert.Equal("First", first.Title);

        int serial = backend.GetSnapshot().Lists!.OpenSerial;
        Assert.True(backend.OpenPage(LocalBackend.AlbumsPill, 0, first.Key));
        var snap = backend.GetSnapshot();
        Assert.Equal(serial + 1, snap.Lists!.OpenSerial);
        Assert.Contains(snap.Lists.Lists, l => l is { Id: LocalBackend.OpenId, Kind: ListKind.OpenedPage, Title: "First" });
        var page = Data(snap, LocalBackend.OpenId);
        Assert.Equal(new[] { "Alpha", "Bravo" }, Enumerable.Range(0, page.Count).Select(i => page.ItemAt(i)!.Value.Title));

        backend.RequestList(LocalBackend.ArtistsPill, 0, 50);
        var artists = Data(backend.GetSnapshot(), LocalBackend.ArtistsPill);
        int ann = Enumerable.Range(0, artists.Count).First(i => artists.ItemAt(i)!.Value.Title == "Ann");
        Assert.Equal("2 songs", artists.ItemAt(ann)!.Value.Artist);
        Assert.True(backend.OpenPage(LocalBackend.ArtistsPill, ann, artists.ItemAt(ann)!.Value.Key));
        Assert.Equal(2, Data(backend.GetSnapshot(), LocalBackend.OpenId).Count);
    }

    [Fact]
    public void Playing_from_a_list_queues_its_songs_that_are_here()
    {
        using var backend = Library();
        backend.RequestList(LocalBackend.LikedPill, 0, 50);
        backend.GetSnapshot();
        Assert.True(backend.PlayFromList(LocalBackend.LikedPill, 1, "s1", PlayHow.PlayList));
        var snap = backend.GetSnapshot();
        // Charlie's audio isn't here: left out of the queue.
        Assert.Equal(new[] { "Bravo", "Alpha" }, snap.Queue!.Items.OrderBy(kv => kv.Key).Select(kv => kv.Value.Title));
        Assert.Equal(1, snap.Queue.Current);
        Assert.Equal("Alpha", snap.NowPlaying!.Message.Title);
        Assert.Equal("s1", snap.NowPlaying.Message.SongId);
        Assert.True(snap.NowPlaying.Message.IsPlaying);

        Assert.False(backend.PlayFromList(LocalBackend.LikedPill, 2, "s3", PlayHow.PlayList));
        Assert.Contains("Charlie", backend.GetSnapshot().Notice!.Text);

        Assert.True(backend.PlayFromList(LocalBackend.LikedPill, 0, "s2", PlayHow.AddToQueue));
        Assert.Equal(3, backend.GetSnapshot().Queue!.Count);
        Assert.True(backend.SendCommand(BridgeCommand.Pause));
        Assert.False(backend.GetSnapshot().NowPlaying!.Message.IsPlaying);
        // Read-only: likes stay the phone's.
        Assert.False(backend.SendCommand(BridgeCommand.Like, 1));
    }

    [Fact]
    public void Shows_the_stored_lyrics_and_cover_of_the_song_playing()
    {
        using var backend = Library();
        var line = new LyricLine(0, 1000, "Hello", LyricLineFlags.None, Array.Empty<LyricWord>(), Array.Empty<LyricWord>());
        var lyrics = new LyricsMessage("s1", LyricsKind.SyncedByLine, "Prism", 250, new[] { line });
        byte[] body = MessageCodec.Encode(lyrics)[ProtocolConstants.HeaderSize..];
        _store.UpsertLyrics(new LibLyricsMessage("s1", body, ReadOnlyMemory<byte>.Empty, "h", "k", "en", LibAlignWants.No, 0, Array.Empty<LibPlanPiece>()));
        _store.SetArt("s1", new byte[] { 0xFF, 0xD8, 0xFF, 0xD9 });

        backend.RequestList(LocalBackend.DownloadsPill, 0, 10);
        backend.GetSnapshot();
        Assert.True(backend.PlayFromList(LocalBackend.DownloadsPill, 0, "s1", PlayHow.PlayList));
        var snap = backend.GetSnapshot();
        Assert.Equal(lyrics, snap.Lyrics);
        Assert.Equal(4, snap.Cover!.Jpeg.Length);
        Assert.Equal(250, snap.NowPlaying!.Message.Extra!.Value.LyricsOffsetMs);

        Assert.True(backend.SendCommand(BridgeCommand.LyricsOffset, -500));
        snap = backend.GetSnapshot();
        Assert.Equal(-500, snap.Lyrics!.OffsetMs);
        Assert.Equal(-500, snap.NowPlaying!.Message.Extra!.Value.LyricsOffsetMs);
    }

    [Fact]
    public void The_pcs_own_word_timing_is_shown_over_the_stored_lyrics_when_there_is_one()
    {
        using var backend = Library();
        var line = new LyricLine(1000, 3000, "Hello world", LyricLineFlags.None, Array.Empty<LyricWord>(), Array.Empty<LyricWord>());
        var stored = new LyricsMessage("s1", LyricsKind.SyncedByLine, "Prism", 0, new[] { line });
        byte[] body = MessageCodec.Encode(stored)[ProtocolConstants.HeaderSize..];
        _store.UpsertLyrics(new LibLyricsMessage("s1", body, ReadOnlyMemory<byte>.Empty, "h", "k", "en", LibAlignWants.Align, 0, Array.Empty<LibPlanPiece>()));
        var final = LocalLyricsTests.Final(new Core.Enhance.AlignedLine(0, "Hello world", 1000, 3000, false, new[]
        {
            new Core.Enhance.AlignedWord(1100, 1900, "Hello "),
            new Core.Enhance.AlignedWord(2000, 2900, "world"),
        }));
        backend.TimedLyrics = id => id == "s1" ? final : null;
        backend.RequestList(LocalBackend.DownloadsPill, 0, 10);
        backend.GetSnapshot();
        backend.PlayFromList(LocalBackend.DownloadsPill, 0, "s1", PlayHow.PlayList);
        var shown = backend.GetSnapshot().Lyrics!;
        Assert.Equal(LyricsKind.SyncedByWord, shown.Kind);
        Assert.Equal(new[] { "Hello ", "world" }, shown.Lines[0].Words.Select(w => w.Text));
        Assert.Equal(2000u, shown.Lines[0].Words[1].StartMs);
    }

    [Fact]
    public void Go_to_album_opens_it_here_and_the_phones_actions_say_so()
    {
        using var backend = Library();
        backend.RequestList(LocalBackend.LikedPill, 0, 50);
        backend.GetSnapshot();
        Assert.True(backend.SongAction(LocalBackend.LikedPill, 0, "s2", SongAction.GoToAlbum));
        var snap = backend.GetSnapshot();
        Assert.Contains(snap.Lists!.Lists, l => l is { Id: LocalBackend.OpenId, Title: "First" });
        backend.SongAction(LocalBackend.LikedPill, 0, "s2", SongAction.StartRadio);
        Assert.Contains("phone", backend.GetSnapshot().Notice!.Text);
    }
}

public class LocalSwitchTests
{
    private sealed class FakeBackend(string name, bool local) : IPlayerBackend
    {
        public readonly List<BridgeCommand> Commands = new();
        public string Name => name;
        public bool IsLocal => local;
        public event Action? Changed { add { } remove { } }
        public BridgeSnapshot GetSnapshot() => new(true, name, null, null, 0, Array.Empty<Core.Streams.StreamSnapshot>());
        public bool SendCommand(BridgeCommand command, long argument = 0, string uid = "", long targetIndex = 0, string targetUid = "")
        {
            Commands.Add(command);
            return true;
        }
        public bool RequestList(string listId, int first, int count) => true;
        public bool SetListFilter(string listId, string filter) => true;
        public bool OpenPage(string listId, int position, string key) => true;
        public bool Search(string query, string? pill = null) => true;
        public bool PlayFromList(string listId, int position, string key, PlayHow how) => true;
        public bool PlayQueued(uint queueIndex, string uid, int position = -1) => true;
        public bool MoveQueued(int from, int to) => true;
        public bool RemoveQueued(uint queueIndex, string uid) => true;
        public bool RequestQueue(int first, int count) => true;
        public bool SongAction(string listId, int position, string key, SongAction action, string argument = "") => true;
        public bool SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs) => true;
        public bool RequestLyrics(string songId) => true;
        public bool StopLyrics() => true;
    }

    [Fact]
    public void No_phone_shows_this_pc_and_a_phone_takes_over_pausing_it()
    {
        var phone = new FakeBackend("Pixel", false);
        var local = new FakeBackend("On this PC", true);
        bool connected = false;
        var players = new BackendSwitch(phone, local, () => connected);
        int switched = 0;
        players.Switched += () => switched++;
        Assert.Same(local, players.Active);
        Assert.True(players.LocalActive);

        connected = true;
        players.PhoneConnected();
        Assert.Same(phone, players.Active);
        Assert.Equal(new[] { BridgeCommand.Pause }, local.Commands);
        Assert.Equal(1, switched);

        // The phone leaves: back to this PC's player, still paused (nothing more sent to it).
        connected = false;
        Assert.Same(local, players.Active);
        Assert.Single(local.Commands);
        Assert.Equal(2, switched);
        Assert.Empty(phone.Commands);
    }

    [Fact]
    public void A_connection_seen_before_its_hello_event_still_pauses_local_playback()
    {
        var phone = new FakeBackend("Pixel", false);
        var local = new FakeBackend("On this PC", true);
        bool connected = false;
        var players = new BackendSwitch(phone, local, () => connected);
        Assert.True(players.LocalActive);
        connected = true;
        Assert.Same(phone, players.Active);
        Assert.Equal(new[] { BridgeCommand.Pause }, local.Commands);
        players.PhoneConnected(); // the event, late: no second switch
        Assert.Same(phone, players.Active);
    }

    [Fact]
    public void Without_a_library_there_is_only_the_phone()
    {
        var phone = new FakeBackend("Pixel", false);
        var players = new BackendSwitch(phone, null, () => false);
        Assert.Same(phone, players.Active);
        Assert.False(players.LocalActive);
        players.PhoneConnected();
        Assert.Same(phone, players.Active);
    }
}
