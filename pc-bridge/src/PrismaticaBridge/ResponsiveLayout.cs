namespace PrismaticaBridge;

/// <summary>
/// A label that wraps to the width it is given (<see cref="HeightFor"/>), on at most <see cref="MaxLines"/> lines
/// (0: any number); text that doesn't fit ends with "…" and the whole of it is in the tooltip. Measured as the label
/// itself draws (its own preferred size at its DPI), so what is measured is what is shown.
/// </summary>
internal sealed class WrapLabel : Label
{
    private static readonly ToolTip Tips = new();
    private string _full = "";
    private int _fitWidth = -1;
    private Font? _fitFont;
    private int _fitHeight;

    public WrapLabel()
    {
        AutoSize = false;
        UseMnemonic = false; // an "&" in a title is text
    }

    public int MaxLines { get; set; }

    /// <summary>The whole text; <see cref="Control.Text"/> shows what fits.</summary>
    public string FullText
    {
        get => _full;
        set
        {
            value ??= "";
            if (value == _full) return;
            _full = value;
            _fitWidth = -1;
            if (MaxLines <= 0) Text = value;
            Parent?.PerformLayout(this, nameof(FullText));
        }
    }

    /// <summary>The height for <paramref name="width"/> (fitting the text to it, once per width and font).</summary>
    public int HeightFor(int width)
    {
        width = Math.Max(1, width);
        if (MaxLines <= 0)
        {
            // No limit: plain Text (status lines set it directly), wrapped.
            if (width != _fitWidth || !ReferenceEquals(Font, _fitFont) || Text != _fitText)
            {
                _fitWidth = width;
                _fitFont = Font;
                _fitText = Text;
                _fitHeight = GetPreferredSize(new Size(width, 0)).Height;
            }
            return _fitHeight;
        }
        if (width != _fitWidth || !ReferenceEquals(Font, _fitFont)) Fit(width);
        return _fitHeight;
    }

    private string? _fitText;

    private Size Measure(string s, int width)
    {
        Text = s;
        return GetPreferredSize(new Size(width, 0));
    }

    private void Fit(int width)
    {
        _fitWidth = width;
        _fitFont = Font;
        int line = Measure("Ag", int.MaxValue).Height;
        int maxHeight = line * MaxLines + MaxLines; // a pixel of slack per line for rounding
        bool Fits(string s)
        {
            var size = Measure(s, width);
            return size.Height <= maxHeight && size.Width <= width;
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
        _fitHeight = Measure(shown, width).Height;
        Tips.SetToolTip(this, shown == _full ? null : _full);
    }
}

/// <summary>
/// The window's content, in one of two arrangements:
/// <list type="bullet">
/// <item>stacked: the column (card, queue, status) as wide as the window;</item>
/// <item>side by side, when the window is landscape (width ≥ 1.3 × height) and wide enough for the column at its
/// natural width plus a queue at least <see cref="QueueMinLogical"/> wide: the column (card and status) on the
/// left, the queue on the right at the window's full height.</item>
/// </list>
/// It switches back a few percent below where it switched over (width ≥ 1.25 × height, 97 % of the width needed), so a
/// window dragged across the line doesn't flip back and forth. Side by side, the left column is 42 % of the width
/// between its natural width and <see cref="LeftMaxLogical"/> (so the card grows a little, to about 1.25×, not to
/// 1.6×), the queue takes the rest up to <see cref="QueueMaxLogical"/>, and the pair is centered beyond that.
/// </summary>
internal sealed class RootLayout : Panel
{
    public const int LeftNaturalLogical = 560;
    public const int LeftMaxLogical = 680;
    public const int QueueMinLogical = 320;
    public const int QueueMaxLogical = 900;
    private const float EnterRatio = 1.3f, LeaveRatio = 1.25f;

    private readonly ColumnPanel _column;
    private readonly Control _queue;
    private bool _side;

    public RootLayout(ColumnPanel column, Control queue)
    {
        DoubleBuffered = true;
        _column = column;
        _queue = queue;
        Controls.Add(column);
    }

    /// <summary>The queue is beside the column (landscape) rather than in it.</summary>
    public bool SideBySide => _side;

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);

