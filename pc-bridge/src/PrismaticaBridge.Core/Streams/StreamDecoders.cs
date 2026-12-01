using Concentus;
using PrismaticaBridge.Core.Flac;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Streams;

/// <summary>Receives decoded audio: interleaved floats starting at <paramref name="firstFrame"/> of the stream.</summary>
internal delegate void AudioSink(long firstFrame, ReadOnlySpan<float> interleaved);

/// <summary>
/// Turns one stream's STREAM_AUDIO messages into audio for its <see cref="StreamBuffer"/>: one instance per stream,
/// called on the connection's reader thread. Throws <see cref="ProtocolException"/> (or <see cref="FlacException"/>)
/// for a broken stream, which closes the connection.
/// </summary>
internal interface IStreamDecoder : IDisposable
{
    /// <summary>Decodes the message's audio and appends it to <paramref name="buffer"/>.</summary>
    void Decode(StreamAudioMessage m, StreamBuffer buffer);

    /// <summary>STREAM_DRAIN arrived: no more audio follows; drop anything held back.</summary>
    void Drain();
}

/// <summary>FLAC streams: exactly one FLAC frame per message (docs/pc-bridge.md, "Streams").</summary>
internal sealed class FlacStreamDecoder : IStreamDecoder
{
    private readonly FlacFrameDecoder _decoder = new();
    private readonly Action<string> _warn;
    private float[] _scratch = Array.Empty<float>();
    private bool _warnedSampleNumber;

    public FlacStreamDecoder(Action<string> warn) => _warn = warn;

    public void Decode(StreamAudioMessage m, StreamBuffer buffer)
    {
        int length = _decoder.Decode(m.Frame.Span, out var header);
        if (length != m.Frame.Length)
            throw new ProtocolException($"stream {m.StreamId}: payload holds {m.Frame.Length} bytes but the FLAC frame is {length}");
        if (header.Channels != buffer.Channels || header.SampleRate != buffer.SampleRate || header.BitsPerSample != buffer.BitsPerSample)
            throw new ProtocolException($"stream {m.StreamId}: frame is {header.BitsPerSample}-bit {header.SampleRate} Hz {header.Channels} ch, " +
                                        $"stream was opened as {buffer.BitsPerSample}-bit {buffer.SampleRate} Hz {buffer.Channels} ch");
        if (header.BlockSize != m.FrameCount)
            throw new ProtocolException($"stream {m.StreamId}: message says {m.FrameCount} frames, FLAC frame has {header.BlockSize}");
        if (header.VariableBlockSize && header.CodedNumber != m.FirstFrame && !_warnedSampleNumber)
        {
            _warnedSampleNumber = true;
            _warn($"stream {m.StreamId}: FLAC sample number {header.CodedNumber} differs from first frame {m.FirstFrame} (using the latter)");
        }
        var samples = _decoder.Samples;
        if (_scratch.Length < samples.Length) _scratch = new float[samples.Length];
        var floats = _scratch.AsSpan(0, samples.Length);
        FlacFrameDecoder.ToFloat(samples, header.BitsPerSample, floats);
        if (m.FirstFrame > long.MaxValue) throw new ProtocolException("first frame out of range");
        buffer.Append((long)m.FirstFrame, floats);
    }

    public void Drain() { }

    public void Dispose() { }
}

/// <summary>
/// Opus streams (docs/pc-bridge.md, "Opus streams (low bitrate)"): every packet decoded in order by one decoder, the
/// first pre-skip decoded frames dropped, and never more appended than the messages' frame counts allow so far
/// (first frame + frame count); decoded frames beyond that wait for the next message and are dropped on DRAIN (the last
/// packet's padding).
/// </summary>
internal sealed class OpusStreamDecoder : IStreamDecoder
{
    public const int SampleRate = 48000;
    /// <summary>The longest Opus packet: 120 ms at 48 kHz.</summary>
    private const int MaxPacketFrames = 5760;
    /// <summary>
    /// Most decoded frames that may wait for a later message's frame count. A packet's padding is under 20 ms; a phone
    /// whose counts lag a second behind what it sent is broken.
    /// </summary>
    private const int MaxHeldFrames = SampleRate;

