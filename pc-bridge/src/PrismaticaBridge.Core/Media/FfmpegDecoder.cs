using System.Buffers.Binary;
using System.Runtime.InteropServices;
using FFmpeg.AutoGen;
using PrismaticaBridge.Core.Library;
using static PrismaticaBridge.Core.Media.FfmpegLibrary;

namespace PrismaticaBridge.Core.Media;

/// <summary>Opens stored files with <see cref="FfmpegDecoder"/> (WAV in-house: <see cref="WavDecoder"/>).</summary>
public sealed class FfmpegDecoderFactory : IAudioFileDecoderFactory
{
    public static FfmpegDecoderFactory Instance { get; } = new();

    /// <summary>Whether FFmpeg's libraries are there and load.</summary>
    public static bool IsAvailable => FfmpegLibrary.IsAvailable;

    public IAudioFileDecoder Open(string path, long decoderOffset)
    {
        // A RIFF/WAVE file is decoded in-house first: the chunk walk survives the malformed LIST/data chunks FFmpeg
        // refuses. Anything it doesn't handle (ADPCM, other tags) falls through to FFmpeg.
        if (WavDecoder.LooksLikeWav(path))
        {
            try { return WavDecoder.Open(path, decoderOffset); }
            catch (InvalidDataException) { }
        }
        return FfmpegDecoder.Open(path, decoderOffset);
    }
}

/// <summary>
/// A stored file decoded by FFmpeg (libavformat + libavcodec) to interleaved float at its own rate and channels, for the
/// library's render streams (docs/pc-library-sync.md, package 2).
/// <para>
/// <b>Frame 0</b> is the first sample FFmpeg outputs from the start of the file, after the gapless information it honours:
/// Opus pre-skip (Ogg, and Matroska/WebM's CodecDelay), MP4 edit lists (AAC priming) and LAME/Xing delay and padding in
/// MP3. <see cref="DecoderOffset"/> then moves it onto ExoPlayer's frame 0: positive drops that many frames, negative
/// plays that many frames of silence first.
/// </para>
/// <para>
/// <b>Positions</b> come from counting samples from the start; after a seek, from the timestamps, mapped onto that count
/// through a reference frame (the second frame of the file, whose timestamp isn't moved by a start skip). Containers
/// whose timestamps are coarser than a sample (Matroska/WebM: milliseconds) are snapped to the codec's frame grid, which
/// is exact for constant frame sizes (YouTube's Opus: 20 ms). A seek goes to the nearest earlier keyframe a pre-roll
/// before the target (the codec's seek pre-roll plus 8192 frames, so MDCT overlap, Opus state and the MP3 bit reservoir
/// have settled), then decodes and discards up to the target.
/// </para>
/// <para><see cref="Frames"/> is measured at open by decoding the last seconds (the whole file when the container gives
/// no usable duration), so it is the exact count the decoder gives. A lossless file uses the container's own count
/// instead (STREAMINFO / the WAV header), which damage cannot move.</para>
/// <para>A damaged packet is not fatal: the decoder keeps going, the next good frame's timestamp places it, and the gap
/// is played as silence (<see cref="UnreadableFrames"/>), so the timeline still matches the phone's.</para>
/// Thread-safe (a lock), though meant for one owner at a time.
/// </summary>
public sealed class FfmpegDecoder : IAudioFileDecoder
{
    private const long Unknown = long.MinValue;
    private const int PrerollExtra = 8192;

    private readonly object _lock = new();
    private readonly Api _api;
    private readonly string _path;

    private IntPtr _fmt, _ctx, _pkt, _frame;
    private int _streamIndex;
    private long _tbNum, _tbDen;
    private int _seekPreroll;
    private bool _disposed;

    // Mapping timestamps to positions (measured at open).
    private long _refPts = Unknown;
    private long _refPos;
    private int _grid;
    private bool _coarse;

    // Decoding state: positions are FFmpeg's (before the offset).
    private float[] _buf = new float[8192];
    private byte[] _scratch = new byte[8192];
    private long _bufStart;
    private int _bufFrames;
    private long _decPos;     // where the next decoded frame starts, or Unknown (take it from its timestamp)
    private long _next;       // the next position Read returns
    private bool _inputDone, _decoderDone;
    private bool _fresh;      // opened and nothing decoded yet: the start's skip is still pending
    private long _total;
    private long? _lostFrom;  // where a damaged region started, until the next good frame places itself
    private long _unreadable;
    private bool _corrupt;
    private bool _tailCounted;

