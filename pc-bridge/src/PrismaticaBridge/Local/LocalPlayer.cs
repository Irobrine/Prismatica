using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Render;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Local;

public sealed class LocalPlayerOptions
{
    /// <summary>How far ahead of what's played the player renders (sound changes are heard within about this).</summary>
    public int AheadMs { get; init; } = 500;
    /// <summary>Most frames rendered at once.</summary>
    public int ChunkFrames { get; init; } = 2048;
    /// <summary>The output's start threshold (StreamBuffer asks four of them until it knows audio comes fast).</summary>
    public uint StartThresholdMs { get; init; } = 60;
    /// <summary>Run the render thread (tests call <see cref="LocalPlayer.Pump"/> themselves).</summary>
    public bool StartThread { get; init; } = true;
    /// <summary>The shuffle's randomness (tests pass a seeded one).</summary>
    public Random? Random { get; init; }
    /// <summary>A monotonic clock in ms for the output buffer (tests pass their own).</summary>
    public Func<long>? NowMs { get; init; }
}

/// <summary>What the window shows of the PC's player: the queue, the song playing and where, the modes and Sing.</summary>
internal sealed record LocalPlayerState(
    IReadOnlyList<LocalEntry> Queue,
    int Current,
    uint QueueVersion,
    bool Playing,
    bool Advancing,
    long PositionMs,
    bool Shuffle,
    RepeatMode Repeat,
    bool HasNext,
    bool SingOn,
    bool SingAvailable,
    int SingLevel,
    int SingKey)
{
    public LocalEntry? CurrentEntry => Current >= 0 && Current < Queue.Count ? Queue[Current] : null;
}

/// <summary>
/// The PC's own player (docs/pc-library-sync.md, "The player on the PC"): a queue of the library's songs played from the
/// PC's copies through the same <see cref="RenderPipeline"/> render streams use (FFmpeg with the decoder offset, Sing
/// with the PC's stems, EQ and Spatial as the phone sent them, the normalizer's gain from the stored loudness, Sonic for
/// speed and pitch) into a <see cref="StreamBuffer"/> played by the bridge's own output (WASAPI). Each song is a
/// pipeline with one copy piece from where it starts (skip silence: past the silence before the first sound) and
/// silence from where it ends (before the silence after the last).
/// <para>
/// Songs follow each other in the same buffer (gapless) when they have the same rate and channels; with crossfade on,
/// the next song's pipeline starts that many seconds before the end and the two are mixed with the curve's gains (only
/// between songs of the same format; others follow without one). A seek, Next, Previous or a song picked opens a new
/// buffer. The position is the player's own clock: the output's played frames, mapped through the marks where each
/// song begins in the buffer; the song shown moves on when its mark is played.
/// </para>
/// Threads: the commands on any thread (the window's), rendering on the player's own thread; one lock.
/// </summary>
internal sealed class LocalPlayer : IDisposable
{
    private readonly IRenderFormSource _forms;
    private readonly IAudioFileDecoderFactory _decoders;
    private readonly IAudioOutputFactory _audio;
    private readonly IBridgeLog _log;
    private readonly LocalPlayerOptions _options;
    private readonly object _lock = new();
    private readonly LocalQueue _queue;
    private readonly AutoResetEvent _wake = new(false);
    private readonly Thread? _thread;
    private volatile bool _stop;

    private LocalSound _sound = LocalSound.Default;
    private bool _playing;
    private bool _singOn;
    private int _singLevel = 100;
    private int _singKey;
    private uint _nextId = 0x4C000000; // the PC's own stream ids, apart from the phone's

    private Session? _session;
    /// <summary>The song being rendered (the outgoing one during a crossfade).</summary>
    private Deck? _deck;
    /// <summary>The song coming in during a crossfade.</summary>
    private Deck? _incoming;
    private long _fadeLength, _fadeDone;
    private Deck? _fadeTried;
    /// <summary>A song of another format waits for the buffer to play out before its own buffer opens.</summary>
    private Deck? _waiting;
    /// <summary>Nothing follows the last song: the buffer plays out and the player stops.</summary>
    private bool _endOfQueue;
    /// <summary>Where the position is with no buffer (stopped, or nothing rendered yet).</summary>
    private long _restingMs;

