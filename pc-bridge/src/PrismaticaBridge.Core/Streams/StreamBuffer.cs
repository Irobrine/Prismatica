using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Streams;

/// <summary>A point-in-time view of a stream, for the UI.</summary>
public readonly record struct StreamSnapshot(
    uint StreamId,
    int SampleRate,
    int Channels,
    int BitsPerSample,
    StreamState State,
    long PlayedFrames,
    long ReceivedFrames,
    long BufferedFrames,
    uint Underruns,
    float Gain,
    StreamCodec Codec = StreamCodec.Flac)
{
    public double BufferedSeconds => SampleRate > 0 ? (double)BufferedFrames / SampleRate : 0;
}

/// <summary>
/// The audio of one bridge stream between the network and the output device, and its state machine
/// (docs/pc-bridge.md, "Streams"). Independent of any audio API: an output calls <see cref="BeginOutput"/>, then
/// <see cref="Render"/> for every block it hands to the device and <see cref="UpdateDeviceClock"/> with the device's
/// play position (in stream frames since <see cref="BeginOutput"/>).
///
/// Frames are tracked as three absolute counters, received ≥ handed ≥ played:
/// received = appended by the network; handed = given to the current output; played = confirmed by the device clock.
/// The ring keeps [played, received), so a new output (device change) restarts from the last played frame and nothing is
/// skipped. Every method takes one short lock; nothing blocks.
/// </summary>
public sealed class StreamBuffer
{
    private readonly object _lock = new();
    private readonly long _maxFrames;
    private readonly long _thresholdFrames;
    private readonly int _rampFrames;

    private float[] _ring;
    private long _capacityFrames;
    private long _received, _handed, _played;

    private bool _playRequested, _drained, _started, _waitingForThreshold = true, _closed, _linkStalled;
    private StreamState _state = StreamState.Buffering;
    private uint _underruns;

    // How fast audio arrives: received frames sampled over time (at most every 100 ms), for the start rule.
    private readonly Func<long> _nowMs;
    private readonly long[] _arrivalAt = new long[ArrivalSamples];
    private readonly long[] _arrivalFrames = new long[ArrivalSamples];
    private int _arrivalCount, _arrivalHead;

    /// <summary>Window the arrival rate is measured over, and the least history that counts as a measure.</summary>
    private const long ArrivalWindowMs = 2000, ArrivalMinMs = 1000;
    private const int ArrivalSamples = 32;
    /// <summary>
    /// Start (and restart) rule (docs/pc-bridge.md, "Streams", "Enough buffered"): the threshold, raised by one
    /// threshold for each underrun this stream has had (up to <see cref="MaxThresholds"/>); but at least
    /// <see cref="SlowThresholds"/> thresholds unless audio is known to arrive at <see cref="FastArrivalRate"/>× real
    /// time or more. An unknown rate counts as slow: a link at exactly real time started on one threshold and ran dry a
    /// few seconds in, and a Bluetooth link that starts slowly ran dry twice before its buffer built.
    /// </summary>
    private const int MaxThresholds = 4, SlowThresholds = 4;
    /// <summary>Arrival rate (seconds of audio per second) that counts as having room to spare.</summary>
    private const double FastArrivalRate = 1.15;

    private float _gain, _targetGain, _gainStep;
    private int _rampRemaining;

    private int _epoch;
    private long _deviceWritten;
    private readonly SegmentQueue _segments = new();

    /// <summary>Frames handed to the output in device order: the first <see cref="RealLength"/> are stream frames, the rest silence.</summary>
    private struct Segment
    {
        public long DeviceStart;
        public long Length;
        public long RealStart;
        public long RealLength;
    }

    public StreamBuffer(uint streamId, int sampleRate, int channels, int bitsPerSample, uint startThresholdMs, float initialGain,
        int maxBufferSeconds = 60, Func<long>? nowMs = null, StreamCodec codec = StreamCodec.Flac)
    {
        _nowMs = nowMs ?? (() => Environment.TickCount64);
        Codec = codec;
        if (sampleRate <= 0) throw new ArgumentOutOfRangeException(nameof(sampleRate));
        if (channels is < 1 or > 8) throw new ArgumentOutOfRangeException(nameof(channels));
        StreamId = streamId;
        SampleRate = sampleRate;
        Channels = channels;
        BitsPerSample = bitsPerSample;
        _maxFrames = (long)sampleRate * maxBufferSeconds;
        // A threshold the buffer can't reach would never start: keep it within half the cap.
        _thresholdFrames = Math.Min((long)sampleRate * startThresholdMs / 1000, _maxFrames / 2);
        _rampFrames = Math.Max(1, sampleRate / 100);
        _capacityFrames = Math.Min(_maxFrames, Math.Max(4096, (long)sampleRate * 2));
        _ring = new float[_capacityFrames * channels];
        _gain = _targetGain = SanitizeGain(initialGain, 1f);
    }

