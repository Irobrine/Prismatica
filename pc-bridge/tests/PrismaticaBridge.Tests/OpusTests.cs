using Concentus;
using Concentus.Enums;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Tests;

/// <summary>
/// Opus streams (docs/pc-bridge.md, "Opus streams (low bitrate)"): a known signal encoded as the phone does (48 kHz,
/// 20 ms packets, constant bit rate, pre-skip = the encoder's look-ahead) and sent with the frame counts the doc defines.
/// </summary>
public class OpusTests
{
    private const int Rate = 48000, PacketFrames = 960;
    private readonly Xunit.Abstractions.ITestOutputHelper _out;
    public OpusTests(Xunit.Abstractions.ITestOutputHelper output) => _out = output;

    /// <summary>What the phone sends for one signal: the packets and their STREAM_OPEN pre-skip.</summary>
    internal sealed record Encoded(int Channels, int Frames, uint PreSkip, List<byte[]> Packets)
    {
        /// <summary>
        /// The frames the stream has after <paramref name="packets"/> packets: what they decode to after the pre-skip,
        /// never more than the source (the last packet's padding isn't part of the stream).
        /// </summary>
        public long FramesAfter(int packets) => Math.Clamp((long)packets * PacketFrames - PreSkip, 0, Frames);

        /// <summary>STREAM_AUDIO messages carrying the packets in groups of the given sizes (cycled).</summary>
        public List<StreamAudioMessage> Messages(uint streamId, params int[] groupSizes)
        {
            var list = new List<StreamAudioMessage>();
            int sent = 0, g = 0;
            while (sent < Packets.Count)
            {
                int n = Math.Min(groupSizes[g++ % groupSizes.Length], Packets.Count - sent);
                long first = FramesAfter(sent), after = FramesAfter(sent + n);
                var payload = OpusPayload.Encode(Packets.Skip(sent).Take(n).Select(p => (ReadOnlyMemory<byte>)p).ToList());
                list.Add(new StreamAudioMessage(streamId, (ulong)first, (uint)(after - first), payload));
                sent += n;
            }
            return list;
        }
    }

    /// <summary>A few unrelated tones per channel at -12 dBFS or so, with a 10 ms fade-in.</summary>
    internal static float[] Signal(int frames, int channels)
    {
        var s = new float[frames * channels];
        for (int n = 0; n < frames; n++)
        {
            double fade = Math.Min(1, n / (0.01 * Rate));
            for (int c = 0; c < channels; c++)
            {
                double t = (double)n / Rate;
                double v = 0.12 * Math.Sin(2 * Math.PI * (440 + 110 * c) * t)
                         + 0.08 * Math.Sin(2 * Math.PI * (1234.5 + 77 * c) * t + 0.3)
                         + 0.05 * Math.Sin(2 * Math.PI * (3001 - 50 * c) * t + 1.1);
                s[n * channels + c] = (float)(fade * v);
            }
        }
        return s;
    }

    internal static Encoded Encode(float[] interleaved, int channels, int bitrate = 256000)
    {
        OpusCodecFactory.AttemptToUseNativeLibrary = false;
        using var enc = OpusCodecFactory.CreateEncoder(Rate, channels, OpusApplication.OPUS_APPLICATION_AUDIO);
        enc.Bitrate = bitrate;
        enc.UseVBR = false;
        int frames = interleaved.Length / channels;
        uint preSkip = (uint)enc.Lookahead;
        // Enough packets that the source survives the pre-skip; the last is padded with silence.
        int packets = (int)((frames + preSkip + PacketFrames - 1) / PacketFrames);
        var padded = new float[packets * PacketFrames * channels];
        interleaved.CopyTo(padded, 0);
        var list = new List<byte[]>();
        var buf = new byte[OpusPayload.MaxPacketBytes];
        for (int p = 0; p < packets; p++)
        {
            int len = enc.Encode(padded.AsSpan(p * PacketFrames * channels, PacketFrames * channels), PacketFrames, buf, buf.Length);
            Assert.True(len > 0, $"encoder failed: {len}");
            list.Add(buf[..len]);
        }
        return new Encoded(channels, frames, preSkip, list);
    }

    /// <summary>The lag (decoded relative to source, in frames, within ±<paramref name="maxLag"/>) of the cross-correlation peak.</summary>
    internal static int PeakLag(ReadOnlySpan<float> source, ReadOnlySpan<float> decoded, int channels, int channel, int maxLag)
    {
        int frames = Math.Min(source.Length, decoded.Length) / channels;
        int best = 0;
        double bestValue = double.NegativeInfinity;
        for (int lag = -maxLag; lag <= maxLag; lag++)
        {
            double sum = 0;
            for (int n = Math.Max(0, -lag); n < frames && n + lag < frames; n++)
                sum += (double)source[n * channels + channel] * decoded[(n + lag) * channels + channel];
            if (sum > bestValue) { bestValue = sum; best = lag; }
        }
        return best;
    }

