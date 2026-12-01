using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using Microsoft.Win32;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge;

/// <summary>The window (hidden to the tray on close) and the tray icon. Everything here runs on the UI thread.</summary>
internal sealed class MainForm : Form
{
    private readonly IBridgeHost _app;

    // Now playing (the card at the top).
    private readonly OneLineLabel _npTitle = new() { Font = new Font(UiFontFamily, 14f, FontStyle.Bold), Margin = new Padding(0) };
    private readonly OneLineLabel _npArtist = new() { Font = new Font(UiFontFamily, 10.5f), Margin = new Padding(0, 2, 0, 0) };
    private readonly OneLineLabel _npAlbum = new() { Font = new Font(UiFontFamily, 9f), Margin = new Padding(0, 1, 0, 0) };
    private readonly Label _npElapsed = new() { AutoSize = true };
    private readonly ProgressLine _npBar = new();
    private readonly Label _npDuration = new() { AutoSize = true };
    private readonly Button _shuffle = TransportButton(Glyphs.Shuffle, "Shuffle");
    private readonly Button _previous = TransportButton(Glyphs.Previous, "Previous");
    private readonly Button _playPause = TransportButton(Glyphs.Play, "Play", main: true);
    private readonly Button _next = TransportButton(Glyphs.Next, "Next");
    private readonly Button _repeat = TransportButton(Glyphs.RepeatAll, "Repeat");
    private readonly ToolTip _tips = new();

