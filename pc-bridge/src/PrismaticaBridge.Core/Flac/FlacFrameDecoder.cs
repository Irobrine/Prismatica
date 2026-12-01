namespace PrismaticaBridge.Core.Flac;

public enum FlacChannelAssignment
{
    Independent,
    LeftSide,
    RightSide,
    MidSide,
}

/// <summary>A parsed FLAC frame header (RFC 9639, section 9.1).</summary>
public readonly record struct FlacFrameHeader(
    bool VariableBlockSize,
    ulong CodedNumber,
    int BlockSize,
    int SampleRate,
    int Channels,
    FlacChannelAssignment Assignment,
    int BitsPerSample,
    int HeaderLength,
    int SampleRateCode,
    int SampleSizeCode)
{
    /// <summary>
    /// The first sample number: the coded number itself for variable block size; for fixed block size, the frame number
    /// times the stream's (fixed) block size, which only the caller knows.
    /// </summary>
    public ulong FirstSample(int fixedBlockSize) => VariableBlockSize ? CodedNumber : CodedNumber * (ulong)fixedBlockSize;
}

/// <summary>
/// Decodes single FLAC frames (RFC 9639): both blocking strategies, every sample rate and sample size code (the
/// "from STREAMINFO" codes only when defaults are given), CONSTANT, VERBATIM, FIXED (order 0-4) and LPC (order 1-32)
/// subframes, wasted bits, Rice partitions with 4- and 5-bit parameters and escapes, all stereo decorrelations, and
/// the CRC-8 and CRC-16 checks. Supports 4 to 32 bits per sample (computed in 64-bit where needed).
/// Not thread safe; reuse one instance per stream.
/// </summary>
public sealed class FlacFrameDecoder
{
    private const int MaxChannels = 8;
    private readonly int _defaultSampleRate;
    private readonly int _defaultBitsPerSample;
    private readonly long[][] _channels = new long[MaxChannels][];
    private int[] _interleaved = Array.Empty<int>();
    private int _sampleCount;

    /// <summary>Optional counters of what the decoded frames used (for tests).</summary>
    internal FlacDecodeStats? Stats { get; set; }

    /// <param name="defaultSampleRate">Used when a header says "get from STREAMINFO"; 0 = such a header is an error.</param>
    /// <param name="defaultBitsPerSample">Same, for the sample size.</param>
    public FlacFrameDecoder(int defaultSampleRate = 0, int defaultBitsPerSample = 0)
    {
        _defaultSampleRate = defaultSampleRate;
        _defaultBitsPerSample = defaultBitsPerSample;
        for (int i = 0; i < MaxChannels; i++) _channels[i] = Array.Empty<long>();
    }

    /// <summary>The interleaved samples of the last decoded frame (valid until the next call).</summary>
    public ReadOnlySpan<int> Samples => _interleaved.AsSpan(0, _sampleCount);

    /// <summary>
    /// Decodes the frame at the start of <paramref name="data"/> and returns its length in bytes (the CRC-16 included).
    /// Bytes after the frame are ignored. Throws <see cref="FlacException"/> for a malformed frame or a CRC mismatch.
    /// </summary>
    public int Decode(ReadOnlySpan<byte> data, out FlacFrameHeader header)
    {
        header = ParseHeader(data, _defaultSampleRate, _defaultBitsPerSample);
        var br = new BitReader(data);
        for (int i = 0; i < header.HeaderLength; i++) br.ReadBits(8); // up to 16 bytes: more than one ReadBits can take

        int bs = header.BlockSize;
        for (int ch = 0; ch < header.Channels; ch++)
        {
            if (_channels[ch].Length < bs) _channels[ch] = new long[Math.Max(bs, 4608)];
            int bps = header.BitsPerSample;
            bool isSide = header.Assignment switch
            {
                FlacChannelAssignment.LeftSide => ch == 1,
                FlacChannelAssignment.RightSide => ch == 0,
                FlacChannelAssignment.MidSide => ch == 1,
                _ => false,
            };
            if (isSide) bps++;
            DecodeSubframe(ref br, _channels[ch].AsSpan(0, bs), bps, Stats);
        }

        br.AlignToByte();
        int crcStart = br.BytePosition;
        ushort expected = (ushort)br.ReadBits(16);
        ushort actual = FlacCrc.Crc16(data[..crcStart]);
        if (expected != actual) throw new FlacException($"frame CRC-16 mismatch (frame says {expected:x4}, computed {actual:x4})");

        if (Stats is not null) { Stats.Frames++; Stats.Assignments[(int)header.Assignment]++; if (header.VariableBlockSize) Stats.VariableFrames++; }
        Decorrelate(header, bs);
        Interleave(header, bs);
        return crcStart + 2;
    }

