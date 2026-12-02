using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class PillsAndFiltersProtocolTests
{
    private static readonly SearchPill[] Pills =
    {
        new("TOP", "Top results"), new("SONGS", "Songs"), new("ALBUMS", "Albums"), new("PHONE", "On this phone"),
    };

    public static IEnumerable<object[]> Messages()
    {
        yield return new object[] { new ListsMessage(4, new[] { new ListEntry("songs", ListKind.LibrarySongs, "Liked songs", 9) }, Pills) };
        yield return new object[] { new ListsMessage(4, new[] { new ListEntry("open", ListKind.OpenedPage, "Discovery", 14) }, Array.Empty<SearchPill>()) };
        yield return new object[] { new ListInfoMessage("songs", 3, 12, "night") };
        yield return new object[] { new ListItemsMessage("search", 2, 0, new[]
        {
            new ListItem("album:7", "Discovery", "Album · Daft Punk", 0, ListItem.PageFlags(PageKind.Album)),
            new ListItem("k1", "One More Time", "Daft Punk", 320_000, ListItemFlags.Explicit),
        }, "daft") };
        yield return new object[] { new ListRequestMessage("pl:2", 5, 0, 60, "ünï night") };
        yield return new object[] { new SearchMessage(9, "daft punk", "ALBUMS") };
        yield return new object[] { new SearchMessage(10, "daft punk", "") };
        yield return new object[] { new OpenMessage("search", 4, "album:7") };
    }

    [Theory]
    [MemberData(nameof(Messages))]
    public void RoundTrip(BridgeMessage message) =>
        Assert.Equal(message, new MessageReader(new MemoryStream(MessageCodec.Encode(message))).Read());

    [Fact]
    public void Layouts()
    {
        // LISTS' pills block: u8 n, then str id, str label.
        var lists = MessageCodec.Encode(new ListsMessage(1, Array.Empty<ListEntry>(), new[] { new SearchPill("TOP", "Top") }));
        Assert.Equal(new byte[] { 1, 3, 0, (byte)'T', (byte)'O', (byte)'P', 3, 0, (byte)'T', (byte)'o', (byte)'p' }, lists[^11..]);
        // SEARCH's pill, LIST_REQUEST's filter: a trailing str.
        Assert.Equal(new byte[] { 0x34, 10, 0, 0, 0, 7, 0, 0, 0, 1, 0, (byte)'q', 1, 0, (byte)'S' }, MessageCodec.Encode(new SearchMessage(7, "q", "S")));
        Assert.Equal(new byte[] { 0x33, 16, 0, 0, 0, 1, 0, (byte)'p', 0, 0, 0, 0, 0, 0, 0, 0, 10, 0, 1, 0, (byte)'n' },
            MessageCodec.Encode(new ListRequestMessage("p", 0, 0, 10, "n")));
        // OPEN: str list id, u32 position, str key.
        Assert.Equal(new byte[] { 0x37, 10, 0, 0, 0, 1, 0, (byte)'s', 4, 0, 0, 0, 1, 0, (byte)'a' }, MessageCodec.Encode(new OpenMessage("s", 4, "a")));
        // A page's flags: bit 2, the kind in bits 4–6.
        Assert.Equal((ListItemFlags)0b0010_0100, ListItem.PageFlags(PageKind.Artist));
        var page = new ListItem("a", "A", "", 0, ListItem.PageFlags(PageKind.Podcast) | ListItemFlags.Explicit);
        Assert.True(page.IsPage);
        Assert.Equal(PageKind.Podcast, page.PageKind);
        Assert.Equal(PageKind.None, new ListItem("k", "", "", 1, ListItemFlags.Explicit).PageKind);
    }

    [Fact]
    public void WithoutTheNewFields_OlderMessagesRead_AndNothingExtraIsWritten()
    {
        // An older phone's LISTS: no pills block at all (null, not empty).
        var old = MessageCodec.Encode(new ListsMessage(1, new[] { new ListEntry("s", ListKind.LibrarySongs, "S", 1) }));
        Assert.Null(Assert.IsType<ListsMessage>(MessageCodec.Decode(0x30, old.AsMemory(5))).Pills);
        // No filter, no pill: the old layouts byte for byte.
        Assert.Equal(16, MessageCodec.Encode(new ListInfoMessage("p", 9, 230)).Length);
        Assert.Equal(12, MessageCodec.Encode(new SearchMessage(7, "q")).Length);
        Assert.Null(Assert.IsType<SearchMessage>(MessageCodec.Decode(0x34, MessageCodec.Encode(new SearchMessage(7, "q")).AsMemory(5))).Pill);
        Assert.Equal("", Assert.IsType<ListInfoMessage>(MessageCodec.Decode(0x31, MessageCodec.Encode(new ListInfoMessage("p", 1, 2)).AsMemory(5))).Filter);
    }

    [Theory]
    [InlineData((byte)0x30, new byte[] { 1, 0, 0, 0, 0, 0, 5, 1, 0, (byte)'a' })]     // 5 pills claimed
    [InlineData((byte)0x30, new byte[] { 1, 0, 0, 0, 0, 0, 1, 9, 0, (byte)'a', 0, 0 })] // a pill id past the end
    [InlineData((byte)0x31, new byte[] { 1, 0, (byte)'p', 1, 0, 0, 0, 2, 0, 0, 0, 4, 0, (byte)'a' })] // filter cut short
    [InlineData((byte)0x34, new byte[] { 1, 0, 0, 0, 0, 0, 3, 0, (byte)'a' })]       // pill cut short
    [InlineData((byte)0x37, new byte[] { 1, 0, (byte)'s', 4, 0, 0 })]                // OPEN cut short
    public void Malformed_Throws(byte type, byte[] payload) =>
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(type, payload));
}

