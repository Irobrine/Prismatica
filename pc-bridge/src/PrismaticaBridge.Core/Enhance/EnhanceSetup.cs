using System.Diagnostics;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Enhance;

/// <summary>Which PyTorch the engine runs on: AMD's ROCm build or NVIDIA's CUDA build.</summary>
public enum GpuBackend
{
    Rocm,
    Cuda,
}

/// <summary>Picks the backend from the PC's display adapters' names: NVIDIA (CUDA) first, then AMD (ROCm).</summary>
public static class GpuBackends
{
    public static GpuBackend? Pick(IEnumerable<string> adapters)
    {
        var names = adapters.Where(n => !string.IsNullOrWhiteSpace(n)).ToList();
        if (names.Any(n => n.Contains("NVIDIA", StringComparison.OrdinalIgnoreCase) || n.Contains("GeForce", StringComparison.OrdinalIgnoreCase)))
            return GpuBackend.Cuda;
        if (names.Any(n => n.Contains("Radeon", StringComparison.OrdinalIgnoreCase) || n.StartsWith("AMD", StringComparison.OrdinalIgnoreCase)))
            return GpuBackend.Rocm;
        return null;
    }

    public static string Describe(GpuBackend b) => b == GpuBackend.Cuda ? "NVIDIA, CUDA" : "AMD, ROCm";
}

/// <summary>
/// Sets the lyrics engine up in <see cref="EnhancePaths.Root"/>, all of it inside that folder: uv (a pinned release,
/// checked by its SHA-256), a Python 3.12 of uv's own, PyTorch for the PC's GPU (AMD's ROCm wheels, or PyTorch's own
/// CUDA 12.8 wheels for NVIDIA), pymss and qwen-asr at the tested versions, the helper script, and the two models
/// (checked by SHA-256). Then a short check job on the GPU; only when it passes is ready.json written. Several
/// gigabytes; each step logs to setup.log.
/// </summary>
public sealed class EnhanceSetup
{
    public const string UvVersion = "0.13.9";
    private const string UvUrl = "https://github.com/astral-sh/uv/releases/download/" + UvVersion + "/uv-x86_64-pc-windows-msvc.zip";
    private const string UvSha256 = "edd61f7f5728a56cc62455386661860bdfc7bab65872f39b0c25bdcc1d8e1beb";
    private const string Amd = "https://repo.radeon.com/rocm/windows/rocm-rel-7.2.1/";

    /// <summary>AMD's ROCm 7.2.1 for Windows and their PyTorch 2.9.1 built on it (Python 3.12).</summary>
    public static readonly string[] AmdWheels =
    {
        Amd + "rocm_sdk_core-7.2.1-py3-none-win_amd64.whl",
        Amd + "rocm_sdk_devel-7.2.1-py3-none-win_amd64.whl",
        Amd + "rocm_sdk_libraries_custom-7.2.1-py3-none-win_amd64.whl",
        Amd + "rocm-7.2.1.tar.gz",
        Amd + "torch-2.9.1%2Brocm7.2.1-cp312-cp312-win_amd64.whl",
        Amd + "torchaudio-2.9.1%2Brocm7.2.1-cp312-cp312-win_amd64.whl",
    };

    /** hf_xet: Hugging Face's own transfer for the aligner's 1.8 GB (plain HTTP dropped part-way when tried). */
    private const string Cu128 = "https://download.pytorch.org/whl/cu128/";

    /// <summary>PyTorch 2.9.1 built for CUDA 12.8 (its CUDA libraries inside; RTX 20 to 50 series), Python 3.12.</summary>
    public static readonly string[] CudaWheels =
    {
        Cu128 + "torch-2.9.1%2Bcu128-cp312-cp312-win_amd64.whl",
        Cu128 + "torchaudio-2.9.1%2Bcu128-cp312-cp312-win_amd64.whl",
    };

