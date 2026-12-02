using System.Buffers.Binary;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class ListsProtocolTests
{
    private static LyricsMessage WordLyrics(int offset = 0) => new("song-1", LyricsKind.SyncedByWord, "LRCLIB", offset, new[]
    {
        new LyricLine(1000, 3000, "Hello world", LyricLineFlags.None,
            new[] { new LyricWord(1000, 1500, "Hello"), new LyricWord(1600, 3000, "world") },
            new[] { new LyricWord(2000, 2500, "(oh)") }),
        new LyricLine(5000, 7000, "Ünïcode", LyricLineFlags.OtherSide | LyricLineFlags.Gap, Array.Empty<LyricWord>(), Array.Empty<LyricWord>()),
    });

    public static IEnumerable<object[]> Messages()
    {
        yield return new object[] { new ListsMessage(3, new[]
        {
            new ListEntry("songs", ListKind.LibrarySongs, "Songs", 1200),
            new ListEntry("pl:42", ListKind.Playlist, "Röad trip", ListEntry.UnknownCount),
            new ListEntry("search", ListKind.SearchResults, "", 0),
        }) };
        yield return new object[] { new ListsMessage(0, Array.Empty<ListEntry>()) };
        yield return new object[] { new ListInfoMessage("pl:42", 9, 230) };
        yield return new object[] { new ListItemsMessage("songs", 2, 100, new[]
        {
            new ListItem("k1", "Title", "Artist", 215_000, ListItemFlags.Explicit | ListItemFlags.Downloaded),
            new ListItem("", "", "", 0, ListItemFlags.None),
        }) };
        yield return new object[] { new ListItemsMessage("songs", 2, 0, Enumerable.Range(0, 25).Select(i => new ListItem($"k{i}", "T", "A", 1, 0)).ToArray()) };
        yield return new object[] { new ListRequestMessage("downloads", 0, 40, 100) };
        yield return new object[] { new SearchMessage(7, "daft punk") };
        yield return new object[] { new SearchMessage(8, "") };
        yield return new object[] { new LyricsRequestMessage("song-1") };
        yield return new object[] { new LyricsRequestMessage(LyricsRequestMessage.Stop) };
        yield return new object[] { WordLyrics() };
        yield return new object[] { WordLyrics(-250) };
        yield return new object[] { new LyricsMessage("x", LyricsKind.Plain, "", 0, new[]
            { new LyricLine(0, 0, "Just text", LyricLineFlags.None, Array.Empty<LyricWord>(), Array.Empty<LyricWord>()) }) };
        yield return new object[] { new LyricsMessage("x", LyricsKind.None, "", 0, Array.Empty<LyricLine>()) };
        yield return new object[] { new CommandMessage(BridgeCommand.PlayFromList, 17, "key-17", ListId: "pl:42", How: PlayHow.AddToQueue) };
        yield return new object[] { new NowPlayingMessage("T", "A", "B", NowPlayingFlags.Playing, RepeatMode.Off, 1000, 0, "song-9") };
    }

    [Theory]
    [MemberData(nameof(Messages))]
    public void RoundTrip(BridgeMessage message)
    {
        var bytes = MessageCodec.Encode(message);
        Assert.Equal((byte)message.Type, bytes[0]);
        Assert.Equal((uint)(bytes.Length - 5), BinaryPrimitives.ReadUInt32LittleEndian(bytes.AsSpan(1)));
        Assert.Equal(message, new MessageReader(new MemoryStream(bytes)).Read());
    }

    [Fact]
    public void Layouts()
    {
        Assert.Equal(new byte[] { 0x30, 18, 0, 0, 0, 3, 0, 0, 0, 1, 0, 1, 0, (byte)'s', 1, 2, 0, (byte)'S', (byte)'o', 0xFF, 0xFF, 0xFF, 0xFF },
            MessageCodec.Encode(new ListsMessage(3, new[] { new ListEntry("s", ListKind.LibrarySongs, "So", ListEntry.UnknownCount) })));
        Assert.Equal(new byte[] { 0x31, 11, 0, 0, 0, 1, 0, (byte)'p', 9, 0, 0, 0, 230, 0, 0, 0 },
            MessageCodec.Encode(new ListInfoMessage("p", 9, 230)));
        Assert.Equal(new byte[]
        {
            0x32, 27, 0, 0, 0,
            1, 0, (byte)'p', 2, 0, 0, 0, 5, 0, 0, 0, 1, 0,      // list id, version, first, n
            1, 0, (byte)'k', 1, 0, (byte)'T', 1, 0, (byte)'A',  // key, title, artist
            0xE8, 3, 0, 0, 3,                                    // duration 1000, flags explicit|downloaded
        }, MessageCodec.Encode(new ListItemsMessage("p", 2, 5, new[] { new ListItem("k", "T", "A", 1000, ListItemFlags.Explicit | ListItemFlags.Downloaded) })));
        Assert.Equal(new byte[] { 0x33, 13, 0, 0, 0, 1, 0, (byte)'p', 0, 0, 0, 0, 40, 0, 0, 0, 100, 0 },
            MessageCodec.Encode(new ListRequestMessage("p", 0, 40, 100)));
        Assert.Equal(new byte[] { 0x34, 7, 0, 0, 0, 7, 0, 0, 0, 1, 0, (byte)'q' }, MessageCodec.Encode(new SearchMessage(7, "q")));
        Assert.Equal(new byte[] { 0x35, 3, 0, 0, 0, 1, 0, (byte)'-' }, MessageCodec.Encode(new LyricsRequestMessage("-")));
        // COMMAND 12: str list id, u32 position, str key, u8 how.
        Assert.Equal(new byte[] { 0x09, 13, 0, 0, 0, 12, 1, 0, (byte)'p', 17, 0, 0, 0, 2, 0, (byte)'k', (byte)'7', 1 },
            MessageCodec.Encode(new CommandMessage(BridgeCommand.PlayFromList, 17, "k7", ListId: "p", How: PlayHow.PlayNext)));
    }

    [Fact]
    public void Lyrics_Layout_WithANegativeOffset_AndBackgroundWords()
    {
        var m = new LyricsMessage("s", LyricsKind.SyncedByWord, "", -250, new[]
        {
            new LyricLine(1000, 2000, "a", LyricLineFlags.OtherSide, new[] { new LyricWord(1000, 2000, "a") }, new[] { new LyricWord(1500, 1900, "b") }),
        });
        Assert.Equal(new byte[]
        {
            0x36, 50, 0, 0, 0,
            1, 0, (byte)'s',            // song id
            3,                          // synced by word
            0, 0,                       // source ""
            0x06, 0xFF, 0xFF, 0xFF,     // offset -250
            1, 0,                       // lines
            0xE8, 3, 0, 0, 0xD0, 7, 0, 0, 1, 0, (byte)'a', 2,   // start, end, text, flags (other side)
            1, 0, 0xE8, 3, 0, 0, 0xD0, 7, 0, 0, 1, 0, (byte)'a', // words
            1, 0, 0xDC, 5, 0, 0, 0x6C, 7, 0, 0, 1, 0, (byte)'b', // background words
        }, MessageCodec.Encode(m));
    }

    [Fact]
    public void NowPlaying_WithoutTheSongId_StillReads()
    {
        // As an older phone sends it: ends after the position.
        var full = MessageCodec.Encode(new NowPlayingMessage("T", "A", "", NowPlayingFlags.None, RepeatMode.Off, 1, 2, "song-1"));
        var old = full.AsMemory(5, full.Length - 5 - 8); // without "song-1" (2 + 6 bytes)
        var m = Assert.IsType<NowPlayingMessage>(MessageCodec.Decode(0x08, old));
        Assert.Equal("", m.SongId);
        Assert.Equal(2u, m.PositionMs);
        Assert.Equal("song-1", ((NowPlayingMessage)MessageCodec.Decode(0x08, full.AsMemory(5))).SongId);
    }

    [Fact]
    public void Limits_AreEnforced()
    {
        var items26 = Enumerable.Range(0, 26).Select(_ => new ListItem("", "", "", 0, 0)).ToArray();
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new ListItemsMessage("p", 1, 0, items26)));
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new ListRequestMessage("p", 1, 0, 101)));

        var p = new List<byte> { 1, 0, (byte)'p', 1, 0, 0, 0, 0, 0, 0, 0, 26, 0 };
        for (int i = 0; i < 26; i++) p.AddRange(new byte[11]);
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x32, p.ToArray()));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x33, new byte[] { 1, 0, (byte)'p', 0, 0, 0, 0, 0, 0, 0, 0, 101, 0 }));
    }

    [Theory]
    [InlineData((byte)0x30, new byte[] { 1, 0, 0, 0, 5, 0, 0, 0 })]                             // LISTS: 5 claimed, 2 bytes
    [InlineData((byte)0x30, new byte[] { 1, 0, 0, 0, 1, 0, 9, 0, 1, 2, 3, 4, 5, 6, 7 })]       // id longer than the payload
    [InlineData((byte)0x31, new byte[] { 1, 0, (byte)'p', 1, 0, 0, 0 })]                        // LIST_INFO cut short
    [InlineData((byte)0x32, new byte[] { 1, 0, (byte)'p', 1, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0, 0 })] // 2 items claimed
    [InlineData((byte)0x34, new byte[] { 1, 0, 0 })]                                            // SEARCH cut short
    [InlineData((byte)0x35, new byte[] { 5, 0, (byte)'a' })]                                    // string past the end
    [InlineData((byte)0x36, new byte[] { 0, 0, 3, 0, 0, 0, 0, 0, 0, 9, 0 })]                    // 9 lines claimed, none there
    [InlineData((byte)0x36, new byte[] { 0, 0, 3, 0, 0, 0, 0, 0, 0, 1, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 200, 0, 0, 0 })]                                       // 200 words claimed
    [InlineData((byte)0x09, new byte[] { 12, 1, 0, (byte)'p', 1, 0, 0, 0, 1, 0, (byte)'k' })]   // COMMAND 12 without "how"
    public void Malformed_Throws(byte type, byte[] payload) =>
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(type, payload));
}

