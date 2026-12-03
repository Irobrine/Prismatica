using System.Diagnostics;
using System.IO.Compression;
using System.Net;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core;

/// <summary>The link a phone is on.</summary>
public enum LinkKind
{
    None,
    Bluetooth,
    /// <summary>The wired link: TCP on loopback, carried over USB by adb's reverse forwarding.</summary>
    Usb,
    /// <summary>TCP from another address (the --tcp test listener).</summary>
    Network,
}

public static class LinkKinds
{
    /// <summary>From a connection's remote description ("Bluetooth AA:BB:…", "TCP 127.0.0.1:52344").</summary>
    public static LinkKind Of(string? remote)
    {
        if (string.IsNullOrEmpty(remote)) return LinkKind.None;
        if (remote.StartsWith("Bluetooth", StringComparison.Ordinal)) return LinkKind.Bluetooth;
        if (!remote.StartsWith("TCP ", StringComparison.Ordinal)) return LinkKind.Network;
        return IPEndPoint.TryParse(remote[4..], out var ep) && IPAddress.IsLoopback(ep.Address) ? LinkKind.Usb : LinkKind.Network;
    }

    /// <summary>"over USB", "over Bluetooth", "over the network", or "".</summary>
    public static string Describe(LinkKind kind) => kind switch
    {
        LinkKind.Usb => "over USB",
        LinkKind.Bluetooth => "over Bluetooth",
        LinkKind.Network => "over the network",
        _ => "",
    };
}

/// <summary>One line of <c>adb devices -l</c>: the serial, its state (device, unauthorized, offline…) and what it says it is.</summary>
public sealed record AdbDevice(string Serial, string State, string? Model = null, string? Product = null, string? TransportId = null)
{
    public bool Ready => State == "device";
    public bool Unauthorized => State == "unauthorized";

    /// <summary>The model with spaces ("Pixel_9_Pro" → "Pixel 9 Pro"), or the serial.</summary>
    public string Name => string.IsNullOrEmpty(Model) ? Serial : Model.Replace('_', ' ');

    /// <summary>The same plugged-in device: a reconnect gets a new transport id, and needs its reverse again.</summary>
    public string AttachKey => $"{Serial}#{TransportId}";
}

/// <summary>Reading adb's output and finding adb.</summary>
public static class Adb
{
    public const int Port = ProtocolConstants.TcpPort;
    public static string ReverseSpec => $"tcp:{Port}";

    /// <summary>
    /// <c>adb devices -l</c>: after "List of devices attached", one device per line: serial, state, then key:value
    /// details. The daemon's own lines ("* daemon started successfully") and blanks are skipped.
    /// </summary>
    public static IReadOnlyList<AdbDevice> ParseDevices(string output)
    {
        var devices = new List<AdbDevice>();
        foreach (var raw in output.Split('\n'))
        {
            string line = raw.Trim();
            if (line.Length == 0 || line.StartsWith('*') || line.StartsWith("List of devices", StringComparison.Ordinal)) continue;
            var parts = line.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length < 2) continue;
            string? Field(string key) => parts.Skip(2).FirstOrDefault(p => p.StartsWith(key + ":", StringComparison.Ordinal))?[(key.Length + 1)..];
            // "no permissions (…)" and similar: the state is the words up to the first key:value.
            string state = parts[1];
            if (state == "no") state = "no permissions";
            devices.Add(new AdbDevice(parts[0], state, Field("model"), Field("product"), Field("transport_id")));
        }
        return devices;
    }

    /// <summary>
    /// <c>adb reverse --list</c>: lines of "&lt;transport&gt; &lt;remote&gt; &lt;local&gt;" ("UsbFfs tcp:47820 tcp:47820",
    /// "(reverse) tcp:47820 tcp:47820"). Whether the phone's port goes to the PC's.
    /// </summary>
    public static bool HasReverse(string output, string remote, string local)
    {
        foreach (var raw in output.Split('\n'))
        {
            var parts = raw.Trim().Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length >= 2 && parts[^2] == remote && parts[^1] == local) return true;
        }
        return false;
    }

    /// <summary>
    /// Where adb is looked for, in order: each folder on PATH, the Android SDK's platform-tools, then the platform-tools
    /// this app downloaded.
    /// </summary>
    public static IReadOnlyList<string> Candidates(string? path, string localAppData)
    {
        var list = new List<string>();
        foreach (var dir in (path ?? "").Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            string d = dir.Trim().Trim('"');
            if (d.Length == 0) continue;
            try { list.Add(Path.Combine(d, "adb.exe")); }
            catch (ArgumentException) { /* a broken PATH entry */ }
        }
        list.Add(Path.Combine(localAppData, "Android", "Sdk", "platform-tools", "adb.exe"));
        list.Add(DownloadedAdb(localAppData));
        return list;
    }

    /// <summary>Where the downloaded platform-tools' adb lives.</summary>
    public static string DownloadedAdb(string localAppData) => Path.Combine(PlatformToolsDirectory(localAppData), "adb.exe");

    public static string PlatformToolsDirectory(string localAppData) => Path.Combine(localAppData, "PrismaticaBridge", "platform-tools");

    /// <summary>The first candidate that exists, or null.</summary>
    public static string? Find(IEnumerable<string> candidates, Func<string, bool> exists) => candidates.FirstOrDefault(exists);

    public static string? FindOnThisPc() =>
        Find(Candidates(Environment.GetEnvironmentVariable("PATH"), Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData)), File.Exists);
}