    private readonly Label _bluetooth = new() { AutoSize = true };
    private readonly Label _tcp = new() { AutoSize = true, Visible = false };
    private readonly Label _phone = new() { AutoSize = true, UseMnemonic = false, Font = new Font(UiFontFamily, 11f, FontStyle.Bold) };
    private readonly Label _output = new() { AutoSize = true, UseMnemonic = false };
    private readonly Label _link = new() { AutoSize = true };
    private readonly Label _streams = new() { AutoSize = true, MaximumSize = new Size(560, 0) };
    private readonly TrackBar _volume = new() { Minimum = 0, Maximum = 100, TickFrequency = 10, Width = 300, AutoSize = false, Height = 32 };
    private readonly Label _volumeText = new() { AutoSize = true, Anchor = AnchorStyles.Left };
    private readonly Button _disconnect = new() { Text = "Disconnect", AutoSize = true };
    private readonly Button _btSettings = new() { Text = "Open Bluetooth settings", AutoSize = true };
    private readonly CheckBox _autostart = new() { Text = "Start with Windows", AutoSize = true };
    private readonly CheckBox _accept = new() { Text = "Accept connections", AutoSize = true };
    private readonly ContextMenuStrip _menu = new();
    private readonly NotifyIcon _tray;
    private readonly ToolStripMenuItem _trayDisconnect;
    private readonly ToolStripMenuItem _trayPlayPause;
    private readonly ToolStripMenuItem _trayNext;
    private readonly ToolStripMenuItem _trayPrevious;
    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 250 };
    private readonly System.Windows.Forms.Timer _saveTimer = new() { Interval = 600 };
    private Palette _palette = Theme.Current;
    private NowPlayingSnapshot? _nowPlaying;
    private bool _connected;
    private bool _exiting;
    private bool _updatingVolume;
    private long _rateBytes = -1;
    private long _rateAtMs;
    private double _rateKbps;
    private readonly Stopwatch _sw = Stopwatch.StartNew();

    public MainForm(IBridgeHost app, bool trayIcon = true)
    {
        _app = app;
        SuspendLayout();
        AutoScaleDimensions = new SizeF(96f, 96f);
        AutoScaleMode = AutoScaleMode.Dpi;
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
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        layout.Controls.Add(BuildNowPlayingCard());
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
            AutoSize = true, MaximumSize = new Size(520, 0),
        }.WithRole(ThemeRole.Muted));
        layout.Controls.Add(Spacer());

        var buttons = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
        buttons.Controls.Add(_disconnect);
        buttons.Controls.Add(_btSettings);
        layout.Controls.Add(buttons);
        layout.Controls.Add(new Label
        {
            Text = "The phone and this PC must be paired once in Bluetooth settings (on either device). " +
                   "Then turn on the PC bridge in Prismatica.",
            AutoSize = true, MaximumSize = new Size(520, 0),
        }.WithRole(ThemeRole.Muted));
        layout.Controls.Add(Spacer());
        var checks = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
        checks.Controls.Add(_accept);
        checks.Controls.Add(_autostart);
        layout.Controls.Add(checks);
        Controls.Add(layout);

        _volume.Value = Math.Clamp(app.Settings.Percent, 0, 100);
        UpdateVolumeText();
        _volume.ValueChanged += (_, _) =>
        {
            UpdateVolumeText();
            if (_updatingVolume) return;
            _app.SetVolume(_volume.Value);
            _saveTimer.Stop();
            _saveTimer.Start();
        };
        _saveTimer.Tick += (_, _) => { _saveTimer.Stop(); _app.SaveSettings(); };
        _disconnect.Click += (_, _) => _app.Disconnect();
        _btSettings.Click += (_, _) => OpenBluetoothSettings();

        _shuffle.Click += (_, _) => _app.SendCommand(BridgeCommand.Shuffle);
        _previous.Click += (_, _) => _app.SendCommand(BridgeCommand.Previous);
        _playPause.Click += (_, _) => _app.SendCommand(BridgeCommand.PlayPause);
        _next.Click += (_, _) => _app.SendCommand(BridgeCommand.Next);
        _repeat.Click += (_, _) => _app.SendCommand(BridgeCommand.Repeat);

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

        _menu.Items.Add("Open", null, (_, _) => ShowWindow());
        _menu.Items.Add(new ToolStripSeparator());
        _trayPlayPause = new ToolStripMenuItem("Play", null, (_, _) => _app.SendCommand(BridgeCommand.PlayPause));
        _trayNext = new ToolStripMenuItem("Next", null, (_, _) => _app.SendCommand(BridgeCommand.Next));
        _trayPrevious = new ToolStripMenuItem("Previous", null, (_, _) => _app.SendCommand(BridgeCommand.Previous));
        _menu.Items.Add(_trayPlayPause);
        _menu.Items.Add(_trayNext);
        _menu.Items.Add(_trayPrevious);
        _menu.Items.Add(new ToolStripSeparator());
        _trayDisconnect = new ToolStripMenuItem("Disconnect", null, (_, _) => _app.Disconnect());
        _menu.Items.Add(_trayDisconnect);
        _menu.Items.Add(new ToolStripSeparator());
        _menu.Items.Add("Exit", null, (_, _) => ExitApp());
        _tray = new NotifyIcon { Icon = Icon, Text = "Prismatica Bridge", ContextMenuStrip = _menu, Visible = trayIcon };
        _tray.DoubleClick += (_, _) => ShowWindow();

        _app.VolumeObserved += percent => BeginInvokeSafe(() =>
        {
            _updatingVolume = true;
            try { _volume.Value = Math.Clamp(percent, 0, 100); }
            finally { _updatingVolume = false; }
        });

        ApplyTheme();
        SystemEvents.UserPreferenceChanged += OnUserPreferenceChanged;

        _timer.Tick += (_, _) => RefreshStatus();
        _timer.Start();
        RefreshStatus();
        ResumeLayout(true);
    }

    private Control BuildNowPlayingCard()
    {
        var card = new TableLayoutPanel
        {
            AutoSize = true, ColumnCount = 1, Dock = DockStyle.Fill,
            Padding = new Padding(14, 12, 14, 8), Margin = new Padding(0, 0, 0, 14),
        }.WithRole(ThemeRole.Surface);
        card.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        _npTitle.Dock = DockStyle.Fill;
        _npArtist.Dock = DockStyle.Fill;
        _npAlbum.Dock = DockStyle.Fill;
        _npAlbum.WithRole(ThemeRole.Muted);
        card.Controls.Add(_npTitle);
        card.Controls.Add(_npArtist);
        card.Controls.Add(_npAlbum);

        // Elapsed | bar | duration. The row keeps its height when hidden (live streams have no duration) so the
        // window doesn't jump between songs.
        var progress = new ProgressRow(_npElapsed, _npBar, _npDuration) { Dock = DockStyle.Fill, Margin = new Padding(0, 10, 0, 0) };
        _npElapsed.WithRole(ThemeRole.Muted);
        _npDuration.WithRole(ThemeRole.Muted);
        card.Controls.Add(progress);

        var transport = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Anchor = AnchorStyles.None, Margin = new Padding(0, 6, 0, 0) };
        foreach (var b in new[] { _shuffle, _previous, _playPause, _next, _repeat }) transport.Controls.Add(b);
        card.Controls.Add(transport);
        return card;
    }

    private static Control Spacer() => new Panel { Height = 8, Width = 1, Margin = new Padding(0) };

    private void UpdateVolumeText() => _volumeText.Text = $"{_volume.Value}%";

    // ---- Theme ----

    private void OnUserPreferenceChanged(object? sender, UserPreferenceChangedEventArgs e)
    {
        // Raised on a system thread; the app mode is a General change (Color/VisualStyle on some builds).
        if (e.Category is UserPreferenceCategory.General or UserPreferenceCategory.Color or UserPreferenceCategory.VisualStyle)
            BeginInvokeSafe(() =>
            {
                if (Theme.Current != _palette) ApplyTheme();
            });
    }

    private void ApplyTheme()
    {
        _palette = Theme.Current;
        Theme.Apply(this, _palette);
        Theme.ApplyTitleBar(this, _palette.Dark);
        Theme.ApplyMenu(_menu, _palette);
        ShowNowPlaying(force: true);
        Invalidate(true);
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        Theme.ApplyTitleBar(this, _palette.Dark);
    }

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
        SystemEvents.UserPreferenceChanged -= OnUserPreferenceChanged;
        _tray.Dispose();
        base.OnFormClosed(e);
        Application.ExitThread();
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            SystemEvents.UserPreferenceChanged -= OnUserPreferenceChanged;
            _timer.Dispose();
            _saveTimer.Dispose();
            _tips.Dispose();
            _tray.Dispose();
            _menu.Dispose();
        }
        base.Dispose(disposing);
    }

    /// <summary>Re-reads the server's state; the screenshot tool calls it after feeding a fake phone.</summary>
    internal void RefreshStatus()
    {
        var snap = _app.GetSnapshot();

        _bluetooth.Text = "Bluetooth: " + DescribeListener(_app.BluetoothHost, unavailable: "no Bluetooth adapter, or Bluetooth is off (retrying)");
        if (_app.TcpHost is { } tcp)
        {
            _tcp.Visible = true;
            _tcp.Text = "TCP (testing): " + DescribeListener(tcp, unavailable: "can't listen");
        }

        _phone.Text = snap.Connected ? $"Connected to {Fallback(snap.PhoneName, "phone")}" : "Waiting for phone";
        _disconnect.Enabled = snap.Connected;
        _trayDisconnect.Enabled = snap.Connected;

        var output = _app.CurrentOutput;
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

        bool changed = _connected != snap.Connected || !Equals(_nowPlaying?.Message, snap.NowPlaying?.Message);
        _connected = snap.Connected;
        _nowPlaying = snap.NowPlaying;
        ShowNowPlaying(force: changed);

        string tip = TrayText(snap);
        _tray.Text = tip.Length > 63 ? tip[..63] : tip;
    }

    private static string TrayText(BridgeSnapshot snap)
    {
        if (snap.NowPlaying?.Message is { IsEmpty: false } np)
            return string.IsNullOrWhiteSpace(np.Artist) ? np.Title : $"{np.Artist} – {np.Title}";
        return snap.Connected ? $"Prismatica Bridge: {Fallback(snap.PhoneName, "phone")}" : "Prismatica Bridge: waiting for phone";
    }

    // ---- Now playing ----

    /// <summary>The card and the tray's playback items. The progress moves on every call; the rest only when <paramref name="force"/>.</summary>
    private void ShowNowPlaying(bool force)
    {
        var np = _connected ? _nowPlaying?.Message : null;
        bool has = np is { IsEmpty: false };

        if (np is { DurationMs: > 0 } && has)
        {
            long pos = _nowPlaying!.PositionMsNow();
            _npElapsed.Text = FormatTime(pos);
            _npBar.Fraction = (double)pos / np.DurationMs;
        }
        if (!force) return;

        var p = _palette;
        _npTitle.FullText = has ? np!.Title : "Nothing playing";
        _npTitle.ForeColor = has ? p.Text : p.Muted;
        _npArtist.FullText = has && np!.Artist.Length > 0 ? np.Artist : " ";
        _npAlbum.FullText = has && np!.Album.Length > 0 ? np.Album : " ";
        bool timed = has && np!.DurationMs > 0;
        _npElapsed.Visible = _npBar.Visible = _npDuration.Visible = timed;
        if (timed)
        {
            long pos = _nowPlaying!.PositionMsNow();
            _npElapsed.Text = FormatTime(pos);
            _npDuration.Text = FormatTime(np!.DurationMs);
            _npBar.Fraction = (double)pos / np.DurationMs;
        }

        bool playing = np?.IsPlaying == true;
        SetGlyph(_playPause, playing ? Glyphs.Pause : Glyphs.Play, playing ? "Pause" : "Play");
        _tips.SetToolTip(_playPause, playing ? "Pause" : "Play");
        _playPause.Enabled = _connected;
        _playPause.BackColor = _connected ? p.Accent : p.ButtonBack;
        _previous.Enabled = _connected && np?.HasPrevious == true;
        _next.Enabled = _connected && np?.HasNext == true;
        _tips.SetToolTip(_previous, "Previous");
        _tips.SetToolTip(_next, "Next");

        bool shuffle = np?.Shuffle == true;
        _shuffle.Enabled = _connected;
        ShowToggle(_shuffle, shuffle);
        _tips.SetToolTip(_shuffle, shuffle ? "Shuffle: on" : "Shuffle: off");

        var repeat = np?.Repeat ?? RepeatMode.Off;
        _repeat.Enabled = _connected;
        SetGlyph(_repeat, repeat == RepeatMode.One ? Glyphs.RepeatOne : Glyphs.RepeatAll, repeat == RepeatMode.One ? "Repeat 1" : "Repeat");
        ShowToggle(_repeat, repeat != RepeatMode.Off);
        _tips.SetToolTip(_repeat, repeat switch { RepeatMode.All => "Repeat: all", RepeatMode.One => "Repeat: one", _ => "Repeat: off" });

        _trayPlayPause.Text = playing ? "Pause" : "Play";
        _trayPlayPause.Enabled = _connected;
        _trayNext.Enabled = _next.Enabled;
        _trayPrevious.Enabled = _previous.Enabled;
    }

    private void ShowToggle(Button b, bool on)
    {
        var p = _palette;
        b.ForeColor = on ? p.Accent : p.Text;
        b.BackColor = on && b.Enabled ? p.AccentTint : p.Surface;
    }

    internal static string FormatTime(long ms)
    {
        var t = TimeSpan.FromMilliseconds(Math.Max(0, ms));
        return t.TotalHours >= 1 ? $"{(int)t.TotalHours}:{t.Minutes:00}:{t.Seconds:00}" : $"{t.Minutes}:{t.Seconds:00}";
    }

    // ---- Transport buttons ----

    private static readonly string UiFontFamily = (SystemFonts.MessageBoxFont ?? Control.DefaultFont).FontFamily.Name;

    /// <summary>Segoe Fluent Icons (Windows 11) or Segoe MDL2 Assets (Windows 10); null: words instead of glyphs.</summary>
    private static readonly string? IconFont = FindIconFont();

    private static string? FindIconFont()
    {
        try
        {
            using var fonts = new InstalledFontCollection();
            var names = fonts.Families.Select(f => f.Name).ToHashSet(StringComparer.OrdinalIgnoreCase);
            return new[] { "Segoe Fluent Icons", "Segoe MDL2 Assets" }.FirstOrDefault(names.Contains);
        }
        catch (Exception)
        {
            return null;
        }
    }

    private static class Glyphs
    {
        public const string Previous = "";
        public const string Next = "";
        public const string Play = "";
        public const string Pause = "";
        public const string Shuffle = "";
        public const string RepeatAll = "";
        public const string RepeatOne = "";
    }

    private static Button TransportButton(string glyph, string words, bool main = false)
    {
        var b = new Button { Margin = new Padding(main ? 10 : 4, 0, main ? 10 : 4, 0), TabStop = true, UseMnemonic = false }
            .WithRole(main ? ThemeRole.AccentButton : ThemeRole.IconButton);
        if (IconFont is not null)
        {
            b.Font = new Font(IconFont, main ? 15f : 12.5f);
            b.Size = main ? new Size(52, 44) : new Size(44, 40);
        }
        else
        {
            b.AutoSize = true;
            b.MinimumSize = new Size(44, 40);
        }
        b.AccessibleName = words;
        SetGlyph(b, glyph, words);
        return b;
    }

    private static void SetGlyph(Button b, string glyph, string words) => b.Text = IconFont is not null ? glyph : words;

    // ---- Stats ----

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