public class ListMirrorTests
{
    private static ListItemsMessage Items(string id, uint version, int first, int n) =>
        new(id, version, (uint)first, Enumerable.Range(first, n).Select(i => new ListItem($"k{i}", $"T{i}", "A", 1000, 0)).ToArray());

    [Fact]
    public void Info_ThenItems_NewVersionDropsThem_OtherVersionsDropped()
    {
        var m = new ListMirror("p");
        Assert.False(m.Snapshot.Known);
        Assert.False(m.Apply(Items("p", 1, 0, 5))); // before LIST_INFO
        Assert.True(m.Apply(new ListInfoMessage("p", 1, 230)));
        Assert.True(m.Apply(Items("p", 1, 0, 25)));
        Assert.Equal(25, m.Snapshot.Items.Count);
        Assert.False(m.Apply(Items("p", 2, 25, 25))); // another version
        Assert.False(m.Apply(new ListInfoMessage("p", 1, 230))); // nothing new
        Assert.True(m.Apply(new ListInfoMessage("p", 2, 231)));
        Assert.Empty(m.Snapshot.Items);
        Assert.Equal(231, m.Snapshot.Count);
    }

    [Fact]
    public void MissingRanges_PendingAndTimeout_LikeTheQueue()
    {
        var m = new ListMirror("p");
        // Length unknown yet: the range itself is what's missing.
        Assert.Equal(new[] { (0, 60) }, m.MissingRanges(0, 59, 0));
        m.Apply(new ListInfoMessage("p", 1, 300));
        m.Apply(Items("p", 1, 0, 50));
        Assert.Equal(new[] { (50, 100), (150, 50) }, m.MissingRanges(0, 199, 0));
        m.MarkRequested(50, 100, 1000);
        Assert.Equal(new[] { (150, 50) }, m.MissingRanges(0, 199, 2000));
        Assert.Equal(new[] { (50, 100), (150, 50) }, m.MissingRanges(0, 199, 1000 + PageTracker.PendingTimeoutMs));
    }
}

