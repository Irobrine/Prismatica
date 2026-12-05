using PrismaticaBridge.Core.Flac;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Core.Render;

public sealed class RenderStreamsOptions
{
    /// <summary>How far ahead of what's played a stream is rendered (live effects are heard within about this).</summary>
    public int RenderAheadMs { get; init; } = 500;
    /// <summary>Nothing received this long while a stream plays: hold playout, as the server does for its streams.</summary>
    public long LinkStallMs { get; init; } = 5000;
    /// <summary>Most render streams one connection may have open.</summary>
    public int MaxStreams { get; init; } = 16;
    /// <summary>Cap on a stream's buffered audio.</summary>
    public int MaxBufferSeconds { get; init; } = 60;
    /// <summary>Most frames rendered at once.</summary>
    public int ChunkFrames { get; init; } = 2048;
    /// <summary>How long the render thread sleeps when it has nothing to do (it's woken by new grants, pieces and audio).</summary>
    public int IdleWaitMs { get; init; } = 10;
}

/// <summary>
/// Render streams on the PC (docs/pc-library-sync.md, "Render streams"): an <see cref="IBridgeExtension"/> that takes
/// RSTREAM_OPEN, PIECE, FX and GRANT, and the stream controls (STREAM_PLAY, PAUSE, GAIN, DRAIN, CLOSE) and STREAM_AUDIO
/// (inline pieces, FLAC) for its stream ids. Each stream renders through an <see cref="IRenderPipeline"/> on its own
/// thread, about <see cref="RenderStreamsOptions.RenderAheadMs"/> ahead of what's played and never past the grant, into
/// a <see cref="StreamBuffer"/> played by the same <see cref="IAudioOutputFactory"/> (WASAPI) as the bridge's own
/// streams: so start, starving, pause, gain, the played count and ENDED behave as theirs (docs/pc-bridge.md, "Streams").
/// STATUS: received = the frames granted. A link stall (nothing received for 5 s while playing) holds playout as the
/// server does. RSTREAM_MISS goes once per form per stream.
/// <para>
/// Start: the stream starts once it has its start threshold rendered (250 ms) and PLAY. <see cref="StreamBuffer"/>'s own
/// rule asks four thresholds while the arrival rate isn't known to be fast, so the buffer gets a quarter of the
/// threshold (rounded up): 250 ms at the start and after an underrun.
/// </para>
/// With no render streams (an older phone never sends RSTREAM_OPEN) it does nothing.
/// </summary>
public sealed class RenderStreams : IBridgeExtension, IDisposable
{
    private readonly IRenderPipelineFactory _pipelines;
    private readonly IAudioOutputFactory _audio;
    private readonly IBridgeLog _log;
    private readonly RenderStreamsOptions _options;
    private readonly Func<long> _nowMs;
    private readonly object _lock = new();
    private readonly Dictionary<uint, RenderStream> _streams = new();
    private int _linkId = -1;
    private bool _stalled;
    private bool _disposed;

    public RenderStreams(IRenderPipelineFactory pipelines, IAudioOutputFactory audio, IBridgeLog? log = null,
        RenderStreamsOptions? options = null, Func<long>? nowMs = null)
    {
        _pipelines = pipelines;
        _audio = audio;
        _log = log ?? NullBridgeLog.Instance;
        _options = options ?? new RenderStreamsOptions();
        _nowMs = nowMs ?? (() => Environment.TickCount64);
    }

    /// <summary>Render streams need the library: WELCOME's flag bit 0 is offered by the library's own extension.</summary>
    public ushort WelcomeFlags => 0;

    /// <summary>The render streams open now (tests, the window).</summary>
    public int Count { get { lock (_lock) return _streams.Count; } }

    /// <summary>A stream's pipeline (tests), or null.</summary>
    public IRenderPipeline? Pipeline(uint streamId)
    {
        lock (_lock) return _streams.TryGetValue(streamId, out var s) ? s.Pipeline : null;
    }

    /// <summary>A stream's buffer (tests, the window), or null.</summary>
    public StreamBuffer? Buffer(uint streamId)
    {
        lock (_lock) return _streams.TryGetValue(streamId, out var s) ? s.Buffer : null;
    }

