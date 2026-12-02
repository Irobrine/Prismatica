using System.Text;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class PlayerFeaturesCodecTests
{
    private static T RoundTrip<T>(T m) where T : BridgeMessage =>
        Assert.IsType<T>(new MessageReader(new MemoryStream(MessageCodec.Encode(m))).Read());

    private static byte[] Payload(BridgeMessage m) => MessageCodec.Encode(m)[ProtocolConstants.HeaderSize..];

    // ---- NOW_PLAYING's trailing fields ----

    [Fact]
    public void NowPlaying_Extras_RoundTrip()
    {
        var m = new NowPlayingMessage("T", "A", "B", NowPlayingFlags.Playing, RepeatMode.Off, 1000, 10, "s1",
            new NowPlayingExtra(SongFlags.Liked | SongFlags.SingAvailable | SongFlags.SingOn, 35, -3, -1200));
        var back = RoundTrip(m);
        Assert.Equal(m, back);
        Assert.True(back.Liked);
        Assert.False(back.NotForMe);
        Assert.True(back.SingOn && back.SingAvailable);
        Assert.Equal((35, -3, -1200), (back.Extra!.Value.SingLevel, back.Extra.Value.SingKey, back.Extra.Value.LyricsOffsetMs));
    }

    [Fact]
    public void NowPlaying_Extras_Layout_AfterTheSongId()
    {
        var bytes = Payload(new NowPlayingMessage("", "", "", 0, 0, 0, 0, "x", new NowPlayingExtra(SongFlags.NotForMe, 100, -6, 500)));
        // ... "x", then flags 2, level 100, key −6 (0xFA), offset 500.
        Assert.Equal(new byte[] { 1, 0, (byte)'x', 2, 100, 0xFA, 0xF4, 0x01, 0, 0 }, bytes[^10..]);
    }

    [Fact]
    public void NowPlaying_FromAnOlderPhone_HasNoExtras()
    {
        Assert.Null(RoundTrip(new NowPlayingMessage("T", "A", "B", 0, 0, 0, 0, "s1")).Extra);
        var oldest = RoundTrip(new NowPlayingMessage("T", "A", "B", 0, 0, 0, 0));
        Assert.Equal(("", (NowPlayingExtra?)null), (oldest.SongId, oldest.Extra));
        Assert.False(oldest.Liked);
    }

    // ---- COMMAND 13–20 ----

    [Theory]
    [InlineData(BridgeCommand.Like, 1L, new byte[] { 13, 1, 0, 0, 0 })]
    [InlineData(BridgeCommand.NotForMe, 0L, new byte[] { 14, 0, 0, 0, 0 })]
    [InlineData(BridgeCommand.Sing, 1L, new byte[] { 17, 1, 0, 0, 0 })]
    [InlineData(BridgeCommand.SingLevel, 40L, new byte[] { 18, 40, 0, 0, 0 })]
    [InlineData(BridgeCommand.SingKey, -2L, new byte[] { 19, 0xFE, 0xFF, 0xFF, 0xFF })]
    [InlineData(BridgeCommand.LyricsOffset, -120000L, new byte[] { 20, 0x40, 0x2B, 0xFE, 0xFF })]
    [InlineData(BridgeCommand.ClearQueue, 0L, new byte[] { 16 })]
    public void Commands_WithTheirArguments(BridgeCommand command, long argument, byte[] payload)
    {
        var m = new CommandMessage(command, argument);
        Assert.Equal(payload, Payload(m));
        Assert.Equal(m, RoundTrip(m));
    }

    [Fact]
    public void RemoveQueued_IndexAndUid()
    {
        var m = new CommandMessage(BridgeCommand.RemoveQueued, 7, "u7");
        Assert.Equal(new byte[] { 15, 7, 0, 0, 0, 2, 0, (byte)'u', (byte)'7' }, Payload(m));
        Assert.Equal(m, RoundTrip(m));
    }

    // ---- LYRICS_EXTRA's translations ----

    [Fact]
    public void LyricsExtra_Translations_RoundTrip_AndAreTrailing()
    {
        var m = new LyricsExtraMessage("s", RomanizationMode.Beside, false, Array.Empty<RomanizedLine>(), Array.Empty<FuriganaLine>(),
            new[] { new TranslatedLine(3, "Calling your name"), new TranslatedLine(5, "Like the stars") });
        var back = RoundTrip(m);
        Assert.Equal(m, back);
        Assert.Equal("Calling your name", back.TranslationOf(3));
        Assert.Null(back.TranslationOf(4));
        var without = Payload(m with { Translations = null });
        Assert.Equal(without, Payload(m)[..without.Length]); // the same bytes, then the block
    }

    [Fact]
    public void LyricsExtra_FromAnOlderPhone_HasNoTranslations()
    {
        var back = RoundTrip(new LyricsExtraMessage("s", RomanizationMode.None, false, Array.Empty<RomanizedLine>(), Array.Empty<FuriganaLine>()));
        Assert.Null(back.Translations);
        Assert.Null(back.TranslationOf(0));
    }

    [Fact]
    public void LyricsExtra_ATranslationCountLargerThanThePayload_IsBroken()
    {
        // Song "", mode 0, under, no romanized lines, no furigana, then 500 translations and nothing after.
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x38, new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0xF4, 0x01 }));
    }

    // ---- New messages ----

    [Fact]
    public void SongAction_Layout()
    {
        var m = new SongActionMessage("queue", 4, "u4", SongAction.AddToPlaylist, "pl:1");
        Assert.Equal(new byte[] { 5, 0, (byte)'q', (byte)'u', (byte)'e', (byte)'u', (byte)'e', 4, 0, 0, 0, 2, 0, (byte)'u', (byte)'4', 7, 4, 0, (byte)'p', (byte)'l', (byte)':', (byte)'1' },
            Payload(m));
        Assert.Equal(m, RoundTrip(m));
        Assert.Equal(new SongActionMessage("now", 0, "", SongAction.StartRadio), RoundTrip(new SongActionMessage("now", 0, "", SongAction.StartRadio)));
    }

    [Fact]
    public void Notice_AndTheLyricsSourceMessages_RoundTrip()
    {
        Assert.Equal(new NoticeMessage("Added to Road trip"), RoundTrip(new NoticeMessage("Added to Road trip")));
        Assert.Equal(new LyricsSourcesRequestMessage(""), RoundTrip(new LyricsSourcesRequestMessage("")));
        Assert.Equal(new LyricsSourceMessage("s1", "lrclib"), RoundTrip(new LyricsSourceMessage("s1", "lrclib")));
        var sources = new LyricsSourcesMessage("s1", "lrclib", new[]
        {
            new LyricsSourceEntry("ytm", "YouTube Music", LyricsSourceState.Plain, false),
            new LyricsSourceEntry("lrclib", "LRCLIB", LyricsSourceState.SyncedByWord, true),
            new LyricsSourceEntry("musixmatch", "Musixmatch", LyricsSourceState.Looking, false),
        });
        var back = RoundTrip(sources);
        Assert.Equal(sources, back);
        Assert.True(back.Sources[1].Censored);
        Assert.Equal(new byte[] { 5, 1 }, Payload(sources)[(2 + 2 + 2 + 6 + 2 + 3 + 2 + 13 + 2 + 2 + 2 + 6 + 2 + 6)..][..2]); // lrclib: word by word, censored
    }

    [Fact]
    public void Cover_IsTheIdThenTheJpeg_AndEmptyMeansNone()
    {
        byte[] jpeg = { 0xFF, 0xD8, 0xFF, 0xE0, 1, 2, 3, 0xFF, 0xD9 };
        var m = new CoverMessage("s1", jpeg);
        Assert.Equal(new byte[] { 2, 0, (byte)'s', (byte)'1' }.Concat(jpeg).ToArray(), Payload(m));
        var back = RoundTrip(m);
        Assert.Equal(m, back);
        Assert.True(back.HasCover);
        Assert.False(RoundTrip(new CoverMessage("s1", ReadOnlyMemory<byte>.Empty)).HasCover);
    }

    [Fact]
    public void Lists_AddTargets_IsKind9()
    {
        var m = new ListsMessage(1, new[] { new ListEntry("add:targets", ListKind.AddTargets, "Add to playlist", 3) });
        Assert.Equal(ListKind.AddTargets, RoundTrip(m).Lists[0].Kind);
        Assert.Equal(9, (int)ListKind.AddTargets);
    }
}

public class PlayerFeaturesSessionTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly BridgeServer _server;

    public PlayerFeaturesSessionTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, new FakeAudio(), _clock);
    }

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    private static void Sync(TestPhone phone, ulong token)
    {
        phone.Send(new PingMessage(token));
        while (phone.Next() is not PongMessage pong || pong.Token != token) { }
    }

    private static NowPlayingMessage Song(string id) => new("Title " + id, "A", "B", NowPlayingFlags.Playing, RepeatMode.Off, 200_000, 0, id);

    [Fact]
    public void TheCover_IsTheSongPlayings_KeptPerSong()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new CoverMessage("s1", new byte[] { 1 }));
        phone.Send(new CoverMessage("s2", new byte[] { 2 }));
        phone.Send(Song("s1"));
        Sync(phone, 1);
        Assert.Equal(new byte[] { 1 }, _server.GetSnapshot().Cover!.Jpeg.ToArray());
        phone.Send(Song("s3")); // no cover for it
        Sync(phone, 2);
        Assert.Null(_server.GetSnapshot().Cover);
        phone.Send(Song("s2"));
        Sync(phone, 3);
        Assert.Equal(new byte[] { 2 }, _server.GetSnapshot().Cover!.Jpeg.ToArray());
        phone.Send(new CoverMessage("s2", ReadOnlyMemory<byte>.Empty)); // "no cover" replaces it
        Sync(phone, 4);
        Assert.Null(_server.GetSnapshot().Cover);
    }

    [Fact]
    public void Notices_CountUp_AndSourcesFollowTheSong()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(Song("s1"));
        phone.Send(new NoticeMessage("Added to Road trip"));
        phone.Send(new LyricsSourcesMessage("s1", "", new[] { new LyricsSourceEntry("a", "A", LyricsSourceState.Looking, false) }));
        Sync(phone, 1);
        var snap = _server.GetSnapshot();
        Assert.Equal(new NoticeSnapshot("Added to Road trip", 1), snap.Notice);
        Assert.Equal("s1", snap.LyricsSources!.SongId);
        phone.Send(new NoticeMessage("Liked"));
        phone.Send(Song("s2"));
        Sync(phone, 2);
        snap = _server.GetSnapshot();
        Assert.Equal(2, snap.Notice!.Serial);
        Assert.Null(snap.LyricsSources); // another song's
    }

    [Fact]
    public void TheNewCommands_AndMessages_GoToThePhone()
    {
        Assert.False(_server.SongAction("songs", 1, "k", SongAction.StartRadio));
        using var phone = new TestPhone(_server);
        phone.Hello();
        Assert.True(_server.SendCommand(BridgeCommand.Like, 1));
        Assert.Equal(new CommandMessage(BridgeCommand.Like, 1), phone.Next());
        Assert.True(_server.RemoveQueued(5, "u5"));
        Assert.Equal(new CommandMessage(BridgeCommand.RemoveQueued, 5, "u5"), phone.Next());
        Assert.True(_server.SendCommand(BridgeCommand.LyricsOffset, -400));
        Assert.Equal(new CommandMessage(BridgeCommand.LyricsOffset, -400), phone.Next());
        Assert.True(_server.SendCommand(BridgeCommand.ClearQueue, 99, "ignored"));
        Assert.Equal(new CommandMessage(BridgeCommand.ClearQueue), phone.Next());
        Assert.True(_server.SongAction("queue", 3, "u3", SongAction.AddToNewPlaylist, "Evening"));
        Assert.Equal(new SongActionMessage("queue", 3, "u3", SongAction.AddToNewPlaylist, "Evening"), phone.Next());
        Assert.True(_server.RequestLyricsSources("s1"));
        Assert.Equal(new LyricsSourcesRequestMessage("s1"), phone.Next());
        Assert.True(_server.SetLyricsSource("s1", "lrclib"));
        Assert.Equal(new LyricsSourceMessage("s1", "lrclib"), phone.Next());
    }
}

