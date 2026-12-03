using System.Text;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class LyricsExtraCodecTests
{
    // 君の名前を呼んで: romaji by word, furigana over 君 [0,1), 名前 [2,4), 呼 [5,6).
    internal static LyricsExtraMessage Japanese(string songId = "jp", RomanizationMode mode = RomanizationMode.Beside, bool over = false) =>
        new(songId, mode, over,
            new[]
            {
                new RomanizedLine(0, "kimi no namae wo yonde",
                    new[] { new LyricWord(1000, 2000, "kimi no"), new LyricWord(2000, 3500, "namae wo"), new LyricWord(3500, 4500, "yonde") },
                    new[] { new LyricWord(1200, 2200, "aa") }),
            },
            new[]
            {
                new FuriganaLine(0, new[] { new FuriganaSpan(0, 1, "きみ"), new FuriganaSpan(2, 4, "なまえ"), new FuriganaSpan(5, 6, "よ") }),
            });

    [Fact]
    public void RoundTrip_AJapaneseLine()
    {
        var m = Japanese(over: true);
        var back = Assert.IsType<LyricsExtraMessage>(new MessageReader(new MemoryStream(MessageCodec.Encode(m))).Read());
        Assert.Equal(m, back);
        Assert.Equal("なまえ", back.FuriganaOf(0)[1].Reading);
        Assert.Equal("yonde", back.RomanizedOf(0)!.Words[2].Text);
        Assert.Empty(back.FuriganaOf(1));
        Assert.Null(back.RomanizedOf(1));
    }

    [Fact]
    public void Layout_AsTheDocSays()
    {
        var m = new LyricsExtraMessage("s", RomanizationMode.Instead, false,
            new[] { new RomanizedLine(2, "yo", new[] { new LyricWord(5, 9, "yo") }, Array.Empty<LyricWord>()) },
            new[] { new FuriganaLine(2, new[] { new FuriganaSpan(0, 1, "よ") }) });
        var bytes = MessageCodec.Encode(m);
        byte[] yo = Encoding.UTF8.GetBytes("よ"); // 3 bytes
        var expected = new List<byte> { 0x38 };
        var payload = new List<byte>
        {
            1, 0, (byte)'s', // song id
            2, 0,            // mode 2 (instead), not over
            1, 0,            // one romanized line
            2, 0, 2, 0, (byte)'y', (byte)'o', // line 2, its text
            1, 0, 5, 0, 0, 0, 9, 0, 0, 0, 2, 0, (byte)'y', (byte)'o', // one word
            0, 0,            // no background words
            1, 0,            // one furigana line
            2, 0, 1, 0,      // line 2, one span
            0, 0, 1, 0, 3, 0, // [0,1), reading of 3 bytes
        };
        payload.AddRange(yo);
        expected.AddRange(BitConverter.GetBytes((uint)payload.Count));
        expected.AddRange(payload);
        Assert.Equal(expected.ToArray(), bytes);
    }

    [Fact]
    public void ACountLargerThanThePayload_IsABrokenMessage()
    {
        // Song "", mode 1, under, 9999 romanized lines and nothing after.
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x38, new byte[] { 0, 0, 1, 0, 0x0F, 0x27 }));
        // No romanized lines, 1 furigana line with 500 spans and nothing after.
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x38, new byte[] { 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, 0xF4, 0x01 }));
    }
}

public class LyricsStateTests
{
    private static LyricsMessage Lyrics(string song) => new(song, LyricsKind.SyncedByWord, "", 0, Array.Empty<LyricLine>());

    [Fact]
    public void ExtrasAfterTheirLyrics_Apply()
    {
        var s = new LyricsState();
        s.Apply(Lyrics("a"));
        Assert.Null(s.CurrentExtra);
        var x = LyricsExtraCodecTests.Japanese("a");
        s.Apply(x);
        Assert.Same(x, s.CurrentExtra);
    }

    [Fact]
    public void LateExtrasOfTheSongBefore_DontReplaceTheShownOnes()
    {
        var s = new LyricsState();
        s.Apply(Lyrics("new"));
        var mine = LyricsExtraCodecTests.Japanese("new");
        s.Apply(mine);
        s.Apply(LyricsExtraCodecTests.Japanese("old")); // the song before's, sent late
        Assert.Same(mine, s.CurrentExtra);
        s.Apply(Lyrics("new")); // its lyrics again (a new offset): still its own
        Assert.Same(mine, s.CurrentExtra);
    }

    [Fact]
    public void ExtrasBeforeTheirLyrics_WhileOthersShow_WaitForTheirLyrics()
    {
        var s = new LyricsState();
        s.Apply(Lyrics("a"));
        var a = LyricsExtraCodecTests.Japanese("a");
        s.Apply(a);
        var b = LyricsExtraCodecTests.Japanese("b");
        s.Apply(b);
        Assert.Same(a, s.CurrentExtra);
        s.Apply(Lyrics("b"));
        Assert.Same(b, s.CurrentExtra);
    }

