using PrismaticaBridge.Core.Flac;

namespace PrismaticaBridge.Tests;

/// <summary>Hand-built frames: every subframe type, header code and residual feature, checked sample-exact.</summary>
public class FlacDecoderTests
{
    private static long[] Signal(int n, int bits, int seed, double amplitude = 0.5)
    {
        var rnd = new Random(seed);
        long max = (1L << (bits - 1)) - 1;
        var s = new long[n];
        for (int i = 0; i < n; i++)
        {
            double v = amplitude * Math.Sin(i * 0.05 + seed) + amplitude * 0.2 * (rnd.NextDouble() * 2 - 1);
            s[i] = Math.Clamp((long)Math.Round(v * max), -max - 1, max);
        }
        return s;
    }

    private static int[] Decode(byte[] frame, out FlacFrameHeader header, int defRate = 0, int defBits = 0)
    {
        var d = new FlacFrameDecoder(defRate, defBits);
        int len = d.Decode(frame, out header);
        Assert.Equal(frame.Length, len);
        return d.Samples.ToArray();
    }

    private static void AssertInterleaved(int[] actual, params long[][] channels)
    {
        int ch = channels.Length;
        Assert.Equal(channels[0].Length * ch, actual.Length);
        for (int i = 0; i < channels[0].Length; i++)
            for (int c = 0; c < ch; c++)
                Assert.True(channels[c][i] == actual[i * ch + c], $"sample {i} channel {c}: expected {channels[c][i]}, got {actual[i * ch + c]}");
    }

