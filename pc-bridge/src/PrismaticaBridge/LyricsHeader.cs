using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>
/// The lyrics tab's controls, over the lyrics: the source (a dropdown listing what each of the phone's lyrics sources
/// has, asked for as it opens), the lyrics' offset (−0.5 s, −0.1 s, where they are, +0.1 s, +0.5 s, reset), and Sing
/// (a toggle, when the song can be sung; on: the voice level and the key). Groups wrap as units in a narrow tab.
/// What the user sets shows at once (optimistic) until the phone's NOW_PLAYING says otherwise.
/// </summary>
internal sealed class LyricsHeader : FlowLayoutPanel
{
    private readonly ThemedComboBox _source = new() { Width = 230, Caption = "Source: ", Placeholder = "—", Margin = new Padding(3, 3, 12, 3) };
    private readonly Label _offset = new() { AutoSize = true, TextAlign = ContentAlignment.MiddleCenter, UseMnemonic = false, Margin = new Padding(2, 3, 2, 3) };
    private readonly RoundButton _back5 = Small("−0.5 s"), _back1 = Small("−0.1 s"), _ahead1 = Small("+0.1 s"), _ahead5 = Small("+0.5 s"), _reset = Small("Reset");
    private readonly RoundButton _sing = Small("Sing");
    private readonly PrismSlider _level = new() { Maximum = 100, Width = 120, Margin = new Padding(3, 7, 3, 3), Step = 5, WheelStep = 5 };
    private readonly Label _voice = new() { Text = "Voice", AutoSize = true, Margin = new Padding(3, 9, 0, 3) };
    private readonly Label _song = new() { Text = "Song", AutoSize = true, Margin = new Padding(0, 9, 8, 3) };
    private readonly RoundButton _keyDown = Small("−"), _keyUp = Small("+");
    private readonly Label _key = new() { AutoSize = true, UseMnemonic = false, Margin = new Padding(2, 9, 2, 3) };
    private readonly FlowLayoutPanel _singControls;
    private readonly Optimistic<int> _offsetShown = new(), _keyShown = new(), _levelShown = new();
    private readonly Optimistic<bool> _singShown = new();
    private readonly System.Diagnostics.Stopwatch _sw = System.Diagnostics.Stopwatch.StartNew();
    private NowPlayingMessage? _np;
    private string _sourcesShown = "";
    private bool _filling;
    private Palette _palette = Theme.Light;

    public LyricsHeader()
    {
        WrapContents = true;
        Margin = Padding.Empty;
        Padding = new Padding(10, 6, 10, 2);
        _offset.WithRole(ThemeRole.Muted);
        _voice.WithRole(ThemeRole.Muted);
        _song.WithRole(ThemeRole.Muted);
        _key.WithRole(ThemeRole.Muted);

        Controls.Add(Group(_source));
        Controls.Add(Group(_back5, _back1, _offset, _ahead1, _ahead5, _reset));
        _singControls = Group(_voice, _level, _song, _keyDown, _key, _keyUp);
        Controls.Add(Group(_sing));
        Controls.Add(_singControls);

        _source.DropDownOpening += (_, _) => SourcesWanted?.Invoke();
        _source.SelectedIndexChanged += (_, _) =>
        {
            if (_filling || _source.SelectedItem is not SourceItem s) return;
            SourcePicked?.Invoke(s.Entry.Id);
        };
        _back5.Click += (_, _) => NudgeOffset(-500);
        _back1.Click += (_, _) => NudgeOffset(-100);
        _ahead1.Click += (_, _) => NudgeOffset(100);
        _ahead5.Click += (_, _) => NudgeOffset(500);
        _reset.Click += (_, _) => SetOffset(0);
        _sing.Click += (_, _) =>
        {
            bool on = !SingOnNow;
            _singShown.Set(on, _np, _sw.ElapsedMilliseconds);
            SingRequested?.Invoke(on);
            Refresh(_np);
        };
        _level.ValueCommitted += v =>
        {
            int level = SongSettings.ClampLevel((int)Math.Round(v));
            _levelShown.Set(level, _np, _sw.ElapsedMilliseconds);
            SingLevelRequested?.Invoke(level);
        };
        _keyDown.Click += (_, _) => NudgeKey(-1);
        _keyUp.Click += (_, _) => NudgeKey(1);

        Tips.SetToolTip(_source, "Where the lyrics come from (the phone looks in each source as this opens)");
        Tips.SetToolTip(_back5, "Lyrics later by half a second");
        Tips.SetToolTip(_back1, "Lyrics later by a tenth of a second");
        Tips.SetToolTip(_ahead1, "Lyrics earlier by a tenth of a second");
        Tips.SetToolTip(_ahead5, "Lyrics earlier by half a second");
        Tips.SetToolTip(_reset, "Lyrics as they came");
        Tips.SetToolTip(_sing, "Sing: the voice taken out of the song, in the key you pick (done on the phone)");
        Tips.SetToolTip(_level, "How much of the voice stays: Voice (none) … Song (all of it)");
        Tips.SetToolTip(_keyDown, "Key down a semitone");
        Tips.SetToolTip(_keyUp, "Key up a semitone");
        Refresh(null);
    }

