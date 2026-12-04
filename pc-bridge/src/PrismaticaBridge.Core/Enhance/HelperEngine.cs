using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Enhance;

/// <summary>Where the lyrics engine lives: <c>%LOCALAPPDATA%\PrismaticaBridge\enhance</c>.</summary>
public sealed class EnhancePaths(string root)
{
    public string Root { get; } = root;
    public string Venv => Path.Combine(Root, "venv");
    public string Python => Path.Combine(Venv, "Scripts", "python.exe");
    public string Script => Path.Combine(Root, "prism_enhance.py");
    public string Models => Path.Combine(Root, "models");
    public string Work => Path.Combine(Root, "work");
    /// <summary>Written by a setup whose check passed: the models' versions and the GPU.</summary>
    public string Ready => Path.Combine(Root, "ready.json");
    public string SetupLog => Path.Combine(Root, "setup.log");
    public string HelperLog => Path.Combine(Root, "helper.log");

    public static EnhancePaths ForThisUser() =>
        new(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PrismaticaBridge", "enhance"));
}

/// <summary>What a finished setup recorded (ready.json).</summary>
public sealed record EnhanceInstall(string Separator, string Aligner, string Device)
{
    public static EnhanceInstall? Read(EnhancePaths paths)
    {
        try
        {
            if (!File.Exists(paths.Ready) || !File.Exists(paths.Python) || !File.Exists(paths.Script)) return null;
            var node = JsonNode.Parse(File.ReadAllText(paths.Ready));
            string? s = node?["separator"]?.GetValue<string>(), a = node?["aligner"]?.GetValue<string>();
            if (string.IsNullOrEmpty(s) || string.IsNullOrEmpty(a)) return null;
            return new EnhanceInstall(s, a, node?["device"]?.GetValue<string>() ?? "");
        }
        catch (Exception e) when (e is IOException or JsonException or InvalidOperationException or UnauthorizedAccessException)
        {
            return null;
        }
    }
}

/// <summary>
/// The lyrics engine as a Python process (pc-bridge/enhance/prism_enhance.py): started on the first job, kept while
/// jobs come, stopped after <see cref="IdleStop"/> without one (its models hold ~3 GB of the GPU's memory). It answers
/// JSON lines; its own log (stderr) goes to helper.log.
/// </summary>
public sealed class HelperEngine : IEnhanceEngine, IDisposable
{
    public static readonly TimeSpan IdleStop = TimeSpan.FromMinutes(10);
    private static readonly TimeSpan StartTimeout = TimeSpan.FromMinutes(3);

    private readonly EnhancePaths _paths;
    private readonly IBridgeLog _log;
    private readonly object _lock = new();
    private readonly SemaphoreSlim _starting = new(1, 1);
    private readonly ConcurrentDictionary<long, Pending> _pending = new();
    private readonly Queue<string> _lastErrors = new();
    private EngineStatus _status = EngineStatus.NotSetUp;
    private Process? _process;
    private TaskCompletionSource<JsonNode>? _ready;
    private long _nextId;
    private Timer? _idle;
    private bool _settingUp;

    public HelperEngine(EnhancePaths paths, IBridgeLog log)
    {
        _paths = paths;
        _log = log;
        Refresh();
    }

    public EnhancePaths Paths => _paths;

    public EngineStatus Status { get { lock (_lock) return _status; } }

    public event Action? StatusChanged;

    private void SetStatus(EngineStatus status)
    {
        lock (_lock)
        {
            if (_status == status) return;
            _status = status;
        }
        try { StatusChanged?.Invoke(); }
        catch (Exception e) { _log.Error("enhance: a status handler failed", e); }
    }

    /// <summary>Reads what's installed again (after a setup, or to retry after a failure).</summary>
    public void Refresh(string? failure = null)
    {
        if (_settingUp) return;
        var install = EnhanceInstall.Read(_paths);
        if (install is null) SetStatus(EngineStatus.NotSetUp);
        else if (failure is not null) SetStatus(new EngineStatus(EngineState.Failed, install.Separator, install.Aligner, failure));
        else SetStatus(new EngineStatus(EngineState.Ready, install.Separator, install.Aligner, install.Device));
    }

    /// <summary>A setup is running (it replaces the engine's files): the helper is stopped first.</summary>
    public void BeginSetup()
    {
        _settingUp = true;
        StopProcess("setting up");
        SetStatus(new EngineStatus(EngineState.SettingUp, Detail: "setting up"));
    }