    private float[] _a = Array.Empty<float>(), _b = Array.Empty<float>();

    public LocalPlayer(IRenderFormSource forms, IAudioFileDecoderFactory decoders, IAudioOutputFactory audio, IBridgeLog? log = null,
        LocalPlayerOptions? options = null)
    {
        _forms = forms;
        _decoders = decoders;
        _audio = audio;
        _log = log ?? NullBridgeLog.Instance;
        _options = options ?? new LocalPlayerOptions();
        _queue = new LocalQueue(_options.Random);
        if (_options.StartThread)
        {
            _thread = new Thread(Loop) { IsBackground = true, Name = "Local player", Priority = ThreadPriority.AboveNormal };
            _thread.Start();
        }
    }

    /// <summary>Raised (on any thread) when the state changed: a command, a song moving on, the end.</summary>
    public event Action? Changed;

    /// <summary>A short message for the listener (a song that can't be played here).</summary>
    public event Action<string>? Notice;

    /// <summary>The phone's sound settings: applied from the next song, seek or crossfade on.</summary>
    public LocalSound Sound
    {
        get { lock (_lock) return _sound; }
        set { lock (_lock) _sound = value ?? LocalSound.Default; }
    }

    // ---------------------------------------------------------------- Commands

    /// <summary>A new queue from <paramref name="tracks"/>, playing <paramref name="start"/> from its beginning.</summary>
    public bool PlayTracks(IReadOnlyList<LocalTrack> tracks, int start)
    {
        if (tracks.Count == 0) return false;
        lock (_lock)
        {
            _queue.Replace(tracks, start);
            _playing = true;
            StartAt(_queue.Current, 0);
        }
        Raise();
        return true;
    }

    /// <summary>Shuffles <paramref name="tracks"/> and plays them (shuffle turns on).</summary>
    public bool ShuffleTracks(IReadOnlyList<LocalTrack> tracks)
    {
        if (tracks.Count == 0) return false;
        lock (_lock)
        {
            _queue.SetShuffle(true);
            var random = _options.Random ?? Random.Shared;
            _queue.Replace(tracks, random.Next(tracks.Count));
            _playing = true;
            StartAt(_queue.Current, 0);
        }
        Raise();
        return true;
    }

    public bool PlayNext(IReadOnlyList<LocalTrack> tracks) => AddTracks(tracks, next: true);

    public bool AddToQueue(IReadOnlyList<LocalTrack> tracks) => AddTracks(tracks, next: false);

    private bool AddTracks(IReadOnlyList<LocalTrack> tracks, bool next)
    {
        if (tracks.Count == 0) return false;
        lock (_lock)
        {
            bool wasEmpty = _queue.Count == 0;
            if (next) _queue.InsertNext(tracks);
            else _queue.Append(tracks);
            // A song added to an empty queue is ready to play (not started: the listener asked for a queue, not playback).
            if (wasEmpty) _restingMs = 0;
        }
        Raise();
        return true;
    }

    public bool Play()
    {
        lock (_lock)
        {
            if (_queue.CurrentEntry is null) return false;
            _playing = true;
            if (_session is null || _deck is null && _incoming is null && _waiting is null)
            {
                // Stopped at the end of a song: it plays again from its start.
                long duration = _queue.CurrentEntry.Track.DurationMs;
                long from = duration > 0 && _restingMs >= duration - 500 ? 0 : _restingMs;
                StartAt(_queue.Current, from, seek: from > 0);
            }
            else _session.Buffer.Play();
        }
        Raise();
        return true;
    }

    public bool Pause()
    {
        lock (_lock)
        {
            if (!_playing) return true;
            _playing = false;
            _session?.Buffer.Pause();
        }
        Raise();
        return true;
    }

    public bool PlayPause()
    {
        bool playing;
        lock (_lock) playing = _playing;
        return playing ? Pause() : Play();
    }

    public bool Next()
    {
        lock (_lock)
        {
            int next = _queue.NextOf(_queue.Current, auto: false);
            if (next < 0) return false;
            _queue.Select(next);
            StartAt(next, 0);
        }
        Raise();
        return true;
    }

