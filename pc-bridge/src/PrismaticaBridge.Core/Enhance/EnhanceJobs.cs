using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Enhance;

/// <summary>Where a job is, for the window.</summary>
public enum JobPhase
{
    /// <summary>Its audio is coming from the phone.</summary>
    Receiving,
    /// <summary>Another job is running.</summary>
    Waiting,
    /// <summary>The engine is starting for it.</summary>
    Starting,
    Working,
    /// <summary>Its stems are going back to the phone.</summary>
    Sending,
}

/// <summary>The job the window shows (the one running, else the next), and how many others there are.</summary>
public sealed record JobSnapshot(JobKind Kind, string Title, JobPhase Phase, double Progress, int Others)
{
    /// <summary>"Separating vocals: Song — receiving the song, 40 % (1 more waiting)".</summary>
    public string Describe()
    {
        string what = Kind == JobKind.Separate ? "Separating vocals" : "Timing lyrics";
        string song = Title.Length > 0 ? $": {Title}" : "";
        string phase = Phase switch
        {
            JobPhase.Receiving => $"receiving the song, {Progress:0%}",
            JobPhase.Waiting => "waiting",
            JobPhase.Starting => "starting the engine",
            JobPhase.Working => $"{Progress:0%}",
            _ => $"sending the result, {Progress:0%}",
        };
        string more = Others > 0 ? $" ({Others} more waiting)" : "";
        return $"{what}{song} — {phase}{more}";
    }

    /// <summary>The bar for it: null while it waits (nothing moves).</summary>
    public double? Bar => Phase is JobPhase.Waiting or JobPhase.Starting ? null : Math.Clamp(Progress, 0, 1);
}

/// <summary>
/// The engine is one (one GPU, one helper): whoever calls it holds this gate, so the phone's jobs and the offline
/// aligner never run engine calls at once. The phone comes first: while a phone job waits for or holds the gate,
/// <see cref="PhoneFirst"/> is true and the offline side doesn't get in (it gives way: <see cref="PhoneWants"/> tells
/// it to cancel what it's running).
/// </summary>
public sealed class EngineGate
{
    private readonly SemaphoreSlim _gate = new(1, 1);
    private int _phone;

    /// <summary>A phone job is waiting for the engine (raised on its thread, before it waits).</summary>
    public event Action? PhoneWants;

    /// <summary>A phone job waits for or holds the engine.</summary>
    public bool PhoneFirst => Volatile.Read(ref _phone) > 0;

    /// <summary>For a phone job: waits for the engine (the offline side is told to give way), released by disposing.</summary>
    public async Task<IDisposable> EnterPhoneAsync(CancellationToken token)
    {
        Interlocked.Increment(ref _phone);
        try
        {
            PhoneWants?.Invoke();
            await _gate.WaitAsync(token).ConfigureAwait(false);
        }
        catch
        {
            Interlocked.Decrement(ref _phone);
            throw;
        }
        return new Release(this, phone: true);
    }

    /// <summary>For the offline aligner: waits for the engine, but gives way (throws <see cref="OperationCanceledException"/>) to a phone job.</summary>
    public async Task<IDisposable> EnterOfflineAsync(CancellationToken token)
    {
        if (PhoneFirst) throw new OperationCanceledException("the phone's job comes first", token);
        await _gate.WaitAsync(token).ConfigureAwait(false);
        if (PhoneFirst)
        {
            _gate.Release();
            throw new OperationCanceledException("the phone's job comes first", token);
        }
        return new Release(this, phone: false);
    }

    private sealed class Release(EngineGate owner, bool phone) : IDisposable
    {
        private int _done;

        public void Dispose()
        {
            if (Interlocked.Exchange(ref _done, 1) != 0) return;
            if (phone) Interlocked.Decrement(ref owner._phone);
            owner._gate.Release();
        }
    }
}

/// <summary>Where a job's answers go: the phone's connection (or a fake in tests).</summary>
public interface IJobLink
{
    /// <summary>Queues a message; false when the connection is closing or closed.</summary>
    bool Send(BridgeMessage message);

    /// <summary>Bytes queued and not yet written: results are paced by it, so they never crowd out the rest.</summary>
    long QueuedBytes { get; }

    bool IsClosed { get; }
}