    public void ShowSetup(string detail, double? progress = null) => SetStatus(new EngineStatus(EngineState.SettingUp, Detail: detail, Progress: progress));

    public void EndSetup(string? failure)
    {
        _settingUp = false;
        if (failure is null) Refresh();
        else if (EnhanceInstall.Read(_paths) is null) SetStatus(new EngineStatus(EngineState.NotSetUp, Detail: failure));
        else Refresh(failure);
    }

    // ---- The process

    public async Task EnsureStartedAsync(CancellationToken token)
    {
        await _starting.WaitAsync(token).ConfigureAwait(false);
        try
        {
            if (_process is { HasExited: false } && _ready is { Task.IsCompletedSuccessfully: true }) return;
            if (EnhanceInstall.Read(_paths) is not { } install) throw new InvalidOperationException("the lyrics engine isn't set up on this PC");
            StopProcess(null);
            // The helper is the app's own: a newer bridge brings a newer one, written over what the setup put there.
            try { UpdateHelper(); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { _log.Warn($"enhance: couldn't update the helper: {e.Message}"); }
            // Still "ready" for the phone while it starts (a job is already waiting on it, and the next ones should
            // come here too, not to the phone's own engine): starting is this side's business.
            _log.Info("enhance: starting the engine");
            var ready = new TaskCompletionSource<JsonNode>(TaskCreationOptions.RunContinuationsAsynchronously);
            _ready = ready;
            var started = Stopwatch.StartNew();
            var p = new Process
            {
                StartInfo = new ProcessStartInfo(_paths.Python)
                {
                    ArgumentList = { "-I", _paths.Script, "--models", _paths.Models },
                    WorkingDirectory = _paths.Root,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardInput = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                    StandardInputEncoding = new UTF8Encoding(false),
                    StandardOutputEncoding = Encoding.UTF8,
                    StandardErrorEncoding = Encoding.UTF8,
                },
                EnableRaisingEvents = true,
            };
            p.Exited += (_, _) => OnExited(p);
            if (!p.Start()) throw new InvalidOperationException("the lyrics engine didn't start");
            _process = p;
            StartReaders(p, ready);
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
            timeout.CancelAfter(StartTimeout);
            JsonNode hello;
            try
            {
                hello = await ready.Task.WaitAsync(timeout.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!token.IsCancellationRequested)
            {
                StopProcess("it took too long to start");
                Refresh("it took too long to start");
                throw new InvalidOperationException("the lyrics engine took too long to start");
            }
            if (hello["fatal"] is { } fatal)
            {
                string why = fatal.GetValue<string>();
                StopProcess(null);
                Refresh(why);
                throw new InvalidOperationException(why);
            }
            string device = hello["device"]?.GetValue<string>() ?? install.Device;
            _log.Info($"enhance: engine ready on {device} in {started.Elapsed.TotalSeconds:0.0} s " +
                      $"(torch {hello["torch"]?.GetValue<string>()}, {hello["separator"]?.GetValue<string>()}, {hello["aligner"]?.GetValue<string>()})");
            SetStatus(new EngineStatus(EngineState.Ready, install.Separator, install.Aligner, device));
            TouchIdle();
        }
        finally
        {
            _starting.Release();
        }
    }

    /** Writes the app's helper over the installed one when they differ. */
    private void UpdateHelper()
    {
        using var stream = typeof(HelperEngine).Assembly.GetManifestResourceStream("enhance/prism_enhance.py");
        if (stream is null) return;
        using var buffer = new MemoryStream();
        stream.CopyTo(buffer);
        byte[] ours = buffer.ToArray();
        if (File.Exists(_paths.Script) && File.ReadAllBytes(_paths.Script).AsSpan().SequenceEqual(ours)) return;
        EnhanceSetup.WriteResource("enhance/prism_enhance.py", _paths.Script);
        _log.Info("enhance: helper updated to this bridge's");
    }

    private void StartReaders(Process p, TaskCompletionSource<JsonNode> ready)
    {
        var stdout = new Thread(() =>
        {
            try
            {
                string? line;
                while ((line = p.StandardOutput.ReadLine()) is not null)
                {
                    JsonNode? node;
                    try { node = JsonNode.Parse(line); }
                    catch (JsonException) { _log.Warn($"enhance: not an answer: {Trim(line)}"); continue; }
                    if (node is null) continue;
                    if (node["ready"] is not null || node["fatal"] is not null) { ready.TrySetResult(node); continue; }
                    long id = node["id"]?.GetValue<long>() ?? -1;
                    if (!_pending.TryGetValue(id, out var pending)) continue;
                    if (node["progress"] is { } progress) { pending.Progress.Report(progress.GetValue<float>()); continue; }
                    _pending.TryRemove(id, out _);
                    pending.Answer.TrySetResult(node);
                }
            }
            catch (Exception e) when (e is IOException or ObjectDisposedException or InvalidOperationException) { }
        }) { IsBackground = true, Name = "Enhance helper stdout" };
        var stderr = new Thread(() =>
        {
            try
            {
                using var log = OpenHelperLog();
                string? line;
                while ((line = p.StandardError.ReadLine()) is not null)
                {
                    log?.WriteLine(line);
                    if (line.Contains("Error", StringComparison.Ordinal) || line.StartsWith("[prism-enhance]", StringComparison.Ordinal))
                    {
                        lock (_lastErrors)
                        {
                            _lastErrors.Enqueue(Trim(line));
                            while (_lastErrors.Count > 6) _lastErrors.Dequeue();
                        }
                    }
                }
            }
            catch (Exception e) when (e is IOException or ObjectDisposedException or InvalidOperationException) { }
        }) { IsBackground = true, Name = "Enhance helper stderr" };
        stdout.Start();
        stderr.Start();
    }

    private StreamWriter? OpenHelperLog()
    {
        try
        {
            var info = new FileInfo(_paths.HelperLog);
            if (info.Exists && info.Length > 4 * 1024 * 1024) File.Move(info.FullName, info.FullName + ".1", overwrite: true);
            var w = new StreamWriter(_paths.HelperLog, append: true, new UTF8Encoding(false)) { AutoFlush = true };
            w.WriteLine($"---- {DateTime.Now:yyyy-MM-dd HH:mm:ss} engine started");
            return w;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return null;
        }
    }

    private static string Trim(string s) => s.Length > 300 ? s[..300] + "…" : s;

    private void OnExited(Process p)
    {
        int code;
        try { code = p.ExitCode; } catch (InvalidOperationException) { code = -1; }
        bool expected;
        lock (_lock)
        {
            expected = _process != p || _stopping;
            if (_process == p) _process = null;
        }
        _ready?.TrySetResult(JsonNode.Parse("{\"fatal\":\"the lyrics engine stopped as it started\"}")!);
        string last;
        lock (_lastErrors) last = _lastErrors.LastOrDefault() ?? "";
        foreach (var (id, pending) in _pending)
        {
            if (_pending.TryRemove(id, out _))
                pending.Answer.TrySetException(new InvalidOperationException($"the lyrics engine stopped (exit {code}){(last.Length > 0 ? ": " + last : "")}"));
        }
        if (!expected)
        {
            _log.Warn($"enhance: the engine exited unexpectedly (code {code}){(last.Length > 0 ? ": " + last : "")}");
            // The next job starts it again; the phone is told it's ready (it is, as far as the install goes).
            Refresh();
        }
    }

    private volatile bool _stopping;

    private void StopProcess(string? why)
    {
        Process? p;
        lock (_lock)
        {
            p = _process;
            _process = null;
            _idle?.Dispose();
            _idle = null;
        }
        if (p is null) return;
        _stopping = true;
        try
        {
            if (!p.HasExited)
            {
                if (why is not null) _log.Info($"enhance: stopping the engine ({why})");
                try { p.StandardInput.WriteLine("{\"op\":\"quit\"}"); p.StandardInput.Flush(); }
                catch (Exception e) when (e is IOException or InvalidOperationException) { }
                if (!p.WaitForExit(3000)) p.Kill(entireProcessTree: true);
            }
        }
        catch (Exception e) when (e is InvalidOperationException or System.ComponentModel.Win32Exception)
        {
            _log.Warn($"enhance: stopping the engine: {e.Message}");
        }
        finally
        {
            _stopping = false;
            p.Dispose();
        }
    }

    private void TouchIdle()
    {
        lock (_lock)
        {
            _idle?.Dispose();
            _idle = new Timer(_ =>
            {
                if (!_pending.IsEmpty) { TouchIdle(); return; }
                StopProcess($"no job for {IdleStop.TotalMinutes:0} minutes");
                // Still ready: the next job starts it again.
                Refresh();
            }, null, IdleStop, Timeout.InfiniteTimeSpan);
        }
    }

    // ---- Jobs

    private sealed record Pending(TaskCompletionSource<JsonNode> Answer, IProgress<float> Progress);

    /** The default options' resolver with lyrics left readable (UTF-8 as they are, not \u escapes). */
    private static readonly JsonSerializerOptions LineOptions = new(JsonSerializerOptions.Default)
    {
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };

    /** One request as the helper reads it: a line of JSON. */
    internal static string ToLine(JsonObject request) => request.ToJsonString(LineOptions);

    /** An alignment request's body (the id is added when it's sent). */
    internal static JsonObject AlignRequestJson(AlignRequest r)
    {
        var pieces = new JsonArray();
        foreach (var p in r.Pieces)
        {
            var units = new JsonArray();
            foreach (string u in p.Units) units.Add(JsonValue.Create(u));
            pieces.Add(new JsonObject { ["from"] = p.FromMs, ["to"] = p.ToMs, ["units"] = units });
        }
        return new JsonObject
        {
            ["op"] = "align", ["input"] = r.Input, ["rate"] = r.SampleRate, ["channels"] = r.Channels, ["pieces"] = pieces,
        };
    }

    private async Task<JsonNode> RequestAsync(JsonObject request, IProgress<float> progress, CancellationToken token)
    {
        Process p = _process ?? throw new InvalidOperationException("the lyrics engine isn't running");
        long id = Interlocked.Increment(ref _nextId);
        request["id"] = id;
        var pending = new Pending(new TaskCompletionSource<JsonNode>(TaskCreationOptions.RunContinuationsAsynchronously), progress);
        _pending[id] = pending;
        TouchIdle();
        string line = ToLine(request);
        lock (p) { p.StandardInput.WriteLine(line); p.StandardInput.Flush(); }
        using var reg = token.Register(() =>
        {
            try { lock (p) { p.StandardInput.WriteLine($"{{\"op\":\"cancel\",\"id\":{id}}}"); p.StandardInput.Flush(); } }
            catch (Exception e) when (e is IOException or InvalidOperationException or ObjectDisposedException) { }
        });
        JsonNode answer = await pending.Answer.Task.ConfigureAwait(false);
        TouchIdle();
        if (answer["ok"]?.GetValue<bool>() == true) return answer;
        if (answer["cancelled"]?.GetValue<bool>() == true) throw new OperationCanceledException(token);
        throw new InvalidOperationException(answer["error"]?.GetValue<string>() ?? "the lyrics engine failed");
    }

    public async Task SeparateAsync(SeparateRequest r, IProgress<float> progress, CancellationToken token)
    {
        await RequestAsync(new JsonObject
        {
            ["op"] = "separate", ["input"] = r.Input, ["rate"] = r.SampleRate, ["channels"] = r.Channels,
            ["vocals"] = r.Vocals, ["instrumental"] = r.Instrumental,
        }, progress, token).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<AlignedPiece>> AlignAsync(AlignRequest r, IProgress<float> progress, CancellationToken token)
    {
        var answer = await RequestAsync(AlignRequestJson(r), progress, token).ConfigureAwait(false);
        var result = new List<AlignedPiece>();
        foreach (var piece in answer["pieces"]?.AsArray() ?? new JsonArray())
        {
            float confidence = piece?["confidence"]?.GetValue<float>() ?? 0;
            var times = new List<UnitTime>();
            foreach (var t in piece?["times"]?.AsArray() ?? new JsonArray())
            {
                long s = t?[0]?.GetValue<long>() ?? 0, e = t?[1]?.GetValue<long>() ?? s;
                times.Add(new UnitTime((uint)Math.Clamp(s, 0, uint.MaxValue), (uint)Math.Clamp(Math.Max(s, e), 0, uint.MaxValue)));
            }
            var certainty = new List<byte>();
            foreach (var c in piece?["certainty"]?.AsArray() ?? new JsonArray())
                certainty.Add((byte)Math.Clamp(Math.Round((c?.GetValue<double>() ?? 0) * 255), 0, 255));
            result.Add(new AlignedPiece(confidence, times, certainty.Count == times.Count ? certainty : null));
        }
        return result;
    }

    public void Dispose()
    {
        StopProcess("the bridge is closing");
    }
}