    /// <summary>Back to the song's start after its first 3 s, else the song before.</summary>
    public bool Previous()
    {
        lock (_lock)
        {
            if (_queue.CurrentEntry is null) return false;
            int previous = _queue.PreviousOf(_queue.Current);
            if (PositionLocked() > 3000 || previous < 0) StartAt(_queue.Current, 0);
            else
            {
                _queue.Select(previous);
                StartAt(previous, 0);
            }
        }
        Raise();
        return true;
    }

    public bool SeekTo(long ms)
    {
        lock (_lock)
        {
            if (_queue.CurrentEntry is not { } e) return false;
            ms = Math.Clamp(ms, 0, Math.Max(0, (long)e.Track.DurationMs));
            StartAt(_queue.Current, ms, seek: true);
        }
        Raise();
        return true;
    }

    public bool SeekBy(long deltaMs)
    {
        long target;
        lock (_lock)
        {
            if (_queue.CurrentEntry is null) return false;
            target = Math.Max(0, PositionLocked() + deltaMs);
        }
        return SeekTo(target);
    }

    public bool ToggleShuffle()
    {
        lock (_lock) _queue.SetShuffle(!_queue.Shuffle);
        Raise();
        return true;
    }

    public bool CycleRepeat()
    {
        lock (_lock) _queue.CycleRepeat();
        Raise();
        return true;
    }

    /// <summary>Plays the queued song with <paramref name="uid"/> (at <paramref name="position"/> if it's still there).</summary>
    public bool PlayQueued(string uid, int position = -1)
    {
        lock (_lock)
        {
            int at = position >= 0 && position < _queue.Count && _queue.Items[position].Uid == uid ? position : _queue.IndexOf(uid);
            if (at < 0) return false;
            _queue.Select(at);
            _playing = true;
            StartAt(at, 0);
        }
        Raise();
        return true;
    }

    public bool MoveQueued(int from, int to)
    {
        bool moved;
        lock (_lock) moved = _queue.Move(from, to);
        if (moved) Raise();
        return moved;
    }

    public bool RemoveQueued(string uid)
    {
        bool removed;
        lock (_lock) removed = _queue.Remove(_queue.IndexOf(uid));
        if (removed) Raise();
        return removed;
    }

    public bool ClearQueue()
    {
        lock (_lock) _queue.ClearAfterCurrent();
        Raise();
        return true;
    }

    /// <summary>Sing on or off (only with the PC's stems for the song).</summary>
    public bool SetSing(bool on)
    {
        bool ok;
        lock (_lock)
        {
            ok = !on || SingAvailableLocked();
            if (ok)
            {
                _singOn = on;
                ApplyLive(new RenderFx[] { SingFxNow() });
            }
            else NoticeLater("Sing needs the song's stems on this PC");
        }
        Raise();
        return ok;
    }

    /// <summary>Sing's level, 0 (the voice out) … 100 (the whole song).</summary>
    public bool SetSingLevel(int level)
    {
        lock (_lock)
        {
            _singLevel = Math.Clamp(level, 0, 100);
            ApplyLive(new RenderFx[] { SingFxNow() });
        }
        Raise();
        return true;
    }

    /// <summary>Sing's key in semitones (−6 … +6): the pitch, not the speed.</summary>
    public bool SetSingKey(int semitones)
    {
        lock (_lock)
        {
            _singKey = Math.Clamp(semitones, -6, 6);
            ApplyLive(new RenderFx[] { SpeedPitchNow() });
        }
        Raise();
        return true;
    }

    // ---------------------------------------------------------------- State

    public LocalPlayerState State()
    {
        lock (_lock)
        {
            FollowMarks();
            bool advancing = _session is { } s && s.Buffer.IsPlaying;
            return new LocalPlayerState(_queue.Items.ToList(), _queue.Current, _queue.Version, _playing, advancing,
                PositionLocked(), _queue.Shuffle, _queue.Repeat, _queue.HasNext, _singOn, SingAvailableLocked(), _singLevel, _singKey);
        }
    }

    /// <summary>The output buffer now (tests), or null.</summary>
    internal StreamBuffer? Buffer
    {
        get { lock (_lock) return _session?.Buffer; }
    }