public class ListFilterTests
{
    private static ListItemsMessage Items(string filter, uint version, int first, int n) =>
        new("p", version, (uint)first, Enumerable.Range(first, n).Select(i => new ListItem($"k{i}", $"T{i}", "A", 1, 0)).ToArray(), filter);

    [Fact]
    public void AFilter_IsAnotherList_AnswersForOtherFiltersDropped()
    {
        var m = new ListMirror("p");
        m.Apply(new ListInfoMessage("p", 1, 300));
        m.Apply(Items("", 1, 0, 25));
        Assert.Equal(25, m.Snapshot.Items.Count);

        Assert.True(m.SetFilter(" night "));
        Assert.Equal("night", m.Snapshot.Filter);
        Assert.False(m.Snapshot.Known);
        Assert.Empty(m.Snapshot.Items);
        Assert.False(m.SetFilter("night"));

        // A late answer for the whole list, and one for an older filter: dropped.
        Assert.False(m.Apply(new ListInfoMessage("p", 1, 300)));
        Assert.False(m.Apply(new ListInfoMessage("p", 1, 40, "nig")));
        Assert.True(m.Apply(new ListInfoMessage("p", 1, 12, "night")));
        Assert.False(m.Apply(Items("", 1, 0, 12)));
        Assert.True(m.Apply(Items("night", 1, 0, 12)));
        Assert.Equal(12, m.Snapshot.Count);
        Assert.Equal(12, m.Snapshot.Items.Count);

        // Back to the whole list: from scratch again.
        Assert.True(m.SetFilter(""));
        Assert.False(m.Snapshot.Known);
    }

    [Fact]
    public void AFilter_ForgetsWhatWasAskedFor()
    {
        var m = new ListMirror("p");
        m.MarkRequested(0, 60, 0);
        Assert.Empty(m.MissingRanges(0, 59, 10));
        m.SetFilter("x");
        Assert.Equal(new[] { (0, 60) }, m.MissingRanges(0, 59, 10));
    }
}

