// ScreenshotForm: draws Prismatica Bridge's window offscreen to PNGs, for checking the layout and both themes without
// running the app (whose single-instance mutex may be held by a running copy). Not shipped.
//
//   dotnet run --project tools/ScreenshotForm -- [--out DIR] [--unaware]
//
// Without --unaware the process is per-monitor DPI aware, so the window is drawn at the primary monitor's scale;
// with it, at 100 %. Each run writes <scale>-<theme>-<scene>.png for the light and dark looks and these scenes:
// disconnected; connected and playing; connected, paused, with a long title, shuffle and repeat one.
// Nothing is saved to the app's settings; no tray icon, no audio, no Bluetooth.

using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using PrismaticaBridge;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

string outDir = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "..", "out-screens"));
bool unaware = false;
for (int i = 0; i < args.Length; i++)
{
    switch (args[i])
    {
        case "--out": outDir = Path.GetFullPath(args[++i]); break;
        case "--unaware": unaware = true; break;
        default: Console.Error.WriteLine($"unknown option {args[i]}"); return 2;
    }
}
Directory.CreateDirectory(outDir);

Application.SetHighDpiMode(unaware ? HighDpiMode.DpiUnaware : HighDpiMode.PerMonitorV2);
Application.EnableVisualStyles();
Application.SetCompatibleTextRenderingDefault(false);

var playing = new NowPlayingMessage("Test Title", "Test Artist", "Test Album",
    NowPlayingFlags.Playing | NowPlayingFlags.HasNext | NowPlayingFlags.HasPrevious, RepeatMode.All, 225_000, 83_000);
var longSong = new NowPlayingMessage(
    "A Very Long Song Title That Goes On And On (Extended Live Version) [Remastered 2024] & More",
    "Somebody & The Band With An Extremely Long Name", "Live at the Very Long Venue Name, Disc 2",
    NowPlayingFlags.Shuffle | NowPlayingFlags.HasPrevious, RepeatMode.One, 4_000_000, 3_725_000);
// Window sizes in 96-DPI units (the whole window); null: the size it opens at.
var scenes = new (string Name, NowPlayingMessage? Song, double? Drag, Size? Size)[]
{
    ("normal-disconnected", null, null, null),
    ("normal-playing", playing, null, null),
    ("normal-noqueue", playing, null, null), // connected, no QUEUE from the phone (an older Prismatica)
    ("tall-playing", playing, null, new Size(560, 1000)),
    ("normal-long", longSong, null, null),
    ("normal-dragging", playing, 0.7, null),
    ("min-long", longSong, null, new Size(360, 300)),
    ("min-disconnected", null, null, new Size(360, 300)),
    ("narrow-long", longSong, null, new Size(420, 820)),
    ("wide-long", longSong, null, new Size(1100, 750)),
    ("wide-playing", playing, null, new Size(1100, 750)),
    ("huge-playing", playing, null, new Size(1900, 1000)),
    // Landscape: the queue beside the card and status (and one just under the switch, still stacked).
    ("land-1200", playing, null, new Size(1200, 700)),
    ("land-1600-long", longSong, null, new Size(1600, 900)),
    ("land-max", playing, null, new Size(1920, 1040)),
    ("land-below", playing, null, new Size(1000, 800)),
    // The queue being reordered (the song at 152 dragged over 154) and a song just picked (153, before the phone answers).
    ("normal-qdrag", playing, null, null),
    ("land-1200-qdrag", playing, null, new Size(1200, 700)),
    ("normal-qpick", playing, null, null),
};
string? only = Environment.GetEnvironmentVariable("SCREENSHOT_ONLY"); // e.g. "wide" to render matching scenes only
if (only is not null) scenes = scenes.Where(s => s.Name.Contains(only)).ToArray();

int failures = 0;
foreach (bool dark in new[] { false, true })
{
    Theme.ForcedDark = dark;
    foreach (var (name, song, drag, size) in scenes)
    {
        try
        {
            string file = Capture(name, song, drag, size, dark);
            Console.WriteLine(file);
        }
        catch (Exception e)
        {
            Console.Error.WriteLine($"{name} ({(dark ? "dark" : "light")}): {e}");
            failures++;
        }
    }
}
return failures == 0 ? 0 : 1;