    private long PositionLocked()
    {
        if (_session is not { } s || s.Marks.Count == 0) return _restingMs;
        long played = (long)s.Buffer.GetStatus().PlayedFrames;
        Mark mark = s.Marks[0];
        foreach (var m in s.Marks)
            if (m.Frame <= played) mark = m;
        if (_queue.CurrentEntry is { } cur && mark.Entry.Uid != cur.Uid) return _restingMs;
        double ms = (mark.SourceStart + (played - mark.Frame) * (double)mark.Speed) * 1000.0 / mark.Rate;
        long duration = mark.Entry.Track.DurationMs;
        long pos = (long)Math.Max(0, ms);
        return duration > 0 ? Math.Min(pos, duration) : pos;
    }

    /// <summary>The song shown moves on when the mark where the next one begins has been played.</summary>
    private void FollowMarks()
    {
        if (_session is not { } s || s.Marks.Count == 0) return;
        long played = (long)s.Buffer.GetStatus().PlayedFrames;
        int last = -1;
        for (int i = 0; i < s.Marks.Count; i++)
            if (s.Marks[i].Frame <= played) last = i;
        if (last < 0) return;
        if (last > 0) s.Marks.RemoveRange(0, last);
        var entry = s.Marks[0].Entry;
        if (_queue.CurrentEntry?.Uid != entry.Uid)
        {
            int at = _queue.IndexOf(entry.Uid);
            if (at >= 0)
            {
                _queue.Select(at);
                _changedLater = true;
            }
        }
    }

    private bool _changedLater;
    private string? _noticeLater;

    private void NoticeLater(string text) => _noticeLater = text;

    private bool SingAvailableLocked()
    {
        if (_queue.CurrentEntry is not { } e) return false;
        try
        {
            var form = _forms.Form(e.Track.FormId);
            return form is { Channels: 2 } && _forms.HasVocals(e.Track.FormId);
        }
        catch { return false; }
    }

    private SingFx SingFxNow() => new(_singOn, _singLevel / 100f, SingSource.SongVocals);

    private SpeedPitchFx SpeedPitchNow() => new(_sound.Speed, _sound.Pitch * MathF.Pow(2f, _singKey / 12f));

    private void ApplyLive(IReadOnlyList<RenderFx> fx)
    {
        _deck?.Pipeline.ApplyFx(LibraryProtocol.Now, fx);
        _incoming?.Pipeline.ApplyFx(LibraryProtocol.Now, fx);
        _waiting?.Pipeline.ApplyFx(LibraryProtocol.Now, fx);
    }

    // ---------------------------------------------------------------- Decks and sessions

    private sealed class Deck(LocalEntry entry, RenderPipeline pipeline, long sourceStart, long sourceEnd, int rate, int channels, float speed)
    {
        public readonly LocalEntry Entry = entry;
        public readonly RenderPipeline Pipeline = pipeline;
        public readonly long SourceStart = sourceStart;
        public readonly long SourceEnd = sourceEnd;
        public readonly int Rate = rate;
        public readonly int Channels = channels;
        public readonly float Speed = speed;
        public volatile bool Failed;

        public long PreLength => Math.Max(0, SourceEnd - SourceStart);
        public long PreRemaining => Math.Max(0, PreLength - Pipeline.PreSonicFrames);
        public bool Done => Failed || PreRemaining == 0;
        public long OutRemaining => (long)Math.Ceiling(PreRemaining / (double)Speed);

        public void Dispose()
        {
            try { Pipeline.Dispose(); } catch { /* gone */ }
        }
    }

    private readonly record struct Mark(long Frame, LocalEntry Entry, long SourceStart, int Rate, float Speed);

    private sealed class Session(StreamBuffer buffer, IStreamOutput? output)
    {
        public readonly StreamBuffer Buffer = buffer;
        public IStreamOutput? Output = output;
        public long Appended;
        public readonly List<Mark> Marks = new();
        public int Rate => Buffer.SampleRate;
        public int Channels => Buffer.Channels;
    }

