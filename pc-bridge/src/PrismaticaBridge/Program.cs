using System.Net;
using System.Reflection;
using PrismaticaBridge.Audio;
using PrismaticaBridge.Bluetooth;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>What the window needs from the app (so it can also be drawn without one, by tools/ScreenshotForm).</summary>
internal interface IBridgeHost
{
    IBridgeLog Log { get; }
    AppSettings Settings { get; }
    ListenerHost BluetoothHost { get; }
    ListenerHost? TcpHost { get; }
    OutputDeviceInfo CurrentOutput { get; }

    /// <summary>The session volume was changed outside the app (Volume Mixer): the slider position for it. Any thread.</summary>
    event Action<int>? VolumeObserved;

    BridgeSnapshot GetSnapshot();
    void SetVolume(int percent);
    void SaveSettings();
    void Disconnect();
    void SetAcceptConnections(bool accept);
    /// <summary>COMMAND to the phone; <paramref name="argument"/> for seek to / seek by (ms).</summary>
    void SendCommand(BridgeCommand command, long argument = 0);

    /// <summary>Asks the phone for the queue positions in this range that aren't loaded or asked for yet.</summary>
    void RequestQueueRange(int first, int last);

    /// <summary>Plays a song of the queue (COMMAND 10); its row (<paramref name="position"/>) shows as current at once.</summary>
    void PlayQueued(uint queueIndex, string uid, int position);

    /// <summary>Moves the song at queue position <paramref name="from"/> into <paramref name="to"/>'s place (COMMAND 11), shown at once.</summary>
    bool MoveQueued(int from, int to);

    /// <summary>Asks for the positions of a list in this range that aren't loaded or asked for yet.</summary>
    void RequestListRange(string listId, int first, int last);

    /// <summary>Plays from a list (COMMAND 12).</summary>
    void PlayFromList(string listId, int position, string key, PlayHow how);

    /// <summary>Searches the phone ("" clears) with a pill (null: none, an older phone).</summary>
    void Search(string query, string? pill = null);

    /// <summary>Shows only a list's songs matching a filter ("" the whole list), filtered by the phone.</summary>
    void SetListFilter(string listId, string filter);

    /// <summary>Opens a page found in a list (OPEN).</summary>
    void OpenPage(string listId, int position, string key);

    /// <summary>Whether lyrics are shown (LYRICS_REQUEST when that changes).</summary>
    void SetLyricsWanted(bool wanted, string songId);
}

/// <summary>Wires the server, the audio engine and the listeners together; the UI talks to this.</summary>
internal sealed class BridgeApp : IBridgeHost, IDisposable
{
    public BridgeApp(IBridgeLog log, AppSettings settings, IPAddress? tcpAddress)
    {
        Log = log;
        Settings = settings;
        string version = Assembly.GetExecutingAssembly().GetName().Version?.ToString(3) ?? "1.0.0";
        Engine = new AudioEngine(log, VolumeCurve.ToScalar(settings.Percent));
        Server = new BridgeServer(new BridgeServerOptions { PcName = Environment.MachineName, AppVersion = version }, Engine, log: log);
        Engine.OutputChanged += Server.NotifyOutputChanged;
        Engine.VolumeObserved += v =>
        {
            // The Volume Mixer sets the scalar; the slider shows it through the curve (the next start applies the
            // slider's step, at most about 3 % louder or quieter than the Mixer's exact value at low levels).
            Settings.VolumePercent = VolumeCurve.ToPercent(v);
            Settings.Volume = v;
            Settings.Save(Log);
            VolumeObserved?.Invoke(Settings.Percent);
        };
        BluetoothHost = new ListenerHost("Bluetooth", () => new RfcommListener(log), Server, log);
        if (tcpAddress is not null)
            TcpHost = new ListenerHost("TCP", () => new TcpBridgeListener(tcpAddress), Server, log, retryMs: 3000);
        if (settings.AcceptConnections) StartListening();
    }

    public IBridgeLog Log { get; }
    public AppSettings Settings { get; }
    public AudioEngine Engine { get; }
    public BridgeServer Server { get; }
    public ListenerHost BluetoothHost { get; }
    public ListenerHost? TcpHost { get; }

    public event Action<int>? VolumeObserved;

    public OutputDeviceInfo CurrentOutput => Engine.CurrentOutput;

    public BridgeSnapshot GetSnapshot() => Server.GetSnapshot();

    public void SendCommand(BridgeCommand command, long argument = 0)
    {
        if (!Server.SendCommand(command, argument)) Log.Info($"COMMAND {command} not sent: no phone connected");
    }

    public void RequestQueueRange(int first, int last) => Server.RequestQueueRange(first, last);

    public void PlayQueued(uint queueIndex, string uid, int position)
    {
        if (!Server.PlayQueued(queueIndex, uid, position)) Log.Info("playing a queued song: no phone connected");
    }

    public bool MoveQueued(int from, int to) => Server.MoveQueued(from, to);

    public void RequestListRange(string listId, int first, int last) => Server.RequestListRange(listId, first, last);