    // ---------------------------------------------------------------- IBridgeExtension

    public void OnWelcome(IExtensionLink link)
    {
        List<RenderStream> old;
        lock (_lock)
        {
            old = _streams.Values.ToList();
            _streams.Clear();
            _linkId = link.Id;
            _stalled = false;
        }
        foreach (var s in old) s.Stop();
    }

    public void OnClosed(IExtensionLink link)
    {
        List<RenderStream> old;
        lock (_lock)
        {
            if (link.Id != _linkId) return;
            _linkId = -1;
            old = _streams.Values.ToList();
            _streams.Clear();
        }
        foreach (var s in old) s.Stop();
    }

    public bool OnMessage(IExtensionLink link, BridgeMessage message)
    {
        lock (_lock)
        {
            if (_disposed || link.Id != _linkId) return false;
        }
        if (_stalled) SetStalled(false, link);
        switch (message)
        {
            case RstreamOpenMessage open:
                Open(link, open);
                return true;
            case RstreamPieceMessage piece:
                return With(piece.StreamId, s => s.Pipeline.AddPiece(piece));
            case RstreamFxMessage fx:
                return With(fx.StreamId, s => s.Pipeline.ApplyFx(fx.At, fx.Fx));
            case RstreamGrantMessage grant:
                return With(grant.StreamId, s => s.Pipeline.Grant(grant.OutputFrames));
            case StreamAudioMessage audio:
                return With(audio.StreamId, s => s.Inline(audio));
            case StreamPlayMessage m:
                return With(m.StreamId, s => s.Buffer.Play());
            case StreamPauseMessage m:
                return With(m.StreamId, s => s.Buffer.Pause());
            case StreamGainMessage m:
                return With(m.StreamId, s => s.Buffer.SetGain(m.Gain));
            case StreamDrainMessage m:
                return With(m.StreamId, s => s.Drain());
            case StreamCloseMessage m:
                return Close(link, m.StreamId);
            case RstreamMissMessage:
                return true; // PC → phone: nothing to do with one coming back
            default:
                return false;
        }
    }

    public void OnTick(IExtensionLink link, long nowMs)
    {
        bool stalled;
        RenderStream[] streams;
        lock (_lock)
        {
            if (link.Id != _linkId || _streams.Count == 0) return;
            stalled = _stalled;
            streams = _streams.Values.ToArray();
        }
        // The link's own last receive time (every message counts, PINGs too), on the server's clock as nowMs.
        long since = nowMs - link.LastReceiveMs;
        if (!stalled && since >= _options.LinkStallMs && streams.Any(s => s.Buffer.IsPlaying)) SetStalled(true, link);
        else if (stalled && since < _options.LinkStallMs) SetStalled(false, link);
    }

    public IReadOnlyList<StreamStatusEntry> StreamStatus(IExtensionLink link)
    {
        RenderStream[] streams;
        lock (_lock)
        {
            if (link.Id != _linkId) return Array.Empty<StreamStatusEntry>();
            streams = _streams.Values.ToArray();
        }
        return streams.Select(s => s.Status()).ToArray();
    }

    public bool AnyStreamActive(IExtensionLink link)
    {
        RenderStream[] streams;
        lock (_lock)
        {
            if (link.Id != _linkId) return false;
            streams = _streams.Values.ToArray();
        }
        return streams.Any(s => s.Buffer.IsActive);
    }

    public bool AnyStreamPlaying(IExtensionLink link)
    {
        RenderStream[] streams;
        lock (_lock)
        {
            if (link.Id != _linkId) return false;
            streams = _streams.Values.ToArray();
        }
        return streams.Any(s => s.Buffer.State == StreamState.Playing);
    }

    // ---------------------------------------------------------------- Streams

