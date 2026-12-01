using System.Buffers.Binary;

namespace PrismaticaBridge.Core.Flac;

/// <summary>The STREAMINFO fields a frame decoder may need.</summary>
public readonly record struct FlacStreamInfo(int MinBlockSize, int MaxBlockSize, int SampleRate, int Channels, int BitsPerSample, ulong TotalSamples);

/// <summary>One frame located in a .flac file.</summary>
public readonly record struct FlacFrameSlice(int Offset, int Length, FlacFrameHeader Header, ulong FirstSample);

/// <summary>
/// Helpers for whole .flac files (used by tests and tools): metadata skipping, STREAMINFO, and splitting the audio
/// into frames by decoding them one after another.
/// </summary>
public static class FlacFile
{
    /// <summary>Parses the "fLaC" marker and metadata blocks; returns STREAMINFO and the offset of the first frame.</summary>
    public static FlacStreamInfo ReadMetadata(ReadOnlySpan<byte> file, out int audioOffset)
    {
        if (file.Length < 4 || !file[..4].SequenceEqual("fLaC"u8)) throw new FlacException("not a FLAC file");
        int pos = 4;
        FlacStreamInfo? info = null;
        while (true)
        {
            if (pos + 4 > file.Length) throw new FlacException("truncated metadata");
            byte h = file[pos];
            bool last = (h & 0x80) != 0;
            int type = h & 0x7F;
            int len = (file[pos + 1] << 16) | (file[pos + 2] << 8) | file[pos + 3];
            pos += 4;
            if (pos + len > file.Length) throw new FlacException("truncated metadata block");
            if (type == 0)
            {
                var b = file.Slice(pos, len);
                int minBs = BinaryPrimitives.ReadUInt16BigEndian(b);
                int maxBs = BinaryPrimitives.ReadUInt16BigEndian(b[2..]);
                ulong packed = BinaryPrimitives.ReadUInt64BigEndian(b[10..]);
                int rate = (int)(packed >> 44);
                int channels = (int)((packed >> 41) & 7) + 1;
                int bps = (int)((packed >> 36) & 31) + 1;
                ulong total = packed & 0xFFFFFFFFFUL;
                info = new FlacStreamInfo(minBs, maxBs, rate, channels, bps, total);
            }
            pos += len;
            if (last) break;
        }
        audioOffset = pos;
        return info ?? throw new FlacException("no STREAMINFO");
    }

    /// <summary>Splits the audio of a .flac file into frames, decoding each (which also checks both CRCs).</summary>
    public static List<FlacFrameSlice> SplitFrames(ReadOnlySpan<byte> file, out FlacStreamInfo info)
    {
        info = ReadMetadata(file, out int pos);
        var decoder = new FlacFrameDecoder(info.SampleRate, info.BitsPerSample);
        var frames = new List<FlacFrameSlice>();
        ulong next = 0;
        while (pos < file.Length)
        {
            int len = decoder.Decode(file[pos..], out var header);
            frames.Add(new FlacFrameSlice(pos, len, header, next));
            next += (ulong)header.BlockSize;
            pos += len;
        }
        return frames;
    }