/// <summary>What an adb call gave: its exit code and output (stdout then stderr), or that it couldn't run / timed out.</summary>
public sealed record AdbResult(int ExitCode, string Output, bool TimedOut = false, string? Error = null)
{
    public bool Ok => !TimedOut && Error is null && ExitCode == 0;

    public string Describe() => TimedOut ? "timed out" : Error ?? (ExitCode == 0 ? "ok" : $"exit {ExitCode}: {Output.Trim()}");
}

/// <summary>Runs adb with arguments (a test gives a fake).</summary>
public interface IAdbRunner
{
    Task<AdbResult> RunAsync(string adb, IReadOnlyList<string> args, TimeSpan timeout, CancellationToken token);
}

/// <summary>Runs adb.exe as a process (no window), its output read, killed (its own process only) when it takes too long.</summary>
public sealed class ProcessAdbRunner : IAdbRunner
{
    public async Task<AdbResult> RunAsync(string adb, IReadOnlyList<string> args, TimeSpan timeout, CancellationToken token)
    {
        var psi = new ProcessStartInfo(adb)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        Process? p;
        try { p = Process.Start(psi); }
        catch (Exception e) { return new AdbResult(-1, "", Error: e.Message); }
        if (p is null) return new AdbResult(-1, "", Error: "adb didn't start");
        using (p)
        {
            var stdout = p.StandardOutput.ReadToEndAsync(token);
            var stderr = p.StandardError.ReadToEndAsync(token);
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(token);
            cts.CancelAfter(timeout);
            try
            {
                await p.WaitForExitAsync(cts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                try { p.Kill(entireProcessTree: false); } catch (Exception) { /* gone */ }
                return new AdbResult(-1, "", TimedOut: true);
            }
            string output;
            try { output = await stdout.ConfigureAwait(false) + await stderr.ConfigureAwait(false); }
            catch (Exception) { output = ""; }
            return new AdbResult(p.ExitCode, output);
        }
    }
}

/// <summary>The wired link's state, for the window's "Wired:" line.</summary>
public enum WiredState
{
    /// <summary>"Use USB when plugged in" is off.</summary>
    Off,
    /// <summary>Looking for adb and phones (just started).</summary>
    Starting,
    /// <summary>No adb on this PC: the platform-tools can be downloaded.</summary>
    NeedsTools,
    Downloading,
    /// <summary>adb is there, no phone on USB.</summary>
    NoPhone,
    /// <summary>A phone is plugged in but hasn't allowed this PC's USB debugging.</summary>
    Unauthorized,
    /// <summary>A phone's port goes to this PC: it connects over USB when its bridge is on.</summary>
    Ready,
    /// <summary>adb failed (it didn't start, crashed, or the reverse was refused).</summary>
    Failed,
}

/// <summary>The wired link's state with what it's about: the phone's name, a download's progress (0..1), an error.</summary>
public sealed record WiredStatus(WiredState State, string? Device = null, double? Progress = null, string? Error = null)
{
    /// <summary>The window's line: "Wired: ready (Pixel 9 Pro)", "Wired: allow USB debugging on the phone", ….</summary>
    public string Describe() => "Wired: " + State switch
    {
        WiredState.Off => "off",
        WiredState.Starting => "looking for adb…",
        WiredState.NeedsTools => Error is null ? "needs Google's Android platform-tools" : $"needs Google's Android platform-tools (download failed: {Error})",
        WiredState.Downloading => Progress is { } p ? $"downloading platform-tools… {p * 100:0} %" : "downloading platform-tools…",
        WiredState.NoPhone => "no phone on USB (plug it in, with USB debugging on)",
        WiredState.Unauthorized => "allow USB debugging on the phone (check its screen)",
        WiredState.Ready => Device is null ? "ready" : $"ready ({Device})",
        WiredState.Failed => $"adb failed ({Error ?? "unknown error"})",
        _ => "",
    };
}

/// <summary>
/// The wired link's adb side (docs/pc-bridge.md "Wired"): finds adb, makes sure its server runs (start-server; never
/// kill-server: other tools share it), and every few seconds lists the devices: for each one in state "device", runs
/// <c>adb -s &lt;serial&gt; reverse tcp:47820 tcp:47820</c> once per attach (a reconnect has a new transport id), and again
/// if a periodic <c>reverse --list</c> lacks it. Turned off, it removes the reverses it set. Every call has a timeout;
/// adb missing or failing is a state, not an exception. Runs on its own task; <see cref="Changed"/> on that thread.
/// </summary>
public sealed class AdbBridge : IDisposable
{
    public static readonly TimeSpan CallTimeout = TimeSpan.FromSeconds(10);
    public const int PollMs = 3000;
    public const int VerifyEveryPolls = 5;

