using System.Diagnostics;
using System.Drawing.Drawing2D;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge;

/// <summary>The window (hidden to the tray on close) and the tray icon. Everything here runs on the UI thread.</summary>
internal sealed class MainForm : Form
{
    private readonly BridgeApp _app;
    private readonly Label _bluetooth = new() { AutoSize = true };
    private readonly Label _tcp = new() { AutoSize = true, Visible = false };
    private readonly Label _phone = new() { AutoSize = true, Font = new Font(SystemFonts.MessageBoxFont!.FontFamily, 11f, FontStyle.Bold) };
    private readonly Label _output = new() { AutoSize = true };
    private readonly Label _link = new() { AutoSize = true };
    private readonly Label _streams = new() { AutoSize = true, MaximumSize = new Size(560, 0) };
    private readonly TrackBar _volume = new() { Minimum = 0, Maximum = 100, TickFrequency = 10, Width = 300, AutoSize = false, Height = 32 };
    private readonly Label _volumeText = new() { AutoSize = true, Anchor = AnchorStyles.Left };
    private readonly Button _disconnect = new() { Text = "Disconnect", AutoSize = true };
    private readonly Button _btSettings = new() { Text = "Open Bluetooth settings", AutoSize = true };
    private readonly CheckBox _autostart = new() { Text = "Start with Windows", AutoSize = true };
    private readonly CheckBox _accept = new() { Text = "Accept connections", AutoSize = true };
    private readonly NotifyIcon _tray;
    private readonly ToolStripMenuItem _trayDisconnect;
    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 250 };
    private readonly System.Windows.Forms.Timer _saveTimer = new() { Interval = 600 };
    private bool _exiting;
    private bool _updatingVolume;
    private long _rateBytes = -1;
    private long _rateAtMs;
    private double _rateKbps;
    private readonly Stopwatch _sw = Stopwatch.StartNew();

    public MainForm(BridgeApp app)
    {
        _app = app;
        Text = "Prismatica Bridge";
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        AutoSize = true;
        AutoSizeMode = AutoSizeMode.GrowAndShrink;
        Padding = new Padding(16);
        Font = SystemFonts.MessageBoxFont ?? Font;
        Icon = AppIcon.Create();

        var layout = new TableLayoutPanel { AutoSize = true, ColumnCount = 1, Dock = DockStyle.Fill, MinimumSize = new Size(480, 0) };
        layout.Controls.Add(_phone);
        layout.Controls.Add(_bluetooth);
        layout.Controls.Add(_tcp);
        layout.Controls.Add(Spacer());
        layout.Controls.Add(_output);
        layout.Controls.Add(_link);
        layout.Controls.Add(_streams);
        layout.Controls.Add(Spacer());

        var volumeRow = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
        volumeRow.Controls.Add(new Label { Text = "Volume", AutoSize = true, Anchor = AnchorStyles.Left, Margin = new Padding(0, 8, 6, 0) });
        volumeRow.Controls.Add(_volume);
        _volumeText.Margin = new Padding(4, 8, 0, 0);
        volumeRow.Controls.Add(_volumeText);
        layout.Controls.Add(volumeRow);
        layout.Controls.Add(new Label
        {
            Text = "This is the PC's own volume for the bridge (also in the Volume Mixer); the phone's volume keys don't change it.",
            AutoSize = true, MaximumSize = new Size(520, 0), ForeColor = SystemColors.GrayText,
        });
        layout.Controls.Add(Spacer());

        var buttons = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
        buttons.Controls.Add(_disconnect);
        buttons.Controls.Add(_btSettings);
        layout.Controls.Add(buttons);
        layout.Controls.Add(new Label
        {
            Text = "The phone and this PC must be paired once in Bluetooth settings (on either device). " +
                   "Then turn on the PC bridge in Prismatica.",
            AutoSize = true, MaximumSize = new Size(520, 0), ForeColor = SystemColors.GrayText,
        });
        layout.Controls.Add(Spacer());
        var checks = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
        checks.Controls.Add(_accept);
        checks.Controls.Add(_autostart);
        layout.Controls.Add(checks);
        Controls.Add(layout);

        _volume.Value = (int)Math.Round(app.Settings.Volume * 100);
        UpdateVolumeText();
        _volume.ValueChanged += (_, _) =>
        {
            UpdateVolumeText();
            if (_updatingVolume) return;
            _app.SetVolume(_volume.Value / 100f);
            _saveTimer.Stop();
            _saveTimer.Start();
        };
        _saveTimer.Tick += (_, _) => { _saveTimer.Stop(); _app.SaveSettings(); };
        _disconnect.Click += (_, _) => _app.Disconnect();
        _btSettings.Click += (_, _) => OpenBluetoothSettings();

        try { _autostart.Checked = Autostart.IsEnabled; }
        catch (Exception e) { _app.Log.Warn($"reading the autostart entry failed: {e.Message}"); }
        _autostart.CheckedChanged += (_, _) =>
        {
            try { Autostart.Set(_autostart.Checked); }
            catch (Exception e)
            {
                _app.Log.Warn($"changing the autostart entry failed: {e.Message}");
                MessageBox.Show(this, "Couldn't change the startup setting: " + e.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        };
        _accept.Checked = app.Settings.AcceptConnections;
        _accept.CheckedChanged += (_, _) => _app.SetAcceptConnections(_accept.Checked);

        var menu = new ContextMenuStrip();
        menu.Items.Add("Open", null, (_, _) => ShowWindow());
        _trayDisconnect = new ToolStripMenuItem("Disconnect", null, (_, _) => _app.Disconnect());
        menu.Items.Add(_trayDisconnect);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("Exit", null, (_, _) => ExitApp());
        _tray = new NotifyIcon { Icon = Icon, Text = "Prismatica Bridge", ContextMenuStrip = menu, Visible = true };
        _tray.DoubleClick += (_, _) => ShowWindow();

        _app.VolumeObserved += v => BeginInvokeSafe(() =>
        {
            _updatingVolume = true;
            try { _volume.Value = Math.Clamp((int)Math.Round(v * 100), 0, 100); }
            finally { _updatingVolume = false; }
        });

        _timer.Tick += (_, _) => RefreshStatus();
        _timer.Start();
        RefreshStatus();
    }

    private static Control Spacer() => new Panel { Height = 8, Width = 1, Margin = new Padding(0) };

    private void UpdateVolumeText() => _volumeText.Text = $"{_volume.Value}%";

    private void BeginInvokeSafe(Action action)
    {
        try
        {
            if (IsHandleCreated && !IsDisposed) BeginInvoke(action);
        }
        catch (InvalidOperationException) { /* closing */ }
    }

    public void ShowWindow()
    {
        if (IsDisposed) return;
        Show();
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
        Activate();
    }

    /// <summary>Called by another instance (named event) or the tray.</summary>
    public void ShowFromOtherThread() => BeginInvokeSafe(ShowWindow);

    private void OpenBluetoothSettings()
    {
        try { Process.Start(new ProcessStartInfo("ms-settings:bluetooth") { UseShellExecute = true }); }
        catch (Exception e) { _app.Log.Warn($"opening Bluetooth settings failed: {e.Message}"); }
    }

    private void ExitApp()
    {
        _exiting = true;
        Close();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (!_exiting && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
            return;
        }
        _timer.Stop();
        _saveTimer.Stop();
        _tray.Visible = false;
        base.OnFormClosing(e);
    }

    protected override void OnFormClosed(FormClosedEventArgs e)
    {
        _tray.Dispose();
        base.OnFormClosed(e);
        Application.ExitThread();
    }

    private void RefreshStatus()
    {
        var snap = _app.Server.GetSnapshot();

        _bluetooth.Text = "Bluetooth: " + DescribeListener(_app.BluetoothHost, unavailable: "no Bluetooth adapter, or Bluetooth is off (retrying)");
        if (_app.TcpHost is { } tcp)
        {
            _tcp.Visible = true;
            _tcp.Text = "TCP (testing): " + DescribeListener(tcp, unavailable: "can't listen");
        }

        _phone.Text = snap.Connected ? $"Connected to {Fallback(snap.PhoneName, "phone")}" : "Waiting for phone";
        _disconnect.Enabled = snap.Connected;
        _trayDisconnect.Enabled = snap.Connected;

        var output = _app.Engine.CurrentOutput;
        _output.Text = output.SampleRate > 0
            ? $"Output: {output.Name} ({output.SampleRate / 1000.0:0.#} kHz, {output.Channels} ch)"
            : $"Output: {output.Name}";

        long now = _sw.ElapsedMilliseconds;
        if (_rateBytes < 0) { _rateBytes = snap.TotalBytesReceived; _rateAtMs = now; }
        else if (now - _rateAtMs >= 1000)
        {
            _rateKbps = (snap.TotalBytesReceived - _rateBytes) * 8.0 / (now - _rateAtMs);
            _rateBytes = snap.TotalBytesReceived;
            _rateAtMs = now;
        }
        _link.Text = snap.Connected ? $"Link: {_rateKbps:0} kbit/s received" : "Link: —";
        LogStreamingStats(snap, now);

        _streams.Text = snap.Streams.Count == 0
            ? (snap.Connected ? "Not streaming" : "")
            : string.Join(Environment.NewLine, snap.Streams.OrderBy(s => s.StreamId).Select(DescribeStream));

        string tip = snap.Connected ? $"Prismatica Bridge: {Fallback(snap.PhoneName, "phone")}" : "Prismatica Bridge: waiting for phone";
        _tray.Text = tip.Length > 63 ? tip[..63] : tip;
    }

    // The last stats line's figures: how the link keeps up, logged every 10 s while streaming (bridge.log).
    private long _statsAtMs = -1;
    private long _statsBytes;
    private readonly Dictionary<uint, (long Received, uint Underruns)> _statsStreams = new();

    /// <summary>
    /// Every 10 s while a stream is open, one line per stream: the link's rate, how fast audio arrives against real
    /// time (below 1.0 the link can't keep up, whatever the buffer), what's buffered and the underruns since the last
    /// line. What tells a slow link from anything else when playback stutters.
    /// </summary>
    private void LogStreamingStats(BridgeSnapshot snap, long now)
    {
        if (snap.Streams.Count == 0) { _statsAtMs = -1; _statsStreams.Clear(); return; }
        if (_statsAtMs < 0)
        {
            _statsAtMs = now;
            _statsBytes = snap.TotalBytesReceived;
            foreach (var s in snap.Streams) _statsStreams[s.StreamId] = (s.ReceivedFrames, s.Underruns);
            return;
        }
        long elapsed = now - _statsAtMs;
        if (elapsed < 10_000) return;
        double kbps = (snap.TotalBytesReceived - _statsBytes) * 8.0 / elapsed;
        foreach (var s in snap.Streams.OrderBy(s => s.StreamId))
        {
            var (received, underruns) = _statsStreams.TryGetValue(s.StreamId, out var was) ? was : (s.ReceivedFrames, s.Underruns);
            double arrival = s.SampleRate > 0 ? (s.ReceivedFrames - received) * 1000.0 / s.SampleRate / elapsed : 0;
            _app.Log.Info($"stats: link {kbps:0} kbit/s; stream {s.StreamId} ({DescribeFormat(s)}) {s.State}, audio arriving at {arrival:0.00}x real time, " +
                          $"{s.BufferedSeconds:0.0} s buffered, {s.Underruns - underruns} new underruns ({s.Underruns} in all)");
        }
        _statsAtMs = now;
        _statsBytes = snap.TotalBytesReceived;
        _statsStreams.Clear();
        foreach (var s in snap.Streams) _statsStreams[s.StreamId] = (s.ReceivedFrames, s.Underruns);
    }

    private static string Fallback(string? s, string fallback) => string.IsNullOrWhiteSpace(s) ? fallback : s;

    private static string DescribeListener(ListenerHost host, string unavailable) => host.State switch
    {
        ListenerState.Listening => $"listening on {host.Detail}",
        ListenerState.Unavailable => unavailable,
        ListenerState.Starting => "starting…",
        _ => "not accepting connections",
    };

    /// <summary>"FLAC 16-bit 44.1 kHz stereo", "Opus 48 kHz stereo".</summary>
    internal static string DescribeFormat(StreamSnapshot s)
    {
        string layout = s.Channels switch { 1 => "mono", 2 => "stereo", 6 => "5.1", 8 => "7.1", _ => $"{s.Channels} ch" };
        return s.Codec == StreamCodec.Opus
            ? $"Opus {s.SampleRate / 1000.0:0.#} kHz {layout}"
            : $"FLAC {s.BitsPerSample}-bit {s.SampleRate / 1000.0:0.#} kHz {layout}";
    }

    internal static string DescribeStream(StreamSnapshot s)
    {
        string state = s.State switch
        {
            StreamState.Buffering => "buffering",
            StreamState.Playing => "playing",
            StreamState.Paused => "paused",
            StreamState.Ended => "ended",
            StreamState.Starved => "waiting for data",
            _ => s.State.ToString(),
        };
        return $"{DescribeFormat(s)}: {state}, {s.BufferedSeconds:0.0} s buffered, " +
               $"{s.Underruns} underrun{(s.Underruns == 1 ? "" : "s")}";
    }
}

internal static class AppIcon
{
    /// <summary>A small prism-coloured disc, drawn at runtime so the repo needs no binary icon.</summary>
    public static Icon Create()
    {
        using var bmp = new Bitmap(32, 32);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);
            using var brush = new LinearGradientBrush(new Rectangle(0, 0, 32, 32), Color.FromArgb(124, 92, 255), Color.FromArgb(0, 196, 220), 45f);
            g.FillEllipse(brush, 2, 2, 28, 28);
            using var pen = new Pen(Color.White, 2.5f);
            g.DrawPolygon(pen, new[] { new PointF(16, 8), new PointF(24, 23), new PointF(8, 23) });
        }
        IntPtr h = bmp.GetHicon();
        var icon = (Icon)Icon.FromHandle(h).Clone();
        DestroyIcon(h);
        return icon;
    }

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern bool DestroyIcon(IntPtr handle);
}