    public int SampleRate { get; private set; }
    public int Channels { get; private set; }
    public long DecoderOffset { get; }
    public long Frames => Math.Max(0, _total - DecoderOffset);

    /// <summary>The file's length in FFmpeg's frames (before the offset).</summary>
    public long DecodedFrames => _total;

    /// <summary>Frames a damaged package could not produce and that are played as silence (counted so far).</summary>
    public long UnreadableFrames => _unreadable;

    /// <summary>Whether decoding met damage at all (a gap it had to silence).</summary>
    public bool IsDamaged => _corrupt || _unreadable > 0;

    /// <summary>The share of the file played as silence (0 when it decodes cleanly).</summary>
    public double UnreadableFraction => _total > 0 && _total != long.MaxValue ? (double)_unreadable / _total : 0;

    /// <summary>More than 10% silence for damage: still played, but worth reporting.</summary>
    public bool SeverelyDamaged => UnreadableFraction > 0.10;

    /// <summary>The codec's name as FFmpeg's id (for logs), e.g. 86076 for Opus.</summary>
    public int CodecId { get; private set; }

    /// <summary>Whether the codec is lossless (FLAC, ALAC, PCM): its decode is the source's samples exactly.</summary>
    public bool IsLossless => IsLosslessCodec(CodecId);

    internal static bool IsLosslessCodec(int codecId) => codecId switch
    {
        (int)AVCodecID.AV_CODEC_ID_FLAC or (int)AVCodecID.AV_CODEC_ID_ALAC => true,
        (int)AVCodecID.AV_CODEC_ID_PCM_U8 or (int)AVCodecID.AV_CODEC_ID_PCM_S8 or
        (int)AVCodecID.AV_CODEC_ID_PCM_S16LE or (int)AVCodecID.AV_CODEC_ID_PCM_S16BE or
        (int)AVCodecID.AV_CODEC_ID_PCM_S24LE or (int)AVCodecID.AV_CODEC_ID_PCM_S24BE or
        (int)AVCodecID.AV_CODEC_ID_PCM_S32LE or (int)AVCodecID.AV_CODEC_ID_PCM_S32BE or
        (int)AVCodecID.AV_CODEC_ID_PCM_F32LE or (int)AVCodecID.AV_CODEC_ID_PCM_F32BE or
        (int)AVCodecID.AV_CODEC_ID_PCM_F64LE or (int)AVCodecID.AV_CODEC_ID_PCM_F64BE => true,
        _ => false,
    };

    private FfmpegDecoder(string path, long decoderOffset)
    {
        _api = Get();
        _path = path;
        DecoderOffset = decoderOffset;
    }

    /// <summary>Opens <paramref name="path"/>; throws <see cref="InvalidDataException"/> when FFmpeg can't decode it.</summary>
    public static FfmpegDecoder Open(string path, long decoderOffset = 0)
    {
        if (!File.Exists(path)) throw new FileNotFoundException("no such file", path);
        var d = new FfmpegDecoder(path, decoderOffset);
        try
        {
            d.Init();
            return d;
        }
        catch
        {
            d.Dispose();
            throw;
        }
    }

    private void Init()
    {
        OpenContext();
        Calibrate();
        MeasureTotal();
        Restart();
        _next = DecoderOffset;
    }

    // ---------------------------------------------------------------- Public API

    public void Seek(long frame)
    {
        lock (_lock)
        {
            ObjectDisposedException.ThrowIf(_disposed, this);
            SeekTo(Math.Max(0, frame) + DecoderOffset);
        }
    }