    /// <summary>Parses and checks (CRC-8) the frame header at the start of <paramref name="data"/>.</summary>
    public static FlacFrameHeader ParseHeader(ReadOnlySpan<byte> data, int defaultSampleRate = 0, int defaultBitsPerSample = 0)
    {
        var br = new BitReader(data);
        uint sync = br.ReadUInt(15);
        if (sync != 0x7FFC) throw new FlacException("no frame sync code");
        bool variable = br.ReadBit();
        int blockCode = (int)br.ReadUInt(4);
        int rateCode = (int)br.ReadUInt(4);
        int chanCode = (int)br.ReadUInt(4);
        int sizeCode = (int)br.ReadUInt(3);
        if (br.ReadBit()) throw new FlacException("reserved header bit is set");

        ulong number = ReadCodedNumber(ref br, variable);

        int blockSize = blockCode switch
        {
            0 => throw new FlacException("reserved block size code"),
            1 => 192,
            >= 2 and <= 5 => 576 << (blockCode - 2),
            6 => (int)br.ReadUInt(8) + 1,
            7 => (int)br.ReadUInt(16) + 1,
            _ => 256 << (blockCode - 8),
        };

        int sampleRate = rateCode switch
        {
            0 => defaultSampleRate > 0 ? defaultSampleRate : throw new FlacException("frame takes its sample rate from STREAMINFO, which this stream doesn't have"),
            1 => 88200,
            2 => 176400,
            3 => 192000,
            4 => 8000,
            5 => 16000,
            6 => 22050,
            7 => 24000,
            8 => 32000,
            9 => 44100,
            10 => 48000,
            11 => 96000,
            12 => (int)br.ReadUInt(8) * 1000,
            13 => (int)br.ReadUInt(16),
            14 => (int)br.ReadUInt(16) * 10,
            _ => throw new FlacException("invalid sample rate code"),
        };
        if (sampleRate == 0) throw new FlacException("sample rate of 0");

        int channels;
        FlacChannelAssignment assignment;
        switch (chanCode)
        {
            case <= 7: channels = chanCode + 1; assignment = FlacChannelAssignment.Independent; break;
            case 8: channels = 2; assignment = FlacChannelAssignment.LeftSide; break;
            case 9: channels = 2; assignment = FlacChannelAssignment.RightSide; break;
            case 10: channels = 2; assignment = FlacChannelAssignment.MidSide; break;
            default: throw new FlacException("reserved channel assignment");
        }

        int bps = sizeCode switch
        {
            0 => defaultBitsPerSample > 0 ? defaultBitsPerSample : throw new FlacException("frame takes its sample size from STREAMINFO, which this stream doesn't have"),
            1 => 8,
            2 => 12,
            3 => throw new FlacException("reserved sample size code"),
            4 => 16,
            5 => 20,
            6 => 24,
            _ => 32,
        };
        if (bps < 4 || bps > 32) throw new FlacException($"unsupported sample size {bps}");

        int headerLen = (int)(br.BitPosition >> 3);
        byte crc = (byte)br.ReadBits(8);
        if (crc != FlacCrc.Crc8(data[..headerLen])) throw new FlacException("frame header CRC-8 mismatch");

        return new FlacFrameHeader(variable, number, blockSize, sampleRate, channels, assignment, bps, headerLen + 1, rateCode, sizeCode);
    }

