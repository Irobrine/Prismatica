using System.Buffers.Binary;
using System.Text.Json;
using PrismaticaBridge.Core.Enhance;
using PrismaticaBridge.Core.Media;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Library;

/// <summary>What the offline aligner is doing, for the window.</summary>
public enum OfflineAlignerState
{
    /// <summary>Nothing to time (every song that wants it has a result).</summary>
    Idle,
    /// <summary>Songs wait, but the lyrics engine isn't set up or ready.</summary>
    NoEngine,
    /// <summary>The phone's own jobs come first: songs wait until they're done.</summary>
    WaitingForPhone,
    Working,
    /// <summary>The listener paused it.</summary>
    Paused,
}

/// <summary>A step of one song's work.</summary>
public enum OfflineStep
{
    None,
    /// <summary>Decoding the stored file (and resampling it).</summary>
    Decoding,
    /// <summary>Separating the vocals (wants 2, no stems kept yet).</summary>
    Separating,
    /// <summary>Aligning the plan's units by readings.</summary>
    Aligning,
    /// <summary>Aligning the units as written (only when they differ from the readings).</summary>
    AligningAsWritten,
    Storing,
}

/// <summary>
/// The offline aligner as the window shows it: its state, the song and step it's on (with the step's progress, 0–1),
/// how many songs are queued, how many it timed since the bridge started, the last problem (empty: none), and how many
/// songs could be timed here (the listener's "Time lyrics…" count).
/// </summary>
public sealed record OfflineAlignerSnapshot(
    OfflineAlignerState State,
    int Waiting,
    string SongId = "",
    string Title = "",
    OfflineStep Step = OfflineStep.None,
    double Progress = 0,
    int Done = 0,
    string LastProblem = "",
    int CanTime = 0)
{
    public static readonly OfflineAlignerSnapshot Initial = new(OfflineAlignerState.Idle, 0);

    /// <summary>"Timing lyrics on this PC: Song — separating the vocals, 40 % (12 more waiting)".</summary>
    public string Describe()
    {
        string more = Waiting > 0 ? $"{Waiting} song{(Waiting == 1 ? "" : "s")} waiting" : "";
        string can = CanTime > 0 ? $"{CanTime} can be timed here" : "";
        string Suffix() => can.Length > 0 ? $" — {can}" : "";
        switch (State)
        {
            case OfflineAlignerState.Idle:
                return can.Length > 0 ? $"Lyrics timing on this PC: {can}" : "Lyrics timing on this PC: nothing to do";
            case OfflineAlignerState.NoEngine:
                return $"Lyrics timing on this PC: waiting for the lyrics engine ({more}){Suffix()}";
            case OfflineAlignerState.WaitingForPhone:
                return $"Lyrics timing on this PC: waiting for the phone's jobs ({more}){Suffix()}";
            case OfflineAlignerState.Paused:
                return $"Lyrics timing on this PC: paused{(more.Length > 0 ? $" ({more})" : "")}{Suffix()}";
        }
        string song = Title.Length > 0 ? $": {Title}" : SongId.Length > 0 ? $": {SongId}" : "";
        string step = Step switch
        {
            OfflineStep.Decoding => "reading the song",
            OfflineStep.Separating => "separating the vocals",
            OfflineStep.Aligning => "timing the words",
            OfflineStep.AligningAsWritten => "timing the words as written",
            OfflineStep.Storing => "keeping the result",
            _ => "starting",
        };
        string others = Waiting > 1 ? $" ({Waiting - 1} more waiting)" : "";
        return $"Timing lyrics on this PC{song} — {step}, {Math.Clamp(Progress, 0, 1):0%}{others}{Suffix()}";
    }

    /// <summary>The bar for it: null unless working.</summary>
    public double? Bar => State == OfflineAlignerState.Working ? Math.Clamp(Progress, 0, 1) : null;
}

/// <summary>
/// Times the lyrics of the PC's library while the phone is away (docs/pc-library-sync.md, "Lyrics timed on the PC",
/// package 6a): the songs the listener queued (<see cref="Enqueue"/>, <see cref="EnqueueAll"/>) whose LIB_LYRICS wants
/// timing (1, or 2 on the vocals), whose file is whole and decodes here, and that have no result for their current keys
/// (lyrics hash, audio key, plan hash) are decoded from the stored file, separated first when wanted (the stems kept in
/// the store), resampled to 16 kHz mono as the phone does it, and aligned through the same engine calls the phone's
/// jobs use, by readings and, when they differ, as written. The raw answers, the 20 ms RMS envelope of exactly what was
/// aligned, the engines and the file's fingerprint are stored as a LIB_RESULT for the phone to take
/// (<see cref="ResultDelivery"/>). Nothing is timed that the listener didn't queue.
/// <para>
/// The queue is kept in <c>align-queue.json</c> in the library's folder, written atomically, so a restart carries on.
/// Each entry remembers the keys it was queued for; a song whose keys changed (new lyrics or audio) is checked again
/// when it is picked, and skipped silently when it no longer needs timing.
/// </para>
/// <para>
/// The phone's work always comes first: nothing starts while a phone job is received, waiting or running, and a step
/// running when one comes is cancelled (the song is done again later). It also waits for the engine to be ready and
/// for the listener (<see cref="Pause"/>). One song at a time, on its own thread.
/// </para>
/// </summary>
public sealed class OfflineAligner : IDisposable
{
    /// <summary>How often the aligner looks again when nothing woke it (a phone job ending, the engine's state).</summary>
    public static readonly TimeSpan DefaultPoll = TimeSpan.FromSeconds(2);