    public int Read(Span<float> destination, int frames)
    {
        lock (_lock)
        {
            ObjectDisposedException.ThrowIf(_disposed, this);
            if (frames <= 0) return 0;
            if (destination.Length < frames * Channels) throw new ArgumentException("destination too small", nameof(destination));
            int done = 0;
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
                if (!(_bufFrames > 0 && _bufStart <= _next && _next < _bufStart + _bufFrames))
                {
                    if (_bufFrames > 0 && _bufStart > _next)
                    {
                        // A hole before the decoded audio (a container's gap): silence up to it.
                        int z = (int)Math.Min(left, _bufStart - _next);
                        destination.Slice(done * Channels, z * Channels).Clear();
                        done += z;
                        _next += z;
                        continue;
                    }
                    if (!DecodeNext())
                    {
                        // The decoder stopped before the container's count (a damaged tail): pad the rest with silence
                        // so the timeline still matches the phone's.
                        long z = Math.Min(frames - done, _total - _next);
                        if (z > 0)
                        {
                            destination.Slice(done * Channels, (int)z * Channels).Clear();
                            if (!_tailCounted) { _unreadable += z; _corrupt = true; _tailCounted = true; }
                            done += (int)z;
                            _next += z;
                        }
                        break;
                    }
                    continue;
                }
                int from = (int)(_next - _bufStart);
                int n = (int)Math.Min(left, _bufFrames - from);
                _buf.AsSpan(from * Channels, n * Channels).CopyTo(destination.Slice(done * Channels));
                done += n;
                _next += n;
            }
            return done;
        }
    }

    public void Dispose()
    {
        lock (_lock)
        {
            if (_disposed) return;
            _disposed = true;
            CloseContext();
        }
        GC.SuppressFinalize(this);
    }

    ~FfmpegDecoder()
    {
        CloseContext();
    }

    // ---------------------------------------------------------------- Opening

    private void OpenContext()
    {
        IntPtr fmt = IntPtr.Zero;
        int r = _api.OpenInput(ref fmt, _path, IntPtr.Zero, IntPtr.Zero);
        if (r < 0) throw new InvalidDataException($"FFmpeg can't open {Path.GetFileName(_path)}: {_api.Error(r)}");
        _fmt = fmt;
        r = _api.FindStreamInfo(_fmt, IntPtr.Zero);
        if (r < 0) throw new InvalidDataException($"FFmpeg can't read {Path.GetFileName(_path)}: {_api.Error(r)}");
        _streamIndex = SelectAudioStream();
        if (_streamIndex < 0) throw new InvalidDataException($"{Path.GetFileName(_path)} has no audio stream");

        IntPtr stream = Marshal.ReadIntPtr(Marshal.ReadIntPtr(_fmt, Off.FmtStreams), _streamIndex * IntPtr.Size);
        IntPtr par = Marshal.ReadIntPtr(stream, Off.StCodecpar);
        _tbNum = Marshal.ReadInt32(stream, Off.StTimeBase);
        _tbDen = Marshal.ReadInt32(stream, Off.StTimeBase + 4);
        if (_tbNum <= 0 || _tbDen <= 0) throw new InvalidDataException("the audio stream has no time base");
        CodecId = Marshal.ReadInt32(par, Off.ParCodecId);
        _seekPreroll = Math.Max(0, Marshal.ReadInt32(par, Off.ParSeekPreroll));
        if (SampleRate == 0)
        {
            SampleRate = Marshal.ReadInt32(par, Off.ParSampleRate);
            Channels = Marshal.ReadInt32(par, Off.ParChLayout + Off.LayoutNbChannels);
        }

        IntPtr codec = _api.FindDecoder(CodecId);
        if (codec == IntPtr.Zero) throw new InvalidDataException($"FFmpeg has no decoder for codec {CodecId}");
        _ctx = _api.AllocContext(codec);
        if (_ctx == IntPtr.Zero) throw new OutOfMemoryException("avcodec_alloc_context3");
        r = _api.ParametersToContext(_ctx, par);
        if (r < 0) throw new InvalidDataException($"FFmpeg: {_api.Error(r)}");
        Marshal.WriteInt32(_ctx, Off.CtxPktTimebase, (int)_tbNum);
        Marshal.WriteInt32(_ctx, Off.CtxPktTimebase + 4, (int)_tbDen);
        r = _api.Open2(_ctx, codec, IntPtr.Zero);
        if (r < 0) throw new InvalidDataException($"FFmpeg can't open the decoder: {_api.Error(r)}");
        // Never refuse a file over a damaged region: the decode path below turns a bad packet into silence.
        Marshal.WriteInt32(_ctx, Off.CtxErrRecognition, 0);

        _pkt = _api.PacketAlloc();
        _frame = _api.FrameAlloc();
        if (_pkt == IntPtr.Zero || _frame == IntPtr.Zero) throw new OutOfMemoryException("av_packet_alloc/av_frame_alloc");
        _decPos = 0;
        _bufFrames = 0;
        _inputDone = _decoderDone = false;
        _fresh = true;
        _lostFrom = null;
    }

    private void CloseContext()
    {
        if (_frame != IntPtr.Zero) _api.FrameFree(ref _frame);
        if (_pkt != IntPtr.Zero) _api.PacketFree(ref _pkt);
        if (_ctx != IntPtr.Zero) _api.FreeContext(ref _ctx);
        if (_fmt != IntPtr.Zero) _api.CloseInput(ref _fmt);
        _frame = _pkt = _ctx = _fmt = IntPtr.Zero;
    }

    /// <summary>Picks the audio stream, never an attached picture (a cover carried as its own stream).</summary>
    private int SelectAudioStream()
    {
        int count = Marshal.ReadInt32(_fmt, Off.FmtNbStreams);
        IntPtr streams = Marshal.ReadIntPtr(_fmt, Off.FmtStreams);
        bool Usable(int index)
        {
            if (index < 0 || index >= count || streams == IntPtr.Zero) return false;
            IntPtr stream = Marshal.ReadIntPtr(streams, index * IntPtr.Size);
            IntPtr par = Marshal.ReadIntPtr(stream, Off.StCodecpar);
            if (Marshal.ReadInt32(par, Off.ParCodecType) != AVMEDIA_TYPE_AUDIO) return false;
            int disposition = Marshal.ReadInt32(stream, Off.StDisposition);
            return (disposition & AV_DISPOSITION_ATTACHED_PIC) == 0;
        }

        int best = _api.FindBestStream(_fmt, AVMEDIA_TYPE_AUDIO, -1, -1, IntPtr.Zero, 0);
        if (Usable(best)) return best;
        for (int i = 0; i < count; i++)
            if (Usable(i)) return i;
        return -1;
    }

    /// <summary>Back to the start of the file: opened again, so the start's skip applies exactly as the first time.</summary>
    private void Restart()
    {
        CloseContext();
        OpenContext();
    }

    /// <summary>Decodes the first frames to tie timestamps to positions and learn the rate, channels and frame grid.</summary>
    private void Calibrate()
    {
        _total = long.MaxValue;
        long firstPts = Unknown;
        int seen = 0;
        while (seen < 2 && DecodeNext(out long pts))
        {
            if (seen == 0) firstPts = pts;
            if (pts != Unknown)
            {
                _refPts = pts;
                _refPos = _bufStart;
                _grid = _bufFrames;
            }
            seen++;
        }
        if (seen == 0) throw new InvalidDataException($"FFmpeg decodes no audio from {Path.GetFileName(_path)}");
        if (_refPts == Unknown && firstPts != Unknown) { _refPts = firstPts; _refPos = 0; }
        if (SampleRate <= 0 || Channels <= 0) throw new InvalidDataException("no sample rate or channels");
        _coarse = (double)_tbDen / _tbNum < SampleRate;
        if (!_coarse) _grid = 0;
    }

    /// <summary>The exact length: decoded from a few seconds before the container's end (or all of it).</summary>
    private void MeasureTotal()
    {
        _total = long.MaxValue;
        IntPtr stream = Marshal.ReadIntPtr(Marshal.ReadIntPtr(_fmt, Off.FmtStreams), _streamIndex * IntPtr.Size);
        long dur = Marshal.ReadInt64(stream, Off.StDuration);
        double seconds = dur != AV_NOPTS_VALUE && dur > 0 ? (double)dur * _tbNum / _tbDen : 0;
        if (seconds <= 0)
        {
            long fd = Marshal.ReadInt64(_fmt, Off.FmtDuration);
            if (fd != AV_NOPTS_VALUE && fd > 0) seconds = fd / 1_000_000.0;
        }
        long estimate = IsLossless && dur != AV_NOPTS_VALUE && dur > 0
            ? (long)Math.Round((decimal)dur * _tbNum * SampleRate / _tbDen, MidpointRounding.AwayFromZero)
            : (long)(seconds * SampleRate);
        // For a lossless file the container's count (STREAMINFO, or the WAV/FIFF header's data size) is the truth:
        // damage in the middle must not move the end, so decode it exactly rather than measuring from the tail.
        if (IsLossless && estimate > 0) { _total = estimate; return; }
        long from = estimate - 4L * SampleRate;
        if (_refPts != Unknown && from > _refPos + Preroll() * 2)
        {
            long end = DecodeToEndFrom(from);
            if (end > from) { _total = end; return; }
        }
        Restart();
        long last = 0;
        while (DecodeNext()) last = _bufStart + _bufFrames;
        _total = last;
    }

    private long DecodeToEndFrom(long pos)
    {
        if (!SeekContainer(pos - Preroll())) return -1;
        long last = -1;
        try
        {
            while (DecodeNext()) last = _bufStart + _bufFrames;
        }
        catch (InvalidDataException) { return -1; }
        return last;
    }

    private int Preroll() => _seekPreroll + PrerollExtra;

    // ---------------------------------------------------------------- Seeking

    private void SeekTo(long target)
    {
        _next = target;
        // Already there, or a little ahead: decode on.
        if (_bufFrames > 0 && _bufStart <= target && target < _bufStart + _bufFrames) return;
        long decodedUpTo = _bufFrames > 0 ? _bufStart + _bufFrames : (_decPos != Unknown ? _decPos : long.MaxValue);
        if (_bufFrames > 0 && target >= decodedUpTo && target - decodedUpTo < SampleRate) return;

        if (_refPts == Unknown || target < _refPos + 2L * Preroll())
        {
            Restart();
            return;
        }
        int preroll = Preroll();
        for (int attempt = 0; attempt < 4; attempt++, preroll *= 2)
        {
            if (!SeekContainer(target - preroll)) break;
            bool got;
            try { got = DecodeNext(); }
            catch (InvalidDataException) { break; }
            if (got && _bufStart <= target) return;
            if (!got) break;
        }
        // The container's index can't land before it: from the start (slow but exact).
        Restart();
    }

    /// <summary>Moves the demuxer to the last keyframe at or before position <paramref name="pos"/>, decoder flushed.</summary>
    private bool SeekContainer(long pos)
    {
        // FFmpeg applies the start's skip (Matroska's CodecDelay, MP3's LAME delay) to the first packet it reads,
        // wherever that is: decode one frame from the start first, so a seek right after opening isn't skipped too.
        if (_fresh && !DecodeNext()) return false;
        long ts = PosToPts(pos);
        int r = _api.SeekFrame(_fmt, _streamIndex, ts, AVSEEK_FLAG_BACKWARD);
        if (r < 0) return false;
        _api.FlushBuffers(_ctx);
        _bufFrames = 0;
        _decPos = Unknown;
        _lostFrom = null;
        _inputDone = _decoderDone = false;
        return true;
    }

    private long PosToPts(long pos)
    {
        // pts = ref + (pos − refPos) / rate / timebase, rounded down.
        decimal d = (decimal)(pos - _refPos) * _tbDen / ((decimal)_tbNum * SampleRate);
        return _refPts + (long)Math.Floor(d);
    }

    private long PtsToPos(long pts)
    {
        decimal d = (decimal)(pts - _refPts) * _tbNum * SampleRate / _tbDen;
        if (_coarse && _grid > 0) return _refPos + (long)Math.Round(d / _grid, MidpointRounding.AwayFromZero) * _grid;
        return _refPos + (long)Math.Round(d, MidpointRounding.AwayFromZero);
    }

    // ---------------------------------------------------------------- Decoding

    private bool DecodeNext() => DecodeNext(out _);

    /// <summary>Decodes the next frame into <see cref="_buf"/>; false at the end.</summary>
    private bool DecodeNext(out long pts)
    {
        pts = Unknown;
        if (_decoderDone) { _bufFrames = 0; return false; }
        while (true)
        {
            int r = _api.ReceiveFrame(_ctx, _frame);
            if (r == 0)
            {
                try
                {
                    int n = Marshal.ReadInt32(_frame, Off.FrameNbSamples);
                    if (n <= 0) continue;
                    pts = Marshal.ReadInt64(_frame, Off.FrameBestEffort);
                    if (pts == AV_NOPTS_VALUE) pts = Marshal.ReadInt64(_frame, Off.FramePts);
                    if (pts == AV_NOPTS_VALUE) pts = Unknown;
                    long pos;
                    if (_decPos != Unknown) { pos = _decPos; _lostFrom = null; }
                    else if (pts != Unknown && _refPts != Unknown)
                    {
                        pos = PtsToPos(pts);
                        if (_lostFrom is long lost)
                        {
                            if (pos > lost) _unreadable += pos - lost;
                            _lostFrom = null;
                        }
                    }
                    else throw new InvalidDataException("a frame without a timestamp after a seek");
                    Convert(n);
                    _bufStart = pos;
                    _bufFrames = n;
                    _fresh = false;
                    _decPos = pos + n;
                    return true;
                }
                finally { _api.FrameUnref(_frame); }
            }
            if (r == AVERROR_EOF)
            {
                _decoderDone = true;
                _bufFrames = 0;
                return false;
            }
            if (r == AVERROR_INVALIDDATA)
            {
                // A damaged packet: skip it, keep the timeline (the next good frame's timestamp places it), and
                // silence the gap in Read. At EOF there is nothing left to resynchronise on.
                MarkLoss();
                if (_inputDone) { _decoderDone = true; _bufFrames = 0; return false; }
                FeedPacket();
                continue;
            }
            if (r != AVERROR_EAGAIN) throw new InvalidDataException($"FFmpeg decode: {_api.Error(r)}");
            FeedPacket();
        }
    }

    /// <summary>A packet/frame was undecodable: remember where it started and let the next good frame place itself.</summary>
    private void MarkLoss()
    {
        _corrupt = true;
        if (_lostFrom is null && _decPos != Unknown) _lostFrom = _decPos;
        _decPos = Unknown;
    }

    private void FeedPacket()
    {
        if (_inputDone)
        {
            // Draining already sent, yet the decoder still wants input: nothing more will come.
            _api.SendPacket(_ctx, IntPtr.Zero);
            return;
        }
        while (true)
        {
            int r = _api.ReadFrame(_fmt, _pkt);
            if (r < 0)
            {
                _inputDone = true;
                _api.SendPacket(_ctx, IntPtr.Zero);
                return;
            }
            try
            {
                if (Marshal.ReadInt32(_pkt, Off.PktStreamIndex) != _streamIndex) continue;
                int s = _api.SendPacket(_ctx, _pkt);
                // A damaged packet is dropped (as players do); anything else is fatal.
                if (s < 0 && s != AVERROR_EAGAIN && s != AVERROR_INVALIDDATA) throw new InvalidDataException($"FFmpeg decode: {_api.Error(s)}");
                if (s == AVERROR_INVALIDDATA) MarkLoss();
                return;
            }
            finally { _api.PacketUnref(_pkt); }
        }
    }

    private static readonly int AVERROR_INVALIDDATA = -(('I') | ('N' << 8) | ('D' << 16) | ('A' << 24));

    /// <summary>The frame's samples (any of FFmpeg's sample formats) to interleaved float in <see cref="_buf"/>.</summary>
    private void Convert(int n)
    {
        int format = Marshal.ReadInt32(_frame, Off.FrameFormat);
        int frameChannels = Marshal.ReadInt32(_frame, Off.FrameChLayout + Off.LayoutNbChannels);
        if (frameChannels <= 0) frameChannels = Channels;
        IntPtr ext = Marshal.ReadIntPtr(_frame, Off.FrameExtendedData);
        bool planar = format >= 5 && format != 10;
        int baseFormat = format switch { 5 => 0, 6 => 1, 7 => 2, 8 => 3, 9 => 4, 11 => 10, _ => format };
        int bytes = baseFormat switch { 0 => 1, 1 => 2, 2 => 4, 3 => 4, 4 => 8, 10 => 8, _ => throw new InvalidDataException($"sample format {format}") };

        int need = n * Channels;
        if (_buf.Length < need) _buf = new float[Math.Max(need, _buf.Length * 2)];
        int planeCount = planar ? frameChannels : 1;
        int planeSamples = planar ? n : n * frameChannels;
        int planeBytes = planeSamples * bytes;
        if (_scratch.Length < planeBytes) _scratch = new byte[Math.Max(planeBytes, _scratch.Length * 2)];

        for (int p = 0; p < planeCount; p++)
        {
            IntPtr data = Marshal.ReadIntPtr(ext, p * IntPtr.Size);
            Marshal.Copy(data, _scratch, 0, planeBytes);
            var src = _scratch.AsSpan(0, planeBytes);
            for (int i = 0; i < planeSamples; i++)
            {
                int ch = planar ? p : i % frameChannels;
                int frame = planar ? i : i / frameChannels;
                float v = baseFormat switch
                {
                    0 => (src[i] - 128) / 128f,
                    1 => BinaryPrimitives.ReadInt16LittleEndian(src.Slice(i * 2)) / 32768f,
                    2 => (float)(BinaryPrimitives.ReadInt32LittleEndian(src.Slice(i * 4)) / 2147483648.0),
                    3 => BinaryPrimitives.ReadSingleLittleEndian(src.Slice(i * 4)),
                    4 => (float)BinaryPrimitives.ReadDoubleLittleEndian(src.Slice(i * 8)),
                    _ => (float)(BinaryPrimitives.ReadInt64LittleEndian(src.Slice(i * 8)) / 9223372036854775808.0),
                };
                if (ch < Channels) _buf[frame * Channels + ch] = v;
                // A mono frame in a stereo file (HE-AAC parametric stereo switching): the same on both.
                if (frameChannels == 1 && Channels > 1)
                    for (int c = 1; c < Channels; c++) _buf[frame * Channels + c] = v;
            }
        }
    }
}