    /// <summary>Signal-to-noise ratio of <paramref name="decoded"/> against <paramref name="source"/> in dB, one channel.</summary>
    internal static double Snr(ReadOnlySpan<float> source, ReadOnlySpan<float> decoded, int channels, int channel)
    {
        int frames = Math.Min(source.Length, decoded.Length) / channels;
        double signal = 0, noise = 0;
        for (int n = 0; n < frames; n++)
        {
            double s = source[n * channels + channel], e = decoded[n * channels + channel] - s;
            signal += s * s;
            noise += e * e;
        }
        return 10 * Math.Log10(signal / Math.Max(noise, 1e-30));
    }

    private static StreamBuffer Buffer(int channels) => new(1, Rate, channels, 16, 0, 1f, 60, null, StreamCodec.Opus);

    /// <summary>Plays the whole (drained) buffer out and returns it.</summary>
    private static float[] PlayOut(StreamBuffer b, int frames)
    {
        b.Play();
        int epoch = b.BeginOutput();
        var o = new float[frames * b.Channels];
        b.Render(epoch, o);
        return o;
    }

    [Theory]
    [InlineData(2, new[] { 1, 3, 2, 5, 1, 4 })]
    [InlineData(1, new[] { 7 })]
    [InlineData(2, new[] { 1 })]
    public void DecodesExactlyTheFramesSent_AlignedWithTheSource(int channels, int[] groups)
    {
        int frames = Rate * 2 + 517; // not a whole number of packets: the last one is padded
        var source = Signal(frames, channels);
        var enc = Encode(source, channels);
        Assert.InRange(enc.PreSkip, 1u, 960u);

        var b = Buffer(channels);
        using var d = new OpusStreamDecoder(1, channels, enc.PreSkip);
        var messages = enc.Messages(1, groups);
        Assert.True(messages[^1].FrameCount < enc.Packets.Count * PacketFrames, "the last count trims the padding");
        long expectFirst = 0;
        foreach (var m in messages)
        {
            Assert.Equal((ulong)expectFirst, m.FirstFrame);
            d.Decode(m, b);
            expectFirst += m.FrameCount;
            Assert.Equal((ulong)expectFirst, b.GetStatus().ReceivedFrames); // never past first + count
        }
        d.Drain();
        b.Drain();
        Assert.Equal((ulong)frames, b.GetStatus().ReceivedFrames);

        var decoded = PlayOut(b, frames);
        for (int c = 0; c < channels; c++)
        {
            int lag = PeakLag(source, decoded, channels, c, 200);
            Assert.InRange(lag, -1, 1);
            double snr = Snr(source, decoded, channels, c);
            _out.WriteLine($"channel {c}: correlation peak at lag {lag}, SNR {snr:0.0} dB (pre-skip {enc.PreSkip})");
            Assert.True(snr > 30, $"channel {c}: SNR {snr:0.0} dB");
        }
    }

    [Fact]
    public void CountsAheadOfTheDecodedAudio_CatchUpLater_NeverPastTheCount()
    {
        // A phone may count frames it has handed the encoder, ahead of what decodes so far: the PC appends what it
        // has, and the rest when later packets bring it.
        var source = Signal(PacketFrames * 10, 2);
        var enc = Encode(source, 2);
        var b = Buffer(2);
        using var d = new OpusStreamDecoder(1, 2, enc.PreSkip);
        var p = enc.Packets.Select(x => (ReadOnlyMemory<byte>)x).ToList();
        d.Decode(new StreamAudioMessage(1, 0, 960, OpusPayload.Encode(p.Take(1).ToList())), b);
        Assert.Equal(960UL - enc.PreSkip, b.GetStatus().ReceivedFrames);
        d.Decode(new StreamAudioMessage(1, 960, 100, OpusPayload.Encode(p.Skip(1).Take(2).ToList())), b);
        Assert.Equal(1060UL, b.GetStatus().ReceivedFrames); // more decoded, but the counts allow 1060
        d.Decode(new StreamAudioMessage(1, 1060, 0, OpusPayload.Encode(Array.Empty<ReadOnlyMemory<byte>>())), b);
        Assert.Equal(1060UL, b.GetStatus().ReceivedFrames);
        d.Decode(new StreamAudioMessage(1, 1060, 500, OpusPayload.Encode(Array.Empty<ReadOnlyMemory<byte>>())), b);
        Assert.Equal(1560UL, b.GetStatus().ReceivedFrames); // held frames, released by the count
    }