    [Theory]
    [InlineData(SubKind.Constant, 0)]
    [InlineData(SubKind.Verbatim, 0)]
    [InlineData(SubKind.Fixed, 0)]
    [InlineData(SubKind.Fixed, 1)]
    [InlineData(SubKind.Fixed, 2)]
    [InlineData(SubKind.Fixed, 3)]
    [InlineData(SubKind.Fixed, 4)]
    public void SubframeTypes_Mono16(SubKind kind, int order)
    {
        var s = kind == SubKind.Constant ? Enumerable.Repeat(-1234L, 300).ToArray() : Signal(300, 16, 1);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { new SubframeSpec(kind, order) }, 16, 44100, 0, true, 0);
        var pcm = Decode(frame, out var h);
        Assert.Equal(300, h.BlockSize);
        AssertInterleaved(pcm, s);
    }

    [Theory]
    [InlineData(1, 12, 3)]
    [InlineData(2, 14, 10)]
    [InlineData(8, 15, 13)]
    [InlineData(32, 15, 14)]
    [InlineData(12, 4, 0)]
    public void Lpc_AnyOrder(int order, int precision, int shift)
    {
        var s = Signal(4096, 16, order);
        var rnd = new Random(order);
        long lim = (1L << (precision - 1)) - 1;
        var coefs = Enumerable.Range(0, order).Select(_ => (long)rnd.Next((int)-lim / 4, (int)lim / 4)).ToArray();
        coefs[0] = Math.Min(lim, 1L << shift); // roughly "previous sample"
        var spec = new SubframeSpec(SubKind.Lpc, order, precision, shift, coefs, Method: 1, PartitionOrder: 4);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { spec }, 16, 48000, 0, true, 123456);
        var pcm = Decode(frame, out var h);
        Assert.True(h.VariableBlockSize);
        Assert.Equal(123456UL, h.CodedNumber);
        AssertInterleaved(pcm, s);
    }

    [Theory]
    [InlineData(8)]
    [InlineData(9)]
    [InlineData(10)]
    public void StereoDecorrelation(int channelCode)
    {
        var l = Signal(1152, 24, 3, 0.9);
        var r = Signal(1152, 24, 4, 0.9);
        long[] a, b;
        switch (channelCode)
        {
            case 8: a = l; b = l.Zip(r, (x, y) => x - y).ToArray(); break;
            case 9: a = l.Zip(r, (x, y) => x - y).ToArray(); b = r; break;
            default:
                a = l.Zip(r, (x, y) => (x + y) >> 1).ToArray();
                b = l.Zip(r, (x, y) => x - y).ToArray();
                break;
        }
        var specs = new[] { new SubframeSpec(SubKind.Fixed, 2, Method: 1, PartitionOrder: 3), new SubframeSpec(SubKind.Verbatim) };
        var frame = TestFlacEncoder.Encode(new[] { a, b }, specs, 24, 96000, channelCode, false, 7);
        var pcm = Decode(frame, out var h);
        Assert.False(h.VariableBlockSize);
        Assert.Equal(7UL * 1152, h.FirstSample(1152));
        AssertInterleaved(pcm, l, r);
    }

    [Fact]
    public void ThirtyTwoBit_MidSide_UsesWideArithmetic()
    {
        var l = Signal(1024, 32, 5, 0.99);
        var r = Signal(1024, 32, 6, -0.99);
        l[0] = int.MaxValue; r[0] = int.MinValue; // side = 2^32 - 1 needs 33 bits
        var mid = l.Zip(r, (x, y) => (x + y) >> 1).ToArray();
        var side = l.Zip(r, (x, y) => x - y).ToArray();
        var specs = new[]
        {
            new SubframeSpec(SubKind.Fixed, 1, Method: 1, PartitionOrder: 2),
            new SubframeSpec(SubKind.Verbatim),
        };
        var frame = TestFlacEncoder.Encode(new[] { mid, side }, specs, 32, 192000, 10, true, 1);
        AssertInterleaved(Decode(frame, out var h), l, r);
        Assert.Equal(32, h.BitsPerSample);
        Assert.Equal(192000, h.SampleRate);
    }

    [Fact]
    public void ThirtyTwoBit_Lpc()
    {
        var s = Signal(2048, 32, 9, 0.9);
        var coefs = new long[] { 3000, -1000 };
        var spec = new SubframeSpec(SubKind.Lpc, 2, 14, 11, coefs, Method: 1, PartitionOrder: 1);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { spec }, 32, 44100, 0, true, 0);
        AssertInterleaved(Decode(frame, out _), s);
    }

    [Fact]
    public void EscapedPartitions_BothMethods()
    {
        var s = Signal(1024, 16, 11, 0.01);
        var esc = new[] { true, false, true, false, false, true, false, true };
        foreach (int method in new[] { 0, 1 })
        {
            var spec = new SubframeSpec(SubKind.Fixed, 2, Method: method, PartitionOrder: 3, EscapePartitions: esc);
            var frame = TestFlacEncoder.Encode(new[] { s }, new[] { spec }, 16, 44100, 0, true, 0);
            var d = new FlacFrameDecoder { Stats = new FlacDecodeStats() };
            d.Decode(frame, out _);
            Assert.Equal(4, d.Stats.Escapes);
            AssertInterleaved(d.Samples.ToArray(), s);
        }
    }

    [Fact]
    public void EscapeWithZeroBits_MeansSilence()
    {
        var s = new long[256];
        var spec = new SubframeSpec(SubKind.Fixed, 0, PartitionOrder: 0, EscapePartitions: new[] { true });
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { spec }, 16, 44100, 0, true, 0);
        AssertInterleaved(Decode(frame, out _), s);
    }

    [Fact]
    public void FiveBitRiceParameters()
    {
        var s = Signal(4096, 24, 12, 0.99);
        var spec = new SubframeSpec(SubKind.Fixed, 0, Method: 1, PartitionOrder: 0, RiceParam: 22);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { spec }, 24, 44100, 0, true, 0);
        AssertInterleaved(Decode(frame, out _), s);
    }

    [Fact]
    public void WastedBits_AllSubframeKinds()
    {
        var s = Signal(512, 24, 13).Select(v => v & ~0xFFL).ToArray();
        var c = Enumerable.Repeat(0x123400L, 512).ToArray();
        foreach (var spec in new[]
                 {
                     new SubframeSpec(SubKind.Verbatim, Wasted: 8),
                     new SubframeSpec(SubKind.Fixed, 3, Wasted: 8, PartitionOrder: 2),
                     new SubframeSpec(SubKind.Lpc, 1, 8, 6, new long[] { 60 }, Wasted: 3),
                 })
        {
            var frame = TestFlacEncoder.Encode(new[] { s }, new[] { spec }, 24, 44100, 0, true, 0);
            AssertInterleaved(Decode(frame, out _), s);
        }
        var cf = TestFlacEncoder.Encode(new[] { c }, new[] { new SubframeSpec(SubKind.Constant, Wasted: 10) }, 24, 44100, 0, true, 0);
        AssertInterleaved(Decode(cf, out _), c);
    }

    [Theory]
    [InlineData(8000)] [InlineData(16000)] [InlineData(22050)] [InlineData(24000)] [InlineData(32000)]
    [InlineData(44100)] [InlineData(48000)] [InlineData(88200)] [InlineData(96000)] [InlineData(176400)]
    [InlineData(192000)] [InlineData(12000)] [InlineData(11025)] [InlineData(384000)] [InlineData(655350)]
    public void SampleRateCodes(int rate)
    {
        var s = Signal(64, 16, rate);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { new SubframeSpec(SubKind.Verbatim) }, 16, rate, 0, true, 0);
        Decode(frame, out var h);
        Assert.Equal(rate, h.SampleRate);
    }

    [Theory]
    [InlineData(1, 192)] [InlineData(6, 1)] [InlineData(6, 17)] [InlineData(6, 256)] [InlineData(7, 257)] [InlineData(7, 65535)]
    [InlineData(2, 576)] [InlineData(3, 1152)] [InlineData(4, 2304)] [InlineData(5, 4608)]
    [InlineData(8, 256)] [InlineData(9, 512)] [InlineData(12, 4096)] [InlineData(15, 32768)]
    public void BlockSizeCodes(int code, int blockSize)
    {
        var s = Signal(blockSize, 16, blockSize);
        var spec = new SubframeSpec(SubKind.Fixed, Math.Min(2, blockSize - 1 < 0 ? 0 : Math.Min(2, blockSize)));
        if (blockSize == 1) spec = new SubframeSpec(SubKind.Verbatim);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { spec }, 16, 44100, 0, true, 0, forceBlockCode: code);
        var pcm = Decode(frame, out var h);
        Assert.Equal(blockSize, h.BlockSize);
        AssertInterleaved(pcm, s);
    }

    [Theory]
    [InlineData(8)] [InlineData(12)] [InlineData(16)] [InlineData(20)] [InlineData(24)] [InlineData(32)]
    public void SampleSizeCodes(int bits)
    {
        var s = Signal(100, bits, bits, 0.99);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { new SubframeSpec(SubKind.Fixed, 1, Method: 1) }, bits, 44100, 0, true, 0);
        var pcm = Decode(frame, out var h);
        Assert.Equal(bits, h.BitsPerSample);
        AssertInterleaved(pcm, s);
    }

    [Fact]
    public void StreamInfoCodes_UseDefaults_OrFail()
    {
        var s = Signal(100, 4, 1, 0.9);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { new SubframeSpec(SubKind.Verbatim) }, 4, 44100, 0, true, 0,
            forceRateCode: 0, sampleSizeFromStreamInfo: true);
        var pcm = Decode(frame, out var h, defRate: 44100, defBits: 4);
        Assert.Equal(4, h.BitsPerSample);
        AssertInterleaved(pcm, s);
        Assert.Throws<FlacException>(() => new FlacFrameDecoder().Decode(frame, out _));
    }

    [Theory]
    [InlineData(0UL)] [InlineData(0x7FUL)] [InlineData(0x80UL)] [InlineData(0x7FFUL)] [InlineData(0x800UL)] [InlineData(0xFFFFUL)]
    [InlineData(0x10000UL)] [InlineData(0x1FFFFFUL)] [InlineData(0x200000UL)] [InlineData(0x3FFFFFFUL)] [InlineData(0x4000000UL)]
    [InlineData(0x7FFFFFFFUL)] [InlineData(0x80000000UL)] [InlineData(0xFFFFFFFFFUL)]
    public void CodedNumbers_UpTo36Bits(ulong number)
    {
        var s = Signal(16, 16, 1);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { new SubframeSpec(SubKind.Verbatim) }, 16, 44100, 0, true, number);
        Decode(frame, out var h);
        Assert.Equal(number, h.CodedNumber);
    }

    [Fact]
    public void EightChannels_Independent()
    {
        var chans = Enumerable.Range(0, 8).Select(c => Signal(777, 24, 100 + c)).ToArray();
        var specs = Enumerable.Range(0, 8).Select(c => new SubframeSpec(c % 2 == 0 ? SubKind.Fixed : SubKind.Verbatim, c % 5)).ToArray();
        var frame = TestFlacEncoder.Encode(chans, specs, 24, 48000, 7, true, 0);
        AssertInterleaved(Decode(frame, out var h), chans);
        Assert.Equal(8, h.Channels);
    }

    [Fact]
    public void CorruptedFrames_AreRejected()
    {
        var s = Signal(1000, 16, 2);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { new SubframeSpec(SubKind.Fixed, 2) }, 16, 44100, 0, true, 0);
        // A flipped bit anywhere fails the CRC-8 (header) or CRC-16 (body).
        foreach (int pos in new[] { 2, 3, 4, 5, frame.Length / 2, frame.Length - 3, frame.Length - 1 })
        {
            var bad = (byte[])frame.Clone();
            bad[pos] ^= 0x10;
            Assert.Throws<FlacException>(() => new FlacFrameDecoder().Decode(bad, out _));
        }
        Assert.Throws<FlacException>(() => new FlacFrameDecoder().Decode(frame.AsSpan(0, frame.Length - 5), out _));
        Assert.Throws<FlacException>(() => new FlacFrameDecoder().Decode(new byte[] { 0x12, 0x34, 0, 0 }, out _));
    }

    [Fact]
    public void RewriteToVariableBlockSize_KeepsSamples()
    {
        var s = Signal(4096, 16, 21);
        var frame = TestFlacEncoder.Encode(new[] { s }, new[] { new SubframeSpec(SubKind.Fixed, 2) }, 16, 44100, 0, false, 3);
        var v = FlacFile.ToVariableBlockSize(frame, 3 * 4096, 44100, 16);
        var pcm = Decode(v, out var h);
        Assert.True(h.VariableBlockSize);
        Assert.Equal(3UL * 4096, h.CodedNumber);
        AssertInterleaved(pcm, s);
    }

    [Fact]
    public void ToFloat_IsExactScaling()
    {
        var f = new float[4];
        FlacFrameDecoder.ToFloat(new[] { -32768, 32767, 0, 1 }, 16, f);
        Assert.Equal(-1f, f[0]);
        Assert.Equal(32767f / 32768f, f[1]);
        Assert.Equal(1f / 32768f, f[3]);
        FlacFrameDecoder.ToFloat(new[] { -8388608, 8388607 }, 24, f);
        Assert.Equal(-1f, f[0]);
        Assert.Equal(8388607f / 8388608f, f[1]);
        Assert.Equal(8388607, (int)(f[1] * 8388608f));
    }
}