public class ListCatalogTests
{
    [Fact]
    public void Lists_ThatGoAway_AreForgotten()
    {
        var c = new ListCatalog();
        c.Apply(new ListsMessage(1, new[] { new ListEntry("a", ListKind.Playlist, "A", 3), new ListEntry("b", ListKind.Playlist, "B", 4) }));
        c.Apply(new ListInfoMessage("a", 1, 3), 0);
        c.Apply(new ListInfoMessage("b", 1, 4), 0);
        Assert.Equal(2, c.Snapshot(0).Data.Count);
        c.Apply(new ListsMessage(2, new[] { new ListEntry("b", ListKind.Playlist, "B", 4) }));
        var s = c.Snapshot(0);
        Assert.Single(s.Lists);
        Assert.Null(s.DataOf("a"));
        Assert.NotNull(s.DataOf("b"));
    }

    [Fact]
    public void Search_Searching_ThenAnswered_WhenNamedAfterTheQuery()
    {
        var c = new ListCatalog();
        Assert.Equal(SearchStatus.None, c.Snapshot(0).Search.Status);
        uint first = c.StartSearch("  daft punk ", 1000);
        Assert.Equal("daft punk", c.Snapshot(1000).Search.Query);
        Assert.Equal(SearchStatus.Searching, c.Snapshot(1000).Search.Status);

        c.Apply(new ListInfoMessage(ListCatalog.SearchListId, 5, 12), 1500);
        Assert.Equal(SearchStatus.Searching, c.Snapshot(1500).Search.Status); // LISTS doesn't name it yet
        c.Apply(new ListsMessage(2, new[] { new ListEntry("search", ListKind.SearchResults, "Daft Punk", 12) }));
        Assert.Equal(SearchStatus.Answered, c.Snapshot(1600).Search.Status);

        // A new search: new id, old results gone at once.
        c.Apply(new ListItemsMessage("search", 5, 0, new[] { new ListItem("k", "T", "A", 1, 0) }));
        uint second = c.StartSearch("air", 2000);
        Assert.True(second > first);
        Assert.Equal(SearchStatus.Searching, c.Snapshot(2000).Search.Status);
        Assert.False(c.Snapshot(2000).DataOf("search")!.Known);
    }