/// <summary>
/// A label that stays on one line: as wide as its text up to <see cref="MaxLogicalWidth"/> (at 96 DPI), and cut with
/// an ellipsis (full text in a tooltip) when longer, so a long song title neither wraps nor widens the window.
/// </summary>
internal sealed class OneLineLabel : Label
{
    private static readonly ToolTip Tips = new();
    private string _full = "";

    public OneLineLabel()
    {
        AutoSize = true;
        UseMnemonic = false; // an "&" in a title is text
    }

    public int MaxLogicalWidth { get; set; } = 440;

    /// <summary>The whole text; <see cref="Control.Text"/> shows it cut to fit, with "…".</summary>
    public string FullText
    {
        get => _full;
        set
        {
            _full = value ?? "";
            Fit();
        }
    }

    protected override void OnFontChanged(EventArgs e)
    {
        base.OnFontChanged(e);
        Fit();
    }

    protected override void OnDpiChangedAfterParent(EventArgs e)
    {
        base.OnDpiChangedAfterParent(e);
        Fit();
    }

    private void Fit()
    {
        // Measured as the label itself lays out (its preferred size, in the pixels it draws in at its DPI);
        // TextRenderer without a device context measures at another scale under per-monitor DPI.
        int max = LogicalToDeviceUnits(MaxLogicalWidth);
        bool Fits(string s)
        {
            Text = s;
            return GetPreferredSize(new Size(int.MaxValue, int.MaxValue)).Width <= max;
        }
        string shown = _full;
        if (!Fits(shown))
        {
            // Longest prefix (binary search) that fits with the ellipsis.
            int lo = 0, hi = _full.Length;
            while (lo < hi)
            {
                int mid = (lo + hi + 1) / 2;
                if (Fits(_full[..mid].TrimEnd() + "…")) lo = mid;
                else hi = mid - 1;
            }
            if (lo > 0 && char.IsHighSurrogate(_full[lo - 1])) lo--;
            shown = _full[..lo].TrimEnd() + "…";
        }
        Text = shown;
        Tips.SetToolTip(this, shown == _full ? null : _full);
    }
}