    public uint StreamId { get; }
    public int SampleRate { get; }
    public int Channels { get; }
    public int BitsPerSample { get; }
    /// <summary>How the stream arrives (for display; the buffer holds decoded audio either way).</summary>
    public StreamCodec Codec { get; }
    public long ThresholdFrames => _thresholdFrames;

    // ---- Network side ----

    /// <summary>
    /// Appends decoded frames (interleaved floats). Throws <see cref="ProtocolException"/> if the first frame doesn't
    /// continue the stream, audio follows DRAIN, or the buffer would exceed its cap.
    /// </summary>
    public void Append(long firstFrame, ReadOnlySpan<float> interleaved)
    {
        if (interleaved.Length % Channels != 0) throw new ArgumentException("partial frame", nameof(interleaved));
        long frames = interleaved.Length / Channels;
        lock (_lock)
        {
            if (_closed) return;
            if (_drained) throw new ProtocolException($"stream {StreamId}: audio after DRAIN");
            if (firstFrame != _received)
                throw new ProtocolException($"stream {StreamId}: audio starts at frame {firstFrame}, expected {_received}");
            if (_received + frames - _played > _maxFrames)
                throw new ProtocolException($"stream {StreamId}: more than {_maxFrames / SampleRate} s of audio buffered");
            EnsureCapacity(_received + frames - _played);
            long pos = _received % _capacityFrames;
            int ch = Channels;
            int first = (int)Math.Min(frames, _capacityFrames - pos);
            interleaved[..(first * ch)].CopyTo(_ring.AsSpan((int)(pos * ch)));
            if (first < frames) interleaved[(first * ch)..].CopyTo(_ring.AsSpan(0));
            _received += frames;
            NoteArrival();
            Reevaluate();
        }
    }

    private void EnsureCapacity(long framesNeeded)
    {
        if (framesNeeded <= _capacityFrames) return;
        long newCap = _capacityFrames;
        while (newCap < framesNeeded) newCap *= 2;
        newCap = Math.Min(newCap, _maxFrames);
        var newRing = new float[newCap * Channels];
        int ch = Channels;
        for (long f = _played; f < _received; f++)
        {
            long src = f % _capacityFrames * ch, dst = f % newCap * ch;
            for (int c = 0; c < ch; c++) newRing[dst + c] = _ring[src + c];
        }
        _ring = newRing;
        _capacityFrames = newCap;
    }

    public void Play() { lock (_lock) { _playRequested = true; Reevaluate(); } }

    public void Pause() { lock (_lock) { _playRequested = false; Reevaluate(); } }

    public void Drain() { lock (_lock) { _drained = true; Reevaluate(); } }

    /// <summary>Sets the gain, ramped linearly over 10 ms of played audio.</summary>
    public void SetGain(float gain)
    {
        lock (_lock)
        {
            float target = SanitizeGain(gain, _targetGain);
            _targetGain = target;
            _rampRemaining = _rampFrames;
            _gainStep = (target - _gain) / _rampFrames;
        }
    }

    /// <summary>
    /// The link went silent (nothing received for a while) or came back. While stalled, a playing stream renders silence
    /// without consuming its buffer, played frames stop advancing (once the device has played what it already had), and
    /// it reports STARVED; no underrun is counted. When the stall ends it continues at once.
    /// </summary>
    public void SetLinkStalled(bool stalled) { lock (_lock) _linkStalled = stalled; }

    /// <summary>
    /// Whether the phone wants this stream to play (PLAY received and not paused) and it isn't over: BUFFERING with
    /// play requested, PLAYING or STARVED. Such streams get STATUS every 100 ms.
    /// </summary>
    public bool IsActive
    {
        get { lock (_lock) return !_closed && _playRequested && _state is StreamState.Buffering or StreamState.Playing or StreamState.Starved; }
    }