    private readonly IAdbRunner _runner;
    private readonly Func<string?> _findAdb;
    private readonly IBridgeLog _log;
    private readonly object _lock = new();
    private readonly Dictionary<string, AdbDevice> _reversed = new(); // by attach key
    private CancellationTokenSource? _cts;
    private Task? _loop;
    private bool _serverStarted;
    private int _polls;
    private WiredStatus _status = new(WiredState.Starting);
    private string? _lastAdb;
    private string _lastLog = "";

    public AdbBridge(IAdbRunner runner, Func<string?> findAdb, IBridgeLog log)
    {
        _runner = runner;
        _findAdb = findAdb;
        _log = log;
    }

    public WiredStatus Status
    {
        get { lock (_lock) return _status; }
    }

    public event Action? Changed;

    /// <summary>Devices this PC set the reverse on (their serials), for tests and the log.</summary>
    public IReadOnlyCollection<string> Reversed
    {
        get { lock (_lock) return _reversed.Values.Select(d => d.Serial).ToArray(); }
    }

    private void SetStatus(WiredStatus status)
    {
        lock (_lock)
        {
            if (_status == status) return;
            _status = status;
        }
        Changed?.Invoke();
    }

    /// <summary>A download is under way or failed (the window's): shown until adb is found.</summary>
    public void ShowDownload(WiredStatus status) => SetStatus(status);

    /// <summary>Starts watching (a no-op when it is).</summary>
    public void Start()
    {
        lock (_lock)
        {
            if (_loop is not null) return;
            _cts = new CancellationTokenSource();
            var token = _cts.Token;
            _loop = Task.Run(() => LoopAsync(token));
        }
    }

    /// <summary>Stops watching and removes the reverses it set; the state shows off.</summary>
    public async Task StopAsync()
    {
        Task? loop;
        CancellationTokenSource? cts;
        lock (_lock)
        {
            loop = _loop;
            cts = _cts;
            _loop = null;
            _cts = null;
        }
        if (cts is not null)
        {
            cts.Cancel();
            try { if (loop is not null) await loop.ConfigureAwait(false); } catch (OperationCanceledException) { }
            cts.Dispose();
        }
        await RemoveReversesAsync().ConfigureAwait(false);
        SetStatus(new WiredStatus(WiredState.Off));
    }