    /// <summary>Starts the song at queue <paramref name="position"/> from <paramref name="ms"/> in a new buffer.</summary>
    private void StartAt(int position, long ms, bool seek = false)
    {
        DropAudio();
        _endOfQueue = false;
        _restingMs = ms;
        // A song that can't be played here: the next one that can (once round the queue at most).
        for (int tries = 0; tries < Math.Max(1, _queue.Count) && position >= 0; tries++)
        {
            var entry = _queue.Items[position];
            var deck = OpenDeck(entry, ms, fromTheStart: ms == 0 && !seek);
            if (deck is not null)
            {
                if (_queue.Current != position) _queue.Select(position);
                _deck = deck;
                _session = OpenSession(deck);
                _session.Marks.Add(new Mark(0, entry, deck.SourceStart, deck.Rate, deck.Speed));
                Wake();
                return;
            }
            NoticeLater($"\"{entry.Track.Title}\" can't be played on this PC");
            int next = _queue.NextOf(position, auto: false);
            if (next < 0 || next == position) break;
            position = next;
            ms = 0;
            seek = false;
        }
        _playing = false;
    }

    private void DropAudio()
    {
        foreach (var d in new[] { _deck, _incoming, _waiting }) d?.Dispose();
        _deck = _incoming = _waiting = null;
        _fadeLength = _fadeDone = 0;
        CloseSession();
    }

    private void CloseSession()
    {
        if (_session is not { } s) return;
        _session = null;
        s.Buffer.Close();
        try { s.Output?.Dispose(); }
        catch (Exception e) { _log.Error("local player: closing its output failed", e); }
    }

    private Session OpenSession(Deck deck)
    {
        var buffer = new StreamBuffer(++_nextId, deck.Rate, deck.Channels, 16, _options.StartThresholdMs, 1f, 60, _options.NowMs);
        IStreamOutput? output = null;
        try { output = _audio.CreateOutput(buffer, ChannelMasks.Resolve(0, deck.Channels)); }
        catch (Exception e) { _log.Error("local player: creating its output failed", e); }
        if (_playing) buffer.Play();
        return new Session(buffer, output);
    }

    /// <summary>A song's pipeline from <paramref name="ms"/> (from its start: past the silence before it, with skip silence on); null when it can't be played here.</summary>
    private Deck? OpenDeck(LocalEntry entry, long ms, bool fromTheStart)
    {
        var track = entry.Track;
        StoredForm? form;
        try { form = _forms.Form(track.FormId); }
        catch (Exception e)
        {
            _log.Warn($"local player: looking up \"{track.FormId}\" failed: {e.Message}");
            return null;
        }
        if (form is null || form.State != FormState.Complete || !_forms.IsCopyable(track.FormId)) return null;
        int rate = (int)form.SampleRate, channels = form.Channels;
        long total = (long)form.Frames;
        bool trim = _sound.SkipSilence && track.Trims;
        if (rate <= 0 || channels <= 0 || total <= 0 || trim)
        {
            try
            {
                using var d = _decoders.Open(form.Path, form.DecoderOffset);
                rate = d.SampleRate;
                channels = d.Channels;
                if (total <= 0) total = d.Frames > 0 ? d.Frames : (long)track.DurationMs * rate / 1000;
                if (trim)
                {
                    var (start, end) = LocalEdges.Find(d, total);
                    _trimStart = start;
                    total = end;
                }
                else _trimStart = 0;
            }
            catch (Exception e)
            {
                _log.Warn($"local player: opening \"{track.Title}\" failed: {e.Message}");
                return null;
            }
        }
        else _trimStart = 0;
        if (channels is < 1 or > 8 || rate <= 0) return null;
        long source = fromTheStart ? _trimStart : Math.Clamp(ms * rate / 1000, 0, Math.Max(0, total - 1));

        var fx = new List<RenderFx> { new SongGainFx(LocalLoudness.GainDb(track, _sound), 0f), SpeedPitchNow() };
        if (_sound.Eq is { } eq) fx.Add(eq);
        if (_sound.Spatial > 0f) fx.Add(new SpatialFx(_sound.Spatial));
        bool stems = channels == 2 && SafeHasVocals(track.FormId);
        if (_singOn && stems) fx.Add(SingFxNow());
        uint id = ++_nextId;
        var open = new RstreamOpenMessage(id, (uint)rate, (byte)channels, 0, 0, 1f, fx);
        RenderPipeline pipeline;
        try { pipeline = new RenderPipeline(open, _forms, _decoders, _log); }
        catch (Exception e)
        {
            _log.Warn($"local player: \"{track.Title}\" can't be rendered: {e.Message}");
            return null;
        }
        var deck = new Deck(entry, pipeline, source, total, rate, channels, SpeedPitchNow().Speed);
        pipeline.Miss += miss =>
        {
            if (miss.Reason is RenderMissReason.NotHeld or RenderMissReason.CantDecode) deck.Failed = true;
        };
        pipeline.AddPiece(new RstreamPieceMessage(id, 0, RenderPieceKind.Copy, track.FormId, track.SongId, (ulong)source));
        pipeline.AddPiece(new RstreamPieceMessage(id, (ulong)deck.PreLength, RenderPieceKind.Silence));
        return deck;
    }