    /// <summary>Stops the stream for good: the output renders silence and should stop.</summary>
    public void Close() { lock (_lock) { _closed = true; _segments.Clear(); } }

    internal static float SanitizeGain(float gain, float fallback)
    {
        if (float.IsNaN(gain)) return fallback;
        return Math.Clamp(gain, 0f, 4f);
    }

    // ---- Output side ----

    /// <summary>Starts a new output (a new device): restarts from the last played frame. Returns its epoch token.</summary>
    public int BeginOutput()
    {
        lock (_lock)
        {
            _epoch++;
            _handed = _played;
            _segments.Clear();
            _deviceWritten = 0;
            Reevaluate();
            return _epoch;
        }
    }

    /// <summary>Whether the output device should be running (playing, starved, or playing out the end of a drain).</summary>
    public bool OutputShouldRun
    {
        get { lock (_lock) return !_closed && _state is StreamState.Playing or StreamState.Starved; }
    }

    /// <summary>
    /// Fills <paramref name="destination"/> (frames × channels floats) with the next audio, or silence where there is
    /// none, and records it for <see cref="UpdateDeviceClock"/>. Calls from a stale epoch render silence.
    /// </summary>
    public void Render(int epoch, Span<float> destination)
    {
        int ch = Channels;
        long frames = destination.Length / ch;
        lock (_lock)
        {
            if (epoch != _epoch || _closed)
            {
                destination.Clear();
                return;
            }
            long real = 0;
            if (_state == StreamState.Playing && !_linkStalled)
            {
                real = Math.Min(frames, _received - _handed);
                CopyOut(destination[..(int)(real * ch)], real);
                if (real < frames && !_drained)
                {
                    // Ran dry while playing: silence, not counted as played, one underrun, wait for the threshold.
                    _underruns++;
                    _waitingForThreshold = true;
                }
            }
            destination[(int)(real * ch)..].Clear();
            AddSegment(frames, _handed - real, real);
            Reevaluate();
        }
    }

    private void CopyOut(Span<float> dst, long frames)
    {
        int ch = Channels;
        int di = 0;
        for (long f = 0; f < frames; f++)
        {
            long src = (_handed + f) % _capacityFrames * ch;
            float g;
            if (_rampRemaining > 0)
            {
                _gain += _gainStep;
                if (--_rampRemaining == 0) _gain = _targetGain;
            }
            g = _gain;
            if (g == 1f)
                for (int c = 0; c < ch; c++) dst[di++] = _ring[src + c];
            else
                for (int c = 0; c < ch; c++) dst[di++] = _ring[src + c] * g;
        }
        _handed += frames;
    }

    private void AddSegment(long length, long realStart, long realLength)
    {
        if (length == 0) return;
        if (_segments.Count > 0)
        {
            // Merge with the last segment when the result still has its real frames first.
            ref var last = ref _segments.Last;
            bool lastAllReal = last.RealLength == last.Length;
            if (realLength == 0 || (lastAllReal && last.RealStart + last.RealLength == realStart))
            {
                last.Length += length;
                last.RealLength += realLength;
                _deviceWritten += length;
                return;
            }
        }
        _segments.Enqueue(new Segment { DeviceStart = _deviceWritten, Length = length, RealStart = realStart, RealLength = realLength });
        _deviceWritten += length;
    }

    /// <summary>Allocation-free (after warm-up) FIFO with access to the last element.</summary>
    private sealed class SegmentQueue
    {
        private Segment[] _items = new Segment[16];
        private int _head;
        public int Count { get; private set; }

        public ref Segment Last => ref _items[(_head + Count - 1) % _items.Length];

        public Segment Peek() => _items[_head];

        public void Enqueue(Segment s)
        {
            if (Count == _items.Length)
            {
                var n = new Segment[_items.Length * 2];
                for (int i = 0; i < Count; i++) n[i] = _items[(_head + i) % _items.Length];
                _items = n;
                _head = 0;
            }
            _items[(_head + Count) % _items.Length] = s;
            Count++;
        }

        public void Dequeue() { _head = (_head + 1) % _items.Length; Count--; }

        public void Clear() { _head = 0; Count = 0; }
    }