    public static string[] WheelsFor(GpuBackend backend) => backend == GpuBackend.Cuda ? CudaWheels : AmdWheels;

    public static readonly string[] Packages = { "pymss==2.4.2", "qwen-asr==0.0.6", "soundfile", "hf_xet" };

    private readonly EnhancePaths _paths;
    private readonly GpuBackend _backend;
    private readonly HttpClient _http;
    private readonly IBridgeLog _log;
    private StreamWriter? _setupLog;

    public EnhanceSetup(EnhancePaths paths, GpuBackend backend, HttpClient http, IBridgeLog log)
    {
        _paths = paths;
        _backend = backend;
        _http = http;
        _log = log;
    }

    private string UvDir => Path.Combine(_paths.Root, "uv");
    private string Uv => Path.Combine(UvDir, "uv.exe");

    private const string AlignerBase = "https://huggingface.co/Qwen/Qwen3-ForcedAligner-0.6B/resolve/c7cbfc2048c462b0d63a45797104fc9db3ad62b7/";
    private const string SeparatorBase = "https://github.com/ZFTurbo/Music-Source-Separation-Training/releases/download/v1.0.20/";

    /// <summary>A file to fetch: where it goes (under the engine's folder) and, when pinned, its SHA-256.</summary>
    public sealed record Download(string Url, string Path, string? Sha256 = null);

    /// <summary>The models, as prism_enhance.py expects them (its SEPARATOR and ALIGNER).</summary>
    public IReadOnlyList<Download> ModelFiles()
    {
        string sep = Path.Combine(_paths.Models, "separator"), ali = Path.Combine(_paths.Models, "qwen3-forcedaligner-0.6b");
        var files = new List<Download>
        {
            new(SeparatorBase + "model_bs_polarformer_float16.ckpt", Path.Combine(sep, "model_bs_polarformer_float16.ckpt"), "fc8b72c3beb92caad4e14f180979c02ddf18a330182176cf6c7bb0eb6c685e87"),
            new(SeparatorBase + "model_bs_polarformer_float16.yaml", Path.Combine(sep, "model_bs_polarformer_float16.yaml"), "0348205cb562a58e9724870a4cf43e5d2c49ae87258159b2827c4e42ed51b00d"),
            new(AlignerBase + "model.safetensors", Path.Combine(ali, "model.safetensors"), "47831d0e82f96b20e9034dba01a075ee06436654719f6a68289e49f1b65ce0e7"),
        };
        foreach (string f in new[] { "config.json", "generation_config.json", "preprocessor_config.json", "chat_template.json", "tokenizer_config.json", "vocab.json", "merges.txt" })
            files.Add(new(AlignerBase + f, Path.Combine(ali, f)));
        return files;
    }

    /// <summary>The GPU's PyTorch wheels, fetched here first (so the download has a bar), then installed from these files.</summary>
    public IReadOnlyList<Download> WheelFiles() =>
        WheelsFor(_backend).Select(u => new Download(u, Path.Combine(_paths.Root, "downloads", Uri.UnescapeDataString(u[(u.LastIndexOf('/') + 1)..])))).ToList();

