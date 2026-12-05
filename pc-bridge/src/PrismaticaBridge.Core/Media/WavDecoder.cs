using System.Buffers.Binary;
using PrismaticaBridge.Core.Library;

namespace PrismaticaBridge.Core.Media;

/// <summary>
/// A RIFF/WAVE file decoded in-house to interleaved float32, for the files FFmpeg refuses: a valid PCM WAV whose
/// LIST (or other) chunk is malformed or truncated. The chunk walk is defensive — a chunk whose size overruns the file
/// is clamped to its end, an unknown chunk is skipped by its declared size, and if a chunk before <c>data</c> lies
/// about its size the walk resynchronises on the next real chunk header. Integer PCM 8/16/24/32-bit, IEEE float
/// 32/64-bit and WAVE_FORMAT_EXTENSIBLE (its sub-format GUID) are supported; anything else falls through to FFmpeg
/// (<see cref="FfmpegDecoderFactory"/>).
/// <para>
/// There is no priming to honour: frame 0 is the data chunk's first sample. <see cref="DecoderOffset"/> behaves as in
/// <see cref="FfmpegDecoder"/> (positive drops frames, negative pads silence), though a WAV's measured offset is 0.
/// </para>
/// </summary>
public sealed class WavDecoder : IAudioFileDecoder
{
    private readonly string _path;
    private readonly FileStream _file;
    private readonly long _length;

    private long _dataOffset;
    private long _dataBytes;
    private int _bytesPerSample;
    private bool _float;
    private int _blockAlign;
    private long _total;
    private long _next;
    private bool _disposed;

    public int SampleRate { get; private set; }
    public int Channels { get; private set; }
    public long DecoderOffset { get; }
    public long Frames => Math.Max(0, _total - DecoderOffset);

    /// <summary>Always true: the samples are the source's, bit for bit.</summary>
    public bool IsLossless => true;

    /// <summary>The file's length in frames (before the offset).</summary>
    public long DecodedFrames => _total;