/// <summary>
/// Elapsed | bar | duration across the width it is given. It asks for no width of its own (a stretched bar would
/// otherwise keep the window as wide as it once was) and keeps its height while its parts are hidden (live streams
/// have no duration), so the window doesn't jump between songs.
/// </summary>
internal sealed class ProgressRow : Panel
{
    private readonly Control _left, _bar, _right;

    public ProgressRow(Control left, Control bar, Control right)
    {
        _left = left;
        _bar = bar;
        _right = right;
        // Laid out by its preferred size (below), shrinking too; a plain Panel would keep its default 200x100.
        AutoSize = true;
        AutoSizeMode = AutoSizeMode.GrowAndShrink;
        Controls.AddRange(new[] { left, bar, right });
    }

    public override Size GetPreferredSize(Size proposedSize)
    {
        int h = Math.Max(LogicalToDeviceUnits(20), Math.Max(_left.GetPreferredSize(Size.Empty).Height, _bar.GetPreferredSize(Size.Empty).Height));
        return new Size(0, h);
    }

    protected override void OnLayout(LayoutEventArgs levent)
    {
        base.OnLayout(levent);
        int gap = LogicalToDeviceUnits(8);
        var l = _left.GetPreferredSize(Size.Empty);
        var r = _right.GetPreferredSize(Size.Empty);
        var b = _bar.GetPreferredSize(Size.Empty);
        int h = ClientSize.Height;
        _left.SetBounds(0, (h - l.Height) / 2, l.Width, l.Height);
        _right.SetBounds(ClientSize.Width - r.Width, (h - r.Height) / 2, r.Width, r.Height);
        int x = l.Width + gap;
        _bar.SetBounds(x, (h - b.Height) / 2, Math.Max(0, ClientSize.Width - r.Width - gap - x), b.Height);
    }
}

