namespace PrismaticaBridge.Core.Dsp;

/// <summary>One song in the queue as <see cref="EdgeSilence"/> sees it: its id, length (µs; null unknown) and whether it's trimmed.</summary>
/// <param name="Trims">False for a podcast episode or a music video's sound (the phone's <c>EdgeSilenceProcessor.trims</c>).</param>
public sealed record EdgeSong(string Id, long? DurationUs, bool Trims = true);

/// <summary>
/// Skip silence for songs: a literal port of the phone's <c>EdgeSilenceProcessor</c>'s decision. Only the silence before
/// a song's first sound (when that comes within 10 s) and after its last is left out, never a pause inside. Silence is
/// every channel's |sample / 32768| ≤ 0.002. In a song's last 10 s, silence is held back, then let through when sound
/// comes back or dropped when the song ends in it. A buffer is split at a song's end, and the processor moves on to the
/// next song itself (a gapless move), by <see cref="Next"/>.
/// </summary>
/// <remarks>
/// Lifecycle: <see cref="Configure"/> → <see cref="Flush"/>(queue, song, position) → <see cref="Process"/> per buffer →
/// <see cref="QueueEndOfStream"/>. The output of a buffer can be longer than the input (held silence released ahead of
/// it): give it <see cref="MaxOutputSamples"/>. <see cref="SkippedFrames"/> counts what was left out since the flush.
/// 16-bit interleaved (the decision on floats would be the same with <c>v</c> read as the float).
/// </remarks>
public sealed class EdgeSilence
{
    private const float Silence = 0.002f;
    /// <summary>The longest silent start that's skipped, and how near the end silence is held back.</summary>
    public const double EdgeSeconds = 10.0;

    /// <summary>Settings → Skip silence.</summary>
    public bool Enabled { get; set; }

    /// <summary>
    /// The song after the one at an index, or −1 (the phone: the timeline's next period by repeat/shuffle mode).
    /// Default: the next index, none after the last (repeat off, no shuffle).
    /// </summary>
    public Func<IReadOnlyList<EdgeSong>, int, int> Next { get; set; } = (q, i) => i + 1 < q.Count ? i + 1 : -1;

    /// <summary>Frames left out since the last flush.</summary>
    public long SkippedFrames { get; private set; }

    /// <summary>Silence held back now (frames), which a later buffer may release ahead of its own.</summary>
    public int HeldFrames => _heldSamples / _channels;

    private int _rate = 48_000;
    private int _channels = 2;

    private IReadOnlyList<EdgeSong>? _timeline;
    private IReadOnlyList<EdgeSong>? _newTimeline;
    private int _index = -1;
    private long _periodFrames = -1;
    private long _position;
    private bool _trims = true;
    private bool _leading;

    private short[] _held = Array.Empty<short>();
    private int _heldSamples;

    /// <summary>The index in the queue of the song the next input frame belongs to (−1 unknown).</summary>
    public int SongIndex => _index;
    /// <summary>The song frame the next input frame is.</summary>
    public long Position => _position;

    public void Configure(int sampleRate, int channels)
    {
        _rate = sampleRate;
        _channels = channels;
    }

    /// <summary>
    /// A seek or a new song: <paramref name="timeline"/> the queue, <paramref name="songIndex"/> the song playing
    /// (−1 unknown), <paramref name="positionUs"/> where in it the next frame is (null: unknown, 0). Only a flush at 0
    /// trims the song's start.
    /// </summary>
    public void Flush(IReadOnlyList<EdgeSong>? timeline, int songIndex, long? positionUs)
    {
        _newTimeline = null;
        _timeline = timeline is { Count: > 0 } ? timeline : null;
        _index = _timeline != null && songIndex >= 0 && songIndex < _timeline.Count ? songIndex : -1;
        _position = positionUs is { } us ? us * _rate / 1_000_000 : 0;
        Identify();
        _leading = _position == 0L;
        _heldSamples = 0;
        SkippedFrames = 0;
    }

    /// <summary>The queue changed (the same songs keep their ids); the current song is found again by id. Any thread.</summary>
    public void TimelineChanged(IReadOnlyList<EdgeSong> timeline) => Volatile.Write(ref _newTimeline, timeline);

    public void QueueEndOfStream()
    {
        SkippedFrames += _heldSamples / _channels;
        _heldSamples = 0;
    }

    public void Reset()
    {
        _timeline = null; _index = -1; _periodFrames = -1; _position = 0;
        _held = Array.Empty<short>(); _heldSamples = 0; SkippedFrames = 0;
    }