    protected override void OnLayout(LayoutEventArgs levent)
    {
        int w = ClientSize.Width, h = ClientSize.Height;
        if (w <= 0 || h <= 0) return;
        int pad = Px(16);
        int need = Px(LeftNaturalLogical + QueueMinLogical) + pad;
        bool side = _side
            ? w >= need * 0.97 && w >= h * LeaveRatio
            : w >= need && w >= h * EnterRatio;
        SuspendLayout();
        try
        {
            if (side != _side) Switch(side);
            if (!side)
            {
                _column.SetBounds(0, 0, w, h);
                return;
            }
            // The left region includes the column's own padding on both sides; that right padding is the gap.
            int left = Math.Clamp(w * 42 / 100, Px(LeftNaturalLogical), Px(LeftMaxLogical));
            int queue = Math.Max(Px(QueueMinLogical) / 2, Math.Min(w - left - pad, Px(QueueMaxLogical)));
            int x = Math.Max(0, (w - (left + queue + pad)) / 2);
            _column.SetBounds(x, 0, left, h);
            _queue.SetBounds(x + left, pad, queue, Math.Max(0, h - 2 * pad));
        }
        finally
        {
            ResumeLayout(false);
        }
    }

    private void Switch(bool side)
    {
        _side = side;
        _column.SuspendLayout();
        try
        {
            if (side)
            {
                _column.SetDetached(_queue, true);
                Controls.Add(_queue); // moves it out of the column (same window: its scroll position stays)
            }
            else
            {
                _column.SetDetached(_queue, false); // back into the column, in its place
            }
        }
        finally
        {
            _column.ResumeLayout(true);
        }
    }

    protected override void OnResize(EventArgs eventargs)
    {
        base.OnResize(eventargs);
        PerformLayout();
    }
}

/// <summary>An item of <see cref="ColumnPanel"/> that takes the height left over (the queue list).</summary>
internal interface IColumnFill
{
    int MinHeight(int width);
    int MaxHeight(int width);
    /// <summary>Its height in the window's opening size.</summary>
    int OpeningHeight(int width);
}

/// <summary>
/// The window's content: items stacked top to bottom, each as wide as the column, which is the window's width less
/// its padding, capped at <see cref="MaxColumnLogical"/> and centered beyond that. Labels wrap to it, flow panels
/// wrap their buttons, the now-playing card lays itself out. Taller than the window: it scrolls vertically; it is
/// never wider than the window, so there's no horizontal scrollbar.
/// </summary>
internal sealed class ColumnPanel : Panel
{
    private readonly List<(Control Control, int GapLogical)> _items = new();
    private bool _arranging;

    public ColumnPanel()
    {
        DoubleBuffered = true;
        AutoScroll = true;
        // Only ever vertical.
        HorizontalScroll.Maximum = 0;
        HorizontalScroll.Visible = false;
    }

    public int PaddingLogical { get; set; } = 16;

    /// <summary>Widest the column gets (96-DPI units), so a maximized window doesn't stretch it across the screen.</summary>
    public int MaxColumnLogical { get; set; } = 1000;

    private readonly HashSet<Control> _hidden = new();

    public void Add(Control control, int gapLogical = 0)
    {
        _items.Add((control, gapLogical));
        Controls.Add(control);
        control.TextChanged += (_, _) => PerformLayout();
    }

    /// <summary>
    /// Shows or hides an item (with its gap). Kept here rather than read from <see cref="Control.Visible"/>, which
    /// is false for everything until the window is shown, when the opening size is measured.
    /// </summary>
    public void SetItemVisible(Control control, bool visible)
    {
        if (visible ? !_hidden.Remove(control) : !_hidden.Add(control)) return;
        control.Visible = visible;
        PerformLayout();
    }

    private readonly HashSet<Control> _detached = new();