    private async Task LoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                await PollAsync(token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested)
            {
                return;
            }
            catch (Exception e)
            {
                _log.Error("wired: adb watch failed", e);
                SetStatus(new WiredStatus(WiredState.Failed, Error: e.Message));
            }
            try { await Task.Delay(PollMs, token).ConfigureAwait(false); }
            catch (OperationCanceledException) { return; }
        }
    }

    private void LogOnce(string message)
    {
        if (message == _lastLog) return;
        _lastLog = message;
        _log.Info(message);
    }

    /// <summary>One look: adb, its server, the devices, their reverses. Public for tests.</summary>
    public async Task PollAsync(CancellationToken token)
    {
        string? adb = _findAdb();
        if (adb is null)
        {
            _serverStarted = false;
            // A download's progress or error stays shown.
            if (Status.State is not (WiredState.Downloading or WiredState.NeedsTools)) SetStatus(new WiredStatus(WiredState.NeedsTools));
            LogOnce("wired: no adb on this PC (PATH, the Android SDK, or the downloaded platform-tools)");
            return;
        }
        if (adb != _lastAdb)
        {
            _lastAdb = adb;
            _serverStarted = false;
            _log.Info($"wired: using {adb}");
        }
        if (!_serverStarted)
        {
            var started = await _runner.RunAsync(adb, new[] { "start-server" }, CallTimeout, token).ConfigureAwait(false);
            if (!started.Ok)
            {
                LogOnce($"wired: adb start-server: {started.Describe()}");
                SetStatus(new WiredStatus(WiredState.Failed, Error: started.TimedOut ? "adb didn't answer" : "adb didn't start"));
                return;
            }
            _serverStarted = true;
        }

        var listed = await _runner.RunAsync(adb, new[] { "devices", "-l" }, CallTimeout, token).ConfigureAwait(false);
        if (!listed.Ok)
        {
            _serverStarted = false; // its server may have gone: start it again next time
            LogOnce($"wired: adb devices: {listed.Describe()}");
            SetStatus(new WiredStatus(WiredState.Failed, Error: listed.TimedOut ? "adb didn't answer" : "adb devices failed"));
            return;
        }
        var devices = Adb.ParseDevices(listed.Output);
        bool verify = ++_polls % VerifyEveryPolls == 0;

        // Devices gone (unplugged, or reconnected with a new transport id): their reverse is gone with them.
        lock (_lock)
        {
            foreach (var key in _reversed.Keys.Where(k => !devices.Any(d => d.Ready && d.AttachKey == k)).ToArray())
            {
                _log.Info($"wired: {_reversed[key].Name} ({_reversed[key].Serial}) went");
                _reversed.Remove(key);
            }
        }

        AdbDevice? ready = null;
        string? failure = null;
        foreach (var d in devices.Where(d => d.Ready))
        {
            bool known;
            lock (_lock) known = _reversed.ContainsKey(d.AttachKey);
            if (known && verify)
            {
                var list = await _runner.RunAsync(adb, new[] { "-s", d.Serial, "reverse", "--list" }, CallTimeout, token).ConfigureAwait(false);
                if (list.Ok && !Adb.HasReverse(list.Output, Adb.ReverseSpec, Adb.ReverseSpec))
                {
                    _log.Info($"wired: {d.Name}'s reverse is gone; setting it again");
                    known = false;
                }
            }
            if (!known)
            {
                var r = await _runner.RunAsync(adb, new[] { "-s", d.Serial, "reverse", Adb.ReverseSpec, Adb.ReverseSpec }, CallTimeout, token).ConfigureAwait(false);
                if (!r.Ok)
                {
                    failure = $"reverse on {d.Name}: {r.Describe()}";
                    LogOnce($"wired: adb reverse on {d.Name} ({d.Serial}) failed: {r.Describe()}");
                    continue;
                }
                lock (_lock) _reversed[d.AttachKey] = d;
                _log.Info($"wired: {d.Name} ({d.Serial}): its port {Adb.Port} goes to this PC");
            }
            ready ??= d;
        }

        if (ready is not null) SetStatus(new WiredStatus(WiredState.Ready, ready.Name));
        else if (devices.Any(d => d.Unauthorized)) SetStatus(new WiredStatus(WiredState.Unauthorized, devices.First(d => d.Unauthorized).Name));
        else if (failure is not null) SetStatus(new WiredStatus(WiredState.Failed, Error: failure));
        else SetStatus(new WiredStatus(WiredState.NoPhone));
    }

    /// <summary>Takes back the reverses this PC set (devices still there; never other tools' reverses).</summary>
    private async Task RemoveReversesAsync()
    {
        AdbDevice[] devices;
        lock (_lock)
        {
            devices = _reversed.Values.ToArray();
            _reversed.Clear();
        }
        string? adb = devices.Length > 0 ? _findAdb() : null;
        if (adb is null) return;
        foreach (var d in devices)
        {
            var r = await _runner.RunAsync(adb, new[] { "-s", d.Serial, "reverse", "--remove", Adb.ReverseSpec }, CallTimeout, CancellationToken.None).ConfigureAwait(false);
            _log.Info($"wired: removing {d.Name}'s reverse: {r.Describe()}");
        }
    }

    public void Dispose()
    {
        CancellationTokenSource? cts;
        lock (_lock)
        {
            cts = _cts;
            _cts = null;
            _loop = null;
        }
        cts?.Cancel();
    }
}

