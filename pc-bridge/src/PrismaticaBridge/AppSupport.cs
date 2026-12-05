using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.Win32;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

internal static class AppPaths
{
    public static string DataDirectory
    {
        get
        {
            string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PrismaticaBridge");
            Directory.CreateDirectory(dir);
            return dir;
        }
    }
}

/// <summary>%LOCALAPPDATA%\PrismaticaBridge\bridge.log, rolled to bridge.log.1 at 1 MB. Never throws.</summary>
internal sealed class FileLog : IBridgeLog
{
    private const long MaxBytes = 1024 * 1024;
    private readonly object _lock = new();
    private readonly string _path;

    public FileLog(string path) => _path = path;

    public void Info(string message) => Write("INFO ", message, null);
    public void Warn(string message) => Write("WARN ", message, null);
    public void Error(string message, Exception? exception = null) => Write("ERROR", message, exception);

    private void Write(string level, string message, Exception? e)
    {
        var line = new StringBuilder()
            .Append(DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff")).Append(' ').Append(level).Append(' ')
            .Append('[').Append(Thread.CurrentThread.Name ?? Environment.CurrentManagedThreadId.ToString()).Append("] ")
            .Append(message);
        if (e is not null) line.Append(Environment.NewLine).Append("    ").Append(e.ToString().Replace("\n", "\n    "));
        line.Append(Environment.NewLine);
        lock (_lock)
        {
            try
            {
                var info = new FileInfo(_path);
                if (info.Exists && info.Length > MaxBytes)
                    File.Move(_path, _path + ".1", overwrite: true);
                File.AppendAllText(_path, line.ToString(), Encoding.UTF8);
            }
            catch (Exception)
            {
                // Logging must never take the app down.
            }
        }
        System.Diagnostics.Debug.Write(line.ToString());
    }
}

internal sealed class AppSettings
{
    /// <summary>The volume slider, 0–100, perceptual (<see cref="VolumeCurve"/>). Missing in settings from before the taper.</summary>
    /// <remarks>No initializer: a file without it must read as null (that is how an old file is told apart).</remarks>
    public int? VolumePercent { get; set; }

    /// <summary>
    /// The session volume scalar itself. Before <see cref="VolumePercent"/> existed this was the (linear) slider; it is
    /// still written, kept equal to the slider's scalar, so an older build reading the file plays at the same loudness.
    /// </summary>
    public float? Volume { get; set; }

    public bool AcceptConnections { get; set; } = true;

    /// <summary>"Use USB when plugged in": the loopback listener and adb reverse (default on; missing in older files: on).</summary>
    public bool UseUsbWhenPluggedIn { get; set; } = WiredDefaults.UseUsb;

    /// <summary>The window's size when last resized (its normal size, in 96-DPI pixels), or null before that.</summary>
    public int? WindowWidth { get; set; }
    public int? WindowHeight { get; set; }
    public bool WindowMaximized { get; set; }

    /// <summary>What clicking and double-clicking the tray icon do (defaults: nothing, show the window).</summary>
    public TrayClickSettings Tray { get; set; } = new();

    /// <summary>The colour scheme and its dark variant (default: Prism).</summary>
    public ColorSchemeChoice Colors { get; set; } = new();

    /// <summary>The phone that last connected over Bluetooth ("AA:BB:CC:DD:EE:FF") and its name: Reconnect calls it.</summary>
    public string? LastPhoneAddress { get; set; }
    public string? LastPhoneName { get; set; }

    /// <summary>
    /// The library's folder (docs/pc-library-sync.md; null: <c>%LOCALAPPDATA%\PrismaticaBridge\library</c>). Read at
    /// start: a change takes effect the next time the bridge starts.
    /// </summary>
    public string? LibraryFolder { get; set; }

    /// <summary>The most bytes the library may take, as the listener set it (null: the library's default, 80 % of the free space when it was made).</summary>
    public ulong? LibraryCapBytes { get; set; }

    /// <summary>The slider position (always set after <see cref="Load"/>).</summary>
    [JsonIgnore]
    public int Percent => VolumePercent ?? VolumeCurve.DefaultPercent;

    /// <summary>Sets the slider position and the scalar written beside it.</summary>
    public void SetPercent(int percent)
    {
        VolumePercent = Math.Clamp(percent, 0, 100);
        Volume = VolumeCurve.ToScalar(VolumePercent.Value);
    }

    private static string FilePath => Path.Combine(AppPaths.DataDirectory, "settings.json");

    public static AppSettings Load(IBridgeLog log)
    {
        try
        {
            if (File.Exists(FilePath))
            {
                var s = JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(FilePath));
                if (s is not null)
                {
                    bool migrate = s.VolumePercent is null;
                    float? legacy = s.Volume;
                    s.SetPercent(VolumeCurve.FromSettings(s.VolumePercent, legacy));
                    s.Tray = (s.Tray ?? new TrayClickSettings()).Sanitized(); // missing or unknown: the defaults
                    s.Colors = (s.Colors ?? new ColorSchemeChoice()).Sanitized();
                    if (migrate)
                    {
                        // Once: the old file stored the linear slider, i.e. the session scalar. Keep its loudness.
                        log.Info($"settings: session volume {(legacy is { } l ? l.ToString("0.###") : "unset")} is {s.Percent} % on the perceptual slider");
                        s.Save(log);
                    }
                    return s;
                }
            }
        }
        catch (Exception e)
        {
            log.Warn($"settings.json unreadable, using defaults: {e.Message}");
        }
        var fresh = new AppSettings();
        fresh.SetPercent(VolumeCurve.DefaultPercent);
        return fresh;
    }

    private static readonly object SaveLock = new();

    /// <summary>Writes the file. Any thread (the UI, the volume mixer's, a connection's): one at a time.</summary>
    public void Save(IBridgeLog log)
    {
        lock (SaveLock)
        {
            try
            {
                string tmp = FilePath + ".tmp";
                File.WriteAllText(tmp, JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
                File.Move(tmp, FilePath, overwrite: true);
            }
            catch (Exception e)
            {
                log.Warn($"saving settings failed: {e.Message}");
            }
        }
    }
}

/// <summary>HKCU\Software\Microsoft\Windows\CurrentVersion\Run entry.</summary>
internal static class Autostart
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string ValueName = "PrismaticaBridge";

    private static string Command => $"\"{Environment.ProcessPath}\" --minimized";

    public static bool IsEnabled
    {
        get
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKey);
            return key?.GetValue(ValueName) is string s && s.Length > 0;
        }
    }

    public static void Set(bool enabled)
    {
        using var key = Registry.CurrentUser.CreateSubKey(RunKey, writable: true);
        if (enabled) key.SetValue(ValueName, Command);
        else key.DeleteValue(ValueName, throwOnMissingValue: false);
    }
}