    /// <summary>How often a running step checks whether it should give way (a phone job, a pause).</summary>
    public const int YieldCheckMs = 50;

    /// <summary>Most songs looked at for the queue.</summary>
    public const int MaxScan = 2000;

    /// <summary>The queue's file in the library's folder.</summary>
    public const string QueueFileName = "align-queue.json";

    private const int AlignRate = 16_000;
    private const int ChunkFrames = 24_000;

    private readonly LibraryStore _store;
    private readonly IEnhanceEngine _engine;
    private readonly string _workDirectory;
    private readonly Func<bool> _phoneBusy;
    private readonly IBridgeLog _log;
    private readonly IAudioFileDecoderFactory _decoders;
    private readonly Func<DateTimeOffset> _clock;
    private readonly TimeSpan _poll;
    private readonly ulong _stemsCap;
    private readonly EngineGate _gate;
    private readonly object _lock = new();
    private readonly AutoResetEvent _wake = new(false);
    private readonly Thread? _worker;
    private readonly Dictionary<string, string> _failed = new();
    private readonly List<string> _preferred = new();
    private readonly List<QueuedSong> _queue = new();
    private readonly Action? _unhook;
    private OfflineAlignerSnapshot _snapshot = OfflineAlignerSnapshot.Initial;
    private CancellationTokenSource? _step;
    private volatile bool _paused;
    private volatile bool _disposed;
    private volatile bool _queueDirty = true;
    private int _canTime;
    private int _nextFile;
    private int _done;
    private long _lastChanged;

    /// <summary>
    /// Times <paramref name="store"/>'s songs on <paramref name="engine"/>, with work files in
    /// <paramref name="workDirectory"/>. <paramref name="phoneBusy"/> says a phone job is received, waiting or running
    /// (the aligner gives way to it). <paramref name="decoders"/>: FFmpeg when null. <paramref name="start"/> false runs
    /// nothing on its own (tests call <see cref="RunOnce"/>).
    /// </summary>
    public OfflineAligner(LibraryStore store, IEnhanceEngine engine, string workDirectory, Func<bool> phoneBusy,
        IBridgeLog? log = null, IAudioFileDecoderFactory? decoders = null, Func<DateTimeOffset>? clock = null,
        bool start = true, TimeSpan? poll = null, ulong stemsCap = LibraryStore.DefaultStemsCap, EngineGate? gate = null)
    {
        _gate = gate ?? new EngineGate();
        _store = store;
        _engine = engine;
        _workDirectory = workDirectory;
        _phoneBusy = phoneBusy;
        _log = log ?? NullBridgeLog.Instance;
        _decoders = decoders ?? FfmpegDecoderFactory.Instance;
        _clock = clock ?? (() => DateTimeOffset.UtcNow);
        _poll = poll ?? DefaultPoll;
        _stemsCap = stemsCap;
        _store.Changed += OnStoreChanged;
        _engine.StatusChanged += Kick;
        _gate.PhoneWants += CancelStep;
        _unhook = () =>
        {
            _store.Changed -= OnStoreChanged;
            _engine.StatusChanged -= Kick;
            _gate.PhoneWants -= CancelStep;
        };
        LoadQueue();
        if (start)
        {
            _worker = new Thread(Work) { IsBackground = true, Name = "offline aligner", Priority = ThreadPriority.BelowNormal };
            _worker.Start();
        }
    }

    /// <summary>
    /// The aligner beside the phone's jobs: it gives way while <paramref name="jobs"/> has any, and looks again as soon
    /// as they change. The two share <see cref="EnhanceJobs.Gate"/>, so their engine calls never overlap.
    /// </summary>
    public static OfflineAligner Beside(EnhanceJobs jobs, LibraryStore store, string workDirectory, IBridgeLog? log = null)
    {
        var aligner = new OfflineAligner(store, jobs.Engine, workDirectory, () => jobs.Count > 0, log, gate: jobs.Gate);
        jobs.Changed += aligner.Kick;
        aligner._extraUnhook = () => jobs.Changed -= aligner.Kick;
        return aligner;
    }

    private Action? _extraUnhook;

    /// <summary>What the window shows.</summary>
    public OfflineAlignerSnapshot Snapshot { get { lock (_lock) return _snapshot; } }

    /// <summary>The snapshot changed (any thread; at most a few times a second while a step moves).</summary>
    public event Action? Changed;

    public bool IsPaused => _paused;

    /// <summary>How many songs are queued for timing (the one in flight included).</summary>
    public int QueuedCount
    {
        get { lock (_lock) return _queue.Count; }
    }