    static OpusStreamDecoder()
    {
        // The managed decoder only: the same result on every PC, whatever opus.dll happens to be on the path.
        OpusCodecFactory.AttemptToUseNativeLibrary = false;
    }

    private readonly object _lock = new();
    private readonly uint _streamId;
    private readonly int _channels;
    private readonly IOpusDecoder _decoder;
    private readonly float[] _pcm;
    private long _preSkipLeft;
    private long _allowed;  // sum of the frame counts so far: the next message's first frame
    private long _appended; // frames handed to the buffer
    private float[] _held = Array.Empty<float>();
    private int _heldFrames;
    private bool _drained, _disposed;

    public OpusStreamDecoder(uint streamId, int channels, uint preSkip)
    {
        if (channels is < 1 or > 2) throw new ArgumentOutOfRangeException(nameof(channels));
        _streamId = streamId;
        _channels = channels;
        _preSkipLeft = preSkip;
        _decoder = OpusCodecFactory.CreateDecoder(SampleRate, channels);
        _pcm = new float[MaxPacketFrames * channels];
    }

    public void Decode(StreamAudioMessage m, StreamBuffer buffer) => Decode(m, buffer.Append);

    /// <summary>As <see cref="Decode(StreamAudioMessage, StreamBuffer)"/>, handing the audio to <paramref name="sink"/>.</summary>
    public void Decode(StreamAudioMessage m, AudioSink sink)
    {
        lock (_lock)
        {
            if (_disposed) return;
            if (_drained) throw new ProtocolException($"stream {_streamId}: audio after DRAIN");
            if (m.FirstFrame != (ulong)_allowed)
                throw new ProtocolException($"stream {_streamId}: audio starts at frame {m.FirstFrame}, expected {_allowed}");
            var packets = OpusPayload.Parse(m.Frame);
            long allowed = _allowed + m.FrameCount;

            for (int i = 0; i < packets.Count; i++)
            {
                int frames;
                try
                {
                    frames = _decoder.Decode(packets[i].Span, _pcm, MaxPacketFrames, false);
                }
                catch (Exception e) when (e is not ProtocolException)
                {
                    throw new ProtocolException($"stream {_streamId}: Opus packet {i} of frame {m.FirstFrame} doesn't decode: {e.Message}", e);
                }
                if (frames < 0) throw new ProtocolException($"stream {_streamId}: Opus packet {i} of frame {m.FirstFrame} doesn't decode ({frames})");
                int skip = (int)Math.Min(frames, _preSkipLeft);
                _preSkipLeft -= skip;
                Hold(_pcm.AsSpan(skip * _channels, (frames - skip) * _channels));
            }

            int take = (int)Math.Min(_heldFrames, allowed - _appended);
            if (take > 0)
            {
                sink(_appended, _held.AsSpan(0, take * _channels));
                _appended += take;
                _held.AsSpan(take * _channels, (_heldFrames - take) * _channels).CopyTo(_held);
                _heldFrames -= take;
            }
            if (_heldFrames > MaxHeldFrames)
                throw new ProtocolException($"stream {_streamId}: {_heldFrames} decoded frames beyond the frame counts sent");
            _allowed = allowed;
        }
    }

    private void Hold(ReadOnlySpan<float> interleaved)
    {
        int need = _heldFrames * _channels + interleaved.Length;
        if (_held.Length < need) Array.Resize(ref _held, Math.Max(need, _held.Length * 2));
        interleaved.CopyTo(_held.AsSpan(_heldFrames * _channels));
        _heldFrames += interleaved.Length / _channels;
    }

    public void Drain()
    {
        lock (_lock)
        {
            _drained = true;
            _heldFrames = 0; // the last packet's padding
        }
    }

    public void Dispose()
    {
        lock (_lock)
        {
            if (_disposed) return;
            _disposed = true;
            _decoder.Dispose();
        }
    }
}