    [Fact]
    public void Search_AnsweredAfterAGrace_IfLISTSIsSlow_NoAnswerAfter20s_EmptyClears()
    {
        var c = new ListCatalog();
        c.StartSearch("air", 0);
        c.Apply(new ListInfoMessage("search", 1, 3), 500);
        Assert.Equal(SearchStatus.Searching, c.Snapshot(1000).Search.Status);
        Assert.Equal(SearchStatus.Answered, c.Snapshot(2000).Search.Status);

        c.StartSearch("zzz", 10_000);
        Assert.Equal(SearchStatus.Searching, c.Snapshot(29_999).Search.Status);
        Assert.Equal(SearchStatus.NoAnswer, c.Snapshot(10_000 + ListCatalog.SearchTimeoutMs).Search.Status);

        c.StartSearch("", 40_000);
        Assert.Equal(SearchStatus.None, c.Snapshot(40_000).Search.Status);
    }
}

public class LyricsTimingTests
{
    private static LyricsMessage Lyrics(int offset = 0, LyricsKind kind = LyricsKind.SyncedByWord) => new("s", kind, "", offset, new[]
    {
        new LyricLine(1000, 3000, "Hello world", LyricLineFlags.None,
            new[] { new LyricWord(1000, 2000, "Hello"), new LyricWord(2000, 3000, "world") },
            new[] { new LyricWord(1500, 2500, "(oh)") }),
        new LyricLine(5000, 6000, "Again", LyricLineFlags.None, new[] { new LyricWord(5000, 6000, "Again") }, Array.Empty<LyricWord>()),
    });

    [Fact]
    public void BeforeTheFirstLine_None()
    {
        Assert.Equal(-1, LyricsTiming.At(Lyrics(), 0).Line);
        Assert.Equal(-1, LyricsTiming.At(Lyrics(), 999).Line);
    }

    [Fact]
    public void InALine_TheWordsFill()
    {
        var p = LyricsTiming.At(Lyrics(), 1500);
        Assert.Equal(0, p.Line);
        Assert.False(p.InGap);
        Assert.Equal(new[] { 0.5f, 0f }, p.Words);
        Assert.Equal(new[] { 0f }, p.Background);
        p = LyricsTiming.At(Lyrics(), 2750);
        Assert.Equal(new[] { 1f, 0.75f }, p.Words);
        Assert.Equal(new[] { 1f }, p.Background);
    }

    [Fact]
    public void BetweenLines_AGap_AndAfterTheLast()
    {
        var gap = LyricsTiming.At(Lyrics(), 4000);
        Assert.Equal(0, gap.Line);
        Assert.True(gap.InGap);
        Assert.Equal(new[] { 1f, 1f }, gap.Words);
        Assert.Equal(1, LyricsTiming.At(Lyrics(), 5000).Line);
        var after = LyricsTiming.At(Lyrics(), 60_000);
        Assert.Equal(1, after.Line);
        Assert.True(after.InGap);
    }