    /// <summary>
    /// Rewrites a frame to blocking strategy 1 (variable block size) with the given first sample number, writing the
    /// sample rate and size explicitly into the header when it used the STREAMINFO codes, and recomputes both CRCs.
    /// The subframes are copied unchanged.
    /// </summary>
    public static byte[] ToVariableBlockSize(ReadOnlySpan<byte> frame, ulong firstSample, int streamSampleRate, int streamBitsPerSample)
    {
        var h = FlacFrameDecoder.ParseHeader(frame, streamSampleRate, streamBitsPerSample);
        var w = new List<byte>(frame.Length + 8);
        int blockCode = (frame[2] >> 4) & 0xF;
        int rateCode = frame[2] & 0xF;
        int chanCode = (frame[3] >> 4) & 0xF;
        int sizeCode = (frame[3] >> 1) & 0x7;

        if (sizeCode == 0)
        {
            sizeCode = streamBitsPerSample switch
            {
                8 => 1, 12 => 2, 16 => 4, 20 => 5, 24 => 6, 32 => 7,
                _ => throw new FlacException($"sample size {streamBitsPerSample} has no header code"),
            };
        }
        byte[] rateBytes = Array.Empty<byte>();
        if (rateCode == 0)
        {
            int r = streamSampleRate;
            if (r % 1000 == 0 && r / 1000 <= 255) { rateCode = 12; rateBytes = new[] { (byte)(r / 1000) }; }
            else if (r <= 65535) { rateCode = 13; rateBytes = new[] { (byte)(r >> 8), (byte)r }; }
            else if (r % 10 == 0 && r / 10 <= 65535) { rateCode = 14; rateBytes = new[] { (byte)(r / 10 >> 8), (byte)(r / 10) }; }
            else throw new FlacException($"sample rate {r} has no header code");
        }

        w.Add(0xFF);
        w.Add(0xF9);
        w.Add((byte)((blockCode << 4) | rateCode));
        w.Add((byte)((chanCode << 4) | (sizeCode << 1)));
        WriteCodedNumber(w, firstSample);

        // Block size bits, then the sample rate bits, as in the original header.
        int pos = 4;
        pos += CodedNumberLength(frame[4]);
        int blockExtra = blockCode == 6 ? 1 : blockCode == 7 ? 2 : 0;
        for (int i = 0; i < blockExtra; i++) w.Add(frame[pos + i]);
        pos += blockExtra;
        int origRateCode = frame[2] & 0xF;
        int rateExtra = origRateCode == 12 ? 1 : origRateCode is 13 or 14 ? 2 : 0;
        if (origRateCode != 0) for (int i = 0; i < rateExtra; i++) w.Add(frame[pos + i]);
        else w.AddRange(rateBytes);
        pos += rateExtra;
        if (pos + 1 != h.HeaderLength) throw new FlacException("header length mismatch while rewriting");

        var header = w.ToArray();
        var output = new byte[header.Length + 1 + frame.Length - h.HeaderLength];
        header.CopyTo(output, 0);
        output[header.Length] = FlacCrc.Crc8(header);
        // Subframes and padding (without the old CRC-16).
        int bodyLen = frame.Length - h.HeaderLength - 2;
        frame.Slice(h.HeaderLength, bodyLen).CopyTo(output.AsSpan(header.Length + 1));
        int crcPos = output.Length - 2;
        ushort crc = FlacCrc.Crc16(output.AsSpan(0, crcPos));
        output[crcPos] = (byte)(crc >> 8);
        output[crcPos + 1] = (byte)crc;
        return output;
    }

    private static int CodedNumberLength(byte first)
    {
        if ((first & 0x80) == 0) return 1;
        if ((first & 0xE0) == 0xC0) return 2;
        if ((first & 0xF0) == 0xE0) return 3;
        if ((first & 0xF8) == 0xF0) return 4;
        if ((first & 0xFC) == 0xF8) return 5;
        if ((first & 0xFE) == 0xFC) return 6;
        if (first == 0xFE) return 7;
        throw new FlacException("invalid coded number");
    }

    /// <summary>Writes FLAC's UTF-8-like coded number (up to 36 bits).</summary>
    public static void WriteCodedNumber(List<byte> w, ulong v)
    {
        if (v < 0x80) { w.Add((byte)v); return; }
        int extra = v < 0x800 ? 1 : v < 0x10000 ? 2 : v < 0x200000 ? 3 : v < 0x4000000 ? 4 : v < 0x80000000 ? 5 : 6;
        if (v >= 1UL << 36) throw new ArgumentOutOfRangeException(nameof(v));
        byte first = extra switch
        {
            1 => (byte)(0xC0 | (v >> 6)),
            2 => (byte)(0xE0 | (v >> 12)),
            3 => (byte)(0xF0 | (v >> 18)),
            4 => (byte)(0xF8 | (v >> 24)),
            5 => (byte)(0xFC | (v >> 30)),
            _ => 0xFE,
        };
        w.Add(first);
        for (int i = extra - 1; i >= 0; i--) w.Add((byte)(0x80 | ((v >> (6 * i)) & 0x3F)));
    }
}