    /// <summary>Room the output of a buffer of <paramref name="inputSamples"/> needs.</summary>
    public int MaxOutputSamples(int inputSamples) => inputSamples + _heldSamples;

    private void Identify()
    {
        _periodFrames = -1;
        _trims = true;
        var tl = _timeline;
        if (tl == null || _index < 0) return;
        var song = tl[_index];
        _trims = song.Trims;
        _periodFrames = song.DurationUs is { } d ? d * _rate / 1_000_000 : -1;
    }

    private void SongEnded()
    {
        SkippedFrames += _heldSamples / _channels;
        _heldSamples = 0;
        _position -= _periodFrames;
        _leading = true;
        var tl = _timeline;
        _index = tl == null || _index < 0 ? -1 : Next(tl, _index);
        Identify();
    }

    /// <summary>
    /// One buffer: writes the frames that go out to <paramref name="output"/> (at least <see cref="MaxOutputSamples"/>
    /// long) and returns how many samples it wrote.
    /// </summary>
    public int Process(ReadOnlySpan<short> input, Span<short> output)
    {
        if (input.Length == 0) return 0;
        var changed = Interlocked.Exchange(ref _newTimeline, null);
        if (changed != null)
        {
            var id = _timeline != null && _index >= 0 ? _timeline[_index].Id : null;
            _timeline = changed.Count > 0 ? changed : null;
            _index = -1;
            if (_timeline != null && id != null)
                for (int k = 0; k < _timeline.Count; k++) if (_timeline[k].Id == id) { _index = k; break; }
            Identify();
        }
        int written = 0;
        int frames = input.Length / _channels;
        int at = 0;
        while (frames > 0)
        {
            if (_periodFrames > 0 && _position >= _periodFrames) SongEnded();
            int n = _periodFrames > 0 ? (int)Math.Min(frames, Math.Max(_periodFrames - _position, 1)) : frames;
            written = Run(input.Slice(at * _channels, n * _channels), output, written);
            at += n;
            frames -= n;
        }
        return written;
    }

    private int Run(ReadOnlySpan<short> input, Span<short> output, int written)
    {
        int frames = input.Length / _channels;
        if (!Enabled || !_trims)
        {
            if (_heldSamples > 0) written = Release(output, written);
            _leading = false;
            input.CopyTo(output.Slice(written));
            _position += frames;
            return written + input.Length;
        }
        long edge = (long)(EdgeSeconds * _rate);
        long tailFrom = _periodFrames > 0 ? _periodFrames - edge : long.MaxValue;
        int runFrom = -1;
        for (int f = 0; f < frames; f++)
        {
            int start = f * _channels;
            bool sound = false;
            for (int c = 0; c < _channels; c++)
            {
                float v = input[start + c] / 32768f;
                if (v > Silence || v < -Silence) sound = true;
            }
            bool passes;
            if (_leading && !sound && _position < edge) { Hold(input, start); passes = false; }
            else if (_leading && !sound) { written = Release(output, written); passes = true; }
            else if (sound)
            {
                if (_leading)
                {
                    SkippedFrames += _heldSamples / _channels;
                    _heldSamples = 0;
                }
                else if (_heldSamples > 0) written = Release(output, written);
                passes = true;
            }
            else if (_position >= tailFrom) { Hold(input, start); passes = false; }
            else passes = true;

            if (passes)
            {
                _leading = false;
                if (runFrom < 0) runFrom = start;
            }
            else if (runFrom >= 0)
            {
                written = Copy(input, runFrom, start, output, written);
                runFrom = -1;
            }
            _position++;
        }
        if (runFrom >= 0) written = Copy(input, runFrom, input.Length, output, written);
        return written;
    }

    private static int Copy(ReadOnlySpan<short> input, int from, int to, Span<short> output, int written)
    {
        input[from..to].CopyTo(output.Slice(written));
        return written + (to - from);
    }

    private void Hold(ReadOnlySpan<short> input, int start)
    {
        if (_held.Length < _heldSamples + _channels)
            Array.Resize(ref _held, Math.Max(Math.Max(_held.Length * 2, _heldSamples + _channels), _rate * _channels));
        input.Slice(start, _channels).CopyTo(_held.AsSpan(_heldSamples));
        _heldSamples += _channels;
    }

    private int Release(Span<short> output, int written)
    {
        _held.AsSpan(0, _heldSamples).CopyTo(output.Slice(written));
        written += _heldSamples;
        _heldSamples = 0;
        return written;
    }
}