    [Fact]
    public void ExtrasBeforeTheirLyrics_AreKept_UntilTheLyricsCome()
    {
        var s = new LyricsState();
        s.Apply(Lyrics("old"));
        var x = LyricsExtraCodecTests.Japanese("new");
        s.Apply(x);
        Assert.Null(s.CurrentExtra); // not the lyrics there now
        s.Apply(Lyrics("new"));
        Assert.Same(x, s.CurrentExtra);
    }

    [Fact]
    public void LyricsForAnotherSong_DropTheExtras()
    {
        var s = new LyricsState();
        s.Apply(Lyrics("a"));
        s.Apply(LyricsExtraCodecTests.Japanese("a"));
        s.Apply(Lyrics("b"));
        Assert.Null(s.CurrentExtra);
        s.Apply(Lyrics("a")); // back to a: its extras are gone, new ones will come
        Assert.Null(s.CurrentExtra);
    }

    [Fact]
    public void NewLyricsForTheSameSong_KeepTheExtras_UntilNewOnes()
    {
        var s = new LyricsState();
        s.Apply(Lyrics("a"));
        var first = LyricsExtraCodecTests.Japanese("a");
        s.Apply(first);
        s.Apply(Lyrics("a") with { OffsetMs = 300 }); // e.g. the listener shifted the lyrics
        Assert.Same(first, s.CurrentExtra);
        var second = LyricsExtraCodecTests.Japanese("a", RomanizationMode.Instead);
        s.Apply(second);
        Assert.Same(second, s.CurrentExtra);
    }

    [Fact]
    public void Clear_DropsBoth()
    {
        var s = new LyricsState();
        s.Apply(Lyrics("a"));
        s.Apply(LyricsExtraCodecTests.Japanese("a"));
        s.Clear();
        Assert.Null(s.Lyrics);
        Assert.Null(s.CurrentExtra);
    }
}

public class LyricsExtraSessionTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly BridgeServer _server;

    public LyricsExtraSessionTests()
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
    public void TheSnapshot_HasTheExtrasOfTheLyricsThere_AndLosesThemOnDisconnect()
    {
        using (var phone = new TestPhone(_server))
        {
            phone.Hello();
            var extra = LyricsExtraCodecTests.Japanese("song-1");
            phone.Send(extra); // before its lyrics
            Sync(phone, 1);
            Assert.Null(_server.GetSnapshot().LyricsExtra);
            phone.Send(new LyricsMessage("song-1", LyricsKind.SyncedByWord, "", 0, Array.Empty<LyricLine>()));
            Sync(phone, 2);
            Assert.Equal(extra, _server.GetSnapshot().LyricsExtra);
            phone.Send(new LyricsMessage("song-2", LyricsKind.Plain, "", 0, Array.Empty<LyricLine>()));
            Sync(phone, 3);
            Assert.Null(_server.GetSnapshot().LyricsExtra);
        }
        SpinWait.SpinUntil(() => !_server.IsConnected, 5000);
        _server.EndSwitchGrace(_clock); // the phone could come back on another link for a few seconds
        Assert.Null(_server.GetSnapshot().LyricsExtra);
    }
}

public class CharacterFillTests
{
    private static readonly LyricWord Namaewo = new(2000, 3500, "名前を")
        { Parts = new[] { new LyricPart(2000, 2500, 1), new LyricPart(2500, 3000, 1), new LyricPart(3000, 3500, 1) } };

    [Fact]
    public void ByParts_EachCharacterFillsInItsOwnPart()
    {
        Assert.Equal(0f, LyricsTiming.CharacterFill(Namaewo, 0, 1999));
        Assert.Equal(0.5f, LyricsTiming.CharacterFill(Namaewo, 0, 2250), 3);
        Assert.Equal(0f, LyricsTiming.CharacterFill(Namaewo, 1, 2250));
        Assert.Equal(1f, LyricsTiming.CharacterFill(Namaewo, 0, 2750));
        Assert.Equal(0.5f, LyricsTiming.CharacterFill(Namaewo, 1, 2750), 3);
        Assert.Equal(1f, LyricsTiming.CharacterFill(Namaewo, 2, 4000));
        Assert.Equal(0f, LyricsTiming.CharacterFill(Namaewo, 3, 4000)); // out of the word
    }

    [Fact]
    public void WithoutParts_TheWordsFillRunsAcrossItsCharacters()
    {
        var w = new LyricWord(0, 1000, "abcd");
        Assert.Equal(1f, LyricsTiming.CharacterFill(w, 0, 500));
        Assert.Equal(1f, LyricsTiming.CharacterFill(w, 1, 500), 3);
        Assert.Equal(0f, LyricsTiming.CharacterFill(w, 2, 500), 3);
        Assert.Equal(0.4f, LyricsTiming.CharacterFill(w, 2, 600), 3);
    }
}