    /// <summary>
    /// Queues <paramref name="songId"/> for timing when it still needs it (lyrics that want timing, a whole copyable
    /// file, no result for its keys); otherwise it is skipped silently (false).
    /// </summary>
    public bool Enqueue(string songId)
    {
        if (_disposed || songId.Length == 0) return false;
        lock (_lock)
        {
            if (_queue.Any(q => q.SongId == songId)) return false;
        }
        if (!Qualifies(songId)) return false;
        lock (_lock)
        {
            if (_queue.Any(q => q.SongId == songId)) return false;
            _queue.Add(new QueuedSong(songId, KeyOf(songId)));
        }
        SaveQueue();
        _log.Info($"offline aligner: {songId} queued");
        Show(s => s with { Waiting = QueuedCount }, force: true);
        _queueDirty = true;
        Kick();
        return true;
    }

    /// <summary>
    /// Queues every song that currently needs timing here (the one in flight included, once). With
    /// <paramref name="onlyWithoutWordTiming"/> those whose lyrics are already word by word are left out — the same
    /// choice the phone's "Sync lyrics" offers.
    /// </summary>
    public void EnqueueAll(bool onlyWithoutWordTiming = false)
    {
        if (_disposed) return;
        List<string> qualified = Qualified(onlyWithoutWordTiming);
        int added = 0;
        lock (_lock)
        {
            foreach (string id in qualified)
            {
                if (_queue.Any(q => q.SongId == id)) continue;
                _queue.Add(new QueuedSong(id, KeyOf(id)));
                added++;
            }
            _canTime = qualified.Count;
        }
        if (added > 0) SaveQueue();
        _log.Info($"offline aligner: queued every song that needs timing{(onlyWithoutWordTiming ? " but isn't word by word yet" : "")} ({added} new, {qualified.Count} can be timed)");
        Show(s => s with { Waiting = QueuedCount, CanTime = qualified.Count }, force: true);
        _queueDirty = true;
        Kick();
    }

    /// <summary>
    /// Drops the whole queue and stops the step in flight: an unfinished song's result is not written, and timing
    /// already done stays. Pause/Resume and the queue's persistence keep working after it.
    /// </summary>
    public void ClearQueue()
    {
        bool had;
        lock (_lock)
        {
            had = _queue.Count > 0;
            _queue.Clear();
            _preferred.Clear();
        }
        if (had) SaveQueue();
        _log.Info("offline aligner: queue cleared");
        CancelStep();
        _queueDirty = true;
        Show(s => s with
        {
            State = _paused ? OfflineAlignerState.Paused : OfflineAlignerState.Idle,
            Waiting = 0,
            SongId = "",
            Title = "",
            Step = OfflineStep.None,
            Progress = 0,
        }, force: true);
        Kick();
    }

    /// <summary>How many songs could be timed here now (the "Time lyrics…" count), read from the store.</summary>
    public int CanTimeNow(bool onlyWithoutWordTiming = false)
    {
        try { return Qualified(onlyWithoutWordTiming).Count; }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            _log.Warn("offline aligner: counting the songs that can be timed failed: " + e.Message);
            return 0;
        }
    }

    /// <summary>Stops after… now: a step running is cancelled (its song is done again on <see cref="Resume"/>).</summary>
    public void Pause()
    {
        if (_paused) return;
        _paused = true;
        _log.Info("offline aligner: paused");
        CancelStep();
        Show(s => s with { State = OfflineAlignerState.Paused, SongId = "", Title = "", Step = OfflineStep.None, Progress = 0 }, force: true);
        Kick();
    }

    public void Resume()
    {
        if (!_paused) return;
        _paused = false;
        _log.Info("offline aligner: resumed");
        lock (_lock) _failed.Clear(); // the listener may have fixed what failed (the engine, the disk)
        _queueDirty = true;
        Kick();
    }

    /// <summary>Times <paramref name="songId"/> next (when it waits at all).</summary>
    public void Prioritize(string songId)
    {
        lock (_lock)
        {
            _preferred.Remove(songId);
            _preferred.Insert(0, songId);
        }
        Kick();
    }

    /// <summary>Look again now (a phone job ended, the engine became ready…).</summary>
    public void Kick()
    {
        if (_disposed) return;
        try { _wake.Set(); } catch (ObjectDisposedException) { }
    }

    private void OnStoreChanged()
    {
        _queueDirty = true;
        Kick();
    }

    // ---- The loop

    private void Work()
    {
        while (!_disposed)
        {
            bool worked;
            try
            {
                worked = RunOnce();
            }
            catch (Exception e)
            {
                _log.Error("offline aligner: " + e.Message, e);
                worked = false;
            }
            if (_disposed) return;
            if (worked) continue; // the next song at once (still checking the phone first)
            try { _wake.WaitOne(_poll); } catch (ObjectDisposedException) { return; }
        }
    }

    /// <summary>
    /// One look: updates the state and, when it may, times the next song. True when a song was worked on (whether it
    /// was finished, failed or gave way).
    /// </summary>
    public bool RunOnce()
    {
        if (_disposed) return false;
        List<string> queue = Queue();
        int waiting = queue.Count;
        int canTime;
        lock (_lock) canTime = _canTime;
        OfflineAlignerState state =
            _paused ? OfflineAlignerState.Paused
            : waiting == 0 ? OfflineAlignerState.Idle
            : _engine.Status.State != EngineState.Ready ? OfflineAlignerState.NoEngine
            : _phoneBusy() ? OfflineAlignerState.WaitingForPhone
            : OfflineAlignerState.Working;
        if (state != OfflineAlignerState.Working)
        {
            Show(s => s with { State = state, Waiting = waiting, CanTime = canTime, SongId = "", Title = "", Step = OfflineStep.None, Progress = 0 }, force: true);
            return false;
        }
        string songId = queue[0];
        TimeSong(songId, waiting);
        return true;
    }