    private long _trimStart;

    private bool SafeHasVocals(string formId)
    {
        try { return _forms.HasVocals(formId); }
        catch { return false; }
    }

    // ---------------------------------------------------------------- Rendering

    /// <summary>Renders what's due (the render thread; tests call it); false when there was nothing to do.</summary>
    public bool Pump()
    {
        bool did;
        bool changed;
        string? notice;
        lock (_lock)
        {
            did = PumpLocked();
            FollowMarks();
            changed = _changedLater;
            _changedLater = false;
            notice = _noticeLater;
            _noticeLater = null;
        }
        if (notice is not null) Notice?.Invoke(notice);
        if (changed) Changed?.Invoke();
        return did;
    }

    private bool PumpLocked()
    {
        if (_session is not { } s) return false;
        long played = (long)s.Buffer.GetStatus().PlayedFrames;

        // The end of the queue (or a song of another format) once everything appended has played.
        if (_endOfQueue || _waiting is not null)
        {
            if (played < s.Appended) return false;
            if (_waiting is { } w)
            {
                _waiting = null;
                CloseSession();
                _deck = w;
                _session = OpenSession(w);
                _session.Marks.Add(new Mark(0, w.Entry, w.SourceStart, w.Rate, w.Speed));
                return true;
            }
            // Stopped at the end of the last song: it stays the current one, paused at its end.
            _restingMs = _queue.CurrentEntry?.Track.DurationMs ?? 0;
            _endOfQueue = false;
            _playing = false;
            CloseSession();
            _changedLater = true;
            return false;
        }
        if (_deck is not { } deck) return false;

        long ahead = (long)s.Rate * _options.AheadMs / 1000;
        long want = played + Math.Max(ahead, s.Rate / 20) - s.Appended;
        if (want <= 0) return false;
        int n = (int)Math.Min(want, _options.ChunkFrames);

        if (deck.Done && _incoming is null)
        {
            if (deck.Failed) _noticeLater = $"\"{deck.Entry.Track.Title}\" can't be played on this PC";
            AdvanceGapless(s, deck);
            return true;
        }
        MaybeStartCrossfade(s, deck);

        int ch = s.Channels;
        if (_a.Length < n * ch) _a = new float[n * ch];
        if (_b.Length < n * ch) _b = new float[n * ch];
        int a = RenderDeck(deck, _a, n);
        int m = a;
        if (_incoming is { } inc)
        {
            int b = RenderDeck(inc, _b, n);
            m = Math.Max(a, b);
            if (a < m) _a.AsSpan(a * ch, (m - a) * ch).Clear();
            if (b < m) _b.AsSpan(b * ch, (m - b) * ch).Clear();
            var curve = _sound.Curve;
            for (int f = 0; f < m; f++)
            {
                float p = _fadeLength <= 0 ? 1f : (float)Math.Min(1.0, (_fadeDone + f) / (double)_fadeLength);
                var (gIn, gOut) = CrossfadeCurves.Gains(curve, p);
                int at = f * ch;
                for (int c = 0; c < ch; c++) _a[at + c] = _a[at + c] * gOut + _b[at + c] * gIn;
            }
            _fadeDone += m;
            if (deck.Done && (_fadeDone >= _fadeLength || a == 0))
            {
                // The outgoing song is over: the incoming one carries on alone.
                deck.Dispose();
                _deck = inc;
                _incoming = null;
            }
        }
        if (m <= 0) return deck.Done;
        s.Buffer.Append(s.Appended, _a.AsSpan(0, m * ch));
        s.Appended += m;
        return true;
    }