/// <summary>
/// The PC's side of the phone's enhancement jobs (docs/pc-bridge.md, "Lyrics enhancement on the PC"): JOB and its
/// JOB_AUDIO are written to a work file; once the audio is all in, the job waits its turn (one at a time, the GPU is
/// one) and runs on the engine; its stems (JOB_STEM, paced) or times (JOB_ALIGNED) go back, then JOB_DONE. A job
/// whose connection ends is dropped with its files.
/// </summary>
public sealed class EnhanceJobs : IDisposable
{
    /// <summary>Longest song taken: 30 minutes (more is a mix or a recording, not a song to time).</summary>
    public const int MaxSeconds = 30 * 60;
    /// <summary>Jobs one connection may have at once (queued, receiving or running).</summary>
    public const int MaxJobsPerLink = 4;
    private const int MaxPieces = 64;
    private const int MaxUnits = 8000;
    /// <summary>Stems are sent while the connection has less than this queued.</summary>
    private const long SendWindow = 1024 * 1024;

    private readonly IEnhanceEngine _engine;
    private readonly string _workDirectory;
    private readonly IBridgeLog _log;
    private readonly object _lock = new();
    private readonly Dictionary<(IJobLink Link, uint Id), Job> _jobs = new();
    private readonly Queue<Job> _ready = new();
    private readonly SemaphoreSlim _signal = new(0);
    private readonly CancellationTokenSource _stop = new();
    private readonly Task _worker;
    private int _nextFile;

    public EnhanceJobs(IEnhanceEngine engine, string workDirectory, IBridgeLog log, EngineGate? gate = null)
    {
        _engine = engine;
        _workDirectory = workDirectory;
        _log = log;
        Gate = gate ?? new EngineGate();
        _worker = Task.Run(WorkAsync);
    }

    public IEnhanceEngine Engine => _engine;

    /// <summary>Held around every engine call; the offline aligner shares it (and gives way to the phone's jobs).</summary>
    public EngineGate Gate { get; }

    /// <summary>What the window shows changed (any thread; at most a few times a second while a job moves).</summary>
    public event Action? Changed;
    private long _lastChanged;

    private void RaiseChanged(bool force = false)
    {
        long now = Environment.TickCount64;
        if (!force && now - Interlocked.Read(ref _lastChanged) < 200) return;
        Interlocked.Exchange(ref _lastChanged, now);
        try { Changed?.Invoke(); }
        catch (Exception e) { _log.Error("enhance: a job display handler failed", e); }
    }

    /// <summary>The job running (else the next one), or null with none.</summary>
    public JobSnapshot? Snapshot()
    {
        lock (_lock)
        {
            if (_jobs.Count == 0) return null;
            var shown = _running is { Finished: false } r ? r : _jobs.Values.OrderBy(j => j.Order).First();
            return new JobSnapshot(shown.Message.Kind, shown.Message.Title, shown.Phase, shown.Progress, _jobs.Count - 1);
        }
    }

    private void Move(Job job, JobPhase phase, double progress)
    {
        bool changed = job.Phase != phase;
        job.Phase = phase;
        job.Progress = progress;
        RaiseChanged(force: changed);
    }

    /// <summary>Jobs being received, waiting or running (for tests and the log).</summary>
    public int Count { get { lock (_lock) return _jobs.Count; } }

    private sealed class Job
    {
        public required IJobLink Link { get; init; }
        public required JobMessage Message { get; init; }
        public required string Input { get; init; }
        public required string Prefix { get; init; }
        public FileStream? File;
        public ulong Received;
        public readonly CancellationTokenSource Cancel = new();
        public bool Finished;
        public int FrameBytes => Message.Channels * 2;
        public int Order;
        public volatile JobPhase Phase = JobPhase.Receiving;
        public double Progress;
    }

    // ---- From the phone (the connection's reader thread)