    /// <summary>
    /// The queued songs that still need timing, the preferred first, then in the order they were queued. Entries whose
    /// keys changed are re-checked: one that no longer needs timing (or whose file is gone) is dropped silently.
    /// </summary>
    private List<string> Queue()
    {
        if (_queueDirty)
        {
            _queueDirty = false;
            List<string> qualified = Qualified();
            bool changed = false;
            lock (_lock)
            {
                for (int i = _queue.Count - 1; i >= 0; i--)
                {
                    QueuedSong q = _queue[i];
                    StoredLyrics? l = _store.Lyrics(q.SongId);
                    StoredSong? s = _store.Song(q.SongId);
                    if (l is null || s is null || l.Wants == LibAlignWants.No || !_store.IsCopyable(s.FormId) ||
                        !qualified.Contains(q.SongId))
                    {
                        _queue.RemoveAt(i);
                        changed = true;
                        continue;
                    }
                    string key = Key(l, s.FormId);
                    if (key != q.Key)
                    {
                        _queue[i] = q with { Key = key };
                        changed = true;
                    }
                }
                _canTime = qualified.Count;
                _preferred.RemoveAll(id => !_queue.Any(q => q.SongId == id));
            }
            if (changed) SaveQueue();
        }
        lock (_lock)
        {
            var result = new List<string>(_queue.Count);
            // A song that failed for these keys isn't tried again until they change (or the listener resumes).
            var failed = _failed.Count == 0 ? null : new Dictionary<string, string>(_failed);
            bool Usable(string id) => failed is null || !failed.TryGetValue(id, out string? key) || key != KeyOf(id);
            bool Queued(string id) => _queue.Any(q => q.SongId == id);
            foreach (string id in _preferred)
                if (Queued(id) && Usable(id)) result.Add(id);
            foreach (QueuedSong q in _queue)
                if (!result.Contains(q.SongId) && Usable(q.SongId)) result.Add(q.SongId);
            return result;
        }
    }

    /// <summary>The songs that still need timing here: lyrics that want it, a whole copyable file, no result for its keys.</summary>
    private List<string> Qualified(bool onlyWithoutWordTiming = false)
    {
        var qualified = new List<string>();
        foreach (string id in _store.SongsToAlign(MaxScan, onlyWithoutWordTiming))
        {
            StoredSong? song = _store.Song(id);
            if (song is not null && _store.IsCopyable(song.FormId)) qualified.Add(id);
        }
        return qualified;
    }

    private bool Qualifies(string songId)
    {
        try
        {
            StoredLyrics? l = _store.Lyrics(songId);
            StoredSong? s = _store.Song(songId);
            return l is not null && s is not null && l.Wants != LibAlignWants.No && _store.IsCopyable(s.FormId) &&
                   _store.SongsToAlign(MaxScan).Contains(songId);
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            _log.Warn($"offline aligner: reading {songId} failed: {e.Message}");
            return false;
        }
    }

    private string KeyOf(string songId)
    {
        StoredLyrics? l = _store.Lyrics(songId);
        StoredSong? s = _store.Song(songId);
        return l is null || s is null ? "" : Key(l, s.FormId);
    }

    private static string Key(StoredLyrics l, string formId) => $"{l.LyricsHash}\n{l.AudioKey}\n{l.PlanHash}\n{formId}\n{(int)l.Wants}";

    /// <summary>Removes a song that was just timed (or no longer needs it) from the queue, keeping the file in step.</summary>
    private void DropQueued(string songId)
    {
        bool removed;
        lock (_lock) removed = _queue.RemoveAll(q => q.SongId == songId) > 0;
        if (removed)
        {
            SaveQueue();
            Show(s => s with { Waiting = QueuedCount }, force: false);
        }
        _queueDirty = true;
    }

    // ---- The queue's file

    private string QueueFile => Path.Combine(_store.Root, QueueFileName);

    private void LoadQueue()
    {
        try
        {
            string path = QueueFile;
            if (!File.Exists(path)) return;
            SavedQueue? saved = JsonSerializer.Deserialize<SavedQueue>(File.ReadAllText(path));
            if (saved?.Songs is null) return;
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (SavedSong song in saved.Songs)
            {
                if (song.Id.Length == 0 || !seen.Add(song.Id)) continue;
                _queue.Add(new QueuedSong(song.Id, song.Key ?? ""));
            }
            _log.Info($"offline aligner: {_queue.Count} song(s) in the saved queue");
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException)
        {
            _log.Warn("offline aligner: the saved queue doesn't read: " + e.Message);
        }
    }

