using System.Buffers.Binary;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Tests;

public class ProtocolTests
{
    public static IEnumerable<object[]> Messages()
    {
        yield return new object[] { new HelloMessage(1, 0, "Pixel 9 — Ethan's", "3.2.1") };
        yield return new object[] { new WelcomeMessage(1, 0, 8000, "DESKTOP-ÄÖ", "1.0.0") };
        yield return new object[] { new ByeMessage(ByeReason.DisconnectedByUser, "disconnected on the PC") };
        yield return new object[] { new PingMessage(0xDEADBEEFCAFEBABE) };
        yield return new object[] { new PongMessage(42) };
        yield return new object[] { new OutputMessage("Speakers (Realtek)", 48000, 2, 32) };
        yield return new object[] { new StreamOpenMessage(7, StreamCodec.Flac, 44100, 2, 16, 3, 1000, 0.5f) };
        yield return new object[] { new StreamOpenMessage(8, StreamCodec.Opus, 48000, 2, 16, 0, 1000, 1f, 312) };
        yield return new object[] { new StreamPlayMessage(1) };
        yield return new object[] { new StreamPauseMessage(2) };
        yield return new object[] { new StreamGainMessage(3, 0.25f) };
        yield return new object[] { new StreamDrainMessage(4) };
        yield return new object[] { new StreamCloseMessage(uint.MaxValue) };
        yield return new object[] { new StatusMessage(new[] { new StreamStatusEntry(1, 100, 200, StreamState.Playing, 3), new StreamStatusEntry(2, 0, 0, StreamState.Ended, 0) }) };
        yield return new object[] { new StatusMessage(Array.Empty<StreamStatusEntry>()) };
        yield return new object[] { new NowPlayingMessage("Täst & Title", "Ärtist", "", NowPlayingFlags.Playing | NowPlayingFlags.HasNext, RepeatMode.One, 225_000, 61_500) };
        yield return new object[] { new NowPlayingMessage("", "", "", NowPlayingFlags.None, RepeatMode.Off, 0, 0) };
        yield return new object[] { new CommandMessage(BridgeCommand.Repeat) };
        yield return new object[] { new CommandMessage(BridgeCommand.PlayQueued, 4_000_000_000, "uid-ß-42") };
        yield return new object[] { new CommandMessage(BridgeCommand.MoveQueued, 152, "song-ä", 4_000_000_000, "") };
        yield return new object[] { new QueueMessage(7, 300, 150) };
        yield return new object[] { new QueueMessage(1, 0, QueueMessage.NoCurrent) };
        yield return new object[] { new QueueItemsMessage(7, 120, new[] { new QueueItem("a", 3, "Tïtle", "Ärtist", 215_000), new QueueItem("", 0, "", "", 0) }) };
        yield return new object[] { new QueueItemsMessage(7, 0, Array.Empty<QueueItem>()) };
        yield return new object[] { new QueueItemsMessage(2, 25, Enumerable.Range(0, 25).Select(i => new QueueItem($"u{i}", (uint)i, $"T{i}", "A", 1000)).ToArray()) };
        yield return new object[] { new QueueRequestMessage(7, 200, 100) };
        yield return new object[] { new EngineMessage(EngineState.Ready, EngineAbilities.Separate | EngineAbilities.Align, "bs-polarformer-f16/1", "qwen3-forcedaligner-0.6b-bf16/1", "AMD Radeon RX 9070 XT") };
        yield return new object[] { new EngineMessage(EngineState.NotSetUp, EngineAbilities.None, "", "", "") };
        yield return new object[] { new JobMessage(7, JobKind.Separate, 44100, 2, 9_062_550, Array.Empty<AlignPiece>()) };
        yield return new object[] { new JobMessage(8, JobKind.Align, 16000, 1, 3_288_000, new[] { new AlignPiece(0, 205_500, new[] { "だ", "れ", "How" }), new AlignPiece(1, 2, Array.Empty<string>()) }) };
        yield return new object[] { new JobMessage(9, JobKind.Separate, 44100, 2, 100, Array.Empty<AlignPiece>(), "ハウメニ - How Many? — RIM") };
        yield return new object[] { new JobMessage(10, JobKind.Align, 16000, 1, 100, new[] { new AlignPiece(0, 1000, new[] { "a" }) }, "Song — Artist") };
        yield return new object[] { new JobAudioMessage(7, 1_000_000_000_000, new byte[] { 1, 2, 3, 4 }) };
        yield return new object[] { new JobCancelMessage(uint.MaxValue) };
        yield return new object[] { new EnhanceStatusMessage("POOL — Rusui, Natrium", 2, "sending the song to the PC", 0.25f, 2, 40, "") };
        yield return new object[] { new EnhanceStatusMessage("", 0, "", -1f, 0, 0, "Looking at lyrics: 3 of 50") };
        yield return new object[] { new EnhanceStatusMessage("", 0, "", -1f, 3, 10, "", Paused: true) };
        yield return new object[] { new EnhanceControlMessage(EnhanceControl.Cancel) };
        yield return new object[] { new SongActionsMessage("lib:songs", SongAction.SyncLyrics, SongActionsMessage.SyncUnsynced, new[] { new SongRef(0, "abc"), new SongRef(4_000_000_000, "ü-key") }) };
        yield return new object[] { new SongActionsMessage("queue", SongAction.RemoveFromQueue, "", Array.Empty<SongRef>()) };
        yield return new object[] { new JobProgressMessage(7, JobStage.Sending, 0.5f) };
        yield return new object[] { new JobStemMessage(7, JobStemKind.Instrumental, 262_144, new byte[] { 9, 8, 7, 6 }) };
        yield return new object[] { new JobAlignedMessage(8, new[] { new AlignedPiece(0.25f, new[] { new UnitTime(9280, 9280), new UnitTime(9520, 9680) }), new AlignedPiece(0, Array.Empty<UnitTime>()) }) };
        yield return new object[] { new JobDoneMessage(8, JobResult.Failed, "the engine stopped: ÄÖ") };
        yield return new object[] { new JobAlignedMessage(9, new[] { new AlignedPiece(0.3f, new[] { new UnitTime(1, 2), new UnitTime(3, 4) }, new byte[] { 255, 3 }), new AlignedPiece(0, Array.Empty<UnitTime>(), Array.Empty<byte>()) }) };

        // ---- Library sync and render streams (docs/pc-library-sync.md)
        var sha = Enumerable.Range(0, 32).Select(i => (byte)(i * 7)).ToArray();
        var pieces = new[] { new AlignedPiece(0.5f, new[] { new UnitTime(100, 200) }, new byte[] { 128 }), new AlignedPiece(0, Array.Empty<UnitTime>()) };
        yield return new object[] { new LibraryMessage(1, "6f1c0b8e-1d2a-4f8b-9a7e-2c3d4e5f6a7b", LibraryState.Ready, 21_000_000_000, ulong.MaxValue, 80_000_000_000, 5000, uint.MaxValue, 3) };
        yield return new object[] { new LibraryMessage(1, "", LibraryState.Off, 0, 0, 0, 0, 0, 0) };
        yield return new object[] { new LibControlMessage(LibControl.Start, LibScope.All) };
        yield return new object[] { new LibControlMessage(LibControl.Start) };
        yield return new object[] { new LibControlMessage(LibControl.Cancel) };
        yield return new object[] { new LibStatusMessage(1, LibSyncState.WaitingForCable, 12, 5000, 1, 48_000_000, 20_000_000_000, "POOL — Rusui", "sending the file", 0.25f) };
        yield return new object[] { new LibStatusMessage(1, LibSyncState.Idle, 0, 0, 0, 0, 0, "", "", 0) };
        yield return new object[] { new LibHaveRequestMessage(7, 1000, 500) };
        yield return new object[] { new LibHaveMessage(7, 42, 2, 0, new[] { new LibHaveEntry("song-ä", "form:1", sha, 3, "h1", LibHaveFlags.AudioComplete | LibHaveFlags.Stems), new LibHaveEntry("", "", new byte[32], 0, "", LibHaveFlags.None) }) };
        yield return new object[] { new LibHaveMessage(8, 0, 0, 0, Array.Empty<LibHaveEntry>()) };
        yield return new object[] { new LibListsMessage(3, new[] { new LibListEntry("liked", LibListKind.Liked, "Liked songs", 1200), new LibListEntry("pl:ß", LibListKind.Playlist, "", 0) }) };
        yield return new object[] { new LibListsMessage(0, Array.Empty<LibListEntry>()) };
        yield return new object[] { new LibListSongsMessage("liked", 3, 1200, 1000, new[] { "a", "ü", "" }) };
        yield return new object[] { new LibListSongsMessage("empty", 1, 0, 0, Array.Empty<string>()) };
        yield return new object[] { new LibSongMessage("id", "form", 9, "ハウメニ", new[] { new LibArtist("RIM", "UC1"), new LibArtist("", "") }, "Album", "MPRE1", 215_000, LibSongFlags.Explicit | LibSongFlags.Video, float.NaN, -1.5f, 2) };
        yield return new object[] { new LibSongMessage("", "", 0, "", Array.Empty<LibArtist>(), "", "", 0, LibSongFlags.None, -14f, 0f, 0) };
        yield return new object[] { new LibFileMessage(5, "song", "form", "audio/webm", "webm", 4_123_456, sha, 215_000, new[] { 0.1f, 0f, 1e-9f }) };
        yield return new object[] { new LibFileMessage(6, "", "", "", "", 0, new byte[32], 0, Array.Empty<float>()) };
        yield return new object[] { new LibFileAckMessage(5, LibFileAckResult.Send, 1_048_576) };
        yield return new object[] { new LibFileAckMessage(5, LibFileAckResult.NoRoom) };
        yield return new object[] { new LibFileDataMessage(5, 1_048_576, new byte[] { 1, 2, 3 }) };
        yield return new object[] { new LibFileDataMessage(5, 0, Array.Empty<byte>()) };
        yield return new object[] { new LibFileDoneMessage(5, LibFileResult.Stored, "4123456:abcdef", 48000, 2, 10_320_000) };
        yield return new object[] { new LibFileDoneMessage(5, LibFileResult.CantDecode, "", 0, 0, 0) };
        yield return new object[] { new LibArtMessage("song", new byte[] { 0xFF, 0xD8, 0xFF }) };
        yield return new object[] { new LibArtMessage("song", Array.Empty<byte>()) };
        yield return new object[] { new LibLyricsMessage("song", MessageCodec.Encode(new LyricsRequestMessage("x"))[5..], new byte[] { 9 }, "lh", "ak", "ja", LibAlignWants.AlignOnVocals, 0xDEADBEEF,
            new[] { new LibPlanPiece(0, 300_000, new[] { new LibPlanUnit("は", "春", 0, 0, 1, 0), new LibPlanUnit("る", "", 0, 0, 1, 0) }), new LibPlanPiece(1, 2, Array.Empty<LibPlanUnit>()) }) };
        yield return new object[] { new LibLyricsMessage("", Array.Empty<byte>(), Array.Empty<byte>(), "", "", "", LibAlignWants.No, 0, Array.Empty<LibPlanPiece>()) };
        yield return new object[] { new LibRemoveMessage(new[] { "a", "b" }) };
        yield return new object[] { new LibRemoveMessage(Array.Empty<string>()) };
        yield return new object[] { new LibSoundMessage("{\"schema\":1,\"eq\":{\"on\":true}}") };
        yield return new object[] { new LibResultRequestMessage("") };
        yield return new object[] { new LibResultMessage("song", "lh", "ak", "ja", true, "fp", "qwen3/1", "polar/1", 77, 1_765_000_000_000, pieces, pieces, new[] { 0.5f, 0f }) };
        yield return new object[] { new LibResultMessage("song", "", "", "", false, "", "", "", 0, 0, Array.Empty<AlignedPiece>(), null, Array.Empty<float>()) };
        yield return new object[] { new LibResultAckMessage("song", LibResultAckResult.KeptOwn) };
        yield return new object[] { new RstreamOpenMessage(3, 44100, 2, 3, 250, 1f, new RenderFx[]
        {
            new SongGainFx(-6.5f, 0.03f), new ChainVolumeFx(0.8f), new EqFx(true, -2f, new[] { 1f, 2f, 3f }, 4f, 5f),
            new HeadphoneEqFx(new[] { new HeadphoneFilter(1, 105f, 3f, 0.7f) }, 0.5f, -4.2f), new SpatialFx(0.3f), new SingFx(true, 0.2f, SingSource.Instrumental),
            new SpeedPitchFx(1.1f, 0.94f),
        }) };
        yield return new object[] { new RstreamOpenMessage(4, 48000, 1, 0, 250, 0f, Array.Empty<RenderFx>()) };
        yield return new object[] { new RstreamPieceMessage(3, 0, RenderPieceKind.Copy, "form", "song", 123_456_789_012) };
        yield return new object[] { new RstreamPieceMessage(3, 44100, RenderPieceKind.Silence) };
        yield return new object[] { new RstreamPieceMessage(3, ulong.MaxValue - 1, RenderPieceKind.Inline) };
        yield return new object[] { new RstreamFxMessage(3, LibraryProtocol.Now, new RenderFx[] { new EqFx(false, 0, Array.Empty<float>(), 0, 0), new HeadphoneEqFx(Array.Empty<HeadphoneFilter>(), 0) }) };
        yield return new object[] { new RstreamFxMessage(3, 0, Array.Empty<RenderFx>()) };
        yield return new object[] { new RstreamGrantMessage(3, ulong.MaxValue) };
        yield return new object[] { new RstreamMissMessage(3, "form", RenderMissReason.NoStems) };
    }

