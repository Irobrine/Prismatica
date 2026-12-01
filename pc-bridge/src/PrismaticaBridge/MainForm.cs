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
    private readonly PrismSlider _timeline = new();
    private readonly Label _npDuration = new() { AutoSize = true };
    private readonly Label _speaker = new() { AutoSize = true, UseMnemonic = false };
    private readonly PrismSlider _volume = new() { Maximum = 100, Step = 1, WheelStep = Core.Shortcuts.WheelVolumeStepPercent };
    private readonly Label _volumeText = new() { AutoSize = true, TextAlign = ContentAlignment.MiddleRight };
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

    // A seek asked for and not answered yet: the timeline shows its target until a newer NOW_PLAYING arrives (or a
    // few seconds pass), so the thumb doesn't jump back after a release.
    private long? _seekTargetMs;
    private NowPlayingMessage? _seekSentWith;
    private long _seekSentAtMs;
    private const long SeekHoldMs = 3000;

    // Left/Right held down: one COMMAND 9 at once, then the presses that follow summed and sent every 250 ms.
    private readonly System.Windows.Forms.Timer _seekByTimer = new() { Interval = 250 };
    private long _seekByPendingMs;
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
        // Resizable and maximizable: the card and its sliders stretch with the window; it never gets smaller than what
        // the content needs (set once laid out, OnLoad), and keeps its size between runs.
        FormBorderStyle = FormBorderStyle.Sizable;
        MaximizeBox = true;
        StartPosition = FormStartPosition.CenterScreen;
        Padding = new Padding(16);
        Font = SystemFonts.MessageBoxFont ?? Font;
        Icon = AppIcon.Create();

        var layout = _layout = new TableLayoutPanel { AutoSize = true, ColumnCount = 1, Dock = DockStyle.Fill, MinimumSize = new Size(480, 0), AutoScroll = true };
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        layout.Controls.Add(BuildNowPlayingCard());
        layout.Controls.Add(_phone);
        layout.Controls.Add(_bluetooth);
        layout.Controls.Add(_tcp);
        layout.Controls.Add(Spacer());
        layout.Controls.Add(_output);
        layout.Controls.Add(_link);
        layout.Controls.Add(_streams);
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
        layout.Controls.Add(new Label { Text = Core.Shortcuts.Hint, AutoSize = true, Margin = new Padding(3, 10, 3, 0) }
            .WithRole(ThemeRole.Muted));
        Controls.Add(layout);

        _volume.Value = Math.Clamp(app.Settings.Percent, 0, 100);
        UpdateVolumeText();
        _volume.ValueChanging += v => SetVolumeFromUser((int)Math.Round(v));
        _saveTimer.Tick += (_, _) => { _saveTimer.Stop(); _app.SaveSettings(); };
        _tips.SetToolTip(_speaker, "The PC's own volume for the bridge (also in the Volume Mixer); the phone's volume keys " +
                                   $"don't change it. {Core.Shortcuts.Label(Core.ShortcutAction.VolumeUp)}/" +
                                   $"{Core.Shortcuts.Label(Core.ShortcutAction.VolumeDown)} or the mouse wheel change it too.");

        _timeline.ValueChanging += v => _npElapsed.Text = FormatTime((long)v);
        _timeline.ValueCommitted += v => SeekTo((long)Math.Round(v));
        _seekByTimer.Tick += (_, _) =>
        {
            if (_seekByPendingMs == 0) { _seekByTimer.Stop(); return; }
            _app.SendCommand(BridgeCommand.SeekBy, _seekByPendingMs);
            _seekByPendingMs = 0;
        };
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
            if (_volume.IsDragging) return; // the user's drag wins; it sets the session volume itself
            _volume.Value = Math.Clamp(percent, 0, 100);
            UpdateVolumeText();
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

        // Elapsed | timeline | duration.
        var progress = new SliderRow(_npElapsed, _timeline, _npDuration) { Dock = DockStyle.Fill, Margin = new Padding(0, 8, 0, 0) };
        _npElapsed.WithRole(ThemeRole.Muted);
        _npDuration.WithRole(ThemeRole.Muted);
        card.Controls.Add(progress);

        var transport = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Anchor = AnchorStyles.None, Margin = new Padding(0, 4, 0, 0) };
        foreach (var b in new[] { _shuffle, _previous, _playPause, _next, _repeat }) transport.Controls.Add(b);
        card.Controls.Add(transport);

        // Speaker | volume | percent.
        if (IconFont is not null) _speaker.Font = new Font(IconFont, 12f);
        _speaker.WithRole(ThemeRole.Muted);
        _volumeText.WithRole(ThemeRole.Muted);
        card.Controls.Add(new SliderRow(_speaker, _volume, _volumeText) { Dock = DockStyle.Fill, Margin = new Padding(0, 10, 0, 0) });
        return card;
    }

    private static Control Spacer() => new Panel { Height = 8, Width = 1, Margin = new Padding(0) };

    private void UpdateVolumeText()
    {
        int v = (int)Math.Round(_volume.Value);
        // Padded with figure spaces (a digit's width) so the slider doesn't shift between 5 % and 100 %.
        _volumeText.Text = $"{v}%".PadLeft(4, ' ');
        string glyph = v == 0 ? Glyphs.Mute : Glyphs.Volume;
        _speaker.Text = IconFont is not null ? glyph : (v == 0 ? "Muted" : "Volume");
    }

    private void SetVolumeFromUser(int percent)
    {
        percent = Math.Clamp(percent, 0, 100);
        _volume.Value = percent;
        UpdateVolumeText();
        _app.SetVolume(percent);
        _saveTimer.Stop();
        _saveTimer.Start();
    }

    // ---- Seeking and shortcuts ----

    private bool CanSeek => _connected && _nowPlaying?.Message is { IsEmpty: false, DurationMs: > 0 };

    /// <summary>The position the timeline shows now: a drag, an unanswered seek, or the server's.</summary>
    private long ShownPositionMs => _timeline.IsDragging ? (long)_timeline.Value
        : _seekTargetMs ?? _nowPlaying?.PositionMs ?? 0;

    private void SeekTo(long ms)
    {
        if (!CanSeek) return;
        ms = Math.Clamp(ms, 0, _nowPlaying!.Message.DurationMs);
        _app.SendCommand(BridgeCommand.SeekTo, ms);
        HoldSeekTarget(ms);
    }

    private void SeekBy(long deltaMs)
    {
        if (!CanSeek) return;
        HoldSeekTarget(Math.Clamp(ShownPositionMs + deltaMs, 0, _nowPlaying!.Message.DurationMs));
        _seekByPendingMs += deltaMs;
        if (!_seekByTimer.Enabled)
        {
            // The first press goes out at once; held down, the repeats are summed every 250 ms.
            _app.SendCommand(BridgeCommand.SeekBy, _seekByPendingMs);
            _seekByPendingMs = 0;
            _seekByTimer.Start();
        }
    }

    private void HoldSeekTarget(long ms)
    {
        _seekTargetMs = ms;
        _seekSentWith = _nowPlaying?.Message;
        _seekSentAtMs = _sw.ElapsedMilliseconds;
        ShowNowPlaying(force: false);
    }

    protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
    {
        // Before any focused control sees the key: a focused button must not also click on Space, and arrows must not
        // move focus or check boxes.
        var action = Core.Shortcuts.Map((int)keyData);
        switch (action)
        {
            case Core.ShortcutAction.PlayPause:
                if (_connected) _app.SendCommand(BridgeCommand.PlayPause);
                return true;
            case Core.ShortcutAction.SeekBack:
                SeekBy(-Core.Shortcuts.SeekStepMs);
                return true;
            case Core.ShortcutAction.SeekForward:
                SeekBy(Core.Shortcuts.SeekStepMs);
                return true;
            case Core.ShortcutAction.VolumeUp:
                SetVolumeFromUser((int)Math.Round(_volume.Value) + Core.Shortcuts.VolumeStepPercent);
                return true;
            case Core.ShortcutAction.VolumeDown:
                SetVolumeFromUser((int)Math.Round(_volume.Value) - Core.Shortcuts.VolumeStepPercent);
                return true;
            case Core.ShortcutAction.Previous:
                if (_previous.Enabled) _app.SendCommand(BridgeCommand.Previous);
                return true;
            case Core.ShortcutAction.Next:
                if (_next.Enabled) _app.SendCommand(BridgeCommand.Next);
                return true;
        }
        return base.ProcessCmdKey(ref msg, keyData);
    }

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

    private TableLayoutPanel _layout = null!;
    private bool _sized;

    /// <summary>
    /// First shown: the window takes the content's own size, which is also its smallest; then the size it had last time
    /// (stored in 96-DPI units, so it follows a change of scaling), and maximized if it was.
    /// </summary>
    protected override void OnLoad(EventArgs e)
    {
        base.OnLoad(e);
        if (_sized) return;
        _sized = true;
        var content = _layout.GetPreferredSize(Size.Empty);
        ClientSize = new Size(content.Width + Padding.Horizontal, content.Height + Padding.Vertical);
        MinimumSize = Size;
        var s = _app.Settings;
        if (s.WindowWidth is int w && s.WindowHeight is int h)
        {
            var wanted = new Size(Scale96(w), Scale96(h));
            var area = Screen.FromControl(this).WorkingArea;
            Size = new Size(Math.Clamp(wanted.Width, MinimumSize.Width, Math.Max(MinimumSize.Width, area.Width)),
                Math.Clamp(wanted.Height, MinimumSize.Height, Math.Max(MinimumSize.Height, area.Height)));
            CenterToScreen();
        }
        if (s.WindowMaximized) WindowState = FormWindowState.Maximized;
    }

    private int Scale96(int v) => (int)Math.Round(v * DeviceDpi / 96.0);
    private int Unscale96(int v) => (int)Math.Round(v * 96.0 / DeviceDpi);

    /// <summary>Remembers the window's size (its normal one when maximized) and whether it's maximized; saved shortly after.</summary>
    private void RememberSize()
    {
        if (!_sized || WindowState == FormWindowState.Minimized) return;
        var normal = WindowState == FormWindowState.Normal ? Size : RestoreBounds.Size;
        var s = _app.Settings;
        int w = Unscale96(normal.Width), h = Unscale96(normal.Height);
        bool max = WindowState == FormWindowState.Maximized;
        if (s.WindowWidth == w && s.WindowHeight == h && s.WindowMaximized == max) return;
        s.WindowWidth = w;
        s.WindowHeight = h;
        s.WindowMaximized = max;
        _saveTimer.Stop();
        _saveTimer.Start();
    }

    protected override void OnResizeEnd(EventArgs e)
    {
        base.OnResizeEnd(e);
        RememberSize();
    }

    private FormWindowState _lastState = FormWindowState.Normal;

    protected override void OnSizeChanged(EventArgs e)
    {
        base.OnSizeChanged(e);
        // Maximize and restore don't end a resize drag: noted here.
        if (WindowState != _lastState)
        {
            _lastState = WindowState;
            RememberSize();
        }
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
        _seekByTimer.Stop();
        if (_saveTimer.Enabled) { _saveTimer.Stop(); _app.SaveSettings(); } // a volume change still waiting to be saved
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
            _seekByTimer.Dispose();
            _tips.Dispose();
            _tray.Dispose();
            _menu.Dispose();
        }
        base.Dispose(disposing);
    }

    /// <summary>For tools/ScreenshotForm: the timeline as if the user were dragging it to <paramref name="fraction"/>.</summary>
    internal void PreviewTimelineDrag(double fraction) => _timeline.PreviewDrag(fraction);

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
        bool timed = has && np!.DurationMs > 0;

        // An unanswered seek holds its target until a newer NOW_PLAYING (a new message object) or a timeout.
        if (_seekTargetMs is not null &&
            (!timed || !ReferenceEquals(np, _seekSentWith) || _sw.ElapsedMilliseconds - _seekSentAtMs > SeekHoldMs))
            _seekTargetMs = null;

        if (timed)
        {
            if (_timeline.Maximum != np!.DurationMs) _timeline.Maximum = np.DurationMs;
            long pos = ShownPositionMs;
            _npElapsed.Text = FormatTime(pos);
            _timeline.Value = pos; // ignored while dragging: the thumb is the user's
        }
        if (!force) return;

        var p = _palette;
        _npTitle.FullText = has ? np!.Title : "Nothing playing";
        _npTitle.ForeColor = has ? p.Text : p.Muted;
        _npArtist.FullText = has && np!.Artist.Length > 0 ? np.Artist : " ";
        _npAlbum.FullText = has && np!.Album.Length > 0 ? np.Album : " ";
        _npElapsed.Visible = _npDuration.Visible = timed;
        _timeline.Enabled = timed;
        if (timed) _npDuration.Text = FormatTime(np!.DurationMs);
        else
        {
            _timeline.Maximum = 1;
            _timeline.Value = 0;
        }

        bool playing = np?.IsPlaying == true;
        string playKey = Core.Shortcuts.Label(Core.ShortcutAction.PlayPause);
        SetGlyph(_playPause, playing ? Glyphs.Pause : Glyphs.Play, playing ? "Pause" : "Play");
        _tips.SetToolTip(_playPause, $"{(playing ? "Pause" : "Play")} ({playKey})");
        _playPause.Enabled = _connected;
        _playPause.BackColor = _connected ? p.Accent : p.ButtonBack;
        _previous.Enabled = _connected && np?.HasPrevious == true;
        _next.Enabled = _connected && np?.HasNext == true;
        _tips.SetToolTip(_previous, $"Previous ({Core.Shortcuts.Label(Core.ShortcutAction.Previous)})");
        _tips.SetToolTip(_next, $"Next ({Core.Shortcuts.Label(Core.ShortcutAction.Next)})");
        _tips.SetToolTip(_timeline, timed
            ? $"Drag or click to move in the song ({Core.Shortcuts.Label(Core.ShortcutAction.SeekBack)}/" +
              $"{Core.Shortcuts.Label(Core.ShortcutAction.SeekForward)}: 5 s back or ahead)"
            : null);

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
        public const string Volume = "";
        public const string Mute = "";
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
/// Label | slider | label across the width it is given (elapsed | timeline | duration; speaker | volume | percent).
/// It asks for no width of its own (a stretched slider would otherwise keep the window as wide as it once was) and
/// keeps its height and the slider's place while the labels are hidden or change width, so nothing jumps.
/// </summary>
internal sealed class SliderRow : Panel
{
    private readonly Control _left, _bar, _right;

    public SliderRow(Control left, Control bar, Control right)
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
        // The side columns never shrink (a time going from 9:59 to 10:00 doesn't move the slider back).
        _leftWidth = Math.Max(_leftWidth, l.Width);
        _rightWidth = Math.Max(_rightWidth, r.Width);
        _left.SetBounds(0, (h - l.Height) / 2, l.Width, l.Height);
        _right.SetBounds(ClientSize.Width - r.Width, (h - r.Height) / 2, r.Width, r.Height);
        int x = _leftWidth + gap;
        _bar.SetBounds(x, (h - b.Height) / 2, Math.Max(0, ClientSize.Width - _rightWidth - gap - x), b.Height);
    }

    private int _leftWidth, _rightWidth;

    protected override void OnDpiChangedAfterParent(EventArgs e)
    {
        base.OnDpiChangedAfterParent(e);
        _leftWidth = _rightWidth = 0;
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