    /// <summary>Writes the queue beside the library, atomically (a crash mid-write leaves the old one).</summary>
    private void SaveQueue()
    {
        SavedQueue saved;
        lock (_lock) saved = new SavedQueue(_queue.Select(q => new SavedSong(q.SongId, q.Key)).ToArray());
        string path = QueueFile;
        try
        {
            Directory.CreateDirectory(_store.Root);
            string temp = path + ".tmp";
            File.WriteAllText(temp, JsonSerializer.Serialize(saved));
            File.Move(temp, path, overwrite: true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or NotSupportedException)
        {
            _log.Warn("offline aligner: couldn't save its queue: " + e.Message);
        }
    }

    private sealed record QueuedSong(string SongId, string Key);

    private sealed record SavedQueue(IReadOnlyList<SavedSong> Songs);

    private sealed record SavedSong(string Id, string Key);

    // ---- One song

    private void TimeSong(string songId, int waiting)
    {
        StoredLyrics? lyrics = _store.Lyrics(songId);
        StoredSong? song = _store.Song(songId);
        StoredForm? form = song is null ? null : _store.Form(song.FormId);
        if (lyrics is null || song is null || form is null || lyrics.Wants == LibAlignWants.No)
        {
            DropQueued(songId);
            return;
        }
        string key = Key(lyrics, form.FormId);
        Show(s => s with { State = OfflineAlignerState.Working, Waiting = waiting, SongId = songId, Title = song.Title, Step = OfflineStep.Decoding, Progress = 0 }, force: true);
        var cts = new CancellationTokenSource();
        lock (_lock) _step = cts;
        using var watch = new Timer(_ =>
        {
            if (ShouldYield() is not null) { try { cts.Cancel(); } catch (ObjectDisposedException) { } }
        }, null, YieldCheckMs, YieldCheckMs);
        string prefix;
        lock (_lock) prefix = Path.Combine(_workDirectory, $"offline{Environment.ProcessId}-{++_nextFile}");
        var started = DateTime.UtcNow;
        try
        {
            Directory.CreateDirectory(_workDirectory);
            LibResultMessage? result = Run(lyrics, song, form, prefix, cts.Token);
            if (result is null) return; // the lyrics changed meanwhile
            _done++;
            _log.Info($"offline aligner: timed {songId} ({song.Title}) in {(DateTime.UtcNow - started).TotalSeconds:0.0} s" +
                      $"{(result.UsedVocals ? " on the vocals" : "")}, {result.ByReadings.Count} piece(s)" +
                      $"{(result.AsWritten is not null ? ", as written too" : "")}");
            Show(s => s with { Done = _done, LastProblem = "" }, force: true);
        }
        catch (OperationCanceledException) when (_disposed || cts.IsCancellationRequested || ShouldYield() is not null)
        {
            string why = _disposed ? "closing" : ShouldYield() ?? "cancelled";
            _log.Info($"offline aligner: {songId} put back ({why})");
        }
        catch (Exception e)
        {
            _log.Warn($"offline aligner: {songId} ({song.Title}) failed: {e.Message}");
            lock (_lock) _failed[songId] = key;
            Show(s => s with { LastProblem = $"{song.Title}: {e.Message}" }, force: true);
        }
        finally
        {
            lock (_lock) _step = null;
            cts.Dispose();
            foreach (string suffix in new[] { ".in.pcm", ".a16.pcm", ".vocals.pcm", ".instrumental.pcm" })
            {
                try { File.Delete(prefix + suffix); }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException) { _log.Warn($"offline aligner: couldn't delete {prefix + suffix}: {e.Message}"); }
            }
            _queueDirty = true;
        }
    }

    /// <summary>Why the work should stop now, or null.</summary>
    private string? ShouldYield()
    {
        if (_disposed) return "closing";
        if (_paused) return "paused";
        if (_gate.PhoneFirst || _phoneBusy()) return "the phone's job comes first";
        if (_engine.Status.State != EngineState.Ready) return "the engine isn't ready";
        return null;
    }

    private void CheckYield(CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (ShouldYield() is { } why)
        {
            CancelStep(); // so the song is put back even if what made it give way is over by the time it's caught
            throw new OperationCanceledException(why, token);
        }
    }