string Capture(string scene, NowPlayingMessage? song, double? drag, Size? size, bool dark)
{
    using var server = new BridgeServer(new BridgeServerOptions { PcName = "TESTPC", TickIntervalMs = 0 }, new FakeAudio());
    using var host = new FakeHost(server);
    using var phone = song is null ? null : FakePhoneConnection.Connect(server, song, withQueue: !scene.Contains("noqueue"));

    using var form = new MainForm(host, trayIcon: false)
    {
        StartPosition = FormStartPosition.Manual,
        Location = new Point(-32000, -32000),
        ShowInTaskbar = false,
    };
    form.Show();
    for (int i = 0; i < 5; i++) { Application.DoEvents(); Thread.Sleep(20); }
    if (size is { } z) form.Size = new Size(z.Width * form.DeviceDpi / 96, z.Height * form.DeviceDpi / 96);
    for (int i = 0; i < 3; i++) { Application.DoEvents(); Thread.Sleep(20); }
    form.RefreshStatus();
    if (scene.Contains("qdrag")) form.PreviewQueueDrag(152, 154);
    if (scene.Contains("qpick"))
    {
        host.PlayQueued(153, "song-153", 153); // the row lights up at once; nothing answers here
        form.RefreshStatus();
    }
    if (drag is { } fraction)
    {
        form.PreviewTimelineDrag(fraction);
        form.RefreshStatus(); // a refresh while dragging must leave the thumb where the user has it
    }
    for (int i = 0; i < 5; i++) { Application.DoEvents(); Thread.Sleep(20); }

    if (Environment.GetEnvironmentVariable("SCREENSHOT_DEBUG") == "1")
    {
        void Dump(Control c, string indent)
        {
            Console.WriteLine($"{indent}{c.GetType().Name} '{(c.Text.Length > 30 ? c.Text[..30] : c.Text)}' {c.Bounds} pref {c.PreferredSize} dpi {c.DeviceDpi}");
            foreach (Control k in c.Controls) Dump(k, indent + "  ");
        }
        Dump(form, "");
    }
    using var bmp = Snapshot(form);
    int percent = (int)Math.Round(form.DeviceDpi * 100 / 96.0);
    string path = Path.Combine(outDir, $"{percent}-{(dark ? "dark" : "light")}-{scene}.png");
    bmp.Save(path, System.Drawing.Imaging.ImageFormat.Png);
    form.Hide();
    return $"{path} ({bmp.Width}x{bmp.Height}, client {form.ClientSize.Width}x{form.ClientSize.Height}, dpi {form.DeviceDpi}; {form.LayoutReport})";
}

static Bitmap Snapshot(Form form)
{
    // The whole window as DWM draws it (title bar included); DrawToBitmap if that isn't available.
    GetWindowRect(form.Handle, out var r);
    var bmp = new Bitmap(r.Right - r.Left, r.Bottom - r.Top);
    using (var g = Graphics.FromImage(bmp))
    {
        IntPtr hdc = g.GetHdc();
        bool ok;
        try { ok = PrintWindow(form.Handle, hdc, 2 /* PW_RENDERFULLCONTENT */); }
        finally { g.ReleaseHdc(hdc); }
        if (ok) return bmp;
    }
    bmp.Dispose();
    var fallback = new Bitmap(form.Width, form.Height);
    form.DrawToBitmap(fallback, new Rectangle(Point.Empty, form.Size));
    return fallback;
}

[DllImport("user32.dll")]
static extern bool PrintWindow(IntPtr hwnd, IntPtr hdc, uint flags);

[DllImport("user32.dll")]
static extern bool GetWindowRect(IntPtr hwnd, out Rect rect);

[StructLayout(LayoutKind.Sequential)]
struct Rect { public int Left, Top, Right, Bottom; }

sealed class FakeAudio : IAudioOutputFactory
{
    public OutputDeviceInfo CurrentOutput => new("Speakers (Realtek(R) Audio)", 48000, 2, 32);
    public IStreamOutput CreateOutput(StreamBuffer buffer, uint channelMask) => new Nothing();
    private sealed class Nothing : IStreamOutput { public void Dispose() { } }
}

/// <summary>The app's side for the window: a real <see cref="BridgeServer"/>, everything else inert.</summary>
sealed class FakeHost : IBridgeHost, IDisposable
{
    private readonly BridgeServer _server;

    public FakeHost(BridgeServer server)
    {
        _server = server;
        Settings.SetPercent(37);
        BluetoothHost = new ListenerHost("Bluetooth", () => throw new InvalidOperationException("not in screenshots"), server, NullBridgeLog.Instance);
    }

