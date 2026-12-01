using PrismaticaBridge.Core.Flac;

namespace PrismaticaBridge.Tests;

internal sealed class BitWriter
{
    private readonly List<byte> _bytes = new();
    private ulong _acc;
    private int _bits;

    public void Write(ulong value, int n)
    {
        for (int i = n - 1; i >= 0; i--)
        {
            _acc = (_acc << 1) | ((value >> i) & 1);
            if (++_bits == 8) { _bytes.Add((byte)_acc); _acc = 0; _bits = 0; }
        }
    }

    public void WriteSigned(long value, int n) => Write((ulong)value & (n == 64 ? ulong.MaxValue : (1UL << n) - 1), n);

    public void WriteUnary(ulong zeros)
    {
        for (ulong i = 0; i < zeros; i++) Write(0, 1);
        Write(1, 1);
    }

    public void AlignZero()
    {
        while (_bits != 0) Write(0, 1);
    }

    public void AddBytes(IEnumerable<byte> b)
    {
        if (_bits != 0) throw new InvalidOperationException("not aligned");
        _bytes.AddRange(b);
    }

    public int ByteLength => _bytes.Count;
    public byte[] ToArray() => _bytes.ToArray();
}

public enum SubKind { Constant, Verbatim, Fixed, Lpc }

/// <summary>How to code one subframe.</summary>
internal sealed record SubframeSpec(SubKind Kind, int Order = 0, int Precision = 12, int Shift = 0, long[]? Coefs = null,
    int Wasted = 0, int Method = 0, int PartitionOrder = 0, int? RiceParam = null, bool[]? EscapePartitions = null);

/// <summary>
/// A straightforward FLAC frame encoder used only to build test frames covering what ffmpeg doesn't produce (escape
/// codes, forced 5-bit parameters, 32-bit and 4-bit samples, every header code). Not optimized at all.
/// </summary>
internal static class TestFlacEncoder
{
    public static byte[] Encode(
        long[][] subframeSignals, // per subframe: samples in the subframe's own domain (side channels as L-R etc.)
        SubframeSpec[] specs,
        int bitsPerSample,
        int sampleRate,
        int channelCode, // 0..7 independent (count-1), 8 left/side, 9 side/right, 10 mid/side
        bool variable,
        ulong number,
        int? forceBlockCode = null,
        int? forceRateCode = null,
        bool sampleSizeFromStreamInfo = false)
    {
        int bs = subframeSignals[0].Length;
        var w = new BitWriter();
        w.Write(0x3FFE, 14);
        w.Write(0, 1);
        w.Write(variable ? 1UL : 0, 1);

        int blockCode = forceBlockCode ?? BlockCode(bs);
        (int rateCode, byte[] rateBytes) = forceRateCode is int rc ? (rc, RateBytes(rc, sampleRate)) : RateCode(sampleRate);
        int sizeCode = sampleSizeFromStreamInfo ? 0 : bitsPerSample switch
        {
            8 => 1, 12 => 2, 16 => 4, 20 => 5, 24 => 6, 32 => 7,
            _ => throw new ArgumentException("needs sampleSizeFromStreamInfo"),
        };
        w.Write((ulong)blockCode, 4);
        w.Write((ulong)rateCode, 4);
        w.Write((ulong)channelCode, 4);
        w.Write((ulong)sizeCode, 3);
        w.Write(0, 1);
        var coded = new List<byte>();
        FlacFile.WriteCodedNumber(coded, number);
        w.AddBytes(coded);
        if (blockCode == 6) w.Write((ulong)(bs - 1), 8);
        if (blockCode == 7) w.Write((ulong)(bs - 1), 16);
        w.AddBytes(rateBytes);
        byte crc8 = FlacCrc.Crc8(w.ToArray());
        w.Write(crc8, 8);

        for (int ch = 0; ch < subframeSignals.Length; ch++)
        {
            bool side = (channelCode == 8 && ch == 1) || (channelCode == 9 && ch == 0) || (channelCode == 10 && ch == 1);
            WriteSubframe(w, subframeSignals[ch], specs[ch], bitsPerSample + (side ? 1 : 0));
        }
        w.AlignZero();
        ushort crc16 = FlacCrc.Crc16(w.ToArray());
        w.Write(crc16, 16);
        return w.ToArray();
    }

    private static int BlockCode(int bs)
    {
        if (bs == 192) return 1;
        for (int k = 0; k < 4; k++) if (bs == 576 << k) return 2 + k;
        for (int k = 0; k < 8; k++) if (bs == 256 << k) return 8 + k;
        return bs <= 256 ? 6 : 7;
    }