    public void PlayFromList(string listId, int position, string key, PlayHow how)
    {
        if (!Server.PlayFromList(listId, position, key, how)) Log.Info("playing from a list: no phone connected");
    }

    public void Search(string query, string? pill = null) => Server.Search(query, pill);

    public void SetListFilter(string listId, string filter) => Server.SetListFilter(listId, filter);

    public void OpenPage(string listId, int position, string key)
    {
        if (!Server.OpenPage(listId, position, key)) Log.Info("opening a page: no phone connected");
    }

    public void SetLyricsWanted(bool wanted, string songId) => Server.SetLyricsWanted(wanted, songId);

    private void StartListening(string? reason = null)
    {
        BluetoothHost.Start(reason);
        TcpHost?.Start(reason);
    }

    public void SetAcceptConnections(bool accept)
    {
        Settings.AcceptConnections = accept;
        Settings.Save(Log);
        // Turning it back on sets up a new listener (socket and SDP record), so it also renews one that stopped working.
        if (accept) StartListening("accepting connections turned on");
        else
        {
            // Stopping can wait for the accept thread; keep the UI responsive.
            Task.Run(() =>
            {
                BluetoothHost.Stop();
                TcpHost?.Stop();
            });
        }
    }

    /// <summary>The slider moved: the session volume follows it through the perceptual curve.</summary>
    public void SetVolume(int percent)
    {
        Settings.SetPercent(percent);
        Engine.SetVolume(VolumeCurve.ToScalar(Settings.Percent));
    }

    public void SaveSettings() => Settings.Save(Log);

    public void Disconnect() => Server.Disconnect(ByeReason.DisconnectedByUser, "disconnected on the PC");

    public void Dispose()
    {
        try { BluetoothHost.Stop(); } catch (Exception e) { Log.Error("stopping Bluetooth failed", e); }
        try { TcpHost?.Stop(); } catch (Exception e) { Log.Error("stopping TCP failed", e); }
        try { Server.Shutdown(TimeSpan.FromSeconds(1)); } catch (Exception e) { Log.Error("server shutdown failed", e); }
        try { Engine.Dispose(); } catch (Exception e) { Log.Error("audio shutdown failed", e); }
        Settings.Save(Log);
    }
}

internal static class Program
{
    private const string MutexName = @"Local\PrismaticaBridge.SingleInstance";
    private const string ShowEventName = @"Local\PrismaticaBridge.Show";

    [STAThread]
    private static int Main(string[] args)
    {
        using var mutex = new Mutex(true, MutexName, out bool first);
        if (!first)
        {
            // Already running: bring its window up instead.
            try
            {
                using var show = EventWaitHandle.OpenExisting(ShowEventName);
                show.Set();
            }
            catch (Exception) { /* the other instance is starting or exiting */ }
            return 0;
        }

        bool minimized = false;
        IPAddress? tcp = null;
        for (int i = 0; i < args.Length; i++)
        {
            switch (args[i])
            {
                case "--minimized":
                    minimized = true;
                    break;
                case "--tcp":
                    tcp = IPAddress.Loopback;
                    if (i + 1 < args.Length && !args[i + 1].StartsWith("--", StringComparison.Ordinal))
                    {
                        if (!IPAddress.TryParse(args[++i], out tcp))
                        {
                            MessageBox.Show($"Not an IP address: {args[i]}", "Prismatica Bridge", MessageBoxButtons.OK, MessageBoxIcon.Error);
                            return 2;
                        }
                    }
                    break;
            }
        }

        var log = new FileLog(Path.Combine(AppPaths.DataDirectory, "bridge.log"));
        log.Info($"Prismatica Bridge starting (args: {string.Join(' ', args)})");
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (_, e) => log.Error("unhandled UI exception", e.Exception);
        AppDomain.CurrentDomain.UnhandledException += (_, e) => log.Error("unhandled exception", e.ExceptionObject as Exception);
        TaskScheduler.UnobservedTaskException += (_, e) => { log.Error("unobserved task exception", e.Exception); e.SetObserved(); };

        ApplicationConfiguration.Initialize();
        var settings = AppSettings.Load(log);
        using var app = new BridgeApp(log, settings, tcp);
        using var form = new MainForm(app);
        _ = form.Handle; // create the handle so other threads can BeginInvoke before the window is ever shown
        // Resume and device changes renew the Bluetooth listener (it can stop accepting silently after sleep).
        using var watcher = new Bluetooth.SystemWatcher(app.BluetoothHost, log);

        using var showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
        var stopShow = new ManualResetEvent(false);
        var showThread = new Thread(() =>
        {
            var handles = new WaitHandle[] { showEvent, stopShow };
            while (WaitHandle.WaitAny(handles) == 0) form.ShowFromOtherThread();
        }) { IsBackground = true, Name = "Show listener" };
        showThread.Start();

        if (!minimized) form.Show();
        Application.Run();
        stopShow.Set();
        log.Info("Prismatica Bridge exiting");
        return 0;
    }
}
