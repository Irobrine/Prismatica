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

    /// <summary>The wired link's loopback listener (null when a --tcp listener covers loopback).</summary>
    ListenerHost? WiredHost { get; }

    /// <summary>The wired link's adb side: its state for the "Wired:" line.</summary>
    WiredStatus WiredStatus { get; }

    /// <summary>The wired state changed (any thread).</summary>
    event Action? WiredChanged;

    /// <summary>"Use USB when plugged in": on, the loopback listener and adb reverse; off, neither.</summary>
    void SetUseUsb(bool use);

    /// <summary>Downloads Google's platform-tools (the user asked), progress in <see cref="WiredStatus"/>.</summary>
    void DownloadPlatformTools();

    /// <summary>The lyrics engine (docs/pc-bridge.md, "Lyrics enhancement on the PC").</summary>
    Core.Enhance.EngineStatus EnhanceStatus { get; }

    /// <summary>The phone's job the engine is on (or the next one), null with none.</summary>
    Core.Enhance.JobSnapshot? EnhanceJob { get; }

    /// <summary>What the phone's enhancement queue says it's doing (the whole of a job, the phone's steps too), or null.</summary>
    EnhanceStatusMessage? PhoneEnhance { get; }

    /// <summary>Pause, resume or cancel the phone's enhancement queue.</summary>
    void ControlEnhance(EnhanceControl control);

    /// <summary>The lyrics engine's state or its job changed (any thread).</summary>
    event Action? EnhanceChanged;

    /// <summary>Sets the lyrics engine up (the user asked): downloads and checks it, progress in <see cref="EnhanceStatus"/>.</summary>
    void SetUpEnhance();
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

    /// <summary>Shuffles a whole list (COMMAND 12, how 3). False when no phone is connected.</summary>
    bool ShuffleList(string listId);

    /// <summary>
    /// Has the last phone connect again (also after a Disconnect): accepting connections turned back on if it was off,
    /// then the phone's doorbell rung (off the UI thread, ~10 s at most). <see cref="Reconnector"/> has the outcome.
    /// </summary>
    void Reconnect();

    /// <summary>Reconnect's state and status line.</summary>
    PhoneReconnector Reconnector { get; }

    /// <summary>Whether Reconnect can be pressed now (no phone connected, one known, not asking already).</summary>
    bool CanReconnect { get; }

    /// <summary>Whether lyrics are shown (LYRICS_REQUEST when that changes).</summary>
    void SetLyricsWanted(bool wanted, string songId);

    /// <summary>A song menu's action (SONG_ACTION): a list's row, a queued song ("queue") or the song playing ("now").</summary>
    void SongAction(string listId, int position, string key, SongAction action, string argument = "");

    /// <summary>Removes a song still to come from the queue (COMMAND 15).</summary>
    void RemoveQueued(uint queueIndex, string uid);

    /// <summary>One action for several songs of a list or the queue, picked together (SONG_ACTIONS).</summary>
    void SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs);

    /// <summary>What each lyrics source has for the song (LYRICS_SOURCES_REQUEST).</summary>
    void RequestLyricsSources(string songId);

    /// <summary>These lyrics for the song from now on (LYRICS_SOURCE).</summary>
    void SetLyricsSource(string songId, string sourceId);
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
        Reconnector = new PhoneReconnector((address, token) => Task.Run(() => RingWhenListening(address, token), token), log);
        Server.PhoneConnected += OnPhoneConnected;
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
        // The wired link (USB through adb reverse): TCP on loopback only. A --tcp listener on loopback or every address
        // already takes those connections (always, whatever the USB setting: it's for testing).
        bool tcpCoversLoopback = tcpAddress is not null && (IPAddress.IsLoopback(tcpAddress) || tcpAddress.Equals(IPAddress.Any));
        if (!tcpCoversLoopback)
            WiredHost = new ListenerHost("USB", () => new TcpBridgeListener(IPAddress.Loopback), Server, log, retryMs: 3000);
        else
            log.Info("wired: the --tcp listener takes loopback connections; no separate USB listener");
        Adb = new AdbBridge(new ProcessAdbRunner(), Core.Adb.FindOnThisPc, log);
        Adb.Changed += () => WiredChanged?.Invoke();
        // The lyrics engine: its helper starts on the phone's first job (over USB) and stops when idle.
        var enhancePaths = Core.Enhance.EnhancePaths.ForThisUser();
        Core.Enhance.EnhanceJobs.CleanWorkDirectory(enhancePaths.Work, log);
        Enhance = new Core.Enhance.HelperEngine(enhancePaths, log);
        Enhance.StatusChanged += () => EnhanceChanged?.Invoke();
        Jobs = new Core.Enhance.EnhanceJobs(Enhance, enhancePaths.Work, log);
        Jobs.Changed += () => EnhanceChanged?.Invoke();
        Server.AttachEnhance(Jobs);
        log.Info($"enhance: {Enhance.Status.Describe()}");
        if (settings.AcceptConnections) StartListening();
        if (settings.UseUsbWhenPluggedIn) Adb.Start();
        else Adb.ShowDownload(new WiredStatus(WiredState.Off));
    }

    /// <summary>The wired link's loopback listener (null when a --tcp listener covers loopback).</summary>
    public ListenerHost? WiredHost { get; }

    public AdbBridge Adb { get; }

    public WiredStatus WiredStatus => Adb.Status;

    public event Action? WiredChanged;

    public void SetUseUsb(bool use)
    {
        if (Settings.UseUsbWhenPluggedIn == use) return;
        Settings.UseUsbWhenPluggedIn = use;
        Settings.Save(Log);
        Log.Info($"wired: use USB when plugged in: {(use ? "on" : "off")}");
        if (use)
        {
            if (Settings.AcceptConnections) WiredHost?.Start("USB turned on");
            Adb.Start();
        }
        else
        {
            // The listener refuses from now on; the reverses this PC set are taken back.
            Task.Run(async () =>
            {
                WiredHost?.Stop();
                await Adb.StopAsync().ConfigureAwait(false);
            });
        }
    }

    private int _downloading;
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromMinutes(5) };

    public void DownloadPlatformTools()
    {
        if (Interlocked.Exchange(ref _downloading, 1) == 1) return;
        string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        Log.Info($"wired: downloading Google's platform-tools from {PlatformTools.Url}");
        Adb.ShowDownload(new WiredStatus(WiredState.Downloading, Progress: 0));
        Task.Run(async () =>
        {
            try
            {
                long lastPercent = -1;
                var progress = new Progress<double>(f =>
                {
                    long percent = (long)(f * 100);
                    if (percent == Interlocked.Exchange(ref lastPercent, percent)) return;
                    Adb.ShowDownload(new WiredStatus(WiredState.Downloading, Progress: f));
                });
                await PlatformTools.InstallAsync(Http, localAppData, progress, CancellationToken.None).ConfigureAwait(false);
                Log.Info($"wired: platform-tools installed in {Core.Adb.PlatformToolsDirectory(localAppData)}");
                Adb.ShowDownload(new WiredStatus(WiredState.Starting));
                if (Settings.UseUsbWhenPluggedIn) await Adb.PollAsync(CancellationToken.None).ConfigureAwait(false);
            }
            catch (Exception e)
            {
                string why = e is HttpRequestException or TaskCanceledException ? "couldn't reach Google" : e.Message;
                Log.Warn($"wired: downloading platform-tools failed: {e.Message}");
                Adb.ShowDownload(new WiredStatus(WiredState.NeedsTools, Error: why));
            }
            finally
            {
                Interlocked.Exchange(ref _downloading, 0);
            }
        });
    }

    public Core.Enhance.HelperEngine Enhance { get; }
    public Core.Enhance.EnhanceJobs Jobs { get; }
    public Core.Enhance.EngineStatus EnhanceStatus => Enhance.Status;
    public Core.Enhance.JobSnapshot? EnhanceJob => Jobs.Snapshot();
    public EnhanceStatusMessage? PhoneEnhance => Server.PhoneEnhanceStatus;

    public void ControlEnhance(EnhanceControl control)
    {
        if (!Server.ControlEnhance(control)) Log.Info($"enhance {control}: no phone connected");
    }
    public event Action? EnhanceChanged;
    private int _settingUp;
    private static readonly HttpClient SetupHttp = new() { Timeout = TimeSpan.FromMinutes(30) };

    /// <summary>The display adapters' names, from their driver entries (the class Windows files graphics cards under).</summary>
    private static List<string> DisplayAdapters()
    {
        var names = new List<string>();
        try
        {
            using var cls = Microsoft.Win32.Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}");
            if (cls is null) return names;
            foreach (string sub in cls.GetSubKeyNames())
            {
                if (!sub.All(char.IsDigit)) continue;
                using var key = cls.OpenSubKey(sub);
                if (key?.GetValue("DriverDesc") is string desc && desc.Length > 0) names.Add(desc);
            }
        }
        catch (Exception e) when (e is System.Security.SecurityException or UnauthorizedAccessException or IOException) { }
        return names;
    }

    public void SetUpEnhance()
    {
        if (Interlocked.Exchange(ref _settingUp, 1) == 1) return;
        Log.Info($"enhance: setting up in {Enhance.Paths.Root}");
        Enhance.BeginSetup();
        Task.Run(async () =>
        {
            string? failure = null;
            var started = System.Diagnostics.Stopwatch.StartNew();
            try
            {
                var adapters = DisplayAdapters();
                Log.Info($"enhance: display adapters: {string.Join(", ", adapters)}");
                var backend = Core.Enhance.GpuBackends.Pick(adapters)
                              ?? throw new InvalidOperationException("it needs an NVIDIA or AMD graphics card");
                Log.Info($"enhance: setting up for {Core.Enhance.GpuBackends.Describe(backend)}");
                var setup = new Core.Enhance.EnhanceSetup(Enhance.Paths, backend, SetupHttp, Log);
                string lastStep = "";
                await setup.RunAsync((step, progress) =>
                {
                    // A step once in the log, not each of its progress updates ("downloading … (1.2 of 3.4 GB)").
                    string name = step.Split(" (")[0];
                    if (name != lastStep) Log.Info($"enhance: setup: {name}");
                    lastStep = name;
                    Enhance.ShowSetup(step, progress);
                }, CancellationToken.None).ConfigureAwait(false);
                Log.Info($"enhance: set up in {started.Elapsed.TotalMinutes:0.0} min");
            }
            catch (Exception e)
            {
                failure = e is HttpRequestException or TaskCanceledException ? "couldn't download it" : e.Message;
                Log.Warn($"enhance: setup failed: {e.Message} (see {Enhance.Paths.SetupLog})");
            }
            finally
            {
                Enhance.EndSetup(failure);
                Interlocked.Exchange(ref _settingUp, 0);
            }
        });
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

    public bool ShuffleList(string listId) => Server.PlayFromList(listId, 0, "", PlayHow.ShuffleList);

    public PhoneReconnector Reconnector { get; }

    /// <summary>A phone connected: remember it (over Bluetooth) for Reconnect; a Reconnect under way is done.</summary>
    private void OnPhoneConnected(string name, string remote)
    {
        Reconnector.OnConnected();
        if (BluetoothAddress.FromRemote(remote) is not { } address) return; // over TCP: nothing to call back
        if (address == Settings.LastPhoneAddress && name == Settings.LastPhoneName) return;
        Settings.LastPhoneAddress = address;
        Settings.LastPhoneName = name;
        Settings.Save(Log);
        Log.Info($"reconnect: the phone to call back is now \"{name}\" ({address})");
    }

    /// <summary>
    /// The doorbell, once this PC is listening on Bluetooth (just turned back on, it may still be setting up): the phone
    /// connects as soon as it's rung, so the listener must be there first. Counted in the reconnector's timeout.
    /// </summary>
    private void RingWhenListening(ulong address, CancellationToken token)
    {
        while (BluetoothHost.State == ListenerState.Starting && !token.IsCancellationRequested)
            token.WaitHandle.WaitOne(100);
        if (BluetoothHost.State != ListenerState.Listening)
            Log.Warn($"reconnect: the Bluetooth listener is {BluetoothHost.State} ({BluetoothHost.Detail}); ringing anyway");
        PhoneDoorbell.Ring(address, token);
    }

    public bool CanReconnect => PhoneReconnector.CanReconnect(Server.IsConnected, Settings.LastPhoneAddress, Reconnector.Status);

    public void Reconnect()
    {
        // What keeps the phone out on the PC: "Accept connections" off. Disconnect (BYE 1) leaves nothing here; the
        // phone waits to be asked, which the doorbell does.
        if (!Settings.AcceptConnections)
        {
            Log.Info("reconnect: accepting connections again");
            SetAcceptConnections(true);
        }
        if (Server.IsConnected)
        {
            Log.Info("reconnect: a phone is connected already");
            return;
        }
        if (!BluetoothAddress.TryParse(Settings.LastPhoneAddress, out _))
        {
            Log.Info("reconnect: no phone has connected over Bluetooth yet; waiting for one to connect");
            return;
        }
        _ = Reconnector.RingAsync(Settings.LastPhoneAddress!); // off the UI thread; logs and reports its outcome
    }

    public void OpenPage(string listId, int position, string key)
    {
        if (!Server.OpenPage(listId, position, key)) Log.Info("opening a page: no phone connected");
    }

    public void SetLyricsWanted(bool wanted, string songId) => Server.SetLyricsWanted(wanted, songId);

    public void SongAction(string listId, int position, string key, SongAction action, string argument = "")
    {
        if (!Server.SongAction(listId, position, key, action, argument)) Log.Info($"song action {action}: no phone connected");
    }

    public void RemoveQueued(uint queueIndex, string uid)
    {
        if (!Server.RemoveQueued(queueIndex, uid)) Log.Info("removing a queued song: no phone connected");
    }

    public void RequestLyricsSources(string songId) => Server.RequestLyricsSources(songId);

    public void SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs)
    {
        if (!Server.SongActions(listId, action, argument, songs)) Log.Info($"song actions {action}: no phone connected");
    }

    public void SetLyricsSource(string songId, string sourceId)
    {
        if (!Server.SetLyricsSource(songId, sourceId)) Log.Info("choosing a lyrics source: no phone connected");
    }

    private void StartListening(string? reason = null)
    {
        BluetoothHost.Start(reason);
        TcpHost?.Start(reason);
        if (Settings.UseUsbWhenPluggedIn) WiredHost?.Start(reason);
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
                WiredHost?.Stop();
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
        try { WiredHost?.Stop(); } catch (Exception e) { Log.Error("stopping the USB listener failed", e); }
        // The reverses stay set on the phones (they point at a port nobody listens on): adb's other users are left alone.
        try { Adb.Dispose(); } catch (Exception e) { Log.Error("stopping adb watch failed", e); }
        try { Jobs.Dispose(); } catch (Exception e) { Log.Error("stopping enhancement jobs failed", e); }
        try { Enhance.Dispose(); } catch (Exception e) { Log.Error("stopping the lyrics engine failed", e); }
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