    private static (int, byte[]) RateCode(int rate) => rate switch
    {
        88200 => (1, Array.Empty<byte>()),
        176400 => (2, Array.Empty<byte>()),
        192000 => (3, Array.Empty<byte>()),
        8000 => (4, Array.Empty<byte>()),
        16000 => (5, Array.Empty<byte>()),
        22050 => (6, Array.Empty<byte>()),
        24000 => (7, Array.Empty<byte>()),
        32000 => (8, Array.Empty<byte>()),
        44100 => (9, Array.Empty<byte>()),
        48000 => (10, Array.Empty<byte>()),
        96000 => (11, Array.Empty<byte>()),
        _ when rate % 1000 == 0 && rate / 1000 <= 255 => (12, RateBytes(12, rate)),
        _ when rate <= 65535 => (13, RateBytes(13, rate)),
        _ => (14, RateBytes(14, rate)),
    };

    private static byte[] RateBytes(int code, int rate) => code switch
    {
        12 => new[] { (byte)(rate / 1000) },
        13 => new[] { (byte)(rate >> 8), (byte)rate },
        14 => new[] { (byte)(rate / 10 >> 8), (byte)(rate / 10) },
        _ => Array.Empty<byte>(),
    };

    private static void WriteSubframe(BitWriter w, long[] signal, SubframeSpec spec, int bps)
    {
        int bs = signal.Length;
        int wasted = spec.Wasted;
        long[] s = signal.Select(v => v >> wasted).ToArray();
        int sbps = bps - wasted;
        w.Write(0, 1);
        int type = spec.Kind switch
        {
            SubKind.Constant => 0,
            SubKind.Verbatim => 1,
            SubKind.Fixed => 8 + spec.Order,
            _ => 31 + spec.Order,
        };
        w.Write((ulong)type, 6);
        if (wasted > 0)
        {
            w.Write(1, 1);
            w.WriteUnary((ulong)(wasted - 1));
        }
        else w.Write(0, 1);

        switch (spec.Kind)
        {
            case SubKind.Constant:
                w.WriteSigned(s[0], sbps);
                return;
            case SubKind.Verbatim:
                foreach (var v in s) w.WriteSigned(v, sbps);
                return;
        }

        int order = spec.Order;
        for (int i = 0; i < order; i++) w.WriteSigned(s[i], sbps);
        var residual = new long[bs];
        if (spec.Kind == SubKind.Fixed)
        {
            for (int i = order; i < bs; i++)
            {
                long pred = order switch
                {
                    0 => 0,
                    1 => s[i - 1],
                    2 => 2 * s[i - 1] - s[i - 2],
                    3 => 3 * s[i - 1] - 3 * s[i - 2] + s[i - 3],
                    _ => 4 * s[i - 1] - 6 * s[i - 2] + 4 * s[i - 3] - s[i - 4],
                };
                residual[i] = s[i] - pred;
            }
        }
        else
        {
            var c = spec.Coefs!;
            w.Write((ulong)(spec.Precision - 1), 4);
            w.WriteSigned(spec.Shift, 5);
            foreach (var coef in c) w.WriteSigned(coef, spec.Precision);
            for (int i = order; i < bs; i++)
            {
                long sum = 0;
                for (int j = 0; j < order; j++) sum += c[j] * s[i - 1 - j];
                residual[i] = s[i] - (sum >> spec.Shift);
            }
        }
        WriteResidual(w, residual, order, spec);
    }

    private static void WriteResidual(BitWriter w, long[] residual, int order, SubframeSpec spec)
    {
        int method = spec.Method;
        int paramBits = method == 0 ? 4 : 5;
        int escape = method == 0 ? 15 : 31;
        w.Write((ulong)method, 2);
        w.Write((ulong)spec.PartitionOrder, 4);
        int partitions = 1 << spec.PartitionOrder;
        int per = residual.Length >> spec.PartitionOrder;
        int pos = order;
        for (int p = 0; p < partitions; p++)
        {
            int count = p == 0 ? per - order : per;
            var part = residual.AsSpan(pos, count).ToArray();
            pos += count;
            bool esc = spec.EscapePartitions is { } e && e[p];
            int k = spec.RiceParam ?? ChooseParam(part);
            if (!esc && k >= escape) esc = true;
            if (esc)
            {
                int bits = 0;
                foreach (var v in part) bits = Math.Max(bits, SignedBits(v));
                w.Write((ulong)escape, paramBits);
                w.Write((ulong)bits, 5);
                foreach (var v in part) w.WriteSigned(v, bits);
            }
            else
            {
                w.Write((ulong)k, paramBits);
                foreach (var v in part)
                {
                    ulong u = (ulong)((v << 1) ^ (v >> 63));
                    w.WriteUnary(u >> k);
                    if (k > 0) w.Write(u & ((1UL << k) - 1), k);
                }
            }
        }
    }

    private static int ChooseParam(long[] part)
    {
        if (part.Length == 0) return 0;
        double mean = part.Average(v => (double)Math.Abs(v));
        int k = 0;
        while (k < 30 && (1L << (k + 1)) < mean * 2) k++;
        return k;
    }

    private static int SignedBits(long v)
    {
        if (v == 0) return 0;
        int n = 1;
        while (v < -(1L << (n - 1)) || v > (1L << (n - 1)) - 1) n++;
        return n;
    }
}