/// <summary>
/// Downloads Google's platform-tools (only when the user asks) and unpacks them into
/// %LOCALAPPDATA%\PrismaticaBridge\platform-tools.
/// </summary>
public static class PlatformTools
{
    public const string Url = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip";
    public const string TermsUrl = "https://developer.android.com/tools/releases/platform-tools";

    /// <summary>Downloads (progress 0..1, when the length is known) and installs. Throws with a short message on failure.</summary>
    public static async Task InstallAsync(HttpClient http, string localAppData, IProgress<double>? progress, CancellationToken token)
    {
        string temp = Path.Combine(Path.GetTempPath(), "PrismaticaBridge-platform-tools-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(temp);
        try
        {
            string zip = Path.Combine(temp, "platform-tools.zip");
            using (var response = await http.GetAsync(Url, HttpCompletionOption.ResponseHeadersRead, token).ConfigureAwait(false))
            {
                response.EnsureSuccessStatusCode();
                long? total = response.Content.Headers.ContentLength;
                await using var from = await response.Content.ReadAsStreamAsync(token).ConfigureAwait(false);
                await using var to = File.Create(zip);
                var buffer = new byte[81920];
                long done = 0;
                int n;
                while ((n = await from.ReadAsync(buffer, token).ConfigureAwait(false)) > 0)
                {
                    await to.WriteAsync(buffer.AsMemory(0, n), token).ConfigureAwait(false);
                    done += n;
                    if (total is > 0) progress?.Report(Math.Min(1.0, (double)done / total.Value));
                }
            }
            Install(zip, localAppData, temp);
        }
        finally
        {
            try { Directory.Delete(temp, recursive: true); } catch (Exception) { /* a file in use: the temp folder keeps it */ }
        }
    }

    /// <summary>
    /// Unpacks the zip (its "platform-tools" folder) beside the old one, then puts it in place: a half-done unpack never
    /// replaces a working adb. The zip must contain platform-tools/adb.exe.
    /// </summary>
    public static void Install(string zip, string localAppData, string workDir)
    {
        string unpacked = Path.Combine(workDir, "unpacked");
        ZipFile.ExtractToDirectory(zip, unpacked, overwriteFiles: true);
        string tools = Path.Combine(unpacked, "platform-tools");
        if (!File.Exists(Path.Combine(tools, "adb.exe"))) throw new InvalidDataException("the download has no platform-tools\\adb.exe");
        string target = Adb.PlatformToolsDirectory(localAppData);
        Directory.CreateDirectory(Path.GetDirectoryName(target)!);
        string old = target + ".old";
        if (Directory.Exists(old)) Directory.Delete(old, recursive: true);
        if (Directory.Exists(target)) Directory.Move(target, old);
        try
        {
            CopyDirectory(tools, target);
        }
        catch
        {
            if (Directory.Exists(target)) Directory.Delete(target, recursive: true);
            if (Directory.Exists(old)) Directory.Move(old, target);
            throw;
        }
        try { if (Directory.Exists(old)) Directory.Delete(old, recursive: true); } catch (Exception) { /* adb.exe running from it */ }
    }

    private static void CopyDirectory(string from, string to)
    {
        Directory.CreateDirectory(to);
        foreach (var file in Directory.GetFiles(from)) File.Copy(file, Path.Combine(to, Path.GetFileName(file)), overwrite: true);
        foreach (var dir in Directory.GetDirectories(from)) CopyDirectory(dir, Path.Combine(to, Path.GetFileName(dir)));
    }
}

/// <summary>The wired link's setting.</summary>
public static class WiredDefaults
{
    /// <summary>"Use USB when plugged in": on unless turned off.</summary>
    public const bool UseUsb = true;
}