    /// <summary>
    /// Runs every step; <paramref name="report"/> gets a short line for the window and, while something downloads,
    /// how far it is (0–1). Throws on failure.
    /// </summary>
    public async Task RunAsync(Action<string, double?> report, CancellationToken token)
    {
        Directory.CreateDirectory(_paths.Root);
        _setupLog = new StreamWriter(_paths.SetupLog, append: true, new UTF8Encoding(false)) { AutoFlush = true };
        try
        {
            Note($"---- setup started {DateTime.Now:yyyy-MM-dd HH:mm:ss} for {GpuBackends.Describe(_backend)}");
            try { File.Delete(_paths.Ready); } catch (IOException) { }

            report("getting uv", null);
            await EnsureUvAsync(token).ConfigureAwait(false);

            report("getting Python 3.12", null);
            await RunAsync(Uv, new[] { "venv", "--python", "3.12", "--managed-python", "--allow-existing", "--no-config", _paths.Venv }, token).ConfigureAwait(false);

            var wheels = WheelFiles();
            await DownloadAllAsync(wheels, _backend == GpuBackend.Cuda ? "downloading PyTorch for CUDA" : "downloading PyTorch for ROCm", report, token).ConfigureAwait(false);

            report("installing PyTorch and the rest", null);
            string constraints = WriteResource("enhance/constraints.txt", Path.Combine(_paths.Root, "constraints.txt"));
            var install = new List<string> { "pip", "install", "--no-config", "--python", _paths.Python, "-c", constraints };
            install.AddRange(wheels.Select(w => w.Path));
            install.AddRange(Packages);
            await RunAsync(Uv, install.ToArray(), token).ConfigureAwait(false);

            WriteResource("enhance/prism_enhance.py", _paths.Script);

            await DownloadAllAsync(ModelFiles(), "downloading the models", report, token).ConfigureAwait(false);

            report("checking it on the GPU", null);
            var output = await RunAsync(_paths.Python, new[] { "-I", _paths.Script, "--models", _paths.Models, "--check" }, token).ConfigureAwait(false);
            JsonNode? check = output.Select(l => { try { return JsonNode.Parse(l); } catch (System.Text.Json.JsonException) { return null; } })
                .LastOrDefault(n => n?["ok"] is not null);
            if (check?["ok"]?.GetValue<bool>() != true) throw new InvalidOperationException("the check on the GPU didn't pass (see setup.log)");
            string device = check["device"]?.GetValue<string>() ?? "";
            Note($"check passed on {device}: separate {check["separate_seconds"]} s, align {check["align_seconds"]} s");

            // The versions are the helper's own (it names them); written last, so a half setup is never "ready".
            var versions = await RunAsync(_paths.Python, new[] { "-I", _paths.Script, "--models", _paths.Models, "--versions" }, token).ConfigureAwait(false);
            var v = JsonNode.Parse(versions.Last(l => l.StartsWith('{')))!;
            var ready = new JsonObject
            {
                ["separator"] = v["separator"]!.GetValue<string>(),
                ["aligner"] = v["aligner"]!.GetValue<string>(),
                ["device"] = device,
                ["backend"] = _backend == GpuBackend.Cuda ? "cuda" : "rocm",
                ["setUp"] = DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss"),
            };
            File.WriteAllText(_paths.Ready, ready.ToJsonString());

            // uv's cache and the wheels are several gigabytes that nothing reads again.
            report("cleaning up", null);
            foreach (string dir in new[] { Path.Combine(_paths.Root, "cache"), Path.Combine(_paths.Root, "downloads") })
            {
                try { if (Directory.Exists(dir)) Directory.Delete(dir, recursive: true); }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException) { Note($"couldn't remove {dir}: {e.Message}"); }
            }
            Note("setup finished");
        }
        catch (Exception e)
        {
            Note($"setup failed: {e}");
            throw;
        }
        finally
        {
            _setupLog.Dispose();
            _setupLog = null;
        }
    }

    /// <summary>"1.2 of 3.4 GB", "350 of 900 MB".</summary>
    public static string Amount(long done, long total) => total >= 1_000_000_000
        ? $"{done / 1e9:0.0} of {total / 1e9:0.0} GB"
        : $"{done / 1e6:0} of {total / 1e6:0} MB";

    /// <summary>
    /// Fetches <paramref name="files"/> with one bar for all of them: their sizes first, then each in turn, carrying on
    /// from a .part an earlier try left (a dropped connection retried a few times). A file that's there whole (and
    /// matches its SHA-256 when pinned) is kept.
    /// </summary>
    private async Task DownloadAllAsync(IReadOnlyList<Download> files, string label, Action<string, double?> report, CancellationToken token)
    {
        report($"{label} (finding the sizes)", 0);
        var sizes = new long[files.Count];
        for (int i = 0; i < files.Count; i++) sizes[i] = await SizeAsync(files[i].Url, token).ConfigureAwait(false);
        long total = sizes.Sum(), done = 0;
        var throttle = System.Diagnostics.Stopwatch.StartNew();
        void Show(bool force = false)
        {
            if (!force && throttle.ElapsedMilliseconds < 250) return;
            throttle.Restart();
            report($"{label} ({Amount(done, total)})", total > 0 ? Math.Clamp(done / (double)total, 0, 1) : null);
        }
        for (int i = 0; i < files.Count; i++)
        {
            var f = files[i];
            Directory.CreateDirectory(Path.GetDirectoryName(f.Path)!);
            if (File.Exists(f.Path) && new FileInfo(f.Path).Length == sizes[i] && (f.Sha256 is null || Sha(f.Path) == f.Sha256))
            {
                done += sizes[i];
                Show(force: true);
                continue;
            }
            string part = f.Path + ".part";
            Note($"downloading {f.Url} ({sizes[i]} bytes)");
            for (int attempt = 1; ; attempt++)
            {
                long have = File.Exists(part) ? new FileInfo(part).Length : 0;
                if (have > sizes[i]) { File.Delete(part); have = 0; }
                long before = done;
                try
                {
                    using var request = new HttpRequestMessage(HttpMethod.Get, f.Url);
                    if (have > 0) request.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(have, null);
                    using var response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token).ConfigureAwait(false);
                    response.EnsureSuccessStatusCode();
                    // A server that ignored the range sends it all again.
                    if (have > 0 && response.StatusCode != System.Net.HttpStatusCode.PartialContent) have = 0;
                    await using var source = await response.Content.ReadAsStreamAsync(token).ConfigureAwait(false);
                    await using var target = new FileStream(part, have > 0 ? FileMode.Append : FileMode.Create, FileAccess.Write, FileShare.None, 1 << 20);
                    done = before + have;
                    var buffer = new byte[1 << 20];
                    int n;
                    while ((n = await source.ReadAsync(buffer, token).ConfigureAwait(false)) > 0)
                    {
                        await target.WriteAsync(buffer.AsMemory(0, n), token).ConfigureAwait(false);
                        done += n;
                        Show();
                    }
                    break;
                }
                catch (Exception e) when (e is HttpRequestException or IOException && attempt < 5 && !token.IsCancellationRequested)
                {
                    Note($"download interrupted ({e.Message}); carrying on, try {attempt + 1}");
                    done = before;
                    await Task.Delay(TimeSpan.FromSeconds(3 * attempt), token).ConfigureAwait(false);
                }
            }
            long got = new FileInfo(part).Length;
            if (got != sizes[i]) throw new InvalidOperationException($"{Path.GetFileName(f.Path)}: {got} bytes, expected {sizes[i]}");
            if (f.Sha256 is { } want && Sha(part) is var sha && sha != want)
            {
                File.Delete(part);
                throw new InvalidOperationException($"{Path.GetFileName(f.Path)}: SHA-256 {sha} is not the expected {want}");
            }
            File.Move(part, f.Path, overwrite: true);
            Show(force: true);
        }
    }

    private async Task<long> SizeAsync(string url, CancellationToken token)
    {
        // One byte asked for: the answer names the whole size (some servers refuse HEAD).
        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        request.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(0, 0);
        using var response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token).ConfigureAwait(false);
        response.EnsureSuccessStatusCode();
        return response.Content.Headers.ContentRange?.Length ?? response.Content.Headers.ContentLength
            ?? throw new InvalidOperationException($"{url} gives no size");
    }

    private static string Sha(string path)
    {
        using var f = File.OpenRead(path);
        return Convert.ToHexString(SHA256.HashData(f)).ToLowerInvariant();
    }

    private void Note(string line)
    {
        _setupLog?.WriteLine(line);
    }

    /// <summary>Writes one of the app's own files (the helper, the constraints) to <paramref name="path"/>.</summary>
    internal static string WriteResource(string name, string path)
    {
        using var s = typeof(EnhanceSetup).Assembly.GetManifestResourceStream(name)
                      ?? throw new InvalidOperationException($"the app is missing {name}");
        string tmp = path + ".part";
        using (var f = File.Create(tmp)) s.CopyTo(f);
        File.Move(tmp, path, overwrite: true);
        return path;
    }

    private async Task EnsureUvAsync(CancellationToken token)
    {
        if (File.Exists(Uv))
        {
            var version = await RunAsync(Uv, new[] { "--version" }, token).ConfigureAwait(false);
            if (version.Any(l => l.Contains(UvVersion, StringComparison.Ordinal))) return;
        }
        Directory.CreateDirectory(UvDir);
        string zip = Path.Combine(_paths.Root, "uv.zip");
        Note($"downloading {UvUrl}");
        using (var response = await _http.GetAsync(UvUrl, HttpCompletionOption.ResponseHeadersRead, token).ConfigureAwait(false))
        {
            response.EnsureSuccessStatusCode();
            await using var f = File.Create(zip);
            await response.Content.CopyToAsync(f, token).ConfigureAwait(false);
        }
        string got;
        using (var f = File.OpenRead(zip)) got = Convert.ToHexString(SHA256.HashData(f)).ToLowerInvariant();
        if (got != UvSha256)
        {
            File.Delete(zip);
            throw new InvalidOperationException($"uv's download has SHA-256 {got}, not the expected {UvSha256}");
        }
        ZipFile.ExtractToDirectory(zip, UvDir, overwriteFiles: true);
        File.Delete(zip);
        if (!File.Exists(Uv)) throw new InvalidOperationException("uv's download had no uv.exe");
    }

    /// <summary>Runs a program with everything uv and Python keep inside the engine's folder; its lines go to setup.log.</summary>
    private async Task<List<string>> RunAsync(string exe, string[] args, CancellationToken token)
    {
        Note($"> {Path.GetFileName(exe)} {string.Join(' ', args.Select(a => a.Contains(' ') ? $"\"{a}\"" : a))}");
        var psi = new ProcessStartInfo(exe)
        {
            WorkingDirectory = _paths.Root,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
        };
        foreach (string a in args) psi.ArgumentList.Add(a);
        psi.Environment["UV_CACHE_DIR"] = Path.Combine(_paths.Root, "cache");
        psi.Environment["UV_PYTHON_INSTALL_DIR"] = Path.Combine(_paths.Root, "python");
        psi.Environment["UV_NO_PROGRESS"] = "1";
        psi.Environment["UV_HTTP_TIMEOUT"] = "300";
        psi.Environment["HF_HOME"] = Path.Combine(_paths.Root, "hf");
        psi.Environment["HF_HUB_DISABLE_TELEMETRY"] = "1";
        var lines = new List<string>();
        using var p = new Process { StartInfo = psi };
        p.OutputDataReceived += (_, e) => { if (e.Data is null) return; lock (lines) lines.Add(e.Data); Note(e.Data); };
        p.ErrorDataReceived += (_, e) => { if (e.Data is null) return; Note(e.Data); };
        p.Start();
        p.BeginOutputReadLine();
        p.BeginErrorReadLine();
        try
        {
            await p.WaitForExitAsync(token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            try { p.Kill(entireProcessTree: true); } catch (InvalidOperationException) { }
            throw;
        }
        p.WaitForExit(); // the last lines
        if (p.ExitCode != 0) throw new InvalidOperationException($"{Path.GetFileName(exe)} failed (exit {p.ExitCode}; see setup.log)");
        lock (lines) return lines.ToList();
    }
}
