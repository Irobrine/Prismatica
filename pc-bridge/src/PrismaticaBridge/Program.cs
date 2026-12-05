using System.Net;
using System.Reflection;
using PrismaticaBridge.Audio;
using PrismaticaBridge.Bluetooth;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Render;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Local;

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
internal sealed class BridgeApp : IBridgeHost, ILibraryHost, IDisposable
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
        OpenLibrary(enhancePaths);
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

    // ---- The player: the phone's, or the PC's own while no phone is connected (Players, docs/pc-library-sync.md).

    public void SendCommand(BridgeCommand command, long argument = 0)
    {
        var player = Players.Active;
        if (!player.SendCommand(command, argument))
            Log.Info(player.IsLocal ? $"COMMAND {command}: not done on this PC's player" : $"COMMAND {command} not sent: no phone connected");
    }

    public void RequestQueueRange(int first, int last) => Players.Active.RequestQueue(first, last - first + 1);

    public void PlayQueued(uint queueIndex, string uid, int position)
    {
        if (!Players.Active.PlayQueued(queueIndex, uid, position)) Log.Info("playing a queued song: no phone connected");
    }

    public bool MoveQueued(int from, int to) => Players.Active.MoveQueued(from, to);

    public void RequestListRange(string listId, int first, int last) => Players.Active.RequestList(listId, first, last - first + 1);

    public void PlayFromList(string listId, int position, string key, PlayHow how)
    {
        var player = Players.Active;
        if (!player.PlayFromList(listId, position, key, how))
            Log.Info(player.IsLocal ? "playing from a list on this PC: not played" : "playing from a list: no phone connected");
    }

    public void Search(string query, string? pill = null) => Players.Active.Search(query, pill);

    public void SetListFilter(string listId, string filter) => Players.Active.SetListFilter(listId, filter);

    public bool ShuffleList(string listId) => Players.Active.PlayFromList(listId, 0, "", PlayHow.ShuffleList);

    public PhoneReconnector Reconnector { get; }

    /// <summary>A phone connected: remember it (over Bluetooth) for Reconnect; a Reconnect under way is done.</summary>
    private void OnPhoneConnected(string name, string remote)
    {
        Reconnector.OnConnected();
        Players.PhoneConnected(); // the phone takes over: the PC's own player pauses, its queue kept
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
        if (!Players.Active.OpenPage(listId, position, key)) Log.Info("opening a page: no phone connected");
    }

    public void SetLyricsWanted(bool wanted, string songId)
    {
        var player = Players.Active;
        if (wanted) player.RequestLyrics(songId);
        else player.StopLyrics();
    }

    public void SongAction(string listId, int position, string key, SongAction action, string argument = "")
    {
        if (!Players.Active.SongAction(listId, position, key, action, argument)) Log.Info($"song action {action}: no phone connected");
    }

    public void RemoveQueued(uint queueIndex, string uid)
    {
        if (!Players.Active.RemoveQueued(queueIndex, uid)) Log.Info("removing a queued song: no phone connected");
    }

    // The lyrics' sources are the phone's (none on this PC).
    public void RequestLyricsSources(string songId)
    {
        if (!Players.LocalActive) Server.RequestLyricsSources(songId);
    }

    public void SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs)
    {
        if (!Players.Active.SongActions(listId, action, argument, songs)) Log.Info($"song actions {action}: not done");
    }

    public void SetLyricsSource(string songId, string sourceId)
    {
        if (Players.LocalActive || !Server.SetLyricsSource(songId, sourceId)) Log.Info("choosing a lyrics source: no phone connected");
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

    // ---- The library (docs/pc-library-sync.md): the store, its sync, render streams, lyrics timed on the PC, the PC's player

    public LibraryStore? Library { get; private set; }
    public LibrarySyncServer? Sync { get; private set; }
    public RenderStreams? Render { get; private set; }
    public OfflineAligner? Aligner { get; private set; }
    public ResultDelivery? Results { get; private set; }
    public LocalPlayer? LocalPlayer { get; private set; }
    public LocalBackend? LocalBackend { get; private set; }
    public PhoneBackend PhoneBackend { get; private set; } = null!;

    /// <summary>The player the window shows: the phone's while one is connected, else the PC's own.</summary>
    public BackendSwitch Players { get; private set; } = null!;

    /// <summary>
    /// Opens the library (the folder from the settings, null the default) and registers what serves it with the server,
    /// before any phone connects. FFmpeg is found in <c>ffmpeg\</c> beside the exe (FfmpegLibrary's own first place
    /// after a test's SearchPath, which is internal to Core). A library that doesn't open leaves the bridge as it was
    /// before (no library flag in WELCOME, no local player).
    /// </summary>
    private void OpenLibrary(Core.Enhance.EnhancePaths enhancePaths)
    {
        try
        {
            Library = new LibraryStore(Settings.LibraryFolder);
            if (Settings.LibraryCapBytes is ulong cap && cap > 0 && cap != Library.Cap) Library.Cap = cap;
            Log.Info($"library: {Library.Root} (id {Library.LibraryId}, cap {Library.Cap / 1e9:0.#} GB)");
        }
        catch (Exception e)
        {
            Log.Error($"library: opening {(Settings.LibraryFolder ?? "the default folder")} failed; library sync and the PC's player are off", e);
            Library = null;
        }
        if (Library is { } store)
        {
            var decoders = Core.Media.FfmpegDecoderFactory.Instance;
            Sync = new LibrarySyncServer(store, Log, decoders);
            Server.AddExtension(Sync);
            Render = new RenderStreams(new RenderPipelineFactory(store, decoders, Log), Engine, Log);
            Server.AddExtension(Render);

            // ---- Lyrics timed on the PC (package 6a): the offline aligner beside the phone's jobs, results to the phone.
            OfflineAligner.CleanWorkDirectory(enhancePaths.Work, Log);
            Aligner = OfflineAligner.Beside(Jobs, store, enhancePaths.Work, Log);
            Results = new ResultDelivery(store, Log);
            Server.AddExtension(Results);

            // ---- The PC's own player (package 7).
            LocalPlayer = new LocalPlayer(new LibraryFormSource(store), decoders, Engine, Log);
            LocalBackend = new LocalBackend(store, LocalPlayer, Log)
            {
                // Package 6b: the PC's own word timing (null when the phone's final words are in the stored lyrics already).
                TimedLyrics = songId => Core.Enhance.AlignFinish.FinalFor(store, songId),
            };

            Sync.Changed += () => LibraryChanged?.Invoke();
            Aligner.Changed += () => LibraryChanged?.Invoke();
            store.Changed += () => LibraryChanged?.Invoke();
        }
        PhoneBackend = new PhoneBackend(Server);
        Players = new BackendSwitch(PhoneBackend, LocalBackend, () => Server.GetSnapshot().Connected);
        Players.Switched += () =>
        {
            Log.Info(Players.LocalActive ? "player: on this PC" : "player: the phone's");
            LibraryChanged?.Invoke();
        };
    }

    // ILibraryHost (MainForm.Library.cs)

    public BridgeSnapshot PlayerSnapshot() => Players.Active.GetSnapshot();

    public bool LocalActive => Players.LocalActive;

    public bool HasLibrary => Library is not null;

    public event Action? LibraryChanged;

    public LibrarySyncSnapshot SyncSnapshot => Sync?.Snapshot ?? LibrarySyncSnapshot.None;

    public bool CanControlSync => Sync?.CanControl == true;

    public bool ControlSync(LibControl control)
    {
        if (Sync is not { } sync) return false;
        bool sent = control switch
        {
            LibControl.Start => sync.Start(),
            LibControl.Pause => sync.Pause(),
            LibControl.Resume => sync.Resume(),
            LibControl.Cancel => sync.Cancel(),
            _ => false,
        };
        Log.Info($"library sync: {control} {(sent ? "sent" : "not sent (no phone)")}");
        return sent;
    }

    public LibraryUsage? LibraryUsageNow()
    {
        try { return Library?.Usage(); }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            Log.Warn($"library: reading its size failed: {e.Message}");
            return null;
        }
    }

    public LibraryState LibraryStateNow => Library?.State ?? LibraryState.Off;

    public LibraryRecheckSnapshot Recheck => Sync?.Recheck ?? LibraryRecheckSnapshot.None;

    public string LibraryFolder => Library?.Root ?? LibraryPaths.ResolveRoot(Settings.LibraryFolder);

    /// <summary>Set by a move: once the window closes, <see cref="Program"/> starts the bridge again.</summary>
    public bool RestartRequested { get; private set; }

    /// <summary>What moving the library to <paramref name="folder"/> would take (or why it can't), without touching either folder.</summary>
    public LibraryMovePlan PlanLibraryMove(string folder) =>
        LibraryMover.Plan(Library?.Root ?? LibraryPaths.ResolveRoot(Settings.LibraryFolder), folder, Library?.LibraryId);

    /// <summary>
    /// Moves the whole library to the plan's target: the sync is paused and everything holding the library is stopped
    /// and closed first, then <see cref="LibraryMover"/> moves the files. On success the new folder is saved and the
    /// bridge asks to be restarted (a failed or cancelled move also restarts, so the library opens again where it is).
    /// </summary>
    public LibraryMoveResult MoveLibrary(LibraryMovePlan plan,
        IProgress<(long Done, long Total, string Step)> progress, CancellationToken cancel)
    {
        if (plan.Error is not null) return new LibraryMoveResult(LibraryMoveOutcome.Failed, plan.Source, plan.Target, plan.Error);
        if (!HasLibrary) return new LibraryMoveResult(LibraryMoveOutcome.Failed, plan.Source, plan.Target, "There's no library on this PC.");
        try { cancel.ThrowIfCancellationRequested(); }
        catch (OperationCanceledException) { return new LibraryMoveResult(LibraryMoveOutcome.Cancelled, plan.Source, plan.Target); }

        Log.Info($"library: moving {plan.Source} to {plan.Target} ({plan.Files:N0} files, {plan.Bytes / 1e9:0.0} GB)");
        try { SuspendLibraryForMove(); }
        catch (Exception e)
        {
            Log.Error("library: stopping it for the move failed", e);
            RestartRequested = true;
            return new LibraryMoveResult(LibraryMoveOutcome.Failed, plan.Source, plan.Target, $"Couldn't stop the library: {e.Message}");
        }

        LibraryMoveResult result;
        try { result = LibraryMover.Move(plan, progress, cancel); }
        catch (Exception e) { result = new LibraryMoveResult(LibraryMoveOutcome.Failed, plan.Source, plan.Target, e.Message); }

        if (result.Succeeded)
        {
            Settings.LibraryFolder = string.Equals(plan.Target, LibraryPaths.DefaultRoot(), StringComparison.OrdinalIgnoreCase) ? null : plan.Target;
            // A limit set for the old drive (often 80% of its free space) would leave the library "full" on a roomier
            // one at once: the room the new drive has becomes the limit, keeping what is already there.
            if (Settings.LibraryCapBytes is { } cap)
            {
                ulong? free = LibraryMover.FreeSpaceOf(plan.Target);
                ulong used = (ulong)Math.Max(0, plan.Bytes);
                if (free is { } f && used + f / 5 > cap)
                {
                    ulong raised = used + f - f / 5; // what fits, leaving a fifth of the drive free
                    Settings.LibraryCapBytes = raised;
                    Log.Info($"library: size limit raised to {raised / 1e9:0.0} GB for {plan.Target} (it was {cap / 1e9:0.0} GB)");
                }
            }
            Settings.Save(Log);
            Log.Info($"library: moved to {plan.Target}; the bridge will restart");
        }
        else
        {
            Log.Warn($"library: moving to {plan.Target} {result.Outcome}: {result.Error ?? "cancelled"}; restarting with the library where it is");
        }
        // Either way the library was stopped: a restart opens it again (at the new folder on success, else the old one).
        RestartRequested = true;
        return result;
    }

    /// <summary>
    /// Stops everything that holds the library before its files move: the sync (paused first, so the phone's transfer
    /// ends), the PC's player, the aligner, render streams and result delivery, then the store, whose connections are
    /// closed so no file handle is left and its WAL is checkpointed. The bridge restarts after the move.
    /// </summary>
    private void SuspendLibraryForMove()
    {
        try { Sync?.Pause(); } catch (Exception e) { Log.Warn($"library: pausing the sync failed: {e.Message}"); }
        try { LocalBackend?.Dispose(); } catch (Exception e) { Log.Warn($"library: stopping the PC's player failed: {e.Message}"); }
        try { LocalPlayer?.Dispose(); } catch (Exception e) { Log.Warn($"library: stopping the PC's player failed: {e.Message}"); }
        try { Aligner?.Dispose(); } catch (Exception e) { Log.Warn($"library: stopping the offline aligner failed: {e.Message}"); }
        try { Render?.Dispose(); } catch (Exception e) { Log.Warn($"library: stopping render streams failed: {e.Message}"); }
        try { Results?.Dispose(); } catch (Exception e) { Log.Warn($"library: stopping result delivery failed: {e.Message}"); }
        try { Sync?.Dispose(); } catch (Exception e) { Log.Warn($"library: stopping the library sync failed: {e.Message}"); }
        try { Library?.Dispose(); } catch (Exception e) { Log.Warn($"library: closing the library failed: {e.Message}"); }
        LocalBackend = null;
        LocalPlayer = null;
        Aligner = null;
        Render = null;
        Results = null;
        Sync = null;
        Library = null;
        // No library now: show only the phone's player until the restart.
        Players = new BackendSwitch(PhoneBackend, null, () => Server.GetSnapshot().Connected);
        LibraryChanged?.Invoke();
    }

    public string SongTitle(string songId)
    {
        try { return Library?.Song(songId)?.Title is { Length: > 0 } t ? t : songId; }
        catch (Exception e) when (e is not OutOfMemoryException) { return songId; }
    }

    /// <summary>The most bytes the library may take (kept with the settings and in the library).</summary>
    public string? SetLibraryCap(ulong bytes)
    {
        if (Library is not { } store) return "There's no library on this PC.";
        if (bytes < 1_000_000_000) return "At least 1 GB.";
        try { store.Cap = bytes; }
        catch (Exception e) when (e is not OutOfMemoryException) { return $"Couldn't change it: {e.Message}"; }
        Settings.LibraryCapBytes = bytes;
        Settings.Save(Log);
        Log.Info($"library: cap {bytes / 1e9:0.#} GB");
        LibraryChanged?.Invoke();
        return null;
    }

    public OfflineAlignerSnapshot? AlignerSnapshot => Aligner?.Snapshot;

    public bool AlignerPaused => Aligner?.IsPaused == true;

    public void PauseAligner(bool pause)
    {
        if (pause) Aligner?.Pause();
        else Aligner?.Resume();
    }

    public int AlignerCanTime(bool onlyWithoutWordTiming) => Aligner?.CanTimeNow(onlyWithoutWordTiming) ?? 0;

    public void TimeAllLyrics(bool onlyWithoutWordTiming)
    {
        if (Aligner is not { } aligner) return;
        aligner.EnqueueAll(onlyWithoutWordTiming);
        Log.Info($"offline aligner: timing every song that needs it{(onlyWithoutWordTiming ? " but isn't word by word yet" : "")} ({aligner.QueuedCount} queued)");
    }

    public void TimeLyricsOnPc(string listId, IReadOnlyList<SongRef> songs)
    {
        if (Aligner is not { } aligner) return;
        int queued = 0;
        foreach (string songId in LocalSongIds(listId, songs).Distinct(StringComparer.Ordinal))
            if (aligner.Enqueue(songId)) queued++;
        Log.Info($"offline aligner: {queued} song(s) queued from the PC's player ({aligner.QueuedCount} queued)");
    }

    public void CancelAligner()
    {
        Aligner?.ClearQueue();
        Log.Info("offline aligner: queue cleared");
    }

    public LibraryDeliverySnapshot Delivery => Sync?.Delivery ?? LibraryDeliverySnapshot.None;

    public LibraryDeliveryPending? DeliveryPending => Sync?.PendingDelivery();

    public bool PauseDelivery()
    {
        bool sent = Sync?.PauseDelivery() == true;
        Log.Info($"library: delivery paused {(sent ? "" : "locally (no phone)")}");
        return sent;
    }

    public bool ResumeDelivery()
    {
        bool sent = Sync?.ResumeDelivery() == true;
        Log.Info($"library: delivery resumed {(sent ? "" : "locally (no phone)")}");
        return sent;
    }

    /// <summary>
    /// "Send to the phone": LIBRARY again and the stems offered anew. The line says what was asked for, counted before
    /// the nudge so it names what the listener pressed for.
    /// </summary>
    public string? SendToPhone()
    {
        if (Sync is not { } sync) return "There's no library on this PC.";
        if (sync.PendingDelivery() is not { } pending) return "No phone is connected: the timed lyrics and the vocals wait for one.";
        if (!pending.Any) return "Nothing is waiting: no timed lyrics or vocals are left to send.";
        if (!sync.Nudge()) return "The phone couldn't be asked: it may have disconnected.";
        string results = pending.Results > 0 ? $"{pending.Results:N0} timed {(pending.Results == 1 ? "song" : "songs")}" : "";
        string stems = pending.Stems > 0 ? $"{pending.Stems:N0} {(pending.Stems == 1 ? "set" : "sets")} of vocals" : "";
        string what = results.Length > 0 && stems.Length > 0 ? results + " and " + stems : results + stems;
        Log.Info($"library: asked the phone to fetch {what}");
        return $"Asked the phone to fetch {what}.";
    }

    /// <summary>The song ids a song menu's targets stand for on the PC's own player (a list's key is its id, the queue's a uid).</summary>
    private IEnumerable<string> LocalSongIds(string listId, IReadOnlyList<SongRef> songs)
    {
        if (listId is SongActionMessage.NowListId or SongActionMessage.QueueListId)
        {
            LocalPlayerState? state = LocalPlayer?.State();
            if (listId == SongActionMessage.NowListId)
            {
                if (state?.CurrentEntry is { } current) yield return current.Track.SongId;
                yield break;
            }
            foreach (SongRef song in songs)
                if (state?.Queue.FirstOrDefault(e => e.Uid == song.Key) is { } entry) yield return entry.Track.SongId;
            yield break;
        }
        foreach (SongRef song in songs)
            if (song.Key.Length > 0) yield return song.Key;
    }

    public void Dispose()
    {
        try { BluetoothHost.Stop(); } catch (Exception e) { Log.Error("stopping Bluetooth failed", e); }
        try { TcpHost?.Stop(); } catch (Exception e) { Log.Error("stopping TCP failed", e); }
        try { WiredHost?.Stop(); } catch (Exception e) { Log.Error("stopping the USB listener failed", e); }
        // The reverses stay set on the phones (they point at a port nobody listens on): adb's other users are left alone.
        try { Adb.Dispose(); } catch (Exception e) { Log.Error("stopping adb watch failed", e); }
        // The PC's player first (its output is the audio engine's), then the aligner (it uses the lyrics engine).
        try { LocalBackend?.Dispose(); } catch (Exception e) { Log.Error("stopping the PC's player failed", e); }
        try { LocalPlayer?.Dispose(); } catch (Exception e) { Log.Error("stopping the PC's player failed", e); }
        try { Aligner?.Dispose(); } catch (Exception e) { Log.Error("stopping the offline aligner failed", e); }
        try { Jobs.Dispose(); } catch (Exception e) { Log.Error("stopping enhancement jobs failed", e); }
        try { Enhance.Dispose(); } catch (Exception e) { Log.Error("stopping the lyrics engine failed", e); }
        try { Server.Shutdown(TimeSpan.FromSeconds(1)); } catch (Exception e) { Log.Error("server shutdown failed", e); }
        // After the server: render streams (their outputs), result delivery, the sync, and the store last.
        try { Render?.Dispose(); } catch (Exception e) { Log.Error("stopping render streams failed", e); }
        try { Results?.Dispose(); } catch (Exception e) { Log.Error("stopping result delivery failed", e); }
        try { Sync?.Dispose(); } catch (Exception e) { Log.Error("stopping the library sync failed", e); }
        try { Library?.Dispose(); } catch (Exception e) { Log.Error("closing the library failed", e); }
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
        bool restart = RunBridge(tcp, minimized);

        if (restart)
        {
            // The app (its library store and listeners) is disposed by now: release the single-instance mutex before
            // starting the new process, or it would only wake this one and exit.
            try { mutex.ReleaseMutex(); } catch (ApplicationException) { }
            try
            {
                log.Info("Prismatica Bridge restarting");
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(Application.ExecutablePath) { UseShellExecute = true });
            }
            catch (Exception e) { log.Error("restarting Prismatica Bridge failed", e); }
        }
        return 0;

        // Everything that needs the app (and its disposal) before a move can restart it: owned here so the store is
        // closed before Process.Start.
        bool RunBridge(IPAddress? tcpAddress, bool startMinimized)
        {
            var settings = AppSettings.Load(log);
            using var app = new BridgeApp(log, settings, tcpAddress);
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

            if (!startMinimized) form.Show();
            Application.Run();
            stopShow.Set();
            log.Info("Prismatica Bridge exiting");
            return app.RestartRequested;
        }
    }
}