    private static ulong ReadCodedNumber(ref BitReader br, bool variable)
    {
        uint first = br.ReadUInt(8);
        int extra;
        ulong value;
        if ((first & 0x80) == 0) { extra = 0; value = first; }
        else if ((first & 0xE0) == 0xC0) { extra = 1; value = first & 0x1F; }
        else if ((first & 0xF0) == 0xE0) { extra = 2; value = first & 0x0F; }
        else if ((first & 0xF8) == 0xF0) { extra = 3; value = first & 0x07; }
        else if ((first & 0xFC) == 0xF8) { extra = 4; value = first & 0x03; }
        else if ((first & 0xFE) == 0xFC) { extra = 5; value = first & 0x01; }
        else if (first == 0xFE) { extra = 6; value = 0; }
        else throw new FlacException("invalid coded frame/sample number");

        // A frame number (fixed block size) has at most 31 bits: 6 bytes.
        if (!variable && extra > 5) throw new FlacException("frame number too long");
        for (int i = 0; i < extra; i++)
        {
            uint b = br.ReadUInt(8);
            if ((b & 0xC0) != 0x80) throw new FlacException("invalid coded number continuation byte");
            value = (value << 6) | (b & 0x3F);
        }
        return value;
    }

    private static void DecodeSubframe(ref BitReader br, Span<long> output, int bps, FlacDecodeStats? stats)
    {
        if (br.ReadBit()) throw new FlacException("subframe padding bit is set");
        int type = (int)br.ReadUInt(6);
        int wasted = 0;
        if (br.ReadBit())
        {
            wasted = (int)br.ReadUnary((ulong)bps) + 1;
            if (wasted >= bps) throw new FlacException("wasted bits leave no sample bits");
        }
        int sbps = bps - wasted;
        if (stats is not null && wasted > 0) stats.WastedBits++;

        if (type == 0)
        {
            output.Fill(br.ReadSigned(sbps));
            if (stats is not null) stats.Constant++;
        }
        else if (type == 1)
        {
            for (int i = 0; i < output.Length; i++) output[i] = br.ReadSigned(sbps);
            if (stats is not null) stats.Verbatim++;
        }
        else if (type >= 8 && type <= 12)
        {
            int order = type - 8;
            if (order > output.Length) throw new FlacException("predictor order exceeds block size");
            for (int i = 0; i < order; i++) output[i] = br.ReadSigned(sbps);
            DecodeResidual(ref br, output, order, stats);
            RestoreFixed(output, order);
            if (stats is not null) stats.Fixed[order]++;
        }
        else if (type >= 32)
        {
            int order = type - 31;
            if (order > output.Length) throw new FlacException("predictor order exceeds block size");
            for (int i = 0; i < order; i++) output[i] = br.ReadSigned(sbps);
            int precisionCode = (int)br.ReadUInt(4);
            if (precisionCode == 15) throw new FlacException("invalid LPC precision");
            int precision = precisionCode + 1;
            int shift = (int)br.ReadSigned(5);
            if (shift < 0) throw new FlacException("negative LPC shift");
            Span<long> coefs = stackalloc long[32];
            for (int i = 0; i < order; i++) coefs[i] = br.ReadSigned(precision);
            DecodeResidual(ref br, output, order, stats);
            RestoreLpc(output, coefs[..order], shift);
            if (stats is not null) { stats.Lpc++; stats.MaxLpcOrder = Math.Max(stats.MaxLpcOrder, order); }
        }
        else
        {
            throw new FlacException($"reserved subframe type {type}");
        }

        if (wasted > 0)
            for (int i = 0; i < output.Length; i++) output[i] <<= wasted;
    }

    /// <summary>Reads the residual into output[order..].</summary>
    private static void DecodeResidual(ref BitReader br, Span<long> output, int order, FlacDecodeStats? stats)
    {
        int method = (int)br.ReadUInt(2);
        if (method > 1) throw new FlacException("reserved residual coding method");
        int paramBits = method == 0 ? 4 : 5;
        int escape = method == 0 ? 15 : 31;
        if (stats is not null && method == 1) stats.Rice2++;
        int partitionOrder = (int)br.ReadUInt(4);
        int partitions = 1 << partitionOrder;
        int bs = output.Length;
        if ((bs >> partitionOrder) << partitionOrder != bs) throw new FlacException("block size not divisible by partition count");
        int perPartition = bs >> partitionOrder;
        if (perPartition < order) throw new FlacException("first partition smaller than predictor order");

        int pos = order;
        for (int p = 0; p < partitions; p++)
        {
            int count = p == 0 ? perPartition - order : perPartition;
            int param = (int)br.ReadUInt(paramBits);
            if (param == escape)
            {
                int bits = (int)br.ReadUInt(5);
                if (stats is not null) stats.Escapes++;
                for (int i = 0; i < count; i++) output[pos++] = br.ReadSigned(bits);
            }
            else
            {
                // Quotient limit keeps (q << param) | r inside 63 bits.
                ulong limit = param >= 62 ? 0 : (1UL << (62 - param)) - 1;
                for (int i = 0; i < count; i++)
                {
                    ulong q = br.ReadUnary(limit);
                    ulong v = (q << param) | br.ReadBits(param);
                    output[pos++] = (long)(v >> 1) ^ -(long)(v & 1);
                }
            }
        }
    }