    /// <summary>
    /// Lends an item to another container (the queue beside the column in a landscape window), or takes it back. A
    /// detached item is left out of the column; taking it back makes it the column's child again in its old place.
    /// </summary>
    public void SetDetached(Control control, bool detached)
    {
        if (detached ? !_detached.Add(control) : !_detached.Remove(control)) return;
        if (!detached) Controls.Add(control);
        PerformLayout();
    }

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);

    /// <summary>
    /// Set while the window is crossing to a monitor with another DPI (MainForm clears it when the change settles):
    /// arranging now would measure every item at each intermediate size, and each wrapped label's fit is about a
    /// millisecond of text measuring. The framework has already scaled the children's bounds by then, so the column
    /// only needs the one arrangement that follows.
    /// </summary>
    public bool DeferLayout { get; set; }

    /// <summary>The content's height at a client width (without a scrollbar), for the window's opening size.</summary>
    public int MeasureHeight(int clientWidth) => Arrange(clientWidth, apply: false);

    /// <summary>
    /// Lays the items out at <paramref name="clientWidth"/>. An <see cref="IColumnFill"/> item takes the height left
    /// over in a window <paramref name="clientHeight"/> tall, between its minimum and maximum, so in a tall window it
    /// grows and in a short one it shrinks before the column has to scroll. Without a height (measuring the opening
    /// size) it takes its opening height.
    /// </summary>
    private int Arrange(int clientWidth, bool apply, int? clientHeight = null)
    {
        int pad = Px(PaddingLogical);
        int column = Math.Max(1, Math.Min(clientWidth - 2 * pad, Px(MaxColumnLogical)));
        int x = Math.Max(pad, (clientWidth - column) / 2);

        var heights = new int[_items.Count];
        for (int i = 0; i < _items.Count; i++)
        {
            var (c, gap) = _items[i];
            if (_hidden.Contains(c) || _detached.Contains(c) || c is IColumnFill) continue;
            heights[i] = HeightOf(c, column);
        }
        // The filling item (the queue, or the list under a tab) runs from its place to the window's bottom: what
        // comes after it (the connection and engine's lines) sits below the fold and the column scrolls to it. That
        // is what a tall window shows — the list to the bottom, not a short list with the window's height under it.
        int above = 2 * pad;
        for (int i = 0; i < _items.Count; i++)
        {
            var (c, gap) = _items[i];
            if (_hidden.Contains(c) || _detached.Contains(c)) continue;
            above += Px(gap);
            if (c is IColumnFill fill)
            {
                int min = fill.MinHeight(column), max = Math.Max(min, fill.MaxHeight(column));
                heights[i] = clientHeight is int h
                    ? Math.Clamp(h - above, min, max)
                    : Math.Clamp(fill.OpeningHeight(column), min, max);
                above += heights[i];
                continue;
            }
            above += heights[i];
        }

        int y = pad;
        for (int i = 0; i < _items.Count; i++)
        {
            var (c, gap) = _items[i];
            if (_hidden.Contains(c) || _detached.Contains(c)) continue;
            y += Px(gap);
            if (apply) c.SetBounds(x, y + AutoScrollPosition.Y, column, heights[i]);
            y += heights[i];
        }
        return y + pad;
    }

    private static int HeightOf(Control c, int width) => c switch
    {
        NowPlayingCard card => card.Arrange(width),
        WrapLabel l => l.HeightFor(width),
        _ => c.GetPreferredSize(new Size(width, 0)).Height,
    };

    protected override void OnLayout(LayoutEventArgs levent)
    {
        if (_arranging) return;
        if (DeferLayout) return; // one layout follows when the DPI change settles (MainForm)
        _arranging = true;
        try
        {
            // Arranging can show or hide the vertical scrollbar, which changes the width: settle in a few passes.
            for (int pass = 0; pass < 3; pass++)
            {
                int width = ClientSize.Width;
                int height = Arrange(width, apply: true, ClientSize.Height);
                AutoScrollMinSize = new Size(0, height);
                base.OnLayout(levent);
                if (ClientSize.Width == width) break;
            }
        }
        finally
        {
            _arranging = false;
        }
    }

    protected override void OnResize(EventArgs eventargs)
    {
        base.OnResize(eventargs);
        PerformLayout();
    }

    /// <summary>An item's size wants changing (the queue's length changed): lay out again.</summary>
    public void ItemChanged() => PerformLayout();
}