    private LibResultMessage? Run(StoredLyrics lyrics, StoredSong song, StoredForm form, string prefix, CancellationToken token)
    {
        string? invalid = OfflineEngineSteps.Validate(lyrics.Plan);
        if (invalid is not null) throw new InvalidOperationException(invalid);
        if (!File.Exists(form.Path)) throw new FileNotFoundException("the song's file isn't there", form.Path);
        bool vocals = lyrics.Wants == LibAlignWants.AlignOnVocals;
        string a16 = prefix + ".a16.pcm";
        var rms = new OfflinePcm.RmsAccumulator();
        long frames16;
        var progress = new StepProgress(this);

        if (!vocals)
        {
            Step(OfflineStep.Decoding, 0);
            frames16 = DecodeTo16k(form, a16, rms, progress, token);
        }
        else
        {
            string stemV = _store.StemsPath(form.FormId, vocals: true), stemI = _store.StemsPath(form.FormId, vocals: false);
            if (!UsableStems(form.FormId, stemV, stemI))
            {
                Step(OfflineStep.Decoding, 0);
                string input = prefix + ".in.pcm";
                (int rate, long frames) = DecodeStereo(form, input, progress, token);
                CheckYield(token);
                Step(OfflineStep.Separating, 0);
                string v = prefix + ".vocals.pcm", i = prefix + ".instrumental.pcm";
                using (EnterEngine(token))
                {
                    _engine.EnsureStartedAsync(token).GetAwaiter().GetResult();
                    CheckYield(token);
                    _engine.SeparateAsync(new SeparateRequest(input, rate, 2, v, i), progress, token).GetAwaiter().GetResult();
                }
                CheckYield(token);
                long want = frames * 4;
                foreach (string stem in new[] { v, i })
                {
                    long length = new FileInfo(stem).Length;
                    if (length != want) throw new InvalidOperationException($"a stem has {length / 4} frames, not {frames}");
                }
                Directory.CreateDirectory(Path.GetDirectoryName(stemV)!);
                File.Move(v, stemV, overwrite: true);
                File.Move(i, stemI, overwrite: true);
                // [want] is already the bytes both files hold (frames × 4, 16-bit stereo): the row keeps that length.
                _store.SetStems(form.FormId, (ulong)want, _clock());
            }
            else
            {
                _store.TouchStems(form.FormId, _clock());
            }
            Step(OfflineStep.Decoding, 0);
            frames16 = StemTo16k(stemV, form.SampleRate, a16, rms, progress, token);
        }
        if (frames16 == 0) throw new InvalidOperationException("no audio");
        if (frames16 > (long)AlignRate * EnhanceJobs.MaxSeconds) throw new InvalidOperationException("longer than 30 minutes");

        CheckYield(token);
        Step(OfflineStep.Aligning, 0);
        IReadOnlyList<AlignPiece> spoken = OfflineEngineSteps.SpokenPieces(lyrics.Plan);
        IReadOnlyList<AlignedPiece> byReadings;
        using (EnterEngine(token))
        {
            _engine.EnsureStartedAsync(token).GetAwaiter().GetResult();
            CheckYield(token);
            byReadings = _engine.AlignAsync(new AlignRequest(a16, AlignRate, 1, spoken), progress, token).GetAwaiter().GetResult();
        }
        OfflineEngineSteps.CheckAnswer(spoken, byReadings);
        CheckYield(token);

        // As the phone's alignOnPc: with readings, the units as written go too (when the engine said how sure it was);
        // a failure there leaves the readings alone.
        IReadOnlyList<AlignedPiece>? asWritten = null;
        if (OfflineEngineSteps.HasReadings(lyrics.Plan) && byReadings.Any(p => p.Certainty is not null))
        {
            Step(OfflineStep.AligningAsWritten, 0);
            IReadOnlyList<AlignPiece> written = OfflineEngineSteps.WrittenPieces(lyrics.Plan);
            try
            {
                IReadOnlyList<AlignedPiece> answer;
                using (EnterEngine(token))
                    answer = _engine.AlignAsync(new AlignRequest(a16, AlignRate, 1, written), progress, token).GetAwaiter().GetResult();
                OfflineEngineSteps.CheckAnswer(written, answer);
                asWritten = answer;
            }
            catch (Exception e) when (e is not OperationCanceledException)
            {
                _log.Warn($"offline aligner: {song.SongId} as written failed: {e.Message}");
            }
            CheckYield(token);
        }

        Step(OfflineStep.Storing, 0);
        string fingerprint = Fingerprint.Of(form.Path) ?? form.Fingerprint;
        EngineStatus status = _engine.Status;
        // The lyrics may have changed while this ran: a result for keys no longer wanted would replace nothing useful.
        StoredLyrics? now = _store.Lyrics(song.SongId);
        if (now is null || now.LyricsHash != lyrics.LyricsHash || now.AudioKey != lyrics.AudioKey || now.PlanHash != lyrics.PlanHash || now.Wants == LibAlignWants.No)
        {
            _log.Info($"offline aligner: {song.SongId}'s lyrics changed while it was timed; dropped");
            return null;
        }
        // A queue cleared while this was finishing keeps its word: nothing is written for a cancelled step.
        token.ThrowIfCancellationRequested();
        var result = new LibResultMessage(song.SongId, lyrics.LyricsHash, lyrics.AudioKey, lyrics.Language, vocals, fingerprint,
            status.AlignerVersion, vocals ? status.SeparatorVersion : "", lyrics.PlanHash, (ulong)_clock().ToUnixTimeMilliseconds(),
            byReadings, asWritten, rms.Frames.ToArray());
        _store.AddResult(result);
        DropQueued(song.SongId);
        // The PC's own word timing, shown at once when the song plays here (the phone's final words win later).
        AlignFinish.FinishAndStore(_store, result, _log);
        if (vocals)
        {
            try { _store.EvictStems(_stemsCap); }
            catch (Exception e) when (e is IOException or InvalidOperationException) { _log.Warn("offline aligner: evicting stems: " + e.Message); }
        }
        Step(OfflineStep.Storing, 1);
        return result;
    }

    /// <summary>Holds the engine for one step (released between steps; a phone job waiting gets it first).</summary>
    private IDisposable EnterEngine(CancellationToken token)
    {
        try
        {
            return _gate.EnterOfflineAsync(token).GetAwaiter().GetResult();
        }
        catch (OperationCanceledException)
        {
            CancelStep(); // gave way: the song is put back, not failed
            throw;
        }
    }