    private void Open(IExtensionLink link, RstreamOpenMessage m)
    {
        lock (_lock)
        {
            if (_streams.ContainsKey(m.StreamId)) throw new ProtocolException($"render stream id {m.StreamId} is already open");
            if (_streams.Count >= _options.MaxStreams) throw new ProtocolException($"more than {_options.MaxStreams} render streams");
        }
        var pipeline = _pipelines.Open(m);
        // StreamBuffer asks four thresholds until the arrival rate is known to be fast: a quarter of 250 ms there is
        // 250 ms rendered before it starts (and again after running dry).
        uint threshold = (m.StartThresholdMs + 3) / 4;
        var buffer = new StreamBuffer(m.StreamId, (int)m.SampleRate, m.Channels, 16, threshold, m.Gain,
            _options.MaxBufferSeconds, _nowMs, StreamCodec.Flac);
        uint mask = ChannelMasks.Resolve(m.ChannelMask, m.Channels);
        var stream = new RenderStream(this, pipeline, buffer);
        pipeline.Miss += miss =>
        {
            if (!link.Send(miss)) _log.Debug($"render stream {m.StreamId}: MISS for \"{miss.FormId}\" not sent (the connection is closing)");
        };
        bool stalled;
        lock (_lock)
        {
            if (_disposed || link.Id != _linkId)
            {
                pipeline.Dispose();
                return;
            }
            _streams.Add(m.StreamId, stream);
            stalled = _stalled;
        }
        if (stalled) buffer.SetLinkStalled(true);
        _log.Info($"connection #{link.Id}: render stream {m.StreamId} opened: {m.SampleRate} Hz, {m.Channels} ch (mask 0x{mask:x}), " +
                  $"threshold {m.StartThresholdMs} ms, gain {m.Gain}, {m.Fx.Count} effect(s)");
        IStreamOutput? output = null;
        try { output = _audio.CreateOutput(buffer, mask); }
        catch (Exception e) { _log.Error($"render stream {m.StreamId}: creating its output failed", e); }
        stream.Start(output);
    }

    private bool With(uint id, Action<RenderStream> action)
    {
        RenderStream? s;
        lock (_lock) _streams.TryGetValue(id, out s);
        if (s is null) return false;
        action(s);
        s.Wake();
        return true;
    }

    private bool Close(IExtensionLink link, uint id)
    {
        RenderStream? s;
        lock (_lock)
            if (!_streams.Remove(id, out s)) return false;
        s.Stop();
        _log.Info($"connection #{link.Id}: render stream {id} closed");
        return true;
    }

    private void SetStalled(bool stalled, IExtensionLink link)
    {
        RenderStream[] streams;
        lock (_lock)
        {
            if (_stalled == stalled) return;
            _stalled = stalled;
            streams = _streams.Values.ToArray();
        }
        foreach (var s in streams) s.Buffer.SetLinkStalled(stalled);
        if (stalled) _log.Warn($"connection #{link.Id}: nothing received for {_options.LinkStallMs / 1000} s; holding render streams");
        else _log.Info($"connection #{link.Id}: data again; render streams continue");
    }

    public void Dispose()
    {
        List<RenderStream> all;
        lock (_lock)
        {
            if (_disposed) return;
            _disposed = true;
            all = _streams.Values.ToList();
            _streams.Clear();
        }
        foreach (var s in all) s.Stop();
    }

    // ---------------------------------------------------------------- One stream

    private sealed class RenderStream
    {
        private readonly RenderStreams _owner;
        private readonly AutoResetEvent _wake = new(false);
        private readonly FlacFrameDecoder _flac = new();
        private float[] _flacFloats = Array.Empty<float>();
        private Thread? _thread;
        private IStreamOutput? _output;
        private volatile bool _stop;
        private volatile bool _drainAsked;
        private bool _bufferDrained;
        private long _appended;
        private readonly float[] _chunk;

        public RenderStream(RenderStreams owner, IRenderPipeline pipeline, StreamBuffer buffer)
        {
            _owner = owner;
            Pipeline = pipeline;
            Buffer = buffer;
            _chunk = new float[Math.Max(64, owner._options.ChunkFrames) * pipeline.Channels];
        }

        public IRenderPipeline Pipeline { get; }
        public StreamBuffer Buffer { get; }
        private uint Id => Pipeline.StreamId;

        public void Start(IStreamOutput? output)
        {
            _output = output;
            _thread = new Thread(Loop) { IsBackground = true, Name = $"Render stream {Id}", Priority = ThreadPriority.AboveNormal };
            _thread.Start();
            if (_stop) DisposeOutput(); // stopped while starting
        }