    /// <summary>Renders up to <paramref name="frames"/> of a song, never past its end; returns how many.</summary>
    private static int RenderDeck(Deck d, float[] destination, int frames)
    {
        if (d.Done) return 0;
        int want = (int)Math.Max(1, Math.Min(frames, d.OutRemaining));
        d.Pipeline.Grant(d.Pipeline.Rendered + (ulong)want);
        return d.Pipeline.Render(destination, want);
    }

    /// <summary>The song ended: the next one in the same buffer (gapless), in a new one after this plays out, or the end.</summary>
    private void AdvanceGapless(Session s, Deck deck)
    {
        int at = _queue.IndexOf(deck.Entry.Uid);
        for (int tries = 0; tries < Math.Max(1, _queue.Count); tries++)
        {
            int next = _queue.NextOf(at, auto: true);
            if (next < 0) break;
            var entry = _queue.Items[next];
            var d = OpenDeck(entry, 0, fromTheStart: true);
            if (d is null)
            {
                _noticeLater = $"\"{entry.Track.Title}\" can't be played on this PC";
                if (next == at) break;
                at = next;
                continue;
            }
            deck.Dispose();
            if (d.Rate == s.Rate && d.Channels == s.Channels)
            {
                _deck = d;
                s.Marks.Add(new Mark(s.Appended, entry, d.SourceStart, d.Rate, d.Speed));
            }
            else
            {
                _deck = null;
                _waiting = d;
                s.Buffer.Drain();
            }
            return;
        }
        deck.Dispose();
        _deck = null;
        _endOfQueue = true;
        s.Buffer.Drain();
    }

    /// <summary>Crossfade on and the song within its length of the end: the next song starts under it.</summary>
    private void MaybeStartCrossfade(Session s, Deck deck)
    {
        if (_incoming is not null || !_sound.Crossfade || _sound.CrossfadeSeconds <= 0f || _queue.Repeat == RepeatMode.One) return;
        if (ReferenceEquals(_fadeTried, deck)) return; // tried for this song already (the next one can't blend in)
        long fade = (long)(_sound.CrossfadeSeconds * s.Rate);
        long remaining = deck.OutRemaining;
        if (remaining > fade || remaining <= 0) return;
        _fadeTried = deck;
        int at = _queue.IndexOf(deck.Entry.Uid);
        int next = _queue.NextOf(at, auto: true);
        if (next < 0 || next == at) return;
        var entry = _queue.Items[next];
        var d = OpenDeck(entry, 0, fromTheStart: true);
        if (d is null) return; // AdvanceGapless deals with it at the end
        if (d.Rate != s.Rate || d.Channels != s.Channels)
        {
            d.Dispose();
            return;
        }
        // At most half the incoming song.
        _fadeLength = Math.Min(remaining, Math.Max(1, d.OutRemaining / 2));
        _fadeDone = 0;
        _incoming = d;
        s.Marks.Add(new Mark(s.Appended, entry, d.SourceStart, d.Rate, d.Speed));
    }

    // ---------------------------------------------------------------- Thread

    private void Wake()
    {
        try { _wake.Set(); } catch (ObjectDisposedException) { }
    }

    private void Raise()
    {
        string? notice;
        lock (_lock)
        {
            notice = _noticeLater;
            _noticeLater = null;
        }
        if (notice is not null) Notice?.Invoke(notice);
        Changed?.Invoke();
    }

    private void Loop()
    {
        while (!_stop)
        {
            try
            {
                if (!Pump()) _wake.WaitOne(10);
            }
            catch (Exception e)
            {
                _log.Error("local player: rendering failed", e);
                lock (_lock)
                {
                    DropAudio();
                    _playing = false;
                }
                Raise();
                _wake.WaitOne(200);
            }
        }
    }

    public void Dispose()
    {
        _stop = true;
        Wake();
        if (_thread is { } t && !t.Join(2000)) _log.Warn("local player: its thread didn't stop in time");
        lock (_lock) DropAudio();
        _wake.Dispose();
    }
}