    public void OnJob(IJobLink link, JobMessage m, bool wired)
    {
        string? refusal = Validate(m);
        if (refusal is null && !wired) refusal = "the PC takes jobs only over USB";
        JobResult result = JobResult.Failed;
        if (refusal is null && _engine.Status.State != EngineState.Ready)
        {
            refusal = "the PC's lyrics engine isn't ready";
            result = JobResult.NoEngine;
        }
        Job? job = null;
        lock (_lock)
        {
            if (refusal is null && _jobs.ContainsKey((link, m.JobId))) refusal = $"job {m.JobId} is already here";
            if (refusal is null && _jobs.Keys.Count(k => k.Link == link) >= MaxJobsPerLink) refusal = "too many jobs at once";
            if (refusal is null)
            {
                Directory.CreateDirectory(_workDirectory);
                string prefix = Path.Combine(_workDirectory, $"job{Environment.ProcessId}-{++_nextFile}");
                job = new Job { Link = link, Message = m, Input = prefix + ".in.pcm", Prefix = prefix, Order = _nextFile };
                try
                {
                    job.File = new FileStream(job.Input, FileMode.Create, FileAccess.Write, FileShare.Read, 1 << 16);
                }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException)
                {
                    refusal = $"couldn't write the work file: {e.Message}";
                    job = null;
                }
                if (job is not null) _jobs[(link, m.JobId)] = job;
            }
        }
        if (refusal is not null)
        {
            _log.Info($"enhance: job {m.JobId} ({m.Kind}) refused: {refusal}");
            link.Send(new JobDoneMessage(m.JobId, result, refusal));
            return;
        }
        RaiseChanged(force: true);
        double seconds = m.Frames / (double)m.SampleRate;
        _log.Info($"enhance: job {m.JobId}{(m.Title.Length > 0 ? $" ({m.Title})" : "")}: {m.Kind}, {seconds:0.0} s of audio at {m.SampleRate} Hz, {m.Channels} ch" +
                  (m.Kind == JobKind.Align ? $", {m.Pieces.Count} piece(s), {m.Pieces.Sum(p => p.Units.Count)} units" : ""));
    }

    private static string? Validate(JobMessage m)
    {
        if (m.Kind is not (JobKind.Separate or JobKind.Align)) return $"unknown job kind {(int)m.Kind}";
        if (m.Channels is < 1 or > 2) return $"{m.Channels} channels";
        if (m.SampleRate is < 8000 or > 192000) return $"a sample rate of {m.SampleRate} Hz";
        if (m.Frames == 0) return "no audio";
        if (m.Frames > (ulong)m.SampleRate * MaxSeconds) return "longer than 30 minutes";
        if (m.Kind == JobKind.Align)
        {
            if (m.Pieces.Count is 0 or > MaxPieces) return $"{m.Pieces.Count} pieces";
            if (m.Pieces.Sum(p => p.Units.Count) > MaxUnits) return "too many units";
            if (m.Pieces.Any(p => p.ToMs <= p.FromMs || p.ToMs - p.FromMs > 300_000)) return "a piece longer than 5 minutes, or empty";
        }
        return null;
    }

    public void OnAudio(IJobLink link, JobAudioMessage m)
    {
        Job? job;
        lock (_lock) _jobs.TryGetValue((link, m.JobId), out job);
        if (job is null || job.File is null) return; // cancelled or refused: its audio is dropped
        string? broken = null;
        int frameBytes = job.FrameBytes;
        if (m.FirstFrame != job.Received) broken = $"audio from frame {m.FirstFrame}, expected {job.Received}";
        else if (m.Pcm.Length % frameBytes != 0) broken = "audio that isn't whole frames";
        else if (job.Received + (ulong)(m.Pcm.Length / frameBytes) > job.Message.Frames) broken = "more audio than announced";
        if (broken is null)
        {
            try
            {
                job.File.Write(m.Pcm.Span);
                job.Received += (ulong)(m.Pcm.Length / frameBytes);
            }
            catch (Exception e) when (e is IOException or ObjectDisposedException)
            {
                broken = $"couldn't write the work file: {e.Message}";
            }
        }
        if (broken is not null)
        {
            Finish(job, JobResult.Failed, broken);
            return;
        }
        Move(job, JobPhase.Receiving, job.Received / (double)Math.Max(1, job.Message.Frames));
        if (job.Received == job.Message.Frames)
        {
            try { job.File.Dispose(); } catch (IOException) { }
            job.File = null;
            Enqueue(job);
        }
    }

    public void OnCancel(IJobLink link, uint jobId)
    {
        Job? job;
        lock (_lock) _jobs.TryGetValue((link, jobId), out job);
        if (job is null) return;
        _log.Info($"enhance: job {jobId} cancelled by the phone");
        // A running job ends through its engine call (which sends JOB_DONE 2); one not running yet ends here.
        job.Cancel.Cancel();
        bool running;
        lock (_lock) running = _running == job;
        if (!running) Finish(job, JobResult.Cancelled, "");
    }

    /// <summary>The connection ended: its jobs go, with their files (nothing can be sent to it now).</summary>
    public void Drop(IJobLink link)
    {
        List<Job> gone;
        lock (_lock) gone = _jobs.Where(kv => kv.Key.Link == link).Select(kv => kv.Value).ToList();
        foreach (var job in gone)
        {
            job.Cancel.Cancel();
            Finish(job, null, "");
        }
        if (gone.Count > 0) _log.Info($"enhance: {gone.Count} job(s) dropped with their connection");
    }

    // ---- The work (one at a time)

    private Job? _running;

    private void Enqueue(Job job)
    {
        lock (_lock)
        {
            if (job.Finished) return;
            _ready.Enqueue(job);
        }
        Move(job, JobPhase.Waiting, 0);
        if (_engine.Status.State != EngineState.Ready || _running is not null)
            job.Link.Send(new JobProgressMessage(job.Message.JobId, JobStage.WaitingForEngine, 0));
        _signal.Release();
    }

    private async Task WorkAsync()
    {
        while (!_stop.IsCancellationRequested)
        {
            try { await _signal.WaitAsync(_stop.Token).ConfigureAwait(false); }
            catch (OperationCanceledException) { return; }
            Job? job;
            lock (_lock)
            {
                if (!_ready.TryDequeue(out job)) continue;
                if (job.Finished) continue;
                _running = job;
            }
            try
            {
                await RunAsync(job).ConfigureAwait(false);
            }
            catch (Exception e)
            {
                _log.Error($"enhance: job {job.Message.JobId} failed unexpectedly", e);
                Finish(job, JobResult.Failed, e.Message);
            }
            finally
            {
                lock (_lock) _running = null;
            }
        }
    }

    private async Task RunAsync(Job job)
    {
        var m = job.Message;
        var token = CancellationTokenSource.CreateLinkedTokenSource(job.Cancel.Token, _stop.Token).Token;
        var started = DateTime.UtcNow;
        long lastSent = 0;
        var progress = new SyncProgress(f =>
        {
            // At most ten a second: the phone's bar needs no more.
            long now = Environment.TickCount64;
            if (now - Interlocked.Read(ref lastSent) < 100 && f < 1) return;
            Interlocked.Exchange(ref lastSent, now);
            job.Link.Send(new JobProgressMessage(m.JobId, JobStage.Working, Math.Clamp(f, 0, 1)));
            Move(job, JobPhase.Working, Math.Clamp(f, 0, 1));
        });
        try
        {
            Move(job, JobPhase.Starting, 0);
            // The engine is the phone's until the answer is in (the offline aligner gives way meanwhile); sending
            // stems back doesn't need it.
            var gate = await Gate.EnterPhoneAsync(token).ConfigureAwait(false);
            try
            {
                await _engine.EnsureStartedAsync(token).ConfigureAwait(false);
                job.Link.Send(new JobProgressMessage(m.JobId, JobStage.Working, 0));
                Move(job, JobPhase.Working, 0);
            }
            catch
            {
                gate.Dispose();
                throw;
            }
            if (m.Kind == JobKind.Separate)
            {
                string vocals = job.Prefix + ".vocals.pcm", instrumental = job.Prefix + ".instrumental.pcm";
                using (gate)
                    await _engine.SeparateAsync(new SeparateRequest(job.Input, (int)m.SampleRate, m.Channels, vocals, instrumental), progress, token).ConfigureAwait(false);
                double took = (DateTime.UtcNow - started).TotalSeconds;
                _log.Info($"enhance: job {m.JobId} separated in {took:0.0} s; sending the stems");
                SendStem(job, JobStemKind.Vocals, vocals, token);
                SendStem(job, JobStemKind.Instrumental, instrumental, token);
                Finish(job, JobResult.Done, "");
            }
            else
            {
                IReadOnlyList<AlignedPiece> pieces;
                using (gate)
                    pieces = await _engine.AlignAsync(new AlignRequest(job.Input, (int)m.SampleRate, m.Channels, m.Pieces), progress, token).ConfigureAwait(false);
                if (pieces.Count != m.Pieces.Count || pieces.Where((p, i) => p.Times.Count != m.Pieces[i].Units.Count).Any())
                    throw new InvalidOperationException("the engine's answer doesn't match the job's pieces");
                double took = (DateTime.UtcNow - started).TotalSeconds;
                _log.Info($"enhance: job {m.JobId} aligned in {took:0.0} s (confidence {string.Join(", ", pieces.Select(p => p.Confidence.ToString("0.00")))})");
                job.Link.Send(new JobAlignedMessage(m.JobId, pieces));
                Finish(job, JobResult.Done, "");
            }
        }
        catch (OperationCanceledException)
        {
            Finish(job, JobResult.Cancelled, "");
        }
        catch (Exception e)
        {
            _log.Warn($"enhance: job {m.JobId} failed: {e.Message}");
            Finish(job, JobResult.Failed, e.Message);
        }
    }

    /// <summary>A stem file, whole frames of at most 1 MiB a message, sent while the connection has room.</summary>
    private void SendStem(Job job, JobStemKind stem, string path, CancellationToken token)
    {
        int frameBytes = job.FrameBytes;
        int chunk = ProtocolConstants.MaxJobPcm / frameBytes * frameBytes;
        ulong expected = job.Message.Frames;
        using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1 << 16);
        if ((ulong)file.Length != expected * (ulong)frameBytes)
            throw new InvalidOperationException($"the {stem} stem has {file.Length / frameBytes} frames, not {expected}");
        var buffer = new byte[chunk];
        ulong frame = 0;
        long total = file.Length, sent = 0;
        while (frame < expected)
        {
            while (job.Link.QueuedBytes > SendWindow)
            {
                token.ThrowIfCancellationRequested();
                if (job.Link.IsClosed) throw new OperationCanceledException();
                Thread.Sleep(5);
            }
            token.ThrowIfCancellationRequested();
            int n = ReadFull(file, buffer);
            if (n == 0) break;
            if (!job.Link.Send(new JobStemMessage(job.Message.JobId, stem, frame, buffer.AsMemory(0, n).ToArray())))
                throw new OperationCanceledException();
            frame += (ulong)(n / frameBytes);
            sent += n;
            float part = stem == JobStemKind.Vocals ? 0 : 0.5f;
            job.Link.Send(new JobProgressMessage(job.Message.JobId, JobStage.Sending, part + 0.5f * sent / Math.Max(1, total)));
            Move(job, JobPhase.Sending, part + 0.5 * sent / Math.Max(1, total));
        }
    }

    private static int ReadFull(Stream s, byte[] buffer)
    {
        int read = 0;
        while (read < buffer.Length)
        {
            int n = s.Read(buffer, read, buffer.Length - read);
            if (n <= 0) break;
            read += n;
        }
        return read;
    }

    /// <summary>Ends a job once: JOB_DONE (unless <paramref name="result"/> is null: no one to tell), files deleted.</summary>
    private void Finish(Job job, JobResult? result, string message)
    {
        lock (_lock)
        {
            if (job.Finished) return;
            job.Finished = true;
            _jobs.Remove((job.Link, job.Message.JobId));
        }
        try { job.File?.Dispose(); } catch (IOException) { }
        job.File = null;
        if (result is { } r) job.Link.Send(new JobDoneMessage(job.Message.JobId, r, message));
        RaiseChanged(force: true);
        foreach (string suffix in new[] { ".in.pcm", ".vocals.pcm", ".instrumental.pcm" })
        {
            try { File.Delete(job.Prefix + suffix); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { _log.Warn($"enhance: couldn't delete {job.Prefix + suffix}: {e.Message}"); }
        }
    }

    /// <summary>Work files a crash left behind (only this app writes there).</summary>
    public static void CleanWorkDirectory(string workDirectory, IBridgeLog log)
    {
        if (!Directory.Exists(workDirectory)) return;
        foreach (string f in Directory.EnumerateFiles(workDirectory, "job*.pcm*"))
        {
            try { File.Delete(f); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { log.Warn($"enhance: couldn't delete {f}: {e.Message}"); }
        }
    }

    public void Dispose()
    {
        _stop.Cancel();
        List<Job> all;
        lock (_lock) all = _jobs.Values.ToList();
        foreach (var job in all) { job.Cancel.Cancel(); Finish(job, null, ""); }
        try { _worker.Wait(TimeSpan.FromSeconds(2)); } catch (AggregateException) { }
    }

    /// <summary>An IProgress that reports on the caller's thread (Progress&lt;T&gt; would post to a thread pool, out of order).</summary>
    private sealed class SyncProgress(Action<float> report) : IProgress<float>
    {
        public void Report(float value) => report(value);
    }
}