    [Fact]
    public void TheOffset_ShiftsEveryTime()
    {
        // +500: everything half a second later.
        Assert.Equal(-1, LyricsTiming.At(Lyrics(500), 1200).Line);
        Assert.Equal(new[] { 0.5f, 0f }, LyricsTiming.At(Lyrics(500), 2000).Words);
        // -500: earlier.
        Assert.Equal(0, LyricsTiming.At(Lyrics(-500), 600).Line);
        Assert.Equal(1, LyricsTiming.At(Lyrics(-500), 4500).Line);
        Assert.Equal(4500, LyricsTiming.LineStartMs(Lyrics(-500), 1));
        Assert.Equal(0, LyricsTiming.LineStartMs(Lyrics(-2000), 0)); // never before the song
    }

    [Fact]
    public void Plain_HasNoTiming()
    {
        Assert.Equal(-1, LyricsTiming.At(Lyrics(kind: LyricsKind.Plain), 2000).Line);
        Assert.Equal(0, LyricsTiming.At(Lyrics(kind: LyricsKind.SyncedByLine), 2000).Line); // synced by line is timed
    }
}

public class ListsSessionTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly BridgeServer _server;

    public ListsSessionTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, new FakeAudio(), _clock);
    }

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    private static void Sync(TestPhone phone, ulong token)
    {
        phone.Send(new PingMessage(token));
        while (phone.Next() is not PongMessage pong || pong.Token != token) { }
    }

    [Fact]
    public void Lists_InTheSnapshot_Requests_AndClearedOnDisconnect()
    {
        var phone = new TestPhone(_server);
        phone.Hello();
        Assert.Empty(_server.GetSnapshot().Lists!.Lists);
        phone.Send(new ListsMessage(1, new[] { new ListEntry("songs", ListKind.LibrarySongs, "Songs", 1200) }));
        Sync(phone, 1);
        Assert.Single(_server.GetSnapshot().Lists!.Lists);

        // Unknown length: one request for the range; then the phone answers.
        Assert.Equal(1, _server.RequestListRange("songs", 0, 59));
        Assert.Equal(new ListRequestMessage("songs", 0, 0, 60), phone.Next());
        Assert.Equal(0, _server.RequestListRange("songs", 0, 59)); // pending
        phone.Send(new ListInfoMessage("songs", 4, 1200));
        phone.Send(new ListItemsMessage("songs", 4, 0, Enumerable.Range(0, 25).Select(i => new ListItem($"k{i}", "T", "A", 1, 0)).ToArray()));
        Sync(phone, 2);
        Assert.Equal(25, _server.GetSnapshot().Lists!.DataOf("songs")!.Items.Count);
        Assert.Equal(2, _server.RequestListRange("songs", 0, 200)); // 60..159 (25..59 still pending), 160..200
        Assert.Equal(new ListRequestMessage("songs", 4, 60, 100), phone.Next());
        Assert.Equal(new ListRequestMessage("songs", 4, 160, 41), phone.Next());

        phone.Dispose();
        SpinWait.SpinUntil(() => !_server.IsConnected, 5000);
        Assert.Null(_server.GetSnapshot().Lists);
    }

    [Fact]
    public void Search_PlayFromList_Lyrics_SendWhatTheDocSays()
    {
        Assert.False(_server.Search("x"));
        using var phone = new TestPhone(_server);
        phone.Hello();
        Assert.True(_server.Search("air"));
        Assert.Equal(new SearchMessage(1, "air"), phone.Next());
        Assert.True(_server.Search("daft punk"));
        Assert.Equal(new SearchMessage(2, "daft punk"), phone.Next());
        Assert.Equal(SearchStatus.Searching, _server.GetSnapshot().Lists!.Search.Status);

        Assert.True(_server.PlayFromList("pl:1", 4, "k4", PlayHow.PlayNext));
        Assert.Equal(new CommandMessage(BridgeCommand.PlayFromList, 4, "k4", ListId: "pl:1", How: PlayHow.PlayNext), phone.Next());

        Assert.True(_server.SetLyricsWanted(true, "song-9"));
        Assert.Equal(new LyricsRequestMessage("song-9"), phone.Next());
        Assert.True(_server.SetLyricsWanted(true, "song-9")); // unchanged: nothing sent
        Assert.True(_server.StopLyrics());
        Assert.Equal(new LyricsRequestMessage("-"), phone.Next());
        phone.ExpectNothingQueued();

        var lyrics = new LyricsMessage("song-9", LyricsKind.Plain, "", 0, Array.Empty<LyricLine>());
        phone.Send(lyrics);
        Sync(phone, 3);
        Assert.Equal(lyrics, _server.GetSnapshot().Lyrics);
    }
}