    private bool UsableStems(string formId, string vocals, string instrumental)
    {
        if (!_store.HasStems(formId)) return false;
        try
        {
            var v = new FileInfo(vocals);
            var i = new FileInfo(instrumental);
            if (v.Exists && i.Exists && v.Length > 0 && v.Length % 4 == 0 && v.Length == i.Length) return true;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
        _store.RemoveStems(formId);
        return false;
    }

    // ---- Audio (as the phone's AudioScratch)

    /// <summary>Reads the stored file as stereo floats (mono doubled, more than two channels: the first two), whole chunks.</summary>
    private IEnumerable<float[]> StereoChunks(IAudioFileDecoder decoder, Action<long> progress, CancellationToken token)
    {
        int ch = decoder.Channels;
        var buf = new float[ChunkFrames * ch];
        long read = 0;
        while (true)
        {
            CheckYield(token);
            int n = decoder.Read(buf, ChunkFrames);
            if (n <= 0) yield break;
            read += n;
            if ((ulong)read > (ulong)decoder.SampleRate * EnhanceJobs.MaxSeconds) throw new InvalidOperationException("longer than 30 minutes");
            var stereo = new float[n * 2];
            for (int f = 0; f < n; f++)
            {
                float l = buf[f * ch];
                float r = ch >= 2 ? buf[f * ch + 1] : l;
                stereo[2 * f] = l;
                stereo[2 * f + 1] = r;
            }
            progress(read);
            yield return stereo;
        }
    }

    private IAudioFileDecoder Open(StoredForm form)
    {
        IAudioFileDecoder d = _decoders.Open(form.Path, form.DecoderOffset);
        if (d.SampleRate is < 8000 or > 192000 || d.Channels < 1)
        {
            int rate = d.SampleRate, channels = d.Channels;
            d.Dispose();
            throw new InvalidOperationException($"{channels} channels at {rate} Hz");
        }
        return d;
    }

    /// <summary>The stored file at 16 kHz mono, 16-bit, into <paramref name="path"/>; its envelope into <paramref name="rms"/>.</summary>
    private long DecodeTo16k(StoredForm form, string path, OfflinePcm.RmsAccumulator rms, StepProgress progress, CancellationToken token)
    {
        using IAudioFileDecoder d = Open(form);
        long total = Math.Max(1, d.Frames);
        var resampler = new OfflineResampler(2, d.SampleRate, AlignRate);
        using var sink = new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.Read, 1 << 16);
        long written = 0;
        foreach (float[] chunk in StereoChunks(d, f => progress.Report((float)Math.Min(1, f / (double)total)), token))
            written += WriteMono(resampler.Push(chunk), sink, rms);
        written += WriteMono(resampler.Finish(), sink, rms);
        return written;
    }