/// <summary>A thin, rounded progress line (WinForms' ProgressBar can't be coloured with visual styles on).</summary>
internal sealed class ProgressLine : Control
{
    private double _fraction;
    private Color _track = Color.LightGray;
    private Color _fill = Color.MediumSlateBlue;

    public ProgressLine()
    {
        SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint |
                 ControlStyles.ResizeRedraw, true);
        SetStyle(ControlStyles.Selectable, false);
        TabStop = false;
    }

    public double Fraction
    {
        get => _fraction;
        set
        {
            double v = double.IsFinite(value) ? Math.Clamp(value, 0, 1) : 0;
            if (Math.Abs(v - _fraction) < 0.0005) return;
            _fraction = v;
            Invalidate();
        }
    }

    public Color TrackColor { get => _track; set { _track = value; Invalidate(); } }
    public Color FillColor { get => _fill; set { _fill = value; Invalidate(); } }

    public override Size GetPreferredSize(Size proposedSize) => new(LogicalToDeviceUnits(200), LogicalToDeviceUnits(14));

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        g.Clear(BackColor);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        float h = LogicalToDeviceUnits(4);
        float y = (Height - h) / 2f;
        float w = Width - 1;
        using (var track = new SolidBrush(_track)) FillRounded(g, track, 0, y, w, h);
        float filled = (float)(w * _fraction);
        if (filled >= 1)
            using (var fill = new SolidBrush(_fill)) FillRounded(g, fill, 0, y, Math.Max(filled, h), h);
    }

    private static void FillRounded(Graphics g, Brush brush, float x, float y, float w, float h)
    {
        using var path = new GraphicsPath();
        float d = Math.Min(h, w);
        path.AddArc(x, y, d, d, 90, 180);
        path.AddArc(x + w - d, y, d, d, 270, 180);
        path.CloseFigure();
        g.FillPath(brush, path);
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