    /// <summary>
    /// The device has played <paramref name="deviceFrames"/> frames of this output (stream frames since
    /// <see cref="BeginOutput"/>). Advances the played counter by the real (non-silence) frames among them.
    /// </summary>
    public void UpdateDeviceClock(int epoch, long deviceFrames)
    {
        lock (_lock)
        {
            if (epoch != _epoch || _closed) return;
            long pos = Math.Min(deviceFrames, _deviceWritten);
            while (_segments.Count > 0)
            {
                var s = _segments.Peek();
                if (pos >= s.DeviceStart + s.Length)
                {
                    _played = Math.Max(_played, s.RealStart + s.RealLength);
                    _segments.Dequeue();
                    continue;
                }
                if (pos > s.DeviceStart)
                    _played = Math.Max(_played, s.RealStart + Math.Min(s.RealLength, pos - s.DeviceStart));
                break;
            }
            Reevaluate();
        }
    }

    private void NoteArrival()
    {
        long now = _nowMs();
        if (_arrivalCount > 0)
        {
            int last = (_arrivalHead + _arrivalCount - 1) % ArrivalSamples;
            if (now - _arrivalAt[last] < 100) { _arrivalFrames[last] = _received; return; }
        }
        if (_arrivalCount == ArrivalSamples) { _arrivalHead = (_arrivalHead + 1) % ArrivalSamples; _arrivalCount--; }
        int i = (_arrivalHead + _arrivalCount) % ArrivalSamples;
        _arrivalAt[i] = now;
        _arrivalFrames[i] = _received;
        _arrivalCount++;
    }

    /// <summary>
    /// Seconds of audio received per second over about the last <see cref="ArrivalWindowMs"/>, or null without
    /// <see cref="ArrivalMinMs"/> of history. Time since the last arrival counts too: a link that went quiet is slow.
    /// </summary>
    private double? ArrivalRate()
    {
        if (_arrivalCount == 0) return null;
        long now = _nowMs();
        int from = _arrivalHead;
        for (int k = 0; k < _arrivalCount; k++)
        {
            int i = (_arrivalHead + k) % ArrivalSamples;
            if (now - _arrivalAt[i] <= ArrivalWindowMs) break;
            from = i;
        }
        long span = now - _arrivalAt[from];
        if (span < ArrivalMinMs) return null;
        return (_received - _arrivalFrames[from]) * 1000.0 / SampleRate / span;
    }

    /// <summary>How much must be buffered before playing starts or continues (see <see cref="MaxThresholds"/>).</summary>
    private long RequiredFrames()
    {
        long threshold = Math.Max(1, _thresholdFrames);
        long required = threshold * Math.Min(1 + _underruns, MaxThresholds);
        bool provenFast = ArrivalRate() is double rate && rate >= FastArrivalRate;
        if (!provenFast) required = Math.Max(required, threshold * SlowThresholds);
        return Math.Min(required, _maxFrames / 2);
    }

    // ---- State ----

    private void Reevaluate()
    {
        if (_drained && _played == _received)
        {
            _state = StreamState.Ended;
            return;
        }
        if (!_playRequested)
        {
            _state = _started ? StreamState.Paused : StreamState.Buffering;
            return;
        }
        if (_waitingForThreshold)
        {
            if (_received - _handed >= RequiredFrames() || _drained)
            {
                _waitingForThreshold = false;
                _started = true;
                _state = StreamState.Playing;
            }
            else
            {
                _state = _started ? StreamState.Starved : StreamState.Buffering;
            }
            return;
        }
        _state = StreamState.Playing;
    }

    /// <summary>The state as reported: a playing stream held by a link stall reports STARVED.</summary>
    private StreamState ReportedState => _linkStalled && _state == StreamState.Playing ? StreamState.Starved : _state;

    public StreamState State { get { lock (_lock) return ReportedState; } }

    /// <summary>Playing as far as the phone and the buffer are concerned (ignoring a link stall).</summary>
    public bool IsPlaying { get { lock (_lock) return !_closed && _state == StreamState.Playing; } }

    public StreamStatusEntry GetStatus()
    {
        lock (_lock) return new StreamStatusEntry(StreamId, (ulong)_played, (ulong)_received, ReportedState, _underruns);
    }

    public StreamSnapshot GetSnapshot()
    {
        lock (_lock)
            return new StreamSnapshot(StreamId, SampleRate, Channels, BitsPerSample, ReportedState, _played, _received,
                _received - _played, _underruns, _targetGain, Codec);
    }
}