public class SongSettingsTests
{
    [Theory]
    [InlineData(0, "In sync")]
    [InlineData(400, "+0.4 s earlier")]
    [InlineData(-1200, "−1.2 s later")]
    [InlineData(120000, "+120.0 s earlier")]
    [InlineData(250, "+0.25 s earlier")]
    public void Offset_Reads(int ms, string text) => Assert.Equal(text, SongSettings.DescribeOffset(ms));

    [Fact]
    public void Limits()
    {
        Assert.Equal(120_000, SongSettings.ClampOffset(500_000));
        Assert.Equal(-120_000, SongSettings.ClampOffset(-500_000));
        Assert.Equal(6, SongSettings.ClampKey(9));
        Assert.Equal(-6, SongSettings.ClampKey(-7));
        Assert.Equal(0, SongSettings.ClampLevel(-1));
        Assert.Equal("−3", SongSettings.DescribeKey(-3));
        Assert.Equal("+2", SongSettings.DescribeKey(2));
    }

    [Fact]
    public void Optimistic_HoldsUntilTheNextAnswer_OrTheTimeRunsOut()
    {
        var o = new Optimistic<bool>();
        object first = new(), second = new();
        o.Set(true, first, 1000);
        Assert.True(o.Resolve(false, first, 1500));       // the phone hasn't answered: the user's value
        Assert.False(o.Resolve(false, second, 1600));     // a new NOW_PLAYING: the phone's
        o.Set(true, second, 2000);
        Assert.False(o.Resolve(false, second, 2000 + Optimistic<bool>.HoldMs)); // no answer for too long
        Assert.False(o.Pending);
    }
}