/// <summary>
/// The now-playing card: title, artist, album, timeline, the transport buttons (always one row, centered), volume.
/// It lays itself out for the width it is given and grows with it: a factor s = width / natural width, from 1 to
/// <see cref="MaxScale"/>, scales the fonts (the title fully, artist and album less), the buttons and their glyphs,
/// the sliders and the spacing (half as much). Scale changes under 0.02 are ignored, so dragging the window's edge
/// doesn't re-create fonts at every pixel.
/// </summary>
internal sealed class NowPlayingCard : Panel
{
    public const float NaturalLogical = 520f;
    public const float MaxScale = 1.6f;

    private readonly WrapLabel _title, _artist, _album;
    private readonly SliderRow _progress, _volumeRow;
    private readonly Label _elapsed, _duration, _percent, _speaker;
    private readonly PrismSlider _timeline, _volume;
    private readonly Button[] _transport;
    private readonly Button _main;
    private readonly CoverView _cover;
    /// <summary>Like, Not for me and the song menu: small icon buttons at the card's top right.</summary>
    private readonly Button[] _songButtons;
    private readonly string _textFamily;
    private readonly string? _iconFamily;
    private readonly float _baseTextSize;
    private readonly List<Font> _fonts = new();
    private float _scale = -1;
    private int _scaleDpi;

    public NowPlayingCard(WrapLabel title, WrapLabel artist, WrapLabel album,
        Label elapsed, PrismSlider timeline, Label duration,
        Button[] transport, Button main,
        Label speaker, PrismSlider volume, Label percent,
        string textFamily, string? iconFamily, float baseTextSize,
        CoverView cover, Button[] songButtons)
    {
        DoubleBuffered = true;
        _cover = cover;
        _songButtons = songButtons;
        (_title, _artist, _album) = (title, artist, album);
        (_elapsed, _timeline, _duration) = (elapsed, timeline, duration);
        (_speaker, _volume, _percent) = (speaker, volume, percent);
        _transport = transport;
        _main = main;
        _textFamily = textFamily;
        _iconFamily = iconFamily;
        _baseTextSize = baseTextSize;
        _progress = new SliderRow(elapsed, timeline, duration);
        _volumeRow = new SliderRow(speaker, volume, percent);
        Controls.Add(title);
        Controls.Add(artist);
        Controls.Add(album);
        Controls.Add(_progress);
        foreach (var b in transport) Controls.Add(b);
        Controls.Add(_volumeRow);
        // Last: adding lays the card out, which needs everything above.
        Controls.Add(cover);
        foreach (var b in songButtons) Controls.Add(b);
    }

    /// <summary>The factor in use (1 at the natural width).</summary>
    public float CurrentScale => _scale;

    /// <summary>
    /// Fonts are given in points but drawn at the system DPI; on a monitor with another DPI WinForms enlarges them by
    /// the ratio, and so must fonts made here.
    /// </summary>
    private static readonly float SystemDpi = GetSystemDpi();

    private static float GetSystemDpi()
    {
        try
        {
            using var g = Graphics.FromHwnd(IntPtr.Zero);
            return g.DpiX > 0 ? g.DpiX : 96f;
        }
        catch (Exception)
        {
            return 96f;
        }
    }

    private Font MakeFont(string family, float points, FontStyle style = FontStyle.Regular)
    {
        var f = new Font(family, points * DeviceDpi / SystemDpi, style);
        _fonts.Add(f);
        return f;
    }

