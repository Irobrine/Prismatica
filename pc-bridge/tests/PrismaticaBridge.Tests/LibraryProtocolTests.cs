using System.Collections.Concurrent;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

/// <summary>The library sync's and render streams' messages (docs/pc-library-sync.md, "Protocol") and the server's extension seam.</summary>
public class LibraryProtocolTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly FakeAudio _audio = new();
    private readonly BridgeServer _server;

    public LibraryProtocolTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { PcName = "TESTPC", AppVersion = "1.2.3", TickIntervalMs = 0 }, _audio, _clock);
    }

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    private static byte[] Str(string s)
    {
        var b = System.Text.Encoding.UTF8.GetBytes(s);
        return new[] { (byte)b.Length, (byte)(b.Length >> 8) }.Concat(b).ToArray();
    }

    private static byte[] U16(int v) => BitConverter.GetBytes((ushort)v);
    private static byte[] U32(uint v) => BitConverter.GetBytes(v);
    private static byte[] U64(ulong v) => BitConverter.GetBytes(v);
    private static byte[] F32(float v) => BitConverter.GetBytes(v);

    private static byte[] Message(byte type, params byte[][] parts)
    {
        var payload = parts.SelectMany(p => p).ToArray();
        return new[] { type }.Concat(U32((uint)payload.Length)).Concat(payload).ToArray();
    }

    [Fact]
    public void TypeNumbers_FollowTheDoc()
    {
        Assert.Equal(0x4A, (byte)MessageType.Library);
        Assert.Equal(0x58, (byte)MessageType.LibRemove);
        Assert.Equal(0x5C, (byte)MessageType.LibResultAck);
        Assert.Equal(0x61, (byte)MessageType.RstreamMiss);
        Assert.Equal(0x62, (byte)MessageType.LibStemOffer);
        Assert.Equal(0x65, (byte)MessageType.LibStemEnd);
        // 0x4A–0x65 are all named, once each.
        var named = Enum.GetValues<MessageType>().Select(t => (byte)t).Where(b => b is >= 0x4A and <= 0x65).ToArray();
        Assert.Equal(Enumerable.Range(0x4A, 0x65 - 0x4A + 1).Select(i => (byte)i), named.OrderBy(b => b));
    }

    [Fact]
    public void LibStem_Layouts()
    {
        var offer = new LibStemOfferMessage(7, "s", "f", 44100, 2, 120_000, 480_000);
        Assert.Equal(Message(0x62, U32(7), Str("s"), Str("f"), U32(44100), new byte[] { 2 }, U64(120_000), U64(480_000)),
            MessageCodec.Encode(offer));
        Assert.Equal(offer, MessageCodec.Decode(0x62, Message(0x62, U32(7), Str("s"), Str("f"), U32(44100), new byte[] { 2 }, U64(120_000), U64(480_000))[5..]));

        Assert.Equal(Message(0x63, U32(7), U64(1_000)), MessageCodec.Encode(new LibStemRequestMessage(7, 1_000)));
        Assert.Equal(new LibStemRequestMessage(7, 1_000), MessageCodec.Decode(0x63, Message(0x63, U32(7), U64(1_000))[5..]));

        var data = new LibStemDataMessage(7, 2_000, new byte[] { 1, 2, 3 });
        Assert.Equal(Message(0x64, U32(7), U64(2_000), new byte[] { 1, 2, 3 }), MessageCodec.Encode(data));
        Assert.Equal(data, MessageCodec.Decode(0x64, Message(0x64, U32(7), U64(2_000), new byte[] { 1, 2, 3 })[5..]));

        Assert.Equal(Message(0x65, U32(7), new byte[] { 0 }, Str("")), MessageCodec.Encode(new LibStemEndMessage(7, LibStemResult.Stored)));
        Assert.Equal(
            new LibStemEndMessage(7, LibStemResult.Cancelled, "not on the cable"),
            MessageCodec.Decode(0x65, Message(0x65, U32(7), new byte[] { 1 }, Str("not on the cable"))[5..]));
        // An older phone's message ends after the result.
        Assert.Equal(new LibStemEndMessage(7, LibStemResult.NoRoom), MessageCodec.Decode(0x65, Message(0x65, U32(7), new byte[] { 2 })[5..]));

        // More than a piece's worth: refused; a count the payload can't hold is broken.
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new LibStemDataMessage(1, 0, new byte[LibraryProtocol.MaxStemData + 1])));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x64, U32(1).Concat(U64(0)).Concat(new byte[LibraryProtocol.MaxStemData + 1]).ToArray()));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x65, U32(1).ToArray()));
    }

    [Fact]
    public void LibFile_Layout()
    {
        var sha = Enumerable.Range(0, 32).Select(i => (byte)i).ToArray();
        var expected = Message(0x52, U32(5), Str("s"), Str("f"), Str("audio/webm"), Str("webm"), U64(4096), sha, U32(1000), U16(2), F32(0.5f), F32(1f));
        Assert.Equal(expected, MessageCodec.Encode(new LibFileMessage(5, "s", "f", "audio/webm", "webm", 4096, sha, 1000, new[] { 0.5f, 1f })));
        // A SHA-256 that isn't 32 bytes isn't sent.
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new LibFileMessage(5, "s", "f", "", "", 0, new byte[31], 0, Array.Empty<float>())));
    }

    [Fact]
    public void LibLyrics_Layout_CarriesBodiesAsBytes()
    {
        byte[] lyrics = { 1, 2, 3 }, extra = Array.Empty<byte>();
        var expected = Message(0x57, Str("s"), U32(3), lyrics, U32(0), Str("h"), Str("k"), Str("ja"), new byte[] { 1 }, U32(0x01020304),
            U16(1), U32(10), U32(20), U16(1), Str("は"), Str("春"), U16(2), U16(3), U16(4), U16(5));
        var m = new LibLyricsMessage("s", lyrics, extra, "h", "k", "ja", LibAlignWants.Align, 0x01020304,
            new[] { new LibPlanPiece(10, 20, new[] { new LibPlanUnit("は", "春", 2, 3, 4, 5) }) });
        Assert.Equal(expected, MessageCodec.Encode(m));
        // A body length past the payload is a broken message.
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x57, Str("s").Concat(U32(100)).Concat(new byte[] { 1 }).ToArray()));
    }

    [Fact]
    public void RstreamPiece_Layouts()
    {
        Assert.Equal(Message(0x5E, U32(3), U64(44100), new byte[] { 1 }, Str("f"), Str("s"), U64(7)),
            MessageCodec.Encode(new RstreamPieceMessage(3, 44100, RenderPieceKind.Copy, "f", "s", 7)));
        // Silence and inline carry no form.
        Assert.Equal(Message(0x5E, U32(3), U64(1), new byte[] { 2 }), MessageCodec.Encode(new RstreamPieceMessage(3, 1, RenderPieceKind.Silence, "ignored")));
        Assert.Equal(Message(0x5E, U32(3), U64(2), new byte[] { 3 }), MessageCodec.Encode(new RstreamPieceMessage(3, 2, RenderPieceKind.Inline)));
    }

    [Fact]
    public void RstreamFx_Layout()
    {
        var m = new RstreamFxMessage(9, LibraryProtocol.Now, new RenderFx[]
        {
            new SongGainFx(-3f, 0.03f), new ChainVolumeFx(0.5f), new EqFx(true, 1f, new[] { 2f }, 3f, 4f),
            new HeadphoneEqFx(new[] { new HeadphoneFilter(2, 100f, 6f, 0.7f) }, 1f, -6.5f), new SpatialFx(0.25f), new SingFx(true, 0.5f, SingSource.Listeners),
            new SpeedPitchFx(1.25f, 0.5f),
        });
        var expected = Message(0x5F, U32(9), U64(ulong.MaxValue), new byte[] { 7 },
            new byte[] { 1 }, F32(-3f), F32(0.03f),
            new byte[] { 2 }, F32(0.5f),
            new byte[] { 3, 1 }, F32(1f), new byte[] { 1 }, F32(2f), F32(3f), F32(4f),
            new byte[] { 4, 1, 2 }, F32(100f), F32(6f), F32(0.7f), F32(1f), F32(-6.5f),
            new byte[] { 5 }, F32(0.25f),
            new byte[] { 6, 1 }, F32(0.5f), new byte[] { 2 },
            new byte[] { 7 }, F32(1.25f), F32(0.5f));
        Assert.Equal(expected, MessageCodec.Encode(m));
        Assert.True(m.IsNow);
    }

    [Fact]
    public void FxBlock_StopsAtAParameterItDoesNotKnow()
    {
        // n = 3: spatial, an unknown parameter 99 with a value, then speed: what comes after 99 can't be read, so it's dropped.
        var payload = U32(1).Concat(U64(0)).Concat(new byte[] { 3, 5 }).Concat(F32(0.5f)).Concat(new byte[] { 99, 1, 2, 3, 4 }).Concat(new byte[] { 7 }).Concat(F32(1f)).Concat(F32(1f)).ToArray();
        var m = Assert.IsType<RstreamFxMessage>(MessageCodec.Decode(0x5F, payload));
        Assert.Equal(new RenderFx[] { new SpatialFx(0.5f) }, m.Fx);
    }

    [Fact]
    public void LibResult_EmbedsJobAlignedBodies_WithTheirCertaintyAlways()
    {
        var p = new AlignedPiece(0.5f, new[] { new UnitTime(1, 2) });
        var bytes = MessageCodec.Encode(new LibResultMessage("s", "", "", "", false, "", "", "", 0, 0, new[] { p }, null, new[] { 1f }));
        var expected = Message(0x5B, Str("s"), Str(""), Str(""), Str(""), new byte[] { 0 }, Str(""), Str(""), Str(""), U32(0), U64(0),
            // by readings: 1 piece, its confidence and unit, then its certainty count (0: none given)
            U16(1), F32(0.5f), U16(1), U32(1), U32(2), U16(0),
            new byte[] { 0 },   // no as-written version
            U32(1), F32(1f));
        Assert.Equal(expected, bytes);
        // JOB_ALIGNED's body is laid out the same after its job id.
        var job = MessageCodec.Encode(new JobAlignedMessage(7, new[] { p with { Certainty = Array.Empty<byte>() } }));
        Assert.Equal(U16(1).Concat(F32(0.5f)).Concat(U16(1)).Concat(U32(1)).Concat(U32(2)).Concat(U16(0)).ToArray(), job[9..]);
    }

    [Fact]
    public void Limits_AreEnforced()
    {
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new LibHaveRequestMessage(1, 0, 501)));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x4D, U32(1).Concat(U32(0)).Concat(U16(501)).ToArray()));
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new LibFileDataMessage(1, 0, new byte[LibraryProtocol.MaxFileData + 1])));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x54, U32(1).Concat(U64(0)).Concat(new byte[LibraryProtocol.MaxFileData + 1]).ToArray()));
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new LibSoundMessage(new string('x', 70_000))));
        // Counts the payload can't hold.
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x4E, U32(1).Concat(U32(1)).Concat(U32(1)).Concat(U32(0)).Concat(U16(2)).Concat(new byte[43]).ToArray()));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x58, U16(3).Concat(Str("a")).ToArray()));
        // LIB_RESULT: no pieces, no as-written version, then 1000 RMS frames claimed with none there.
        var result = Str("s").Concat(Str("")).Concat(Str("")).Concat(Str("")).Concat(new byte[] { 0 }).Concat(Str("")).Concat(Str("")).Concat(Str(""))
            .Concat(U32(0)).Concat(U64(0)).Concat(U16(0)).Concat(new byte[] { 0 }).Concat(U32(1000)).ToArray();
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x5B, result));
        // Cut short.
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x4B, new byte[] { 1 }));          // START without its scope
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x5E, U32(1).Concat(U64(0)).Concat(new byte[] { 1 }).ToArray())); // copy without its form
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x53, U32(1).Concat(new byte[] { 0, 1 }).ToArray()));
    }

    // ---- The extension seam

    private sealed class FakeExtension : IBridgeExtension
    {
        public ushort WelcomeFlags { get; init; } = ProtocolConstants.FlagLibrary;
        public readonly ConcurrentQueue<BridgeMessage> Seen = new();
        public readonly ConcurrentQueue<string> Events = new();
        public volatile IExtensionLink? Link;
        public StreamStatusEntry[] Status = Array.Empty<StreamStatusEntry>();
        public bool Active;

        public void OnWelcome(IExtensionLink link)
        {
            Link = link;
            Events.Enqueue($"welcome {link.PhoneFlags}");
            link.Send(new LibraryMessage(LibraryProtocol.Schema, "lib", LibraryState.Ready, 0, 0, 0, 0, 1, 0));
        }

        public bool OnMessage(IExtensionLink link, BridgeMessage message)
        {
            Seen.Enqueue(message);
            if (message is LibHaveRequestMessage r) link.Send(new LibHaveMessage(r.Request, 1, 0, r.First, Array.Empty<LibHaveEntry>()));
            return message is not UnknownMessage;
        }

        public void OnClosed(IExtensionLink link) => Events.Enqueue("closed");

        public IReadOnlyList<StreamStatusEntry> StreamStatus(IExtensionLink link) => Status;
        public bool AnyStreamActive(IExtensionLink link) => Active;
    }

    private static void Eventually(Func<bool> condition, string what)
    {
        var sw = System.Diagnostics.Stopwatch.StartNew();
        while (!condition())
        {
            if (sw.ElapsedMilliseconds > 5000) Assert.Fail("timed out waiting for " + what);
            Thread.Sleep(5);
        }
    }

    [Fact]
    public void Welcome_HasFlagLibrary_WithAnExtensionOfferingIt_AndTheExtensionSpeaks()
    {
        var x = new FakeExtension();
        _server.AddExtension(x);
        using var phone = new TestPhone(_server);
        phone.Send(new HelloMessage(1, ProtocolConstants.FlagLibrary, "Pixel", "9.9"));
        var w = phone.Expect<WelcomeMessage>();
        Assert.Equal(ProtocolConstants.FlagLibrary, (ushort)(w.Flags & ProtocolConstants.FlagLibrary));
        phone.Expect<OutputMessage>();
        // After WELCOME and OUTPUT: what the extension sends on welcome.
        Assert.Equal("lib", phone.Expect<LibraryMessage>().LibraryId);
        Assert.Equal(new[] { "welcome 1" }, x.Events);
        Assert.True(x.Link!.PhoneLibrary);
        Assert.False(x.Link.IsWired);

        // Messages the server doesn't handle itself reach the extension, which answers.
        phone.Send(new LibStatusMessage(1, LibSyncState.Sending, 1, 2, 0, 3, 4, "s", "t", 0.5f));
        phone.Send(new LibHaveRequestMessage(4, 0, 500));
        Assert.Equal(new LibHaveMessage(4, 1, 0, 0, Array.Empty<LibHaveEntry>()), phone.Next());
        Assert.IsType<LibStatusMessage>(x.Seen.ToArray()[0]);
        // Unknown types too, and the connection stays up.
        phone.SendRaw(new byte[] { 0x7E, 1, 0, 0, 0, 9 });
        phone.ExpectNothingQueued();
        Eventually(() => x.Seen.Any(m => m is UnknownMessage { RawType: 0x7E }), "the unknown message offered");

        phone.Dispose();
        Eventually(() => x.Events.Contains("closed"), "OnClosed");
    }

    [Fact]
    public void Welcome_HasNoFlags_WithoutExtensions()
    {
        using var phone = new TestPhone(_server);
        phone.Send(new HelloMessage(1, ProtocolConstants.FlagLibrary, "Pixel", "9.9"));
        Assert.Equal(0, phone.Expect<WelcomeMessage>().Flags);
    }

    [Fact]
    public void Server_WithoutTheExtension_SkipsTheNewTypes_AndStaysUp()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        var sha = new byte[32];
        phone.Send(new LibStatusMessage(1, LibSyncState.Idle, 0, 0, 0, 0, 0, "", "", 0));
        phone.Send(new LibFileMessage(1, "s", "f", "audio/webm", "webm", 10, sha, 0, Array.Empty<float>()));
        phone.Send(new LibFileDataMessage(1, 0, new byte[] { 1, 2 }));
        phone.Send(new LibLyricsMessage("s", Array.Empty<byte>(), Array.Empty<byte>(), "", "", "", LibAlignWants.No, 0, Array.Empty<LibPlanPiece>()));
        phone.Send(new RstreamOpenMessage(1, 44100, 2, 0, 250, 1f, Array.Empty<RenderFx>()));
        phone.Send(new RstreamGrantMessage(1, 100));
        // PC → phone types arriving at the PC: skipped as well.
        phone.Send(new LibraryMessage(1, "x", LibraryState.Ready, 0, 0, 0, 0, 0, 0));
        phone.ExpectNothingQueued();
        Assert.True(_server.GetSnapshot().Connected);
    }

    [Fact]
    public void Extension_TakesStreamControls_ForItsStreams_AndItsStatusIsMerged()
    {
        var x = new FakeExtension { Status = new[] { new StreamStatusEntry(7, 10, 20, StreamState.Playing, 0) }, Active = true };
        _server.AddExtension(x);
        using var phone = new TestPhone(_server);
        // A phone with library sync: an extension's streams (and the empty STATUS after the last one) are only theirs.
        phone.Hello(flags: ProtocolConstants.FlagLibrary);
        phone.Expect<LibraryMessage>();
        // A stream the server has (STREAM_OPEN) stays the server's; one it doesn't have goes to the extension.
        phone.Send(new StreamOpenMessage(2, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        phone.Send(new StreamPlayMessage(2));
        phone.Send(new StreamPlayMessage(7));
        phone.Send(new StreamCloseMessage(7));
        phone.ExpectNothingQueued();
        Assert.Equal(new BridgeMessage[] { new StreamPlayMessage(7), new StreamCloseMessage(7) }, x.Seen.ToArray());

        _clock.NowMs += 1000;
        _server.Tick();
        var status = phone.Expect<StatusMessage>();
        Assert.Equal(new uint[] { 2, 7 }, status.Streams.Select(s => s.StreamId));

        // The extension's last stream gone (and the server's closed): one more, empty STATUS.
        phone.Send(new StreamCloseMessage(2));
        Assert.Equal(new uint[] { 7 }, phone.Expect<StatusMessage>().Streams.Select(s => s.StreamId));
        x.Status = Array.Empty<StreamStatusEntry>();
        x.Active = false;
        _clock.NowMs += 1000;
        _server.Tick();
        Assert.Empty(phone.Expect<StatusMessage>().Streams);
        _clock.NowMs += 1000;
        _server.Tick();
        phone.ExpectNothingQueued();
    }

    [Fact]
    public void ExtensionFailure_IsLogged_AndTheConnectionStaysUp()
    {
        _server.AddExtension(new ThrowingExtension());
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new LibStatusMessage(1, LibSyncState.Idle, 0, 0, 0, 0, 0, "", "", 0));
        phone.ExpectNothingQueued();
    }

    private sealed class ThrowingExtension : IBridgeExtension
    {
        public void OnWelcome(IExtensionLink link) => throw new InvalidOperationException("welcome");
        public bool OnMessage(IExtensionLink link, BridgeMessage message) => throw new InvalidOperationException("message");
        public void OnClosed(IExtensionLink link) => throw new InvalidOperationException("closed");
    }
}