    [Fact]
    public void ContinuityErrors_AndAudioAfterDrain_AreProtocolErrors()
    {
        var enc = Encode(Signal(PacketFrames * 8, 2), 2);
        var messages = enc.Messages(1, 2);
        var b = Buffer(2);
        using var d = new OpusStreamDecoder(1, 2, enc.PreSkip);
        Assert.Throws<ProtocolException>(() => d.Decode(messages[0] with { FirstFrame = 1 }, b));
        d.Decode(messages[0], b);
        Assert.Throws<ProtocolException>(() => d.Decode(messages[2], b));             // a message skipped
        Assert.Throws<ProtocolException>(() => d.Decode(messages[1] with { FirstFrame = messages[1].FirstFrame - 1 }, b));
        Assert.Throws<ProtocolException>(() => d.Decode(messages[0], b));             // a message repeated
        d.Decode(messages[1], b);
        d.Drain();
        Assert.Throws<ProtocolException>(() => d.Decode(messages[2], b));
    }

    [Fact]
    public void ACorruptPacket_IsAProtocolError()
    {
        var enc = Encode(Signal(PacketFrames * 4, 2), 2);
        var b = Buffer(2);
        using var d = new OpusStreamDecoder(1, 2, enc.PreSkip);
        d.Decode(enc.Messages(1, 1)[0], b);
        // Code 3 (a frame count follows) announcing zero frames: not a valid Opus packet (RFC 6716, 3.2.5).
        var bad = OpusPayload.Encode(new ReadOnlyMemory<byte>[] { new byte[] { 0xFF, 0x00, 0x00 } });
        var first = b.GetStatus().ReceivedFrames;
        Assert.Throws<ProtocolException>(() => d.Decode(new StreamAudioMessage(1, first, 960, bad), b));
    }

    [Fact]
    public void FramesHeldFarBeyondTheCounts_AreAProtocolError()
    {
        var enc = Encode(Signal(PacketFrames * 60, 1), 1);
        var b = Buffer(1);
        using var d = new OpusStreamDecoder(1, 1, enc.PreSkip);
        var p = enc.Packets.Select(x => (ReadOnlyMemory<byte>)x).ToList();
        // 1.2 s of packets, all announced as 0 frames.
        Assert.Throws<ProtocolException>(() => d.Decode(new StreamAudioMessage(1, 0, 0, OpusPayload.Encode(p.Take(60).ToList())), b));
    }

    // ---- Through the server ----

    [Fact]
    public void Session_OpusStream_ReceivesExactly_AndPlaysToTheEnd()
    {
        var clock = new ManualClock();
        var audio = new FakeAudio();
        using var server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, audio, clock);
        using var phone = new TestPhone(server);
        phone.Hello();
        int frames = Rate + 123;
        var enc = Encode(Signal(frames, 2), 2);
        phone.Send(new StreamOpenMessage(1, StreamCodec.Opus, Rate, 2, 16, 0, 100, 1f, enc.PreSkip));
        foreach (var m in enc.Messages(1, 3, 1, 4)) phone.Send(m);
        phone.Send(new StreamDrainMessage(1));
        phone.Send(new StreamPlayMessage(1));
        phone.ExpectNothingQueued();
        clock.NowMs = 100;
        server.Tick();
        var st = Assert.Single(phone.Expect<StatusMessage>().Streams);
        Assert.Equal((ulong)frames, st.ReceivedFrames);
        Assert.Equal(StreamState.Playing, st.State);
        var snap = Assert.Single(server.GetSnapshot().Streams);
        Assert.Equal(StreamCodec.Opus, snap.Codec);
        Assert.Equal(Rate, snap.SampleRate);
    }

    [Theory]
    [InlineData("rate")]
    [InlineData("channels")]
    [InlineData("corrupt")]
    [InlineData("continuity")]
    [InlineData("payload")]
    public void Session_BrokenOpusStreams_CloseTheConnection(string kind)
    {
        var audio = new FakeAudio();
        using var server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, audio, new ManualClock());
        using var phone = new TestPhone(server);
        phone.Hello();
        var enc = Encode(Signal(PacketFrames * 6, 2), 2);
        var open = new StreamOpenMessage(1, StreamCodec.Opus, Rate, 2, 16, 0, 1000, 1f, enc.PreSkip);
        var messages = enc.Messages(1, 2);
        switch (kind)
        {
            case "rate": phone.Send(open with { SampleRate = 44100 }); break;
            case "channels": phone.Send(open with { Channels = 3 }); break;
            case "corrupt":
                phone.Send(open);
                phone.Send(messages[0]);
                phone.Send(new StreamAudioMessage(1, messages[1].FirstFrame, messages[1].FrameCount,
                    OpusPayload.Encode(new ReadOnlyMemory<byte>[] { new byte[] { 0xFF, 0x00, 0x00 } })));
                break;
            case "continuity":
                phone.Send(open);
                phone.Send(messages[0]);
                phone.Send(messages[2]);
                break;
            case "payload":
                phone.Send(open);
                phone.Send(messages[0] with { Frame = messages[0].Frame.ToArray().Concat(new byte[] { 0 }).ToArray() });
                break;
        }
        phone.ExpectEnd();
    }
}