    public ToolTip Tips { get; } = new();

    /// <summary>The lyrics' offset to set (absolute ms, clamped).</summary>
    public event Action<int>? OffsetRequested;

    /// <summary>The source list is opening: ask the phone what each source has.</summary>
    public event Action? SourcesWanted;

    /// <summary>A source picked: its id.</summary>
    public event Action<string>? SourcePicked;

    public event Action<bool>? SingRequested;
    public event Action<int>? SingLevelRequested;
    public event Action<int>? SingKeyRequested;

    /// <summary>For tools/ScreenshotForm: the source dropdown.</summary>
    internal ThemedComboBox SourceBox => _source;

    private static RoundButton Small(string text) =>
        new() { Text = text, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, MinimumSize = new Size(30, 28), Margin = new Padding(2, 3, 2, 3), TabStop = true, UseMnemonic = false, Padding = new Padding(2, 0, 2, 0) };

    private static FlowLayoutPanel Group(params Control[] controls)
    {
        var g = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0, 0, 10, 0) };
        g.Controls.AddRange(controls);
        return g;
    }

    private int OffsetNow => _offsetShown.Resolve(_np?.Extra?.LyricsOffsetMs ?? 0, _np, _sw.ElapsedMilliseconds);
    private bool SingOnNow => _singShown.Resolve(_np?.SingOn == true, _np, _sw.ElapsedMilliseconds);
    private int KeyNow => _keyShown.Resolve(_np?.Extra?.SingKey ?? 0, _np, _sw.ElapsedMilliseconds);
    private int LevelNow => _levelShown.Resolve(_np?.Extra?.SingLevel ?? 100, _np, _sw.ElapsedMilliseconds);

    private void NudgeOffset(int by) => SetOffset(OffsetNow + by);

    private void SetOffset(int ms)
    {
        ms = SongSettings.ClampOffset(ms);
        _offsetShown.Set(ms, _np, _sw.ElapsedMilliseconds);
        OffsetRequested?.Invoke(ms);
        Refresh(_np);
    }

    private void NudgeKey(int by)
    {
        int key = SongSettings.ClampKey(KeyNow + by);
        _keyShown.Set(key, _np, _sw.ElapsedMilliseconds);
        SingKeyRequested?.Invoke(key);
        Refresh(_np);
    }

    /// <summary>The theme's colours (the Sing toggle shows on in the accent).</summary>
    public void ApplyPalette(Palette p)
    {
        _palette = p;
        ShowSing();
    }

    /// <summary>With each status refresh: the song (its offset and Sing) and the sources the phone reported.</summary>
    public void Show(NowPlayingMessage? np, LyricsSourcesMessage? sources)
    {
        if (np?.SongId != _np?.SongId) _sourcesShown = "\u0001"; // another song: its own sources
        Refresh(np);
        ShowSources(np is null ? null : sources);
    }

    private void Refresh(NowPlayingMessage? np)
    {
        _np = np;
        bool song = np is { IsEmpty: false };
        bool extras = song && np!.Extra is not null; // an older phone: no offset or Sing from the PC
        int offset = OffsetNow;
        string text = extras ? SongSettings.DescribeOffset(offset) : "Offset";
        if (_offset.Text != text) _offset.Text = text;
        foreach (var b in new[] { _back5, _back1, _ahead1, _ahead5 }) b.Enabled = extras;
        _back5.Enabled = _back1.Enabled = extras && offset > -SongSettings.MaxLyricsOffsetMs;
        _ahead1.Enabled = _ahead5.Enabled = extras && offset < SongSettings.MaxLyricsOffsetMs;
        _reset.Enabled = extras && offset != 0;
        _source.Enabled = song;
        _sing.Enabled = song && np!.SingAvailable;
        ShowSing();
    }

    private void ShowSing()
    {
        var p = _palette;
        bool on = _sing.Enabled && SingOnNow;
        _sing.BackColor = on ? p.AccentTint : p.ButtonBack;
        _sing.ForeColor = on ? p.Accent : p.Text;
        _sing.AccessibleName = on ? "Sing: on" : "Sing: off";
        _sing.Invalidate();
        if (_singControls.Visible != on) _singControls.Visible = on;
        if (!on) return;
        if (!_level.IsDragging) _level.Value = LevelNow;
        int key = KeyNow;
        _key.Text = "Key " + SongSettings.DescribeKey(key);
        _keyDown.Enabled = key > SongSettings.MinSingKey;
        _keyUp.Enabled = key < SongSettings.MaxSingKey;
    }

    /// <summary>A source in the list: its name, what it has, censored.</summary>
    private sealed record SourceItem(LyricsSourceEntry Entry) : IDropDownItem
    {
        public string Text => Entry.Name;
        public string? Detail => SongSettings.DescribeSource(Entry.State);
        public string? Badge => Entry.Censored ? "Censored" : null;
        public override string ToString() => Entry.Name;
    }

    private void ShowSources(LyricsSourcesMessage? sources)
    {
        string signature = sources is null ? "" : sources.Shown + "|" + string.Join("\n", sources.Sources.Select(s => $"{s.Id}\t{s.Name}\t{s.State}\t{s.Censored}"));
        if (signature == _sourcesShown) return;
        _sourcesShown = signature;
        _filling = true;
        try
        {
            _source.Items.Clear();
            if (sources is not null)
            {
                foreach (var s in sources.Sources) _source.Items.Add(new SourceItem(s));
                int shown = sources.Sources.ToList().FindIndex(s => s.Id == sources.Shown);
                _source.SelectedIndex = shown;
            }
            // Before the phone answers: the lyrics' own source name, from LYRICS (set by the section).
            _source.Placeholder = FallbackSource;
            _source.Invalidate();
            _source.RefreshDropDown();
        }
        finally
        {
            _filling = false;
        }
    }

    /// <summary>The source named in LYRICS, shown until the phone lists them ("—" with none).</summary>
    public string FallbackSource
    {
        get => _fallback;
        set
        {
            string v = string.IsNullOrWhiteSpace(value) ? "—" : value;
            if (v == _fallback) return;
            _fallback = v;
            _source.Placeholder = v;
            _source.Invalidate();
        }
    }

    private string _fallback = "—";

    /// <summary>For tools/ScreenshotForm: Sing shown on with this level and key.</summary>
    internal void PreviewSing(int level, int key)
    {
        _singShown.Set(true, _np, _sw.ElapsedMilliseconds);
        _levelShown.Set(level, _np, _sw.ElapsedMilliseconds);
        _keyShown.Set(key, _np, _sw.ElapsedMilliseconds);
        Refresh(_np);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) Tips.Dispose();
        base.Dispose(disposing);
    }
}
