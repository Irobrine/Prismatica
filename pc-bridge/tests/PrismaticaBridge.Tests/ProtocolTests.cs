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
    }

    [Fact]
    public void NowPlaying_Layout()
    {
        var m = new NowPlayingMessage("T", "Ar", "", NowPlayingFlags.Playing | NowPlayingFlags.Shuffle | NowPlayingFlags.HasPrevious,
            RepeatMode.All, 0x01020304, 0x0A0B0C0D);
        var bytes = MessageCodec.Encode(m);
        Assert.Equal(new byte[]
        {
            0x08, 19, 0, 0, 0,
            1, 0, (byte)'T',
            2, 0, (byte)'A', (byte)'r',
            0, 0,
            0b1011, // playing, shuffle, has previous
            1,      // repeat all
            0x04, 0x03, 0x02, 0x01,
            0x0D, 0x0C, 0x0B, 0x0A,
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
        Assert.Equal(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 }, Enum.GetValues<BridgeCommand>().Select(c => (byte)c).ToArray());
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