    [Fact]
    public void Job_Layouts()
    {
        // JOB (align): id, kind, rate, channels, frames, then one piece with one unit.
        Assert.Equal(new byte[]
        {
            0x41, 33, 0, 0, 0,
            5, 0, 0, 0, 2, 0x80, 0x3E, 0, 0, 1, 0x10, 0, 0, 0, 0, 0, 0, 0,
            1, 0, 100, 0, 0, 0, 200, 0, 0, 0, 1, 0, 1, 0, (byte)'a',
        }, MessageCodec.Encode(new JobMessage(5, JobKind.Align, 16000, 1, 16, new[] { new AlignPiece(100, 200, new[] { "a" }) })));
        // A separation carries no pieces.
        Assert.Equal(5 + 18, MessageCodec.Encode(new JobMessage(5, JobKind.Separate, 16000, 1, 16, Array.Empty<AlignPiece>())).Length);
        // A unit count the payload can't hold is a broken message.
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x41, new byte[] { 5, 0, 0, 0, 2, 0x80, 0x3E, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0xFF, 0xFF }));
    }

    [Fact]
    public void Queue_Layouts()
    {
        Assert.Equal(new byte[] { 0x0A, 12, 0, 0, 0, 7, 0, 0, 0, 0x2C, 1, 0, 0, 0xFF, 0xFF, 0xFF, 0xFF },
            MessageCodec.Encode(new QueueMessage(7, 300, QueueMessage.NoCurrent)));
        Assert.Equal(new byte[] { 0x0C, 10, 0, 0, 0, 7, 0, 0, 0, 0xC8, 0, 0, 0, 100, 0 },
            MessageCodec.Encode(new QueueRequestMessage(7, 200, 100)));
        Assert.Equal(new byte[]
        {
            0x0B, 27, 0, 0, 0,
            2, 0, 0, 0,          // version
            5, 0, 0, 0,          // first
            1, 0,                // n
            1, 0, (byte)'u',     // uid
            9, 0, 0, 0,          // queue index
            1, 0, (byte)'T',     // title
            1, 0, (byte)'A',     // artist
            0xE8, 3, 0, 0,       // duration 1000 ms
        }, MessageCodec.Encode(new QueueItemsMessage(2, 5, new[] { new QueueItem("u", 9, "T", "A", 1000) })));
        // COMMAND 10: u32 index, then str uid.
        Assert.Equal(new byte[] { 0x09, 8, 0, 0, 0, 10, 3, 0, 0, 0, 1, 0, (byte)'x' },
            MessageCodec.Encode(new CommandMessage(BridgeCommand.PlayQueued, 3, "x")));
    }

    [Fact]
    public void Queue_Limits_AreEnforced()
    {
        var items26 = Enumerable.Range(0, 26).Select(i => new QueueItem("", 0, "", "", 0)).ToArray();
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new QueueItemsMessage(1, 0, items26)));
        Assert.Throws<ArgumentException>(() => MessageCodec.Encode(new QueueRequestMessage(1, 0, 101)));

        // 26 items claimed: refused (each payload otherwise well formed).
        var p = new List<byte> { 1, 0, 0, 0, 0, 0, 0, 0, 26, 0 };
        for (int i = 0; i < 26; i++) p.AddRange(new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 });
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x0B, p.ToArray()));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x0C, new byte[] { 1, 0, 0, 0, 0, 0, 0, 0, 101, 0 }));
    }

    [Theory]
    [InlineData(new byte[] { 1, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0 })]                 // QUEUE_ITEMS: 2 claimed, 2 bytes left
    [InlineData(new byte[] { 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 5, 0, 1, 2, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0 })] // a string past the end
    [InlineData(new byte[] { 1, 0, 0, 0, 0, 0 })]                                   // header cut short
    public void QueueItems_Malformed_Throws(byte[] payload) =>
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x0B, payload));

    [Fact]
    public void Command11_Layout()
    {
        // u8 11, u32 index + str uid of the song, u32 index + str uid of the song whose place it takes.
        Assert.Equal(new byte[] { 0x09, 16, 0, 0, 0, 11, 152, 0, 0, 0, 1, 0, (byte)'a', 154, 0, 0, 0, 2, 0, (byte)'b', (byte)'c' },
            MessageCodec.Encode(new CommandMessage(BridgeCommand.MoveQueued, 152, "a", 154, "bc")));
        // The target is only sent with command 11.
        Assert.Equal(new byte[] { 0x09, 8, 0, 0, 0, 10, 3, 0, 0, 0, 1, 0, (byte)'x' },
            MessageCodec.Encode(new CommandMessage(BridgeCommand.PlayQueued, 3, "x", 9, "ignored")));
    }

    [Theory]
    [InlineData(new byte[] { 11, 1, 0, 0, 0, 1, 0, (byte)'a' })]                       // no target
    [InlineData(new byte[] { 11, 1, 0, 0, 0, 1, 0, (byte)'a', 2, 0, 0, 0 })]           // target uid missing
    [InlineData(new byte[] { 11, 1, 0, 0, 0, 1, 0, (byte)'a', 2, 0, 0, 0, 5, 0, 1 })]  // target uid cut short
    [InlineData(new byte[] { 11, 1, 0 })]                                              // index cut short
    public void Command11_Malformed_Throws(byte[] payload) =>
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x09, payload));

    [Fact]
    public void Queue_AndCommand10_Truncated_Throw()
    {
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x0A, new byte[] { 1, 0, 0, 0, 2, 0, 0, 0 }));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x0C, new byte[] { 1, 0, 0, 0, 2, 0, 0, 0, 3 }));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x09, new byte[] { 10, 3, 0, 0, 0 }));          // no uid
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x09, new byte[] { 10, 3, 0, 0, 0, 4, 0, 1 })); // uid cut short
    }

    [Fact]
    public void NowPlaying_Layout()
    {
        var m = new NowPlayingMessage("T", "Ar", "", NowPlayingFlags.Playing | NowPlayingFlags.Shuffle | NowPlayingFlags.HasPrevious,
            RepeatMode.All, 0x01020304, 0x0A0B0C0D);
        var bytes = MessageCodec.Encode(m);
        Assert.Equal(new byte[]
        {
            0x08, 21, 0, 0, 0,
            1, 0, (byte)'T',
            2, 0, (byte)'A', (byte)'r',
            0, 0,
            0b1011, // playing, shuffle, has previous
            1,      // repeat all
            0x04, 0x03, 0x02, 0x01,
            0x0D, 0x0C, 0x0B, 0x0A,
            0, 0,   // song id: ""
        }, bytes);
        var back = Assert.IsType<NowPlayingMessage>(MessageCodec.Decode(0x08, bytes.AsMemory(5)));
        Assert.True(back.IsPlaying);
        Assert.True(back.Shuffle);
        Assert.False(back.HasNext);
        Assert.True(back.HasPrevious);
        Assert.False(back.IsEmpty);
    }

    [Fact]
    public void Command_Layout()
    {
        Assert.Equal(new byte[] { 0x09, 1, 0, 0, 0, 4 }, MessageCodec.Encode(new CommandMessage(BridgeCommand.Next)));
        Assert.Equal(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20 }, Enum.GetValues<BridgeCommand>().Select(c => (byte)c).ToArray());
        // Seek to: u32 position.
        Assert.Equal(new byte[] { 0x09, 5, 0, 0, 0, 8, 0x04, 0x03, 0x02, 0x01 },
            MessageCodec.Encode(new CommandMessage(BridgeCommand.SeekTo, 0x01020304)));
        // Seek by: i32, negative back.
        Assert.Equal(new byte[] { 0x09, 5, 0, 0, 0, 9, 0x78, 0xEC, 0xFF, 0xFF },
            MessageCodec.Encode(new CommandMessage(BridgeCommand.SeekBy, -5000)));
        // An argument given to a command without one isn't sent (and doesn't come back).
        Assert.Equal(new byte[] { 0x09, 1, 0, 0, 0, 1 }, MessageCodec.Encode(new CommandMessage(BridgeCommand.PlayPause, 7)));
    }

    [Theory]
    [InlineData(BridgeCommand.SeekTo, 0L)]
    [InlineData(BridgeCommand.SeekTo, 3_725_000L)]
    [InlineData(BridgeCommand.SeekTo, 4_294_967_295L)]
    [InlineData(BridgeCommand.SeekBy, 5000L)]
    [InlineData(BridgeCommand.SeekBy, -5000L)]
    [InlineData(BridgeCommand.SeekBy, -2_147_483_648L)]
    public void Command_Seek_RoundTrip(BridgeCommand command, long argument)
    {
        var bytes = MessageCodec.Encode(new CommandMessage(command, argument));
        Assert.Equal(new CommandMessage(command, argument), new MessageReader(new MemoryStream(bytes)).Read());
    }

    [Fact]
    public void Command_Seek_OutOfRange_IsClamped_AndTruncated_Throws()
    {
        var back = MessageCodec.Decode(0x09, MessageCodec.Encode(new CommandMessage(BridgeCommand.SeekTo, -10)).AsMemory(5));
        Assert.Equal(new CommandMessage(BridgeCommand.SeekTo, 0), back);
        back = MessageCodec.Decode(0x09, MessageCodec.Encode(new CommandMessage(BridgeCommand.SeekBy, 1L << 40)).AsMemory(5));
        Assert.Equal(new CommandMessage(BridgeCommand.SeekBy, int.MaxValue), back);
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x09, new byte[] { 8, 1, 2 }));
    }

    [Fact]
    public void NowPlaying_Truncated_Throws()
    {
        var bytes = MessageCodec.Encode(new NowPlayingMessage("T", "A", "B", NowPlayingFlags.None, RepeatMode.Off, 1, 2));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x08, bytes.AsMemory(5, bytes.Length - 6)));
    }

    [Theory]
    [MemberData(nameof(Messages))]
    public void RoundTrip(BridgeMessage message)
    {
        var bytes = MessageCodec.Encode(message);
        Assert.Equal((byte)message.Type, bytes[0]);
        Assert.Equal((uint)(bytes.Length - 5), BinaryPrimitives.ReadUInt32LittleEndian(bytes.AsSpan(1)));
        var back = new MessageReader(new MemoryStream(bytes)).Read();
        Assert.Equal(message, back);
    }

    [Fact]
    public void StreamAudio_RoundTrip_AndLayout()
    {
        var frame = new byte[] { 0xFF, 0xF9, 1, 2, 3 };
        var bytes = MessageCodec.Encode(new StreamAudioMessage(9, 0x0102030405060708, 4096, frame));
        // type, len, u32 id, u64 first, u32 count, frame
        Assert.Equal(5 + 4 + 8 + 4 + frame.Length, bytes.Length);
        Assert.Equal(9u, BinaryPrimitives.ReadUInt32LittleEndian(bytes.AsSpan(5)));
        Assert.Equal(0x0102030405060708UL, BinaryPrimitives.ReadUInt64LittleEndian(bytes.AsSpan(9)));
        Assert.Equal(4096u, BinaryPrimitives.ReadUInt32LittleEndian(bytes.AsSpan(17)));
        var m = Assert.IsType<StreamAudioMessage>(new MessageReader(new MemoryStream(bytes)).Read());
        Assert.Equal(frame, m.Frame.ToArray());
        Assert.Equal(4096u, m.FrameCount);
    }

    [Fact]
    public void StreamOpen_PreSkip_OnlyForOpus_AndTrailingBytesIgnored()
    {
        var flac = MessageCodec.Encode(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f, 312));
        Assert.Equal(5 + 23, flac.Length); // no pre-skip for FLAC
        var opus = MessageCodec.Encode(new StreamOpenMessage(1, StreamCodec.Opus, 48000, 2, 16, 0, 1000, 1f, 312));
        Assert.Equal(5 + 27, opus.Length);
        Assert.Equal(312u, BinaryPrimitives.ReadUInt32LittleEndian(opus.AsSpan(5 + 23)));

        // A later version's extra fields, after either layout, are ignored.
        var flacMore = MessageCodec.Decode((byte)MessageType.StreamOpen, flac[5..].Concat(new byte[] { 9, 9, 9, 9, 9 }).ToArray());
        Assert.Equal(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f), flacMore);
        var opusMore = MessageCodec.Decode((byte)MessageType.StreamOpen, opus[5..].Concat(new byte[] { 9, 9, 9 }).ToArray());
        Assert.Equal(new StreamOpenMessage(1, StreamCodec.Opus, 48000, 2, 16, 0, 1000, 1f, 312), opusMore);
        // An Opus STREAM_OPEN without its pre-skip is truncated.
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode((byte)MessageType.StreamOpen, opus[5..^4]));
    }

    [Fact]
    public void OpusPayload_RoundTrip_AndLayout()
    {
        var packets = new ReadOnlyMemory<byte>[] { new byte[] { 1, 2, 3 }, new byte[OpusPayload.MaxPacketBytes], new byte[] { 7 } };
        var payload = OpusPayload.Encode(packets);
        Assert.Equal(2 + 2 + 3 + 2 + OpusPayload.MaxPacketBytes + 2 + 1, payload.Length);
        Assert.Equal(3, BinaryPrimitives.ReadUInt16LittleEndian(payload));
        Assert.Equal(3, BinaryPrimitives.ReadUInt16LittleEndian(payload.AsSpan(2)));
        var bytes = MessageCodec.Encode(new StreamAudioMessage(4, 960, 1920, payload));
        var m = Assert.IsType<StreamAudioMessage>(new MessageReader(new MemoryStream(bytes)).Read());
        Assert.Equal(960UL, m.FirstFrame);
        Assert.Equal(1920u, m.FrameCount);
        var back = OpusPayload.Parse(m.Frame);
        Assert.Equal(packets.Length, back.Count);
        for (int i = 0; i < packets.Length; i++) Assert.Equal(packets[i].ToArray(), back[i].ToArray());
        Assert.Empty(OpusPayload.Parse(new byte[] { 0, 0 }));
    }

    [Theory]
    [InlineData(new byte[] { })]                        // no packet count
    [InlineData(new byte[] { 1 })]                      // half a count
    [InlineData(new byte[] { 1, 0, 0, 0 })]             // a packet of 0 bytes
    [InlineData(new byte[] { 1, 0, 2, 0, 5 })]          // truncated packet
    [InlineData(new byte[] { 1, 0, 1, 0, 5, 6 })]       // a byte after the last packet
    [InlineData(new byte[] { 2, 0, 1, 0, 5 })]          // fewer packets than announced
    [InlineData(new byte[] { 0, 0, 9 })]                // no packets, but bytes
    [InlineData(new byte[] { 1, 0, 0x00, 0x10, 5, 5 })] // 4096 bytes: more than 1275 × 3
    public void OpusPayload_Malformed_Throws(byte[] payload)
    {
        Assert.Throws<ProtocolException>(() => OpusPayload.Parse(payload));
    }

    [Fact]
    public void Hello_ExactBytes()
    {
        var bytes = MessageCodec.Encode(new HelloMessage(1, 0, "A", "é"));
        Assert.Equal(new byte[] { 0x01, 15, 0, 0, 0, (byte)'P', (byte)'R', (byte)'S', (byte)'M', 1, 0, 0, 0, 1, 0, (byte)'A', 2, 0, 0xC3, 0xA9 }, bytes);
    }

    [Fact]
    public void Hello_OtherVersion_ParsesWithoutTheRest()
    {
        var payload = new byte[] { (byte)'P', (byte)'R', (byte)'S', (byte)'M', 2, 0, 0xFF };
        var m = Assert.IsType<HelloMessage>(MessageCodec.Decode(0x01, payload));
        Assert.Equal(2, m.Version);
    }

    [Fact]
    public void Hello_BadMagic_Throws()
    {
        var payload = new byte[] { (byte)'X', (byte)'R', (byte)'S', (byte)'M', 1, 0, 0, 0, 0, 0, 0, 0 };
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode(0x01, payload));
    }

    [Fact]
    public void UnknownType_IsSkippable_AndFollowingMessageReads()
    {
        var ms = new MemoryStream();
        ms.Write(new byte[] { 0x7E, 3, 0, 0, 0, 9, 9, 9 });
        ms.Write(MessageCodec.Encode(new PingMessage(5)));
        ms.Position = 0;
        var r = new MessageReader(ms);
        var u = Assert.IsType<UnknownMessage>(r.Read());
        Assert.Equal(0x7E, u.RawType);
        Assert.Equal(new PingMessage(5), r.Read());
        Assert.Null(r.Read());
    }

    [Fact]
    public void ExtraTrailingFields_AreIgnored()
    {
        var bytes = MessageCodec.Encode(new PingMessage(77)).ToList();
        bytes.AddRange(new byte[] { 1, 2, 3 });
        var arr = bytes.ToArray();
        BinaryPrimitives.WriteUInt32LittleEndian(arr.AsSpan(1), 11);
        Assert.Equal(new PingMessage(77), new MessageReader(new MemoryStream(arr)).Read());
    }

    [Fact]
    public void Truncated_Throws()
    {
        var bytes = MessageCodec.Encode(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        Assert.Throws<ProtocolException>(() => new MessageReader(new MemoryStream(bytes[..^2])).Read());
        // Payload shorter than its fields
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode((byte)MessageType.StreamOpen, new byte[5]));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode((byte)MessageType.Status, new byte[] { 255, 255, 255, 255 }));
    }

    [Fact]
    public void BrokenLength_Throws()
    {
        var header = new byte[] { 0x11, 0, 0, 0x80, 0 }; // 8 MiB + ...
        BinaryPrimitives.WriteUInt32LittleEndian(header.AsSpan(1), ProtocolConstants.BrokenPayload + 1);
        Assert.Throws<ProtocolException>(() => new MessageReader(new MemoryStream(header)).Read());
    }

    [Fact]
    public void Encode_RefusesOversizedPayload()
    {
        Assert.Throws<ProtocolException>(() => MessageCodec.Encode(new StreamAudioMessage(1, 0, 1, new byte[ProtocolConstants.MaxPayload])));
    }

    [Fact]
    public void Reader_HandlesOneByteReads()
    {
        var all = Messages().Select(m => MessageCodec.Encode((BridgeMessage)m[0])).SelectMany(b => b).ToArray();
        var r = new MessageReader(new TrickleStream(all));
        int n = 0;
        while (r.Read() is not null) n++;
        Assert.Equal(Messages().Count(), n);
        Assert.Equal(all.Length, r.BytesRead);
    }

    private sealed class TrickleStream : MemoryStream
    {
        public TrickleStream(byte[] b) : base(b) { }
        public override int Read(byte[] buffer, int offset, int count) => base.Read(buffer, offset, Math.Min(1, count));
    }
}