    private WavDecoder(string path, long decoderOffset)
    {
        _path = path;
        DecoderOffset = decoderOffset;
        _file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite, 1, FileOptions.RandomAccess);
        _length = _file.Length;
        try
        {
            Parse();
        }
        catch
        {
            _file.Dispose();
            throw;
        }
        _next = DecoderOffset;
    }

    /// <summary>Whether <paramref name="path"/> starts with a RIFF/WAVE header (whatever its chunks look like).</summary>
    public static bool LooksLikeWav(string path)
    {
        try
        {
            if (!File.Exists(path)) return false;
            using var f = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite, 12, FileOptions.RandomAccess);
            Span<byte> h = stackalloc byte[12];
            int got = ReadFully(f, h);
            return got == 12 && IsId(h, 0, "RIFF") && IsId(h, 8, "WAVE");
        }
        catch (IOException) { return false; }
        catch (UnauthorizedAccessException) { return false; }
    }

    /// <summary>Opens <paramref name="path"/>; throws <see cref="InvalidDataException"/> when it isn't a supported WAV.</summary>
    public static WavDecoder Open(string path, long decoderOffset = 0)
    {
        if (!File.Exists(path)) throw new FileNotFoundException("no such file", path);
        return new WavDecoder(path, decoderOffset);
    }

    // ---------------------------------------------------------------- Public API

    public void Seek(long frame)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        _next = Math.Max(0, frame) + DecoderOffset;
    }

    public int Read(Span<float> destination, int frames)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (frames <= 0) return 0;
        if (destination.Length < frames * Channels) throw new ArgumentException("destination too small", nameof(destination));

        int done = 0;
        byte[] scratch = new byte[Math.Max(_blockAlign, 65536 / _blockAlign * _blockAlign)];
        while (done < frames)
        {
            long left = Math.Min(frames - done, _total - _next);
            if (left <= 0) break;
            if (_next < 0)
            {
                int z = (int)Math.Min(left, -_next);
                destination.Slice(done * Channels, z * Channels).Clear();
                done += z;
                _next += z;
                continue;
            }

            int n = (int)Math.Min(left, scratch.Length / _blockAlign);
            int want = n * _blockAlign;
            int got = ReadAt(_dataOffset + _next * _blockAlign, scratch.AsSpan(0, want));
            n = got / _blockAlign;
            if (n <= 0) break;

            Convert(scratch.AsSpan(0, n * _blockAlign), n, destination.Slice(done * Channels));
            done += n;
            _next += n;
        }
        return done;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _file.Dispose();
        GC.SuppressFinalize(this);
    }

    // ---------------------------------------------------------------- Parsing

    private void Parse()
    {
        Span<byte> head = stackalloc byte[12];
        if (ReadAt(0, head) < 12 || !IsId(head, 0, "RIFF") || !IsId(head, 8, "WAVE"))
            throw new InvalidDataException($"not a RIFF/WAVE file: {Path.GetFileName(_path)}");

        bool haveFmt = false;
        Span<byte> ch = stackalloc byte[8];
        long at = 12;
        while (at + 8 <= _length)
        {
            if (ReadAt(at, ch) < 8) break;
            string id = Ascii(ch[..4]);
            uint declared = BinaryPrimitives.ReadUInt32LittleEndian(ch[4..]);
            long body = at + 8;
            long available = _length - body;
            long actual = Math.Min((long)declared, Math.Max(0, available));
            bool overrun = (long)declared > available;

            if (id == "fmt ")
            {
                if (actual >= 16) { ParseFmt(body, actual); haveFmt = true; }
            }
            else if (id == "data")
            {
                if (!haveFmt) throw new InvalidDataException($"WAV data comes before its fmt chunk: {Path.GetFileName(_path)}");
                _dataOffset = body;
                _dataBytes = actual;
                break;
            }

            if (overrun && _dataOffset == 0)
            {
                // A lying or truncated chunk before the audio: resync on the next plausible header instead of
                // skipping past the end of the file.
                long next = ScanChunk(body + 1);
                if (next < 0) break;
                at = next;
                continue;
            }

            long nextAt = body + actual + (actual & 1);
            if (nextAt <= at) nextAt = at + 8;
            at = nextAt;
        }

        if (_dataOffset == 0 || !haveFmt) throw new InvalidDataException($"WAV has no fmt/data chunk: {Path.GetFileName(_path)}");
        if (SampleRate <= 0 || Channels <= 0) throw new InvalidDataException("WAV has no rate or channels");
        if (_blockAlign <= 0) _blockAlign = Channels * _bytesPerSample;
        if (_blockAlign <= 0) throw new InvalidDataException("WAV has no block alignment");
        _total = _dataBytes / _blockAlign;
    }

    private void ParseFmt(long body, long length)
    {
        Span<byte> fmt = stackalloc byte[(int)Math.Min(length, 40)];
        int got = ReadAt(body, fmt);
        if (got < 16) throw new InvalidDataException("WAV fmt chunk is too short");

        int tag = BinaryPrimitives.ReadUInt16LittleEndian(fmt);
        Channels = BinaryPrimitives.ReadUInt16LittleEndian(fmt[2..]);
        SampleRate = (int)Math.Min(int.MaxValue, BinaryPrimitives.ReadUInt32LittleEndian(fmt[4..]));
        _blockAlign = BinaryPrimitives.ReadUInt16LittleEndian(fmt[12..]);
        int bits = BinaryPrimitives.ReadUInt16LittleEndian(fmt[14..]);

        if (tag == 0xFFFE) // WAVE_FORMAT_EXTENSIBLE
        {
            if (got < 40) throw new InvalidDataException("WAVE_FORMAT_EXTENSIBLE fmt chunk is too short");
            var guid = fmt.Slice(24, 16);
            if (!(guid[2] == 0 && guid[3] == 0 && guid[4] == 0 && guid[5] == 0 && guid[6] == 0x10 && guid[7] == 0 &&
                  guid[8] == 0x80 && guid[9] == 0x00 && guid[10] == 0x00 && guid[11] == 0xAA &&
                  guid[12] == 0x00 && guid[13] == 0x38 && guid[14] == 0x9B && guid[15] == 0x71))
                throw new InvalidDataException("WAV has an unknown extensible sub-format");
            tag = BinaryPrimitives.ReadUInt16LittleEndian(guid);
        }

        _float = tag switch
        {
            1 => false,  // WAVE_FORMAT_PCM
            3 => true,   // WAVE_FORMAT_IEEE_FLOAT
            _ => throw new InvalidDataException($"WAV format {tag} isn't handled here"),
        };

        int supported = _float ? (bits == 32 || bits == 64 ? bits : 0) : (bits is 8 or 16 or 24 or 32 ? bits : 0);
        if (supported == 0) throw new InvalidDataException($"WAV {bits}-bit {(_float ? "float" : "PCM")} isn't handled here");
        _bytesPerSample = bits / 8;
        if (_blockAlign <= 0) _blockAlign = Channels * _bytesPerSample;
    }

    /// <summary>The offset of the next <c>data</c> or <c>fmt </c> header at or after <paramref name="from"/>, or -1.</summary>
    private long ScanChunk(long from)
    {
        Span<byte> h = stackalloc byte[8];
        for (long at = Math.Max(12, from); at + 8 <= _length; at++)
        {
            if (ReadAt(at, h) < 8) return -1;
            bool data = IsId(h, 0, "data");
            if (!data && !IsId(h, 0, "fmt ")) continue;
            long body = at + 8;
            uint size = BinaryPrimitives.ReadUInt32LittleEndian(h[4..]);
            // Only a plausible header: the payload must fit the file (a truncated final chunk's size may not).
            if (body > _length) continue;
            if ((long)size > _length - body) continue;
            return at;
        }
        return -1;
    }

    // ---------------------------------------------------------------- Samples

    private void Convert(ReadOnlySpan<byte> src, int frames, Span<float> dest)
    {
        int bytes = _bytesPerSample;
        for (int f = 0; f < frames; f++)
        {
            for (int c = 0; c < Channels; c++)
            {
                var s = src.Slice((f * Channels + c) * bytes, bytes);
                dest[f * Channels + c] = _float
                    ? (bytes == 4 ? BinaryPrimitives.ReadSingleLittleEndian(s) : (float)BinaryPrimitives.ReadDoubleLittleEndian(s))
                    : bytes switch
                    {
                        1 => (s[0] - 128) / 128f,
                        2 => BinaryPrimitives.ReadInt16LittleEndian(s) / 32768f,
                        3 => ReadInt24(s) / 8388608f,
                        _ => (float)(BinaryPrimitives.ReadInt32LittleEndian(s) / 2147483648.0),
                    };
            }
        }
    }

    private static int ReadInt24(ReadOnlySpan<byte> s)
    {
        int v = s[0] | (s[1] << 8) | (s[2] << 16);
        return (v & 0x800000) != 0 ? v - 0x1000000 : v;
    }

    // ---------------------------------------------------------------- Reading

    private int ReadAt(long position, Span<byte> destination)
    {
        if (position < 0 || position >= _length) return 0;
        _file.Position = position;
        return ReadFully(_file, destination);
    }

    private static int ReadFully(Stream stream, Span<byte> destination)
    {
        int got = 0;
        while (got < destination.Length)
        {
            int n = stream.Read(destination[got..]);
            if (n <= 0) break;
            got += n;
        }
        return got;
    }

    private static bool IsId(ReadOnlySpan<byte> b, int at, string id) =>
        b[at] == id[0] && b[at + 1] == id[1] && b[at + 2] == id[2] && b[at + 3] == id[3];

    private static string Ascii(ReadOnlySpan<byte> b) =>
        new(new[] { (char)b[0], (char)b[1], (char)b[2], (char)b[3] });
}