public class OpenAndPillsSessionTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly BridgeServer _server;

    public OpenAndPillsSessionTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, new FakeAudio(), _clock);
    }

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    private static void Sync(TestPhone phone, ulong token)
    {
        phone.Send(new PingMessage(token));
        while (phone.Next() is not PongMessage pong || pong.Token != token) { }
    }

    private static readonly SearchPill[] Pills = { new("TOP", "Top results"), new("SONGS", "Songs") };

    [Fact]
    public void Search_SendsThePill_OnlyToAPhoneWithPills()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new ListsMessage(1, Array.Empty<ListEntry>()));
        Sync(phone, 1);
        Assert.True(_server.Search("air", "TOP"));
        Assert.Equal(new SearchMessage(1, "air"), phone.Next()); // an older phone: no pill field

        phone.Send(new ListsMessage(2, Array.Empty<ListEntry>(), Pills));
        Sync(phone, 2);
        Assert.Equal(Pills, _server.GetSnapshot().Lists!.Pills);
        Assert.True(_server.Search("air", "SONGS"));
        Assert.Equal(new SearchMessage(2, "air", "SONGS"), phone.Next());
        Assert.Equal("SONGS", _server.GetSnapshot().Lists!.Search.Pill);
    }

    [Fact]
    public void Open_ThenTheAnnouncedPage_RaisesOpenSerial_OldPageCleared()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new ListsMessage(1, new[] { new ListEntry("open", ListKind.OpenedPage, "First album", 10) }));
        phone.Send(new ListInfoMessage("open", 1, 10));
        Sync(phone, 1);
        Assert.Equal(0, _server.GetSnapshot().Lists!.OpenSerial); // not opened from here
        Assert.True(_server.GetSnapshot().Lists!.DataOf("open")!.Known);

        Assert.True(_server.OpenPage("search", 4, "album:7"));
        Assert.Equal(new OpenMessage("search", 4, "album:7"), phone.Next());
        Assert.False(_server.GetSnapshot().Lists!.DataOf("open")!.Known); // the old page's songs went

        phone.Send(new ListsMessage(2, new[] { new ListEntry("open", ListKind.OpenedPage, "Discovery", 14) }));
        Sync(phone, 2);
        Assert.Equal(1, _server.GetSnapshot().Lists!.OpenSerial);
        // Another LISTS (a rename elsewhere): no second switch.
        phone.Send(new ListsMessage(3, new[] { new ListEntry("open", ListKind.OpenedPage, "Discovery", 14) }));
        Sync(phone, 3);
        Assert.Equal(1, _server.GetSnapshot().Lists!.OpenSerial);

        // Opening the same page again (LISTS unchanged): still counts.
        Assert.True(_server.OpenPage("search", 4, "album:7"));
        phone.Next();
        phone.Send(new ListsMessage(3, new[] { new ListEntry("open", ListKind.OpenedPage, "Discovery", 14) }));
        Sync(phone, 4);
        Assert.Equal(2, _server.GetSnapshot().Lists!.OpenSerial);
    }

    [Fact]
    public void AFilteredList_IsRequestedWithItsFilter()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        Assert.True(_server.SetListFilter("songs", "night"));
        Assert.Equal(1, _server.RequestListRange("songs", 0, 39));
        Assert.Equal(new ListRequestMessage("songs", 0, 0, 40, "night"), phone.Next());
        phone.Send(new ListInfoMessage("songs", 2, 3, "night"));
        phone.Send(new ListItemsMessage("songs", 2, 0, new[] { new ListItem("songs:9", "Night", "A", 1, 0) }, "night"));
        Sync(phone, 1);
        var data = _server.GetSnapshot().Lists!.DataOf("songs")!;
        Assert.Equal(("night", 3, 1), (data.Filter, data.Count, data.Items.Count));
        // Playing a filtered song: COMMAND 12 with its position in the filtered list and its key.
        Assert.True(_server.PlayFromList("songs", 0, "songs:9", PlayHow.PlayList));
        Assert.Equal(new CommandMessage(BridgeCommand.PlayFromList, 0, "songs:9", ListId: "songs"), phone.Next());
    }
}