    public IBridgeLog Log => NullBridgeLog.Instance;
    public AppSettings Settings { get; } = new();
    public ListenerHost BluetoothHost { get; }
    public ListenerHost? TcpHost => null;
    public OutputDeviceInfo CurrentOutput => new("Speakers (Realtek(R) Audio)", 48000, 2, 32);
#pragma warning disable CS0067 // never raised: there is no Volume Mixer here
    public event Action<int>? VolumeObserved;
#pragma warning restore CS0067
    public BridgeSnapshot GetSnapshot() => _server.GetSnapshot();
    public void SetVolume(int percent) { }
    public void SaveSettings() { }
    public void Disconnect() { }
    public void SetAcceptConnections(bool accept) { }
    public void SendCommand(BridgeCommand command, long argument = 0) => Console.WriteLine($"COMMAND {command} {argument}");
    // The real server: asking marks positions pending (the fake phone here doesn't answer, so they stay placeholders).
    public void RequestQueueRange(int first, int last) => _server.RequestQueueRange(first, last);
    public void PlayQueued(uint queueIndex, string uid, int position) => _server.PlayQueued(queueIndex, uid, position);
    public bool MoveQueued(int from, int to) => _server.MoveQueued(from, to);
    public void Dispose() => BluetoothHost.Dispose();
}

/// <summary>A phone on loopback TCP that says HELLO, sends what's playing and opens one (empty) stream.</summary>
sealed class FakePhoneConnection : IDisposable
{
    private readonly Socket _client;

    private FakePhoneConnection(Socket client) => _client = client;

    /// <summary>
    /// With <paramref name="withQueue"/>: a queue of 300 songs, the current one at 150, loaded 120..200 except
    /// 156..161 (rows not loaded yet show their placeholder). Nothing answers QUEUE_REQUEST here.
    /// </summary>
    public static FakePhoneConnection Connect(BridgeServer server, NowPlayingMessage song, bool withQueue = true)
    {
        using var listener = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
        listener.Bind(new IPEndPoint(IPAddress.Loopback, 0));
        listener.Listen(1);
        var client = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
        client.Connect(listener.LocalEndPoint!);
        var accepted = listener.Accept();
        server.Accept(new SocketTransport(accepted, "TCP 127.0.0.1"));

        var phone = new FakePhoneConnection(client);
        var net = new NetworkStream(client, ownsSocket: false);
        void Send(BridgeMessage m) => net.Write(MessageCodec.Encode(m));
        Send(new HelloMessage(ProtocolConstants.Version, 0, "Pixel 9 Pro", "4.2.0"));
        var reader = new MessageReader(net);
        if (reader.Read() is not WelcomeMessage) throw new InvalidOperationException("no WELCOME");
        Send(song);
        Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        if (withQueue)
        {
            Send(new QueueMessage(1, 300, 150));
            string[] titles = { "Electric Rivers", "Quiet Skyline", "Golden Echoes (Extended Mix)", "Broken Midnight", "Endless Gardens",
                "Neon Signals", "Paper Harbor", "Velvet Motion", "Hollow Static", "Bright Summer", "A Much Longer Song Title Than Most of the Others Here" };
            string[] artists = { "The Lanterns", "Mira Vale", "Northbound", "Kito & The Tides", "Seven Owls", "Lumen", "Ada Frost" };
            var items = Enumerable.Range(120, 81).Where(p => p is < 156 or > 161)
                .Select(p => (p, new QueueItem($"song-{p}", (uint)p, p == 150 ? song.Title : titles[p % titles.Length],
                    p == 150 ? song.Artist : artists[p % artists.Length], (uint)(150_000 + p * 7919 % 180_000))))
                .ToList();
            // Runs of consecutive positions, in messages of at most 25.
            for (int i = 0; i < items.Count;)
            {
                int start = items[i].p, n = 1;
                while (i + n < items.Count && n < QueueItemsMessage.MaxItems && items[i + n].p == start + n) n++;
                Send(new QueueItemsMessage(1, (uint)start, items.Skip(i).Take(n).Select(x => x.Item2).ToArray()));
                i += n;
            }
        }
        var deadline = Environment.TickCount64 + 3000;
        while (server.GetSnapshot() is not { NowPlaying: not null, Streams.Count: > 0 } s || (withQueue && s.Queue?.Items.Count != 75))
        {
            if (Environment.TickCount64 > deadline) throw new TimeoutException("the server didn't take NOW_PLAYING");
            Thread.Sleep(10);
        }
        return phone;
    }

    public void Dispose() => _client.Dispose();
}