    /// <summary>The stored file at its own rate, stereo 16-bit (the separator's input, as the phone sends a separation job).</summary>
    private (int Rate, long Frames) DecodeStereo(StoredForm form, string path, StepProgress progress, CancellationToken token)
    {
        using IAudioFileDecoder d = Open(form);
        long total = Math.Max(1, d.Frames);
        using var sink = new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.Read, 1 << 16);
        long frames = 0;
        byte[] bytes = Array.Empty<byte>();
        foreach (float[] chunk in StereoChunks(d, f => progress.Report((float)Math.Min(1, f / (double)total)), token))
        {
            if (bytes.Length < chunk.Length * 2) bytes = new byte[chunk.Length * 2];
            for (int i = 0; i < chunk.Length; i++) BinaryPrimitives.WriteInt16LittleEndian(bytes.AsSpan(i * 2), OfflinePcm.ToPcm16(chunk[i]));
            sink.Write(bytes, 0, chunk.Length * 2);
            frames += chunk.Length / 2;
        }
        if (frames == 0) throw new InvalidOperationException("no audio");
        return (d.SampleRate, frames);
    }

    /// <summary>A stem (16-bit stereo at <paramref name="rate"/>) at 16 kHz mono, as the phone's <c>AudioScratch.fromStem</c>.</summary>
    private long StemTo16k(string stem, uint rate, string path, OfflinePcm.RmsAccumulator rms, StepProgress progress, CancellationToken token)
    {
        if (rate is < 8000 or > 192000) throw new InvalidOperationException($"the stems' rate of {rate} Hz");
        var resampler = new OfflineResampler(2, (int)rate, AlignRate);
        using var input = new FileStream(stem, FileMode.Open, FileAccess.Read, FileShare.Read, 1 << 16);
        using var sink = new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.Read, 1 << 16);
        long totalFrames = input.Length / 4;
        var bytes = new byte[ChunkFrames * 4];
        long at = 0, written = 0;
        while (at < totalFrames)
        {
            CheckYield(token);
            int want = (int)Math.Min(ChunkFrames, totalFrames - at);
            input.ReadExactly(bytes, 0, want * 4);
            var floats = new float[want * 2];
            for (int i = 0; i < floats.Length; i++) floats[i] = BinaryPrimitives.ReadInt16LittleEndian(bytes.AsSpan(i * 2)) / 32768f;
            written += WriteMono(resampler.Push(floats), sink, rms);
            at += want;
            progress.Report((float)(at / (double)Math.Max(1, totalFrames)));
        }
        written += WriteMono(resampler.Finish(), sink, rms);
        return written;
    }

    private static long WriteMono(float[] stereo, Stream sink, OfflinePcm.RmsAccumulator rms)
    {
        if (stereo.Length < 2) return 0;
        short[] mono = OfflinePcm.StereoToMono16(stereo);
        var bytes = new byte[mono.Length * 2];
        for (int i = 0; i < mono.Length; i++)
        {
            BinaryPrimitives.WriteInt16LittleEndian(bytes.AsSpan(i * 2), mono[i]);
            rms.Add(mono[i]);
        }
        sink.Write(bytes);
        return mono.Length;
    }

    // ---- The window

    private void Step(OfflineStep step, double progress) =>
        Show(s => s with { Step = step, Progress = progress }, force: Snapshot.Step != step);

    private void Show(Func<OfflineAlignerSnapshot, OfflineAlignerSnapshot> change, bool force)
    {
        bool changed;
        lock (_lock)
        {
            var next = change(_snapshot);
            changed = next != _snapshot;
            _snapshot = next;
        }
        if (!changed) return;
        long now = Environment.TickCount64;
        if (!force && now - Interlocked.Read(ref _lastChanged) < 200) return;
        Interlocked.Exchange(ref _lastChanged, now);
        try { Changed?.Invoke(); }
        catch (Exception e) { _log.Error("offline aligner: a display handler failed", e); }
    }

    /// <summary>The engine's progress, on the caller's thread, into the snapshot.</summary>
    private sealed class StepProgress(OfflineAligner owner) : IProgress<float>
    {
        public void Report(float value) => owner.Show(s => s with { Progress = Math.Clamp(value, 0, 1) }, force: false);
    }

    private void CancelStep()
    {
        CancellationTokenSource? cts;
        lock (_lock) cts = _step;
        try { cts?.Cancel(); } catch (ObjectDisposedException) { }
    }

    /// <summary>Work files a crash left behind (only this app writes there).</summary>
    public static void CleanWorkDirectory(string workDirectory, IBridgeLog log)
    {
        if (!Directory.Exists(workDirectory)) return;
        foreach (string f in Directory.EnumerateFiles(workDirectory, "offline*.pcm*"))
        {
            try { File.Delete(f); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { log.Warn($"offline aligner: couldn't delete {f}: {e.Message}"); }
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        CancelStep();
        _unhook?.Invoke();
        _extraUnhook?.Invoke();
        try { _wake.Set(); } catch (ObjectDisposedException) { }
        _worker?.Join(TimeSpan.FromSeconds(5));
        _wake.Dispose();
    }
}

/// <summary>
/// The engine calls as the phone's jobs make them (EnhanceJobs and the phone's <c>PcAlignPlan</c>): the pieces a plan
/// sends by readings and as written, the limits a job is held to, and the check of an answer against its pieces.
/// </summary>
public static class OfflineEngineSteps
{
    private const int MaxPieces = 64;
    private const int MaxUnits = 8000;
    private const uint MaxPieceMs = 300_000;

    /// <summary>The plan's pieces with their spoken units (what the aligner hears: readings).</summary>
    public static IReadOnlyList<AlignPiece> SpokenPieces(IReadOnlyList<LibPlanPiece> plan) =>
        plan.Select(p => new AlignPiece(p.FromMs, p.ToMs, p.Units.Select(u => u.Spoken).ToArray())).ToArray();

    /// <summary>The plan's pieces as written (<c>PcAlignPlan.writtenPieces</c>: the clean text, which is the spoken one when the same).</summary>
    public static IReadOnlyList<AlignPiece> WrittenPieces(IReadOnlyList<LibPlanPiece> plan) =>
        plan.Select(p => new AlignPiece(p.FromMs, p.ToMs, p.Units.Select(u => u.Clean.Length > 0 ? u.Clean : u.Spoken).ToArray())).ToArray();

    /// <summary>Some units are read differently from how they're written (<c>PcAlignPlan.readings</c>).</summary>
    public static bool HasReadings(IReadOnlyList<LibPlanPiece> plan) =>
        plan.Any(p => p.Units.Any(u => u.Clean.Length > 0 && u.Clean != u.Spoken));

    /// <summary>Why a plan can't be run (as a JOB with it would be refused), or null.</summary>
    public static string? Validate(IReadOnlyList<LibPlanPiece> plan)
    {
        if (plan.Count is 0 or > MaxPieces) return $"{plan.Count} pieces";
        if (plan.Sum(p => p.Units.Count) > MaxUnits) return "too many units";
        if (plan.Any(p => p.ToMs <= p.FromMs || p.ToMs - p.FromMs > MaxPieceMs)) return "a piece longer than 5 minutes, or empty";
        if (plan.Any(p => p.Units.Count == 0)) return "a piece without units";
        return null;
    }

    /// <summary>The engine's answer has a piece per piece and a time per unit (as EnhanceJobs checks it).</summary>
    public static void CheckAnswer(IReadOnlyList<AlignPiece> pieces, IReadOnlyList<AlignedPiece> answer)
    {
        if (answer.Count != pieces.Count || answer.Where((p, i) => p.Times.Count != pieces[i].Units.Count).Any())
            throw new InvalidOperationException("the engine's answer doesn't match the pieces");
    }
}