    private void ApplyScale(float s)
    {
        if (Math.Abs(s - _scale) <= 0.02f && _scaleDpi == DeviceDpi) return;
        _scale = s;
        _scaleDpi = DeviceDpi;
        var old = _fonts.ToArray();
        _fonts.Clear();
        float text = 1 + (s - 1) * 0.35f; // times, percent: a little
        _title.Font = MakeFont(_textFamily, 14f * s, FontStyle.Bold);
        _artist.Font = MakeFont(_textFamily, 10.5f * (1 + (s - 1) * 0.6f));
        _album.Font = MakeFont(_textFamily, 9f * (1 + (s - 1) * 0.5f));
        _elapsed.Font = MakeFont(_textFamily, _baseTextSize * text);
        _duration.Font = MakeFont(_textFamily, _baseTextSize * text);
        _percent.Font = MakeFont(_textFamily, _baseTextSize * text);
        if (_iconFamily is not null)
        {
            _speaker.Font = MakeFont(_iconFamily, 12f * s);
            foreach (var b in _transport) b.Font = MakeFont(_iconFamily, (b == _main ? 15f : 12.5f) * s);
            foreach (var b in _songButtons) b.Font = MakeFont(_iconFamily, 11f * (1 + (s - 1) * 0.5f));
        }
        _timeline.SizeScale = s;
        _volume.SizeScale = s;
        _progress.ResetColumns();
        _volumeRow.ResetColumns();
        foreach (var f in old) f.Dispose();
    }

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);

    /// <summary>Scales for <paramref name="width"/>, places everything and returns the card's height.</summary>
    public int Arrange(int width)
    {
        float s = Math.Clamp(width * 96f / DeviceDpi / NaturalLogical, 1f, MaxScale);
        SuspendLayout();
        try
        {
            ApplyScale(s);
            s = _scale;
            float sp = 1 + (s - 1) * 0.5f; // spacing grows half as much
            int padX = Px(14 * sp), padTop = Px(12 * sp), padBottom = Px(10 * sp);
            int inner = Math.Max(1, width - 2 * padX);
            int y = padTop;

            // The cover at the left (smaller in a narrow card), the song's buttons at the top right, the text between.
            int coverSize = inner < Px(400) ? Px(60) : Px(80 * sp);
            int bs = Px(34 * (1 + (s - 1) * 0.5f)), bgap = Px(2);
            int actionsW = _songButtons.Length == 0 ? 0 : _songButtons.Length * bs + (_songButtons.Length - 1) * bgap + Px(6);
            _cover.SetBounds(padX, y, coverSize, coverSize);
            for (int i = 0; i < _songButtons.Length; i++)
                _songButtons[i].SetBounds(padX + inner - actionsW + Px(6) + i * (bs + bgap), y - Px(2), bs, bs);
            int textX = padX + coverSize + Px(12 * sp);
            int textW = Math.Max(Px(40), padX + inner - actionsW - textX);
            int ty = Place(_title, textX, y, textW);
            ty = Place(_artist, textX, ty + Px(2 * sp), textW);
            ty = Place(_album, textX, ty + Px(1 * sp), textW);
            y = Math.Max(ty, y + coverSize);

            y += Px(8 * sp);
            int h = _progress.GetPreferredSize(Size.Empty).Height;
            _progress.SetBounds(padX, y, inner, h);
            y += h + Px(4 * sp);

            // One row, centered; narrower than that (only at the very smallest widths) the buttons shrink to fit.
            var sizes = _transport.Select(b => b == _main ? new Size(Px(52 * s), Px(44 * s)) : new Size(Px(44 * s), Px(40 * s))).ToArray();
            int gap = Px(8 * s), mainGap = Px(20 * s);
            int total = sizes.Sum(z => z.Width) + gap * (_transport.Length - 1) + 2 * (mainGap - gap);
            float fit = total > inner ? (float)inner / total : 1f;
            int rowHeight = (int)(sizes.Max(z => z.Height) * fit);
            int x = padX + (inner - (int)(total * fit)) / 2;
            for (int i = 0; i < _transport.Length; i++)
            {
                var b = _transport[i];
                var z = new Size((int)(sizes[i].Width * fit), (int)(sizes[i].Height * fit));
                if (i > 0) x += (int)((b == _main || _transport[i - 1] == _main ? mainGap : gap) * fit);
                b.SetBounds(x, y + (rowHeight - z.Height) / 2, z.Width, z.Height);
                x += z.Width;
            }
            y += rowHeight + Px(10 * sp);

            h = _volumeRow.GetPreferredSize(Size.Empty).Height;
            _volumeRow.SetBounds(padX, y, inner, h);
            y += h + padBottom;
            return y;
        }
        finally
        {
            ResumeLayout(false);
        }
    }

    private static int Place(WrapLabel l, int x, int y, int width)
    {
        int h = l.HeightFor(width);
        l.SetBounds(x, y, width, h);
        return y + h;
    }

    protected override void OnLayout(LayoutEventArgs levent)
    {
        // A title changed (or the width): place again; a new height is the column's to handle.
        int h = Arrange(Width);
        if (h != Height) Parent?.PerformLayout();
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            foreach (var f in _fonts) f.Dispose();
            _fonts.Clear();
        }
        base.Dispose(disposing);
    }
}
