using System.Net;
using System.Reflection;
using PrismaticaBridge.Audio;
using PrismaticaBridge.Bluetooth;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>Wires the server, the audio engine and the listeners together; the UI talks to this.</summary>
internal sealed class BridgeApp : IDisposable
{
    public BridgeApp(IBridgeLog log, AppSettings settings, IPAddress? tcpAddress)
    {
        Log = log;
        Settings = settings;
        string version = Assembly.GetExecutingAssembly().GetName().Version?.ToString(3) ?? "1.0.0";
        Engine = new AudioEngine(log, settings.Volume);
        Server = new BridgeServer(new BridgeServerOptions { PcName = Environment.MachineName, AppVersion = version }, Engine, log: log);
        Engine.OutputChanged += Server.NotifyOutputChanged;
        Engine.VolumeObserved += v =>
        {
            Settings.Volume = v;
            Settings.Save(Log);
            VolumeObserved?.Invoke(v);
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

    public event Action<float>? VolumeObserved;

    private void StartListening()
    {
        BluetoothHost.Start();
        TcpHost?.Start();
    }

    public void SetAcceptConnections(bool accept)
    {
        Settings.AcceptConnections = accept;
        Settings.Save(Log);
        if (accept) StartListening();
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

    public void SetVolume(float volume)
    {
        Settings.Volume = volume;
        Engine.SetVolume(volume);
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
