using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.Runtime.InteropServices;
using Microsoft.Win32;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge;

/// <summary>The window (hidden to the tray on close) and the tray icon. Everything here runs on the UI thread.</summary>
internal sealed partial class MainForm : Form
{
    private readonly IBridgeHost _app;

    // Now playing (the card at the top).
    // Fonts and sizes of the card's parts are set by NowPlayingCard as it scales with the window.
    private readonly WrapLabel _npTitle = new() { MaxLines = 2 };
    private readonly WrapLabel _npArtist = new() { MaxLines = 2 };
    private readonly WrapLabel _npAlbum = new() { MaxLines = 2 };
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

    // Status lines wrap to the column's width (ColumnPanel sizes them).
    private readonly WrapLabel _bluetooth = new();
    private readonly WrapLabel _tcp = new();
    private readonly WrapLabel _phone = new() { Font = new Font(UiFontFamily, 11f, FontStyle.Bold) };
    private readonly WrapLabel _output = new();
    private readonly WrapLabel _link = new();
    private readonly WrapLabel _streams = new();
    private readonly ColumnPanel _column = new();
    private RootLayout _root = null!;
    private readonly NowPlayingCard _card;
    private readonly QueueSection _queue = new QueueSection().WithRole(ThemeRole.Surface);
    private readonly LibrarySection _library;
    private readonly Button _disconnect = new RoundButton { Text = "Disconnect", AutoSize = true };
    /// <summary>Reconnect's progress ("Asking the phone to connect…", or why it didn't); hidden when there's nothing to say.</summary>
    private readonly WrapLabel _reconnectStatus = new WrapLabel().WithRole(ThemeRole.Muted);
    private readonly Button _btSettings = new RoundButton { Text = "Open Bluetooth settings", AutoSize = true };
    private readonly RoundCheckBox _autostart = new() { Text = "Start with Windows", AutoSize = true };
    private readonly RoundCheckBox _accept = new() { Text = "Accept connections", AutoSize = true };
    private readonly ContextMenuStrip _menu = new();
    private readonly NotifyIcon _tray;
    private readonly ToolStripMenuItem _trayDisconnect;
    private readonly ToolStripMenuItem _trayPlayPause;
    private readonly ToolStripMenuItem _trayNext;
    private readonly ToolStripMenuItem _trayPrevious;
    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 250 };
    private readonly MiddleDragScroll _middleDrag;
    private readonly TabShortcutFilter _tabShortcut;
    private readonly System.Windows.Forms.Timer _saveTimer = new() { Interval = 600 };
    /// <summary>Runs after the last WM_DPICHANGED of a burst (dragging the window across monitors): one layout then.</summary>
    private readonly System.Windows.Forms.Timer _dpiSettle = new() { Interval = 150 };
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
        _mediaWanted = trayIcon; // the screenshot tool's windows stay out of Windows' media flyout
        // The colour scheme chosen, before anything takes its colours.
        Theme.Scheme = app.Settings.Colors;
        _palette = Theme.Current;
        SuspendLayout();
        AutoScaleDimensions = new SizeF(96f, 96f);
        AutoScaleMode = AutoScaleMode.Dpi;
        // The window is repainted as a whole when it is resized by a DPI change (dragged to another monitor).
        DoubleBuffered = true;
        Text = "Prismatica Bridge";
        // Resizable and maximizable. The content is one column that wraps to the window's width (and scrolls when the
        // window is shorter than it); the now-playing card grows with a wider window. See ResponsiveLayout.cs.
        FormBorderStyle = FormBorderStyle.Sizable;
        MaximizeBox = true;
        StartPosition = FormStartPosition.CenterScreen;
        Font = SystemFonts.MessageBoxFont ?? Font;
        Icon = AppIcon.Create();

        // Windows' middle-button drag scrolling, over the lists and the page alike.
        _middleDrag = new MiddleDragScroll();
        Application.AddMessageFilter(_middleDrag);
        // Ctrl+Tab switches tabs whatever has the focus: a focused button or a popup would otherwise take the Tab for
        // focus navigation and move on to the next control instead.
        _tabShortcut = new TabShortcutFilter(this);
        Application.AddMessageFilter(_tabShortcut);

        _card = BuildNowPlayingCard();
        var column = _column;
        column.Add(_card);
        BuildPlayerSource(column);
        // The queue takes whatever height is left (a few rows at least), shrinking before the rest has to scroll.
        _queue.HeaderFont = new Font(UiFontFamily, 10.5f, FontStyle.Bold);
        _queue.RequestRange += (first, last) => _app.RequestQueueRange(first, last);
        _queue.PlayQueued += (index, uid, position) =>
        {
            _app.PlayQueued(index, uid, position);
            RefreshStatus(); // the picked row lights up now, not at the next tick
        };
        _queue.MoveQueued += (from, to) =>
        {
            if (_app.MoveQueued(from, to)) RefreshStatus(); // shown moved now
        };
        // The queue is the first tab; lyrics, search and the phone's lists are the others (LibraryView.cs).
        _library = new LibrarySection(_queue).WithRole(ThemeRole.Surface);
        _library.Tabs.Font = new Font(UiFontFamily, 10f);
        _library.Lists.HeaderFont = new Font(UiFontFamily, 10.5f, FontStyle.Bold);
        _library.Lists.RequestRange += (id, first, last) => _app.RequestListRange(id, first, last);
        _library.Search.Results.RequestRange += (id, first, last) => _app.RequestListRange(id, first, last);
        _library.Lists.PlayFromList += (id, pos, key, how) => _app.PlayFromList(id, pos, key, how);
        _library.Search.Results.PlayFromList += (id, pos, key, how) => _app.PlayFromList(id, pos, key, how);
        _library.Search.SearchRequested += (query, pill) =>
        {
            _app.Search(query, pill);
            RefreshStatus(); // "Searching…" at once
        };
        _library.Lists.OpenPage += (id, pos, key) => _app.OpenPage(id, pos, key);
        _library.Search.Results.OpenPage += (id, pos, key) => _app.OpenPage(id, pos, key);
        _library.Lists.FilterChanged += (id, filter) =>
        {
            _app.SetListFilter(id, filter);
            RefreshStatus(); // the list empties at once and loads for the filter
        };
        _library.Lyrics.SeekRequested += ms => _app.SendCommand(BridgeCommand.SeekTo, ms);
        _library.TabChanged += RefreshStatus;
        InitPlayer();
        column.Add(_library, gapLogical: 12);
        column.Add(_phone, gapLogical: 14);
        column.Add(_bluetooth, gapLogical: 2);
        column.Add(_tcp);
        BuildWired(column);
        BuildEnhance(column);
        BuildLibrary(column);
        column.SetItemVisible(_tcp, false);
        column.Add(_output, gapLogical: 8);
        column.Add(_link);
        column.Add(_streams);

        // Rows of buttons and check boxes wrap onto another line when the window is narrow.
        var buttons = new FlowLayoutPanel { WrapContents = true, Margin = new Padding(0) };
        buttons.Controls.Add(_disconnect);
        buttons.Controls.Add(_btSettings);
        column.Add(buttons, gapLogical: 10);
        column.Add(_reconnectStatus, gapLogical: 2);
        column.SetItemVisible(_reconnectStatus, false);
        column.Add(new WrapLabel
        {
            Text = "The phone and this PC must be paired once in Bluetooth settings (on either device). " +
                   "Then turn on the PC bridge in Prismatica.",
        }.WithRole(ThemeRole.Muted), gapLogical: 2);
        var checks = new FlowLayoutPanel { WrapContents = true, Margin = new Padding(0) };
        checks.Controls.Add(_accept);
        checks.Controls.Add(_autostart);
        checks.Controls.Add(_useUsb);
        column.Add(checks, gapLogical: 8);
        column.Add(BuildSchemeSettings(), gapLogical: 6);
        column.Add(BuildTraySettings(), gapLogical: 2);
        column.Add(new WrapLabel { Text = Core.Shortcuts.Hint }.WithRole(ThemeRole.Muted), gapLogical: 8);
        // Stacked, or the queue beside the rest when the window is landscape (RootLayout).
        _root = new RootLayout(column, _library) { Dock = DockStyle.Fill };
        Controls.Add(_root);

        _volume.Value = Math.Clamp(app.Settings.Percent, 0, 100);
        UpdateVolumeText();
        _volume.ValueChanging += v => SetVolumeFromUser((int)Math.Round(v));
        _saveTimer.Tick += (_, _) => { _saveTimer.Stop(); _app.SaveSettings(); };
        // After a DPI change has settled: lay the column out once. Laying it out while the window is being dragged
        // across monitors meant re-fitting every wrapped label (about a millisecond of text measuring each) for each
        // intermediate size, inside Windows' move loop.
        _dpiSettle.Tick += (_, _) =>
        {
            _dpiSettle.Stop();
            FlushLayout();
        };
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
        // Disconnect while a phone is connected; Reconnect (ring the last phone) when none is.
        _disconnect.Click += (_, _) => DisconnectOrReconnect();
        _app.Reconnector.Changed += () =>
        {
            if (!IsHandleCreated || IsDisposed) return;
            try { BeginInvoke(OnReconnectChanged); } catch (InvalidOperationException) { /* closing */ }
        };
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
        _trayDisconnect = new ToolStripMenuItem("Disconnect", null, (_, _) => DisconnectOrReconnect());
        _menu.Items.Add(_trayDisconnect);
        _menu.Items.Add(new ToolStripSeparator());
        _menu.Items.Add("Exit", null, (_, _) => ExitApp());
        _tray = new NotifyIcon { Icon = Icon, Text = "Prismatica Bridge", ContextMenuStrip = _menu, Visible = trayIcon };
        // Clicks on the icon: what the settings say (a single click waits to see if it's a double click, when that
        // does something).
        _trayClicks.SingleClick = app.Settings.Tray.SingleClick;
        _trayClicks.DoubleClick = app.Settings.Tray.DoubleClick;
        _trayClicks.Fire += RunTrayAction;
        // Presses, timed here (TrayClickDispatcher.Press): the tray's own click and double click events can come in an
        // order that let a double click do the single click's action too.
        _tray.MouseDown += (_, e) =>
        {
            if (e.Button != MouseButtons.Left) return; // the right button opens the menu
            _trayClickTimer.Stop();
            _trayClicks.Press(_sw.ElapsedMilliseconds);
            if (_trayClicks.PendingDueMs is not null)
            {
                _trayClickTimer.Interval = _trayClicks.DoubleClickMs + 10;
                _trayClickTimer.Start();
            }
        };
        _trayClickTimer.Tick += (_, _) =>
        {
            _trayClickTimer.Stop();
            _trayClicks.Tick(_sw.ElapsedMilliseconds);
        };
        _library.Lists.ShuffleRequested += id =>
        {
            if (!_app.ShuffleList(id)) Notify("No phone connected.");
        };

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

    private NowPlayingCard BuildNowPlayingCard()
    {
        _npAlbum.WithRole(ThemeRole.Muted);
        _npElapsed.WithRole(ThemeRole.Muted);
        _npDuration.WithRole(ThemeRole.Muted);
        _speaker.WithRole(ThemeRole.Muted);
        _volumeText.WithRole(ThemeRole.Muted);
        // Title, artist, album; elapsed | timeline | duration; the buttons; speaker | volume | percent.
        return new NowPlayingCard(_npTitle, _npArtist, _npAlbum,
            _npElapsed, _timeline, _npDuration,
            new[] { _shuffle, _previous, _playPause, _next, _repeat }, _playPause,
            _speaker, _volume, _volumeText,
            UiFontFamily, IconFont, Font.SizeInPoints,
            _cover, new Button[] { _like, _notForMe, _songMore }).WithRole(ThemeRole.Surface);
    }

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

    // ---- The tray icon's clicks ----

    // At most 300 ms: Windows' double click time (500 ms by default) made a single click on the icon feel slow, and
    // two quick presses on it come well within 300.
    private readonly TrayClickDispatcher _trayClicks = new(Math.Min(SystemInformation.DoubleClickTime, 300));
    private readonly System.Windows.Forms.Timer _trayClickTimer = new();
    private readonly ThemedComboBox _traySingle = TrayCombo();
    private readonly ThemedComboBox _trayDouble = TrayCombo();
    private readonly ThemedComboBox _trayPlaylist = new() { Width = 200, Margin = new Padding(3, 3, 12, 3) };
    private readonly Label _trayPlaylistLabel = new() { Text = "Playlist" };
    private FlowLayoutPanel? _trayPlaylistPair;
    private bool _trayPlaylistShown, _trayPlaylistOn;
    private BridgeSnapshot? _lastSnap;
    private string _playlistChoices = "";
    private bool _fillingTray;

    /// <summary>An action shown by name in the tray dropdowns.</summary>
    private sealed record ActionChoice(TrayAction Action)
    {
        public override string ToString() => TrayClickSettings.Describe(Action);
    }

    /// <summary>A playlist to shuffle from the tray: by id, with its title (and whether the phone has it now).</summary>
    private sealed record PlaylistChoice(string Id, string Title, bool OnPhone)
    {
        public override string ToString() => OnPhone ? Title : $"{Title} (not on the phone now)";
    }

    private static ThemedComboBox TrayCombo()
    {
        var box = new ThemedComboBox { Width = 190, Margin = new Padding(3, 3, 12, 3) };
        foreach (var a in Enum.GetValues<TrayAction>()) box.Items.Add(new ActionChoice(a));
        return box;
    }

    /// <summary>
    /// A label and its dropdown, kept together (rows of them wrap as pairs, not words); the label as tall as the
    /// dropdown with its text centred, so they line up.
    /// </summary>
    private static FlowLayoutPanel Pair(Label label, Control box)
    {
        label.AutoSize = true;
        label.TextAlign = ContentAlignment.MiddleLeft;
        label.Margin = new Padding(3, box.Margin.Top, 3, box.Margin.Bottom);
        label.MinimumSize = new Size(0, box.Height);
        box.SizeChanged += (_, _) => label.MinimumSize = new Size(0, box.Height);
        var pair = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
        pair.Controls.Add(label);
        pair.Controls.Add(box);
        return pair;
    }

    // ---- Colour scheme ----

    private readonly ThemedComboBox _scheme = new() { Width = 150, Margin = new Padding(3, 3, 12, 3) };
    private readonly ThemedComboBox _darkVariant = new() { Width = 120, Margin = new Padding(3, 3, 12, 3) };
    private readonly ThemedComboBox _lightVariant = new() { Width = 120, Margin = new Padding(3, 3, 12, 3) };
    private FlowLayoutPanel? _darkVariantPair, _lightVariantPair;
    private bool _fillingScheme;

    private sealed record SchemeItem(ColorScheme Scheme)
    {
        public override string ToString() => Scheme.Name;
    }

    private sealed record VariantItem(DarkVariant Variant)
    {
        public override string ToString() => Variant.Name;
    }

    /// <summary>
    /// The colour scheme (Prism, Kanagawa…) and, for a scheme with more than one dark look, which the dark mode uses
    /// (the light mode has one). Saved with the settings and applied at once.
    /// </summary>
    private Control BuildSchemeSettings()
    {
        var row = new FlowLayoutPanel { WrapContents = true, Margin = new Padding(0) };
        foreach (var s in ColorSchemes.All) _scheme.Items.Add(new SchemeItem(s));
        row.Controls.Add(Pair(new Label { Text = "Color scheme" }, _scheme));
        _lightVariantPair = Pair(new Label { Text = "Light variant" }, _lightVariant);
        row.Controls.Add(_lightVariantPair);
        _darkVariantPair = Pair(new Label { Text = "Dark variant" }, _darkVariant);
        row.Controls.Add(_darkVariantPair);
        FillSchemeChoices();
        _scheme.SelectedIndexChanged += (_, _) =>
        {
            if (_fillingScheme || _scheme.SelectedItem is not SchemeItem s) return;
            _app.Settings.Colors = new ColorSchemeChoice { Scheme = s.Scheme.Id }.Sanitized();
            SchemeChanged();
        };
        _darkVariant.SelectedIndexChanged += (_, _) =>
        {
            if (_fillingScheme || _darkVariant.SelectedItem is not VariantItem v) return;
            var c = _app.Settings.Colors;
            _app.Settings.Colors = new ColorSchemeChoice { Scheme = c.Scheme, LightVariant = c.LightVariant, DarkVariant = v.Variant.Id }.Sanitized();
            SchemeChanged();
        };
        _lightVariant.SelectedIndexChanged += (_, _) =>
        {
            if (_fillingScheme || _lightVariant.SelectedItem is not VariantItem v) return;
            var c = _app.Settings.Colors;
            _app.Settings.Colors = new ColorSchemeChoice { Scheme = c.Scheme, DarkVariant = c.DarkVariant, LightVariant = v.Variant.Id }.Sanitized();
            SchemeChanged();
        };
        _tips.SetToolTip(_scheme, "The app's colours, like the phone's color schemes");
        _tips.SetToolTip(_darkVariant, "Which of the scheme's dark looks the dark mode uses");
        _tips.SetToolTip(_lightVariant, "Which of the scheme's light looks the light mode uses");
        return row;
    }

    /// <summary>The dropdowns showing the setting; the dark variant only for a scheme that has several.</summary>
    private void FillSchemeChoices()
    {
        var choice = _app.Settings.Colors;
        var scheme = choice.SchemeInfo;
        _fillingScheme = true;
        try
        {
            _scheme.SelectedIndex = Math.Max(0, ColorSchemes.All.ToList().FindIndex(s => s.Id == scheme.Id));
            _darkVariant.Items.Clear();
            foreach (var v in scheme.DarkVariants) _darkVariant.Items.Add(new VariantItem(v));
            _darkVariant.SelectedIndex = Math.Max(0, scheme.DarkVariants.ToList().FindIndex(v => v.Id == choice.DarkVariant));
            _lightVariant.Items.Clear();
            foreach (var v in scheme.LightVariants) _lightVariant.Items.Add(new VariantItem(v));
            _lightVariant.SelectedIndex = Math.Max(0, scheme.LightVariants.ToList().FindIndex(v => v.Id == choice.LightVariant));
        }
        finally
        {
            _fillingScheme = false;
        }
        // Tracked here: Visible reads false for everything until the window shows.
        bool darks = scheme.DarkVariants.Count > 1, lights = scheme.LightVariants.Count > 1;
        if (_darkVariantPair is null || _lightVariantPair is null || (_darkVariantOn == darks && _lightVariantOn == lights)) return;
        _darkVariantOn = darks;
        _lightVariantOn = lights;
        _darkVariantPair.Visible = darks;
        _lightVariantPair.Visible = lights;
        _darkVariantPair.Parent?.PerformLayout();
        _column.ItemChanged();
    }

    private bool? _darkVariantOn, _lightVariantOn;

    private void SchemeChanged()
    {
        FillSchemeChoices();
        _app.SaveSettings();
        _app.Log.Info($"colour scheme: {_app.Settings.Colors.SchemeInfo.Name} (light: {_app.Settings.Colors.LightVariant}, dark: {_app.Settings.Colors.DarkVariant})");
        Theme.Scheme = _app.Settings.Colors;
        ApplyTheme();
    }

    /// <summary>For tools/ScreenshotForm: a scheme as if picked.</summary>
    internal void PreviewScheme(ColorSchemeChoice choice)
    {
        _app.Settings.Colors = choice.Sanitized();
        Theme.Scheme = _app.Settings.Colors;
        FillSchemeChoices();
        ApplyTheme();
    }

    /// <summary>For tools/ScreenshotForm: the colour scheme dropdown and the tray click one (drawn open).</summary>
    internal ThemedComboBox SchemeBoxForTools => _scheme;
    internal ThemedComboBox TraySingleForTools => _traySingle;

    /// <summary>The tray settings row: what a click and a double click on the icon do, and the playlist to shuffle.</summary>
    private Control BuildTraySettings()
    {
        var row = new FlowLayoutPanel { WrapContents = true, Margin = new Padding(0) };
        row.Controls.Add(Pair(new Label { Text = "Tray icon: click" }, _traySingle));
        row.Controls.Add(Pair(new Label { Text = "Double-click" }, _trayDouble));
        _trayPlaylistPair = Pair(_trayPlaylistLabel, _trayPlaylist);
        row.Controls.Add(_trayPlaylistPair);

        var tray = _app.Settings.Tray;
        _fillingTray = true;
        _traySingle.SelectedIndex = (int)tray.SingleClick;
        _trayDouble.SelectedIndex = (int)tray.DoubleClick;
        _fillingTray = false;
        FillPlaylistChoices(null);
        ShowPlaylistPicker();
        _traySingle.SelectedIndexChanged += (_, _) => TraySettingsChanged();
        _trayDouble.SelectedIndexChanged += (_, _) => TraySettingsChanged();
        _trayPlaylist.SelectedIndexChanged += (_, _) =>
        {
            if (_fillingTray || _trayPlaylist.SelectedItem is not PlaylistChoice p) return;
            _app.Settings.Tray.PlaylistId = p.Id;
            _app.Settings.Tray.PlaylistTitle = p.Title;
            _app.SaveSettings();
        };
        _tips.SetToolTip(_traySingle, "What a click on the tray icon does");
        _tips.SetToolTip(_trayDouble, "What a double click on the tray icon does");
        return row;
    }

    private void TraySettingsChanged()
    {
        if (_fillingTray) return;
        var tray = _app.Settings.Tray;
        if (_traySingle.SelectedItem is ActionChoice s) tray.SingleClick = s.Action;
        if (_trayDouble.SelectedItem is ActionChoice d) tray.DoubleClick = d.Action;
        _trayClicks.SingleClick = tray.SingleClick;
        _trayClicks.DoubleClick = tray.DoubleClick;
        ShowPlaylistPicker();
        _app.SaveSettings();
    }

    /// <summary>The playlist picker shows only when a click shuffles a playlist.</summary>
    private void ShowPlaylistPicker()
    {
        var tray = _app.Settings.Tray;
        bool show = tray.SingleClick == TrayAction.ShufflePlaylist || tray.DoubleClick == TrayAction.ShufflePlaylist;
        // Tracked here: Visible reads false for everything until the window shows.
        if (_trayPlaylistPair is null || (_trayPlaylistShown && _trayPlaylistOn == show)) return;
        _trayPlaylistShown = true;
        _trayPlaylistOn = show;
        _trayPlaylistPair.Visible = show;
        _trayPlaylistPair.Parent?.PerformLayout();
        _column.ItemChanged();
    }

    /// <summary>
    /// The playlists to pick from: the phone's (when connected), and the one picked before even if the phone doesn't
    /// have it now (named from the settings). Refilled only when that changes.
    /// </summary>
    private void FillPlaylistChoices(CatalogSnapshot? catalog)
    {
        var tray = _app.Settings.Tray;
        var choices = (catalog?.Lists ?? Array.Empty<ListEntry>()).Where(l => l.Kind == ListKind.Playlist)
            .Select(l => new PlaylistChoice(l.Id, l.Title, true)).ToList();
        if (tray.PlaylistId is { } saved && !choices.Any(c => c.Id == saved))
            choices.Insert(0, new PlaylistChoice(saved, tray.PlaylistTitle ?? saved, false));
        string signature = string.Join("\n", choices.Select(c => $"{c.Id}\t{c}"));
        if (signature == _playlistChoices) return;
        _playlistChoices = signature;
        _fillingTray = true;
        try
        {
            _trayPlaylist.Items.Clear();
            foreach (var c in choices) _trayPlaylist.Items.Add(c);
            int at = choices.FindIndex(c => c.Id == tray.PlaylistId);
            _trayPlaylist.SelectedIndex = at;
            if (_trayPlaylist.Items.Count == 0) _trayPlaylist.Items.Add("(connect the phone to pick one)");
        }
        finally
        {
            _fillingTray = false;
        }
    }

    /// <summary>For tools/ScreenshotForm: the tray settings as if picked (the playlist picker showing).</summary>
    internal void PreviewTraySettings(TrayAction single, TrayAction @double)
    {
        _traySingle.SelectedIndex = (int)single;
        _trayDouble.SelectedIndex = (int)@double;
    }

    /// <summary>A short note from the tray icon (and the log), e.g. why a click did nothing.</summary>
    private void Notify(string text)
    {
        _app.Log.Info("tray: " + text);
        try { if (_tray.Visible) _tray.ShowBalloonTip(3000, "Prismatica Bridge", text, ToolTipIcon.Info); }
        catch (Exception) { /* no balloons: the log has it */ }
    }

    /// <summary>Carries out what a click on the tray icon is set to do.</summary>
    private void RunTrayAction(TrayAction action)
    {
        bool connected = _lastSnap?.Connected == true;
        switch (action)
        {
            case TrayAction.DoNothing:
                break;
            case TrayAction.ShowWindow:
                ShowWindow();
                break;
            case TrayAction.ShowHideWindow:
                if (Visible && WindowState != FormWindowState.Minimized) Hide();
                else ShowWindow();
                break;
            case TrayAction.PlayPause or TrayAction.Previous or TrayAction.Next:
                if (!connected) { Notify("No phone connected."); break; }
                _app.SendCommand(action switch
                {
                    TrayAction.PlayPause => BridgeCommand.PlayPause,
                    TrayAction.Previous => BridgeCommand.Previous,
                    _ => BridgeCommand.Next,
                });
                break;
            case TrayAction.ShuffleLikedSongs or TrayAction.ShuffleDownloads or TrayAction.ShuffleLocalFiles:
            {
                var kind = action switch
                {
                    TrayAction.ShuffleLikedSongs => ListKind.LibrarySongs,
                    TrayAction.ShuffleDownloads => ListKind.Downloads,
                    _ => ListKind.LocalFiles,
                };
                if (!connected) { Notify("No phone connected."); break; }
                var list = _lastSnap?.Lists?.Lists.FirstOrDefault(l => l.Kind == kind);
                if (list?.Id is not { } id) { Notify($"The phone has no {TrayClickSettings.Describe(action)[8..]} list."); break; }
                _app.ShuffleList(id);
                break;
            }
            case TrayAction.ShufflePlaylist:
            {
                var tray = _app.Settings.Tray;
                if (tray.PlaylistId is not { } id) { Notify("No playlist picked to shuffle (settings, under the tray icon)."); break; }
                if (!connected) { Notify("No phone connected."); break; }
                if (_lastSnap?.Lists?.Lists.Any(l => l.Id == id) != true)
                {
                    Notify($"“{tray.PlaylistTitle ?? id}” isn't on the phone now.");
                    break;
                }
                _app.ShuffleList(id);
                break;
            }
            case TrayAction.DisconnectReconnect:
                if (!connected && !BluetoothAddress.TryParse(_app.Settings.LastPhoneAddress, out _))
                    Notify("No phone to call yet: waiting for one to connect.");
                DisconnectOrReconnect();
                break;
        }
    }

    /// <summary>The Disconnect/Reconnect button (and tray item and action): disconnect a connected phone, else reconnect.</summary>
    private void DisconnectOrReconnect()
    {
        if (_app.GetSnapshot().Connected)
        {
            _app.Disconnect();
        }
        else
        {
            _app.Reconnect();
            _accept.Checked = _app.Settings.AcceptConnections; // Reconnect turns accepting back on
        }
        RefreshStatus();
    }

    /// <summary>Reconnect's state changed (any thread, posted here): the button and status line; a failure noted from the tray too.</summary>
    private void OnReconnectChanged()
    {
        RefreshStatus();
        if (_app.Reconnector.Status == ReconnectStatus.Failed && (!Visible || WindowState == FormWindowState.Minimized))
            Notify(PhoneReconnector.FailedText);
    }

    /// <summary>Ctrl+Tab / Ctrl+Shift+Tab from anywhere: the tabs' own step (<see cref="LibrarySection.SelectRelative"/>).</summary>
    internal void SelectTabRelative(int direction) => _library.SelectRelative(direction);

    /// <summary>
    /// Takes Ctrl+Tab and Ctrl+Shift+Tab before the control with the focus sees them, and switches tabs. Without this a
    /// focused button (or a list's popup) takes the Tab as focus navigation and the next control gets picked instead.
    /// </summary>
    private sealed class TabShortcutFilter : IMessageFilter
    {
        private const int WmKeyDown = 0x0100, WmSysKeyDown = 0x0104, VkTab = 0x09, VkControl = 0x11, VkShift = 0x10;
        private readonly MainForm _form;

        public TabShortcutFilter(MainForm form) => _form = form;

        public bool PreFilterMessage(ref Message m)
        {
            if (m.Msg is not (WmKeyDown or WmSysKeyDown) || (int)m.WParam != VkTab) return false;
            if ((NativeMethods.GetKeyState(VkControl) & 0x8000) == 0) return false;
            bool back = (NativeMethods.GetKeyState(VkShift) & 0x8000) != 0;
            _form.BeginInvokeSafe(() => _form.SelectTabRelative(back ? -1 : 1));
            return true;
        }

        private static class NativeMethods
        {
            [System.Runtime.InteropServices.DllImport("user32.dll")]
            internal static extern short GetKeyState(int key);
        }
    }

    /// <summary>The control that has the focus, down through nested containers.</summary>
    private Control? ActiveControlDeep()
    {
        Control? c = ActiveControl;
        while (c is ContainerControl { ActiveControl: { } inner }) c = inner;
        return c;
    }

    protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
    {
        // Before any focused control sees the key: a focused button must not also click on Space, and arrows must not
        // move focus or check boxes.
        var action = Core.Shortcuts.Map((int)keyData);
        // Typing in a text box (search, a list's filter): Space, the arrows and the rest are the box's, not the
        // window's; only switching tabs (Ctrl+Tab) works there too.
        if (ActiveControlDeep() is TextBoxBase && !Core.Shortcuts.WorksWhileTyping(action)) return base.ProcessCmdKey(ref msg, keyData);
        switch (action)
        {
            case Core.ShortcutAction.NextTab:
                _library.SelectRelative(1);
                return true;
            case Core.ShortcutAction.PreviousTab:
                _library.SelectRelative(-1);
                return true;
            case Core.ShortcutAction.NextPill:
                _library.SelectPillRelative(1);
                return true;
            case Core.ShortcutAction.PreviousPill:
                _library.SelectPillRelative(-1);
                return true;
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
        Theme.ApplyTitleBar(this, _palette.Dark, _palette);
        Theme.ApplyMenu(_menu, _palette);
        foreach (var m in _library.Menus) Theme.ApplyMenu(m, _palette);
        Theme.ApplyMenu(_cardMenu, _palette);
        ShowNowPlaying(force: true);
        Invalidate(true);
    }

    private bool _sized;

    /// <summary>The window's opening width (client area, 96-DPI units) when it has no saved size.</summary>
    internal const int NaturalClientWidthLogical = 560;

    /// <summary>The smallest the window may get (the whole window, 96-DPI units).</summary>
    internal static readonly Size MinimumLogical = new(360, 300);

    /// <summary>
    /// First shown: the natural width and the content's height at it (capped by the screen), or the size it had last
    /// time (stored in 96-DPI units, so it follows a change of scaling), and maximized if it was. It can be made much
    /// smaller than that, down to <see cref="MinimumLogical"/>: the content wraps and scrolls.
    /// </summary>
    protected override void OnLoad(EventArgs e)
    {
        base.OnLoad(e);
        if (_sized) return;
        _sized = true;
        MinimumSize = new Size(Scale96(MinimumLogical.Width), Scale96(MinimumLogical.Height));
        int width = Scale96(NaturalClientWidthLogical);
        var screen = Screen.FromControl(this).WorkingArea;
        int chrome = Height - ClientSize.Height;
        ClientSize = new Size(width, Math.Min(_column.MeasureHeight(width), Math.Max(100, screen.Height - chrome)));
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

    private const int WmEnterSizeMove = 0x0231, WmExitSizeMove = 0x0232, WmDpiChanged = 0x02E0;

    /// <summary>Inside Windows' move/size loop (a title-bar drag or a resize).</summary>
    private bool _moving;
    /// <summary>A WM_DPICHANGED swallowed during the drag, to be replayed once it has ended.</summary>
    private bool _dpiPending;
    private IntPtr _pendingDpiWParam;
    private DpiRect _pendingDpiRect;
    /// <summary>Where the window was when that change was swallowed (the replay shifts the suggestion by the drag).</summary>
    private DpiRect _pendingWindowRect;
    /// <summary>The unmanaged copy of the replayed message's RECT (the pointer must outlive the post). Kept, not leaked.</summary>
    private IntPtr _dpiRectBuffer;

    /// <summary>
    /// Windows' own move/size loop and a monitor's DPI change. A crossing is the expensive part: WinForms rescales the
    /// whole control tree synchronously, inside the loop, so the window stops following the cursor for a frame or more.
    /// So while the drag runs the change is swallowed (the window keeps its pixel size, which is what dragging should
    /// feel like) and replayed once the drag has ended, outside the loop. The 250 ms refresh also stops for the drag,
    /// and the replayed change's layout waits for <see cref="_dpiSettle"/>.
    /// </summary>
    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WmDpiChanged && _moving && m.LParam != IntPtr.Zero)
        {
            // Not passed on: WinForms would scale the tree right here. The DPI and the suggested rectangle are
            // copied (the RECT belongs to the caller and is only valid for this call).
            _dpiPending = true;
            _pendingDpiWParam = m.WParam;
            _pendingDpiRect = Marshal.PtrToStructure<DpiRect>(m.LParam);
            GetWindowRect(Handle, out _pendingWindowRect);
            // The frame gets thicker/thinner at the crossing and that resizes the client area: laying the column out
            // for it now would measure every label in the middle of the drag for a few pixels.
            _column.DeferLayout = true;
            return;
        }

        base.WndProc(ref m);
        switch (m.Msg)
        {
            case WmEnterSizeMove:
                _moving = true;
                _timer.Stop();
                _dpiSettle.Stop(); // no layout of a change that happened just before the drag, mid-drag
                // Nothing repaints while the window is dragged: Windows moves the frame and what is in it, so the
                // window follows the pointer with no drawing at all; the one repaint comes when it is let go. This is
                // what took the last of the lag at a monitor's edge, where a thicker frame repaints the whole client.
                SetRedraw(false);
                break;
            case WmExitSizeMove:
                _moving = false;
                SetRedraw(true);
                _timer.Start();
                // The replayed change lays itself out when it settles; without one, the column is laid out now.
                if (!ReplayDpiChange()) FlushLayout();
                RefreshStatus();
                break;
            case WmDpiChanged:
                _dpiPending = false; // a real change supersedes one swallowed earlier
                _column.DeferLayout = true;
                _dpiSettle.Stop();
                _dpiSettle.Start();
                break;
        }
    }

    /// <summary>Windows' redrawing of this window on or off (during a drag), without touching the frame.</summary>
    private void SetRedraw(bool on)
    {
        SendMessage(Handle, 0x000B /* WM_SETREDRAW */, on ? 1 : 0, IntPtr.Zero);
        if (on)
        {
            Invalidate(true);
            Update();
        }
    }

    /// <summary>Lays the window out once (deferred by a DPI change) and repaints it.</summary>
    private void FlushLayout()
    {
        _column.DeferLayout = false;
        _column.PerformLayout();
        _root.PerformLayout();
        Invalidate(true);
    }

    /// <summary>
    /// Posts the WM_DPICHANGED swallowed during the drag back to the window, so WinForms scales and the app lays out
    /// once, after the drag. False when there is nothing to replay (the drag ended on the monitor it started from).
    /// </summary>
    private bool ReplayDpiChange()
    {
        if (!_dpiPending) return false;
        _dpiPending = false;

        int pendingDpi = (int)((long)_pendingDpiWParam & 0xFFFF); // the X DPI (the Y one in the high word is the same)
        int nowDpi = (int)GetDpiForWindow(Handle);
        if (nowDpi == 0 || nowDpi == DeviceDpi) return false; // back where it came from: nothing to scale

        IntPtr wParam = _pendingDpiWParam;
        var rect = _pendingDpiRect;
        // What the drag did since the crossing, in the old DPI's pixels: the window is where the mouse left it (and
        // as big as it was left), while the suggestion's size is the same size at the new DPI.
        double k = DeviceDpi > 0 ? (double)nowDpi / DeviceDpi : 1;
        bool hasNow = GetWindowRect(Handle, out var now);
        if (nowDpi != pendingDpi || !hasNow)
        {
            // The drag ended on a monitor no later crossing reported: the message for where the window is now, its
            // rectangle grown as the new DPI would size it.
            wParam = (IntPtr)(((long)nowDpi << 16) | (uint)nowDpi);
            if (hasNow)
            {
                int w = (int)Math.Round((now.Right - now.Left) * k), h = (int)Math.Round((now.Bottom - now.Top) * k);
                rect = new DpiRect { Left = now.Left, Top = now.Top, Right = now.Left + w, Bottom = now.Top + h };
            }
        }
        else
        {
            // The crossing's suggestion, moved with the rest of the drag (and grown by any resizing since).
            int dx = now.Left - _pendingWindowRect.Left, dy = now.Top - _pendingWindowRect.Top;
            int dw = (now.Right - now.Left) - (_pendingWindowRect.Right - _pendingWindowRect.Left);
            int dh = (now.Bottom - now.Top) - (_pendingWindowRect.Bottom - _pendingWindowRect.Top);
            rect = new DpiRect
            {
                Left = _pendingDpiRect.Left + dx,
                Top = _pendingDpiRect.Top + dy,
                Right = _pendingDpiRect.Right + dx + (int)Math.Round(dw * k),
                Bottom = _pendingDpiRect.Bottom + dy + (int)Math.Round(dh * k),
            };
        }

        if (_dpiRectBuffer == IntPtr.Zero) _dpiRectBuffer = Marshal.AllocHGlobal(Marshal.SizeOf<DpiRect>());
        Marshal.StructureToPtr(rect, _dpiRectBuffer, false);
        if (PostMessage(Handle, WmDpiChanged, wParam, _dpiRectBuffer)) return true;
        Marshal.FreeHGlobal(_dpiRectBuffer); // the message never went out
        _dpiRectBuffer = IntPtr.Zero;
        return false;
    }

    /// <summary>A Win32 RECT (the lParam of WM_DPICHANGED: the window rectangle Windows suggests for the new DPI).</summary>
    [StructLayout(LayoutKind.Sequential)]
    private struct DpiRect
    {
        public int Left, Top, Right, Bottom;
    }

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetWindowRect(IntPtr hwnd, out DpiRect rect);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool PostMessage(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern IntPtr SendMessage(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam);

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        Theme.ApplyTitleBar(this, _palette.Dark, _palette);
        InitMediaControls();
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
            Application.RemoveMessageFilter(_middleDrag);
            _middleDrag.Dispose();
            Application.RemoveMessageFilter(_tabShortcut);
            SystemEvents.UserPreferenceChanged -= OnUserPreferenceChanged;
            _timer.Dispose();
            _saveTimer.Dispose();
            _seekByTimer.Dispose();
            _dpiSettle.Dispose();
            if (_dpiRectBuffer != IntPtr.Zero) Marshal.FreeHGlobal(_dpiRectBuffer);
            _trayClickTimer.Dispose();
            _tips.Dispose();
            _tray.Dispose();
            _menu.Dispose();
            DisposePlayer();
        }
        base.Dispose(disposing);
    }

    /// <summary>For tools/ScreenshotForm: the content's scrollbars and the card's scale factor.</summary>
    internal string LayoutReport =>
        $"{(_root.SideBySide ? "side by side" : "stacked")}, hscroll {_column.HorizontalScroll.Visible}, vscroll {_column.VerticalScroll.Visible}, queue top row {_queue.List.TopIndex} of {_queue.List.Items.Count}, " +
        $"card scale {_card.CurrentScale:0.00}, card {_card.Bounds}";

    /// <summary>For tools/ScreenshotForm: the queue as if the user were dragging the song at <paramref name="from"/> over <paramref name="to"/>.</summary>
    internal void PreviewQueueDrag(int from, int to) => _queue.List.PreviewDrag(from, to);

    /// <summary>For tools/ScreenshotForm: the tabs (to pick one, type a search).</summary>
    internal LibrarySection LibraryForTools => _library;

    /// <summary>For tools/ScreenshotForm: the queue's songs as the user sees them now.</summary>
    internal QueueList QueueListForTools => _queue.List;

    /// <summary>For tools/ScreenshotForm: the timeline as if the user were dragging it to <paramref name="fraction"/>.</summary>
    internal void PreviewTimelineDrag(double fraction) => _timeline.PreviewDrag(fraction);

    /// <summary>Re-reads the server's state; the screenshot tool calls it after feeding a fake phone.</summary>
    internal void RefreshStatus()
    {
        var snap = _app.GetSnapshot();
        _lastSnap = snap;
        FillPlaylistChoices(snap.Connected ? snap.Lists : null);

        _bluetooth.Text = "Bluetooth: " + DescribeListener(_app.BluetoothHost, unavailable: "no Bluetooth adapter, or Bluetooth is off (retrying)");
        if (_app.TcpHost is { } tcp)
        {
            _column.SetItemVisible(_tcp, true);
            _tcp.Text = "TCP (testing): " + DescribeListener(tcp, unavailable: "can't listen");
        }

        _phone.Text = DescribeConnection(snap);
        ShowWired();
        ShowEnhance();
        ShowLibrary();
        // Disconnect while connected; Reconnect otherwise, when a phone is known (it connected over Bluetooth before).
        bool canReconnect = !snap.Connected && _app.CanReconnect;
        string connectText = snap.Connected ? "Disconnect" : "Reconnect";
        if (_disconnect.Text != connectText)
        {
            _disconnect.Text = connectText;
            _disconnect.Parent?.PerformLayout();
        }
        _disconnect.Enabled = snap.Connected || canReconnect;
        _trayDisconnect.Text = connectText;
        _trayDisconnect.Enabled = snap.Connected || canReconnect;
        string connectTip = snap.Connected ? "Disconnect the phone (it waits until it's asked to connect again)"
            : _app.Settings.LastPhoneAddress is null ? "No phone to call yet: one must connect over Bluetooth once"
            : $"Ask {Fallback(_app.Settings.LastPhoneName, "the phone")} to connect again";
        if (_tips.GetToolTip(_disconnect) != connectTip) _tips.SetToolTip(_disconnect, connectTip);
        string? reconnectText = snap.Connected ? null : _app.Reconnector.StatusText;
        if (_reconnectStatus.Text != (reconnectText ?? ""))
        {
            _reconnectStatus.Text = reconnectText ?? "";
            _column.SetItemVisible(_reconnectStatus, reconnectText is not null);
        }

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

        // The player shown: the phone's, or this PC's own while no phone is connected (MainForm.Library.cs).
        bool wasLocal = _localShown;
        ShowPlayerSource(snap);
        var player = PlayerSnapshot(snap);
        bool changed = _connected != player.Connected || wasLocal != _localShown || !Equals(_nowPlaying?.Message, player.NowPlaying?.Message);
        _connected = player.Connected;
        _nowPlaying = player.NowPlaying;
        ShowNowPlaying(force: changed);
        _library.ShowState(player);
        ShowPlayerExtras(player);
        _library.Lyrics.SizeScale = _card.CurrentScale;
        // Lyrics from the phone only while they're shown (the tab, the window); "-" otherwise.
        if (player.Connected)
        {
            bool wanted = _library.LyricsShown && Visible && WindowState != FormWindowState.Minimized;
            _app.SetLyricsWanted(wanted, player.NowPlaying?.Message.SongId ?? "");
        }

        string tip = TrayText(player);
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
        var b = new RoundButton { Margin = new Padding(main ? 10 : 4, 0, main ? 10 : 4, 0), TabStop = true, UseMnemonic = false }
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

    /// <summary>The side labels' fonts changed: measure their widths afresh.</summary>
    public void ResetColumns()
    {
        _leftWidth = _rightWidth = 0;
        PerformLayout();
    }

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