        public void Wake()
        {
            try { _wake.Set(); } catch (ObjectDisposedException) { }
        }

        public StreamStatusEntry Status()
        {
            var s = Buffer.GetStatus();
            return s with { ReceivedFrames = Pipeline.Granted };
        }

        /// <summary>STREAM_AUDIO of an inline piece: one FLAC frame, numbered in pre-Sonic frames.</summary>
        public void Inline(StreamAudioMessage m)
        {
            int length;
            FlacFrameHeader header;
            try { length = _flac.Decode(m.Frame.Span, out header); }
            catch (FlacException e) { throw new ProtocolException($"render stream {Id}: {e.Message}", e); }
            if (length != m.Frame.Length)
                throw new ProtocolException($"render stream {Id}: payload holds {m.Frame.Length} bytes but the FLAC frame is {length}");
            if (header.Channels != Pipeline.Channels || header.SampleRate != Pipeline.SampleRate)
                throw new ProtocolException($"render stream {Id}: frame is {header.SampleRate} Hz {header.Channels} ch, " +
                                            $"the stream was opened as {Pipeline.SampleRate} Hz {Pipeline.Channels} ch");
            if (header.BlockSize != m.FrameCount)
                throw new ProtocolException($"render stream {Id}: message says {m.FrameCount} frames, FLAC frame has {header.BlockSize}");
            var samples = _flac.Samples;
            if (_flacFloats.Length < samples.Length) _flacFloats = new float[samples.Length];
            var floats = _flacFloats.AsSpan(0, samples.Length);
            FlacFrameDecoder.ToFloat(samples, header.BitsPerSample, floats);
            Pipeline.AddInline(m.FirstFrame, floats, (int)header.BlockSize);
        }

        public void Drain()
        {
            Pipeline.Drain();
            _drainAsked = true;
        }

        private void Loop()
        {
            try
            {
                while (!_stop)
                {
                    if (!Pump()) _wake.WaitOne(_owner._options.IdleWaitMs);
                }
            }
            catch (Exception e)
            {
                if (!_stop) _owner._log.Error($"render stream {Id}: rendering failed; the stream stops here", e);
            }
        }

        /// <summary>Renders what's due; false when there was nothing to do.</summary>
        private bool Pump()
        {
            if (_bufferDrained) return false;
            bool drain = _drainAsked;
            long granted = (long)Math.Min(Pipeline.Granted, long.MaxValue);
            long played = (long)Buffer.GetStatus().PlayedFrames;
            long ahead = (long)Pipeline.SampleRate * _owner._options.RenderAheadMs / 1000;
            // At least the start threshold's worth ahead, so a stream can always start.
            ahead = Math.Max(ahead, Buffer.ThresholdFrames * 4 + Pipeline.SampleRate / 20);
            long target = drain ? granted : Math.Min(granted, played + ahead);
            long want = target - _appended;
            if (want > 0)
            {
                int frames = (int)Math.Min(want, _chunk.Length / Pipeline.Channels);
                int n = Pipeline.Render(_chunk, frames);
                if (n > 0)
                {
                    Buffer.Append(_appended, _chunk.AsSpan(0, n * Pipeline.Channels));
                    _appended += n;
                    return true;
                }
            }
            if (drain && _appended >= (long)Math.Min(Pipeline.Granted, long.MaxValue))
            {
                // Every granted frame is in: play it out and report ENDED.
                _bufferDrained = true;
                Buffer.Drain();
            }
            return false;
        }

        public void Stop()
        {
            _stop = true;
            Wake();
            Buffer.Close();
            if (_thread is { } t && t != Thread.CurrentThread && !t.Join(2000))
                _owner._log.Warn($"render stream {Id}: its render thread didn't stop in time");
            DisposeOutput();
            try { Pipeline.Dispose(); }
            catch (Exception e) { _owner._log.Error($"render stream {Id}: disposing its pipeline failed", e); }
            _wake.Dispose();
        }

        private void DisposeOutput()
        {
            var o = Interlocked.Exchange(ref _output, null);
            if (o is null) return;
            try { o.Dispose(); }
            catch (Exception e) { _owner._log.Error($"render stream {Id}: disposing its output failed", e); }
        }
    }
}