    private static void RestoreFixed(Span<long> s, int order)
    {
        switch (order)
        {
            case 0: break;
            case 1: for (int i = 1; i < s.Length; i++) s[i] += s[i - 1]; break;
            case 2: for (int i = 2; i < s.Length; i++) s[i] += 2 * s[i - 1] - s[i - 2]; break;
            case 3: for (int i = 3; i < s.Length; i++) s[i] += 3 * s[i - 1] - 3 * s[i - 2] + s[i - 3]; break;
            case 4: for (int i = 4; i < s.Length; i++) s[i] += 4 * s[i - 1] - 6 * s[i - 2] + 4 * s[i - 3] - s[i - 4]; break;
        }
    }

    private static void RestoreLpc(Span<long> s, ReadOnlySpan<long> coefs, int shift)
    {
        int order = coefs.Length;
        for (int i = order; i < s.Length; i++)
        {
            long sum = 0;
            for (int j = 0; j < order; j++) sum += coefs[j] * s[i - 1 - j];
            s[i] += sum >> shift;
        }
    }

    private void Decorrelate(in FlacFrameHeader h, int bs)
    {
        var a = _channels[0];
        var b = h.Channels > 1 ? _channels[1] : null;
        switch (h.Assignment)
        {
            case FlacChannelAssignment.LeftSide: // a = left, b = side; right = left - side
                for (int i = 0; i < bs; i++) b![i] = a[i] - b[i];
                break;
            case FlacChannelAssignment.RightSide: // a = side, b = right; left = side + right
                for (int i = 0; i < bs; i++) a[i] += b![i];
                break;
            case FlacChannelAssignment.MidSide:
                for (int i = 0; i < bs; i++)
                {
                    long side = b![i];
                    long mid = (a[i] << 1) | (side & 1);
                    a[i] = (mid + side) >> 1;
                    b[i] = (mid - side) >> 1;
                }
                break;
        }
    }

    private void Interleave(in FlacFrameHeader h, int bs)
    {
        int ch = h.Channels;
        _sampleCount = bs * ch;
        if (_interleaved.Length < _sampleCount) _interleaved = new int[_sampleCount];
        var dst = _interleaved;
        for (int c = 0; c < ch; c++)
        {
            var src = _channels[c];
            for (int i = 0, j = c; i < bs; i++, j += ch) dst[j] = (int)src[i];
        }
    }

    /// <summary>Converts integer samples of the given depth to float in [-1, 1): exact for up to 24 bits.</summary>
    public static void ToFloat(ReadOnlySpan<int> samples, int bitsPerSample, Span<float> destination)
    {
        if (bitsPerSample <= 24)
        {
            float scale = 1f / (1 << (bitsPerSample - 1));
            for (int i = 0; i < samples.Length; i++) destination[i] = samples[i] * scale;
        }
        else
        {
            double scale = 1.0 / (1L << (bitsPerSample - 1));
            for (int i = 0; i < samples.Length; i++) destination[i] = (float)(samples[i] * scale);
        }
    }
}

/// <summary>What decoded frames contained; lets tests prove which features they exercised.</summary>
internal sealed class FlacDecodeStats
{
    public int Frames, VariableFrames, Constant, Verbatim, Lpc, MaxLpcOrder, Rice2, Escapes, WastedBits;
    public int[] Fixed { get; } = new int[5];
    public int[] Assignments { get; } = new int[4];

    public override string ToString() =>
        $"frames {Frames} (variable {VariableFrames}), constant {Constant}, verbatim {Verbatim}, fixed [{string.Join(",", Fixed)}], " +
        $"lpc {Lpc} (max order {MaxLpcOrder}), rice2 partitions-sets {Rice2}, escapes {Escapes}, wasted {WastedBits}, " +
        $"assignments indep/left-side/right-side/mid-side [{string.Join(",", Assignments)}]";
}
