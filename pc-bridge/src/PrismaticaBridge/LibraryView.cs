using System.Diagnostics;
using System.Drawing.Drawing2D;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>
/// A row of tabs: muted labels, the selected one in the text colour with an accent underline. A tab can open a
/// dropdown (the playlists). When the tabs don't fit, the strip scrolls sideways: ‹ › at its ends and the mouse wheel.
/// </summary>
internal sealed class TabStrip : Control
{
    public sealed record Tab(string Key, string Text, bool Dropdown = false);

    private IReadOnlyList<Tab> _tabs = Array.Empty<Tab>();
    private string _selected = "";
    private int _scroll;
    private int _hover = -1;
    private Rectangle[] _rects = Array.Empty<Rectangle>();
    private int _contentWidth;
    private Font? _boldBase, _bold;

    public TabStrip()
    {
        SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint |
                 ControlStyles.ResizeRedraw, true);
        SetStyle(ControlStyles.Selectable, false);
        TabStop = false;
    }

    public Palette Palette { get; set; } = Theme.Light;

    /// <summary>A tab clicked: its key and where it is on screen (for a dropdown under it).</summary>
    public event Action<string, Rectangle>? TabClicked;

    public string Selected
    {
        get => _selected;
        set
        {
            if (_selected == value) return;
            _selected = value;
            Arrange();
            BringSelectedIntoView();
            Invalidate();
        }
    }

    /// <summary>The tabs' keys, in order.</summary>
    public IReadOnlyList<string> Keys => _tabs.Select(t => t.Key).ToList();

    public void SetTabs(IReadOnlyList<Tab> tabs)
    {
        if (tabs.SequenceEqual(_tabs)) return;
        _tabs = tabs;
        Arrange();
        BringSelectedIntoView();
        Invalidate();
    }

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);
    private int ArrowWidth => Px(22);
    private bool Overflowing => _contentWidth > Width;

    public override Size GetPreferredSize(Size proposedSize) => new(0, Px(36));

    private Font BoldFont()
    {
        if (_bold is null || !ReferenceEquals(_boldBase, Font))
        {
            _bold?.Dispose();
            _boldBase = Font;
            _bold = new Font(Font, FontStyle.Bold);
        }
        return _bold;
    }

    private static string Label(Tab t) => t.Dropdown ? t.Text + " ▾" : t.Text;

    /// <summary>Where each tab is (before scrolling), measured as it is drawn (bold, so selecting doesn't shift them).</summary>
    private void Arrange()
    {
        if (!IsHandleCreated) return;
        using var g = CreateGraphics();
        int x = 0, pad = Px(9); // all seven usual tabs fit the window's natural width
        _rects = new Rectangle[_tabs.Count];
        for (int i = 0; i < _tabs.Count; i++)
        {
            int w = TextRenderer.MeasureText(g, Label(_tabs[i]), BoldFont(), Size.Empty, TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding).Width + 2 * pad;
            _rects[i] = new Rectangle(x, 0, w, Height);
            x += w;
        }
        _contentWidth = x;
        _scroll = Math.Clamp(_scroll, 0, MaxScroll);
    }

    private int MaxScroll => Math.Max(0, _contentWidth - Width + (Overflowing ? 2 * ArrowWidth : 0));
    private int Origin => Overflowing ? ArrowWidth - _scroll : 0;

    private void BringSelectedIntoView()
    {
        int i = IndexOf(_selected);
        if (i < 0 || !Overflowing) return;
        int visible = Width - 2 * ArrowWidth;
        var r = _rects[i];
        if (r.Left < _scroll) _scroll = r.Left;
        else if (r.Right > _scroll + visible) _scroll = r.Right - visible;
        _scroll = Math.Clamp(_scroll, 0, MaxScroll);
    }

    private int IndexOf(string key)
    {
        for (int i = 0; i < _tabs.Count; i++) if (_tabs[i].Key == key) return i;
        return -1;
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        Arrange();
    }

    protected override void OnResize(EventArgs e)
    {
        base.OnResize(e);
        Arrange();
        BringSelectedIntoView();
    }

    protected override void OnFontChanged(EventArgs e)
    {
        base.OnFontChanged(e);
        Arrange();
    }

    private int HitTest(Point pt)
    {
        int o = Origin;
        for (int i = 0; i < _rects.Length; i++)
        {
            var r = _rects[i];
            r.Offset(o, 0);
            if (r.Contains(pt)) return i;
        }
        return -1;
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        base.OnMouseMove(e);
        int h = Overflowing && (e.X < ArrowWidth || e.X >= Width - ArrowWidth) ? -1 : HitTest(e.Location);
        if (h != _hover)
        {
            _hover = h;
            Invalidate();
        }
    }

    protected override void OnMouseLeave(EventArgs e)
    {
        base.OnMouseLeave(e);
        _hover = -1;
        Invalidate();
    }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        base.OnMouseDown(e);
        if (e.Button != MouseButtons.Left) return;
        if (Overflowing && e.X < ArrowWidth) { ScrollBy(-1); return; }
        if (Overflowing && e.X >= Width - ArrowWidth) { ScrollBy(1); return; }
        int i = HitTest(e.Location);
        if (i < 0) return;
        var r = _rects[i];
        r.Offset(Origin, 0);
        TabClicked?.Invoke(_tabs[i].Key, RectangleToScreen(r));
    }

    protected override void OnMouseWheel(MouseEventArgs e)
    {
        base.OnMouseWheel(e);
        if (!Overflowing) return;
        ScrollBy(e.Delta > 0 ? -1 : 1);
        if (e is HandledMouseEventArgs h) h.Handled = true;
    }

    /// <summary>Scrolls a tab's width at a time.</summary>
    private void ScrollBy(int direction)
    {
        _scroll = Math.Clamp(_scroll + direction * Px(90), 0, MaxScroll);
        Invalidate();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        var p = Palette;
        g.Clear(BackColor);
        if (_rects.Length != _tabs.Count) Arrange();
        using (var line = new SolidBrush(Theme.Blend(p.Border, BackColor, 0.6))) g.FillRectangle(line, 0, Height - Math.Max(1, Px(1)), Width, Math.Max(1, Px(1)));

        int origin = Origin;
        var clip = Overflowing ? new Rectangle(ArrowWidth, 0, Width - 2 * ArrowWidth, Height) : ClientRectangle;
        g.SetClip(clip);
        for (int i = 0; i < _tabs.Count; i++)
        {
            var r = _rects[i];
            r.Offset(origin, 0);
            bool selected = _tabs[i].Key == _selected;
            Color color = selected ? p.Text : i == _hover ? Theme.Blend(p.Text, p.Muted, 0.6) : p.Muted;
            TextRenderer.DrawText(g, Label(_tabs[i]), selected ? BoldFont() : Font, r, color,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine);
            if (selected)
            {
                int bar = Math.Max(2, Px(3)), inset = Px(10);
                using var accent = new SolidBrush(p.Accent);
                g.FillRectangle(accent, r.X + inset, r.Bottom - bar, r.Width - 2 * inset, bar);
            }
        }
        g.ResetClip();

        if (Overflowing)
        {
            // ‹ › over a fade of the background, so tabs slide under them.
            foreach (bool left in new[] { true, false })
            {
                var r = left ? new Rectangle(0, 0, ArrowWidth, Height) : new Rectangle(Width - ArrowWidth, 0, ArrowWidth, Height);
                using (var b = new SolidBrush(BackColor)) g.FillRectangle(b, r);
                bool can = left ? _scroll > 0 : _scroll < MaxScroll;
                TextRenderer.DrawText(g, left ? "‹" : "›", BoldFont(), r, can ? p.Text : Theme.Blend(p.Muted, BackColor, 0.5),
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPrefix);
            }
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _bold?.Dispose();
        base.Dispose(disposing);
    }
}

/// <summary>
/// Search's pills, as the phone shows them: a row of rounded toggles in the phone's order, the selected one filled with
/// the accent. When they don't fit they wrap onto more rows (<see cref="HeightFor"/>).
/// </summary>
internal sealed class PillBar : Control
{
    private IReadOnlyList<SearchPill> _pills = Array.Empty<SearchPill>();
    private string? _selected;
    private Rectangle[] _rects = Array.Empty<Rectangle>();
    private int _hover = -1;
    private int _laidOutWidth = -1;

    public PillBar()
    {
        SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint |
                 ControlStyles.ResizeRedraw, true);
        SetStyle(ControlStyles.Selectable, false);
        TabStop = false;
    }

    public Palette Palette { get; set; } = Theme.Light;

    /// <summary>A pill picked (its id).</summary>
    public event Action<string>? PillPicked;

    public IReadOnlyList<SearchPill> Pills => _pills;

    public string? Selected
    {
        get => _selected;
        set
        {
            if (_selected == value) return;
            _selected = value;
            Invalidate();
        }
    }

    public void SetPills(IReadOnlyList<SearchPill> pills)
    {
        if (pills.SequenceEqual(_pills)) return;
        _pills = pills;
        _laidOutWidth = -1;
        Invalidate();
    }

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);
    private int PillHeight => Px(28);
    private int Gap => Px(6);

    /// <summary>The pills placed for a width: rows that wrap. Returns the height they take (0 with no pills).</summary>
    public int HeightFor(int width)
    {
        if (_pills.Count == 0) return 0;
        Arrange(width);
        return _rects.Length == 0 ? 0 : _rects.Max(r => r.Bottom);
    }

    private void Arrange(int width)
    {
        if (width == _laidOutWidth && _rects.Length == _pills.Count) return;
        _laidOutWidth = width;
        _rects = new Rectangle[_pills.Count];
        int x = 0, y = 0, h = PillHeight, pad = Px(12);
        // Measured on this control's own surface (its DPI), as it draws.
        using var g = IsHandleCreated ? CreateGraphics() : null;
        for (int i = 0; i < _pills.Count; i++)
        {
            const TextFormatFlags flags = TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding;
            int w = (g is null ? TextRenderer.MeasureText(_pills[i].Label, Font, Size.Empty, flags)
                               : TextRenderer.MeasureText(g, _pills[i].Label, Font, Size.Empty, flags)).Width + 2 * pad;
            if (x > 0 && x + w > width) { x = 0; y += h + Gap; }
            _rects[i] = new Rectangle(x, y, w, h);
            x += w + Gap;
        }
    }

    protected override void OnResize(EventArgs e)
    {
        base.OnResize(e);
        _laidOutWidth = -1;
    }

    protected override void OnFontChanged(EventArgs e)
    {
        base.OnFontChanged(e);
        _laidOutWidth = -1;
    }

    private int HitTest(Point p)
    {
        for (int i = 0; i < _rects.Length; i++) if (_rects[i].Contains(p)) return i;
        return -1;
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        base.OnMouseMove(e);
        int h = HitTest(e.Location);
        if (h != _hover) { _hover = h; Invalidate(); }
        Cursor = h >= 0 ? Cursors.Hand : Cursors.Default;
    }

    protected override void OnMouseLeave(EventArgs e)
    {
        base.OnMouseLeave(e);
        _hover = -1;
        Invalidate();
    }

    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        int i = HitTest(e.Location);
        if (e.Button != MouseButtons.Left || i < 0) return;
        Selected = _pills[i].Id;
        PillPicked?.Invoke(_pills[i].Id);
    }

    /// <summary>Picks the next (+1) or previous (-1) pill, wrapping, as a click on it would (Ctrl+`, Ctrl+Shift+`).</summary>
    public void Step(int direction)
    {
        if (_pills.Count == 0 || !Visible) return;
        int i = -1;
        for (int k = 0; k < _pills.Count; k++) if (_pills[k].Id == Selected) { i = k; break; }
        int next = i < 0 ? 0 : ((i + direction) % _pills.Count + _pills.Count) % _pills.Count;
        Selected = _pills[next].Id;
        PillPicked?.Invoke(_pills[next].Id);
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        var p = Palette;
        g.Clear(BackColor);
        Arrange(Width);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        for (int i = 0; i < _pills.Count && i < _rects.Length; i++)
        {
            var r = _rects[i];
            bool on = _pills[i].Id == _selected;
            using var path = Rounded(new RectangleF(r.X + 0.5f, r.Y + 0.5f, r.Width - 1, r.Height - 1), r.Height / 2f);
            Color fill = on ? p.Accent : i == _hover ? (p.Dark ? p.ButtonHover : Theme.Blend(Color.Black, BackColor, 0.05)) : BackColor;
            using (var b = new SolidBrush(fill)) g.FillPath(b, path);
            if (!on)
                using (var pen = new Pen(Theme.Blend(p.Muted, BackColor, 0.55), Math.Max(1, Px(1)))) g.DrawPath(pen, path);
            TextRenderer.DrawText(g, _pills[i].Label, Font, r, on ? p.OnAccent : p.Text,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine);
        }
    }

    private static GraphicsPath Rounded(RectangleF r, float radius)
    {
        var path = new GraphicsPath();
        float d = Math.Min(radius * 2, Math.Min(r.Width, r.Height));
        path.AddArc(r.X, r.Y, d, d, 90, 180);
        path.AddArc(r.Right - d, r.Y, d, d, 270, 180);
        path.CloseFigure();
        return path;
    }
}

/// <summary>
/// One of the phone's lists (library songs, downloads, local files, a playlist, search results): owner-drawn rows
/// like the queue's (<see cref="SongRowPainter"/>), one per position, "…" until loaded. Double-click or Enter plays
/// from that song.
/// </summary>
internal sealed class SongList : ListBox
{
    private const int WmVScroll = 0x0115, WmMouseWheel = 0x020A;

    public SongList()
    {
        DrawMode = DrawMode.OwnerDrawFixed;
        IntegralHeight = false;
        BorderStyle = BorderStyle.None;
        // Several rows at once (Ctrl and Shift, Ctrl+A): the menu acts on all of them.
        SelectionMode = SelectionMode.MultiExtended;
        DoubleBuffered = true;
        ItemHeight = Math.Min(255, RowHeight);
    }

    /// <summary>Every row picked (each list's rows, loaded or not).</summary>
    public void SelectAll()
    {
        BeginUpdate();
        try { for (int i = 0; i < Items.Count; i++) SetSelected(i, true); }
        finally { EndUpdate(); }
    }

    /// <summary>The picked rows that are loaded songs (a page row, or one not loaded yet, can't be acted on).</summary>
    public List<int> SelectedSongRows() =>
        SelectedIndices.Cast<int>().Where(i => List?.ItemAt(i) is { IsPage: false }).OrderBy(i => i).ToList();

    /// <summary>The row the menu acts on: picked alone unless it's one of the rows already picked.</summary>
    private void PickForMenu(int row)
    {
        if (row < 0 || row >= Items.Count || GetSelected(row)) return;
        ClearSelected();
        SetSelected(row, true);
    }

    public ListSnapshot? List { get; private set; }
    public Palette Palette { get; set; } = Theme.Light;

    public event Action<int>? PlayRequested;
    public event Action? UserScrolled;

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);
    public int RowHeight => Px(30);
    public int VisibleRows => Math.Max(1, (ClientSize.Height + RowHeight - 1) / RowHeight);

    protected override void OnDpiChangedAfterParent(EventArgs e)
    {
        base.OnDpiChangedAfterParent(e);
        ItemHeight = Math.Min(255, RowHeight);
    }

    /// <summary>Shows a list (null: none). A different list starts at <paramref name="top"/>.</summary>
    public void Show(ListSnapshot? list, int top = 0)
    {
        var old = List;
        List = list;
        int count = list is { Known: true } ? list.Count : 0;
        bool otherList = old?.Id != list?.Id || old?.Filter != list?.Filter; // another filter: other songs, from the top
        if (Items.Count != count || otherList)
        {
            int keepTop = otherList ? top : TopIndex;
            BeginUpdate();
            try
            {
                Items.Clear();
                if (count > 0)
                {
                    Items.AddRange(Enumerable.Range(0, count).Select(i => (object)i).ToArray());
                    TopIndex = Math.Clamp(keepTop, 0, count - 1);
                }
            }
            finally
            {
                EndUpdate();
            }
        }
        else if (old?.Revision != list?.Revision)
        {
            Invalidate();
        }
    }

    protected override void WndProc(ref Message m)
    {
        base.WndProc(ref m);
        if (m.Msg is WmVScroll or WmMouseWheel) UserScrolled?.Invoke();
    }

    protected override bool IsInputKey(Keys keyData) => keyData == Keys.Enter || base.IsInputKey(keyData);

    protected override void OnKeyDown(KeyEventArgs e)
    {
        base.OnKeyDown(e);
        if (e.KeyCode == Keys.A && e.Control)
        {
            SelectAll();
            e.Handled = e.SuppressKeyPress = true;
        }
        else if (e.KeyCode == Keys.Enter && SelectedIndex >= 0)
        {
            PlayRequested?.Invoke(SelectedIndex);
            e.Handled = true;
        }
        else if (e.KeyCode is Keys.PageUp or Keys.PageDown or Keys.Home or Keys.End)
        {
            UserScrolled?.Invoke();
        }
    }

    // ---- The ⋯ on a hovered song row: its menu ----

    private int _hover = -1, _hotChip = -1, _chipDown = -1;

    /// <summary>The ⋯ of a row was clicked: the row, and where to open its menu (client coordinates).</summary>
    public event Action<int, Point>? MoreRequested;

    /// <summary>A loaded song (not a page): it has a song menu, so a ⋯.</summary>
    private bool HasChips(int row) => row >= 0 && row < Items.Count && List?.ItemAt(row) is { IsPage: false };

    private Rectangle[] ChipsOf(int row) => HasChips(row) ? RowChips.Layout(GetItemRectangle(row), 1, DeviceDpi) : Array.Empty<Rectangle>();

    private void InvalidateRow(int row)
    {
        if (row >= 0 && row < Items.Count) Invalidate(GetItemRectangle(row));
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        base.OnMouseMove(e);
        int row = IndexFromPoint(e.Location);
        if (row < 0 || row >= Items.Count || !GetItemRectangle(row).Contains(e.Location)) row = -1;
        int chip = RowChips.HitTest(ChipsOf(row), e.Location);
        if (row == _hover && chip == _hotChip) return;
        InvalidateRow(_hover);
        _hover = row;
        _hotChip = chip;
        InvalidateRow(_hover);
    }

    protected override void OnMouseLeave(EventArgs e)
    {
        base.OnMouseLeave(e);
        InvalidateRow(_hover);
        _hover = _hotChip = -1;
    }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        int i = IndexFromPoint(e.Location);
        _chipDown = e.Button == MouseButtons.Left && RowChips.HitTest(ChipsOf(i), e.Location) >= 0 ? i : -1;
        // The menu acts on this row, or on all the rows picked when it's one of them (the ⋯ too: no click selects).
        if (e.Button == MouseButtons.Right || _chipDown >= 0)
        {
            PickForMenu(i);
            return;
        }
        base.OnMouseDown(e);
    }

    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        int i = IndexFromPoint(e.Location);
        var chips = ChipsOf(i);
        if (e.Button == MouseButtons.Left && _chipDown >= 0 && i == _chipDown && RowChips.HitTest(chips, e.Location) == 0)
        {
            PickForMenu(i);
            MoreRequested?.Invoke(i, new Point(chips[0].Left, chips[0].Bottom));
        }
        _chipDown = -1;
    }

    protected override void OnMouseDoubleClick(MouseEventArgs e)
    {
        base.OnMouseDoubleClick(e);
        int i = IndexFromPoint(e.Location);
        if (RowChips.HitTest(ChipsOf(i), e.Location) >= 0) return; // a quick second click on the ⋯
        if (e.Button == MouseButtons.Left && i >= 0 && i < Items.Count) PlayRequested?.Invoke(i);
    }

    protected override void OnDrawItem(DrawItemEventArgs e)
    {
        if (e.Index < 0) return;
        var p = Palette;
        bool selected = (e.State & DrawItemState.Selected) != 0;
        Color back = selected ? (p.Dark ? p.ButtonHover : Theme.Blend(Color.Black, p.Surface, 0.06)) : p.Surface;
        using (var b = new SolidBrush(back)) e.Graphics.FillRectangle(b, e.Bounds);
        var item = List?.ItemAt(e.Index);
        if (item is { IsPage: true } page)
        {
            // A page (album, artist, playlist, show): its kind as a mark on the right, what the phone shows under it as
            // the subtitle, no duration; opened rather than played.
            SongRowPainter.DrawText(e.Graphics, e.Bounds, Font, Font, p, back, false, DeviceDpi,
                (page.Title, page.Artist, 0u), PageLabel(page.PageKind));
            return;
        }
        SongRowPainter.DrawText(e.Graphics, e.Bounds, Font, Font, p, back, false, DeviceDpi,
            item is { } it ? (it.Title, it.Artist, it.DurationMs) : null,
            item is { } f && (f.Flags & ListItemFlags.Explicit) != 0 ? "🅴" : null);
        if (e.Index == _hover && HasChips(e.Index))
            RowChips.Draw(e.Graphics, e.Bounds, ChipsOf(e.Index), new[] { Icons.More }, new[] { "…" }, _hotChip, p, back, DeviceDpi);
    }

    /// <summary>For tools/ScreenshotForm: the look of the mouse over a row (and over its ⋯ when <paramref name="chip"/>).</summary>
    internal void PreviewHover(int row, bool chip)
    {
        _hover = row;
        _hotChip = chip ? 0 : -1;
        Invalidate();
    }

    /// <summary>What a page row says it is.</summary>
    public static string PageLabel(PageKind kind) => kind switch
    {
        PageKind.Album => "Album  ›",
        PageKind.Artist => "Artist  ›",
        PageKind.Playlist => "Playlist  ›",
        PageKind.Podcast => "Podcast  ›",
        _ => "Open  ›",
    };
}

/// <summary>
/// A list's page: its title and length, a box to search inside the list (filtered by the phone, 300 ms after typing
/// stops; Esc clears it), then its <see cref="SongList"/>, loading rows as they come into view (20 more either side,
/// 150 ms after scrolling stops) and a menu: Play from here, Play next, Add to queue (a page row: Open only). Each
/// list keeps its own scroll position while the page shows another; its filter is cleared when the page shows
/// another list.
/// </summary>
internal sealed class ListPage : Panel
{
    private const int MarginRows = 20;

    private readonly Label _title = new() { AutoSize = true, UseMnemonic = false };
    private readonly Label _count = new() { AutoSize = true, UseMnemonic = false };
    private readonly Label _empty = new() { AutoSize = true, UseMnemonic = false };
    private readonly System.Windows.Forms.Timer _requestTimer = new() { Interval = 150 };
    private readonly System.Windows.Forms.Timer _filterTimer = new() { Interval = 300 };
    private readonly Dictionary<string, int> _tops = new();
    private readonly bool _header;
    private readonly bool _filterable;

    public ListPage(bool header = true, bool filterable = false)
    {
        _header = header;
        _filterable = filterable;
        DoubleBuffered = true;
        _count.WithRole(ThemeRole.Muted);
        _empty.WithRole(ThemeRole.Muted);
        Controls.Add(_title);
        Controls.Add(_count);
        Controls.Add(ShuffleButton);
        Controls.Add(LoadAllButton);
        Controls.Add(SelectAllButton);
        Controls.Add(FilterBox);
        // Shuffle the whole list, as its Shuffle button in Prismatica does (a list's page, not search results).
        ShuffleButton.Visible = header && filterable;
        ShuffleButton.Click += (_, _) =>
        {
            if (List.List is { } l) ShuffleRequested?.Invoke(l.Id);
        };
        // Load all: every row of the list from the phone (it sends them after audio, 25 at a time). Select all picks
        // every row, loading what isn't yet.
        LoadAllButton.Visible = SelectAllButton.Visible = header;
        LoadAllButton.Click += (_, _) => LoadAll();
        SelectAllButton.Click += (_, _) =>
        {
            LoadAll();
            List.SelectAll();
            List.Focus();
        };
        Controls.Add(List);
        Controls.Add(_empty);
        _empty.BringToFront();
        _title.Visible = _count.Visible = header;
        FilterBox.Visible = filterable;
        FilterBox.PlaceholderText = "Search in this list";
        FilterBox.TextChanged += (_, _) =>
        {
            // Typing: the phone filters once it pauses.
            _filterTimer.Stop();
            _filterTimer.Start();
        };
        FilterBox.KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.Escape)
            {
                FilterBox.Text = "";
                ApplyFilter();
                e.Handled = e.SuppressKeyPress = true;
            }
            else if (e.KeyCode == Keys.Enter)
            {
                ApplyFilter();
                e.Handled = e.SuppressKeyPress = true;
            }
            else if (e.KeyCode == Keys.Down && List.Items.Count > 0)
            {
                // Down into the results.
                if (List.SelectedIndex < 0) List.SelectedIndex = 0;
                List.Focus();
                e.Handled = e.SuppressKeyPress = true;
            }
        };
        _filterTimer.Tick += (_, _) => ApplyFilter();
        List.UserScrolled += ScheduleRequest;
        List.Resize += (_, _) => ScheduleRequest();
        List.PlayRequested += pos => Play(pos, PlayHow.PlayList);
        _requestTimer.Tick += (_, _) =>
        {
            _requestTimer.Stop();
            RequestVisible();
        };

        var open = new ToolStripMenuItem("Open", null, (_, _) => Play(List.SelectedIndex, PlayHow.PlayList));
        var play = new ToolStripMenuItem("Play from here", null, (_, _) => Play(List.SelectedIndex, PlayHow.PlayList));
        var separator = new ToolStripSeparator();
        // One song: COMMAND 12 as before; several: one SONG_ACTIONS for them all.
        var next = new ToolStripMenuItem("Play next", null, (_, _) =>
        {
            if (SongMenu!.Count > 1) SongMenu.Batch(SongAction.PlayNext, "");
            else Play(List.SelectedIndex, PlayHow.PlayNext);
        });
        var add = new ToolStripMenuItem("Add to queue", null, (_, _) =>
        {
            if (SongMenu!.Count > 1) SongMenu.Batch(SongAction.AddToQueue, "");
            else Play(List.SelectedIndex, PlayHow.AddToQueue);
        });
        Menu.Items.AddRange(new ToolStripItem[] { open, play, separator, next, add });
        Menu.Opening += (_, e) =>
        {
            if (List.SelectedIndex < 0) { e.Cancel = true; return; }
            int songs = List.SelectedSongRows().Count;
            var item = List.List?.ItemAt(List.SelectedIndex);
            bool page = item is { IsPage: true } && songs <= 1;
            // A page only opens: playing it next or queueing it isn't a thing.
            open.Visible = page;
            play.Visible = separator.Visible = next.Visible = add.Visible = !page;
            // Several songs: play from here is one song's; the rest say how many.
            play.Visible &= songs <= 1;
            next.Text = songs > 1 ? $"Play next ({songs} songs)" : "Play next";
            add.Text = songs > 1 ? $"Add to queue ({songs} songs)" : "Add to queue";
            play.Enabled = next.Enabled = add.Enabled = item is not null || songs > 0;
        };
        // Prismatica's song menu after those, for a loaded song (a page keeps its own menu).
        SongMenu = new SongMenu(Menu, () =>
            List.List is { } l && List.SelectedIndex >= 0 && l.ItemAt(List.SelectedIndex) is { IsPage: false } song
                ? new SongTarget(l.Id, List.SelectedIndex, song.Key)
                : null,
            many: () => List.List is { } l
                ? List.SelectedSongRows().Select(i => new SongTarget(l.Id, i, l.ItemAt(i)!.Value.Key)).ToList()
                : Array.Empty<SongTarget>());
        List.ContextMenuStrip = Menu;
        // The ⋯ on a hovered row: the same menu, under it.
        List.MoreRequested += (_, at) => Menu.Show(List, at);
    }

    /// <summary>The song items of the rows' menu (wired by the window).</summary>
    public SongMenu SongMenu { get; }

    public SongList List { get; } = new();
    public ContextMenuStrip Menu { get; } = new();

    /// <summary>Search inside the list (shown when the page is filterable).</summary>
    public TextBox FilterBox { get; } = new() { BorderStyle = BorderStyle.FixedSingle };

    /// <summary>Shuffle the whole list (in the header row, beside the title and count).</summary>
    public Button ShuffleButton { get; } = new RoundButton { Text = "Shuffle", AutoSize = true, Enabled = false, TabStop = false };

    /// <summary>Asks the phone for every row of the list not loaded yet.</summary>
    private void LoadAll()
    {
        if (List.List is { Known: true, Count: > 0 } l) RequestRange?.Invoke(l.Id, 0, l.Count - 1);
    }

    /// <summary>Load every row of the list (in the header row).</summary>
    public Button LoadAllButton { get; } = new RoundButton { Text = "Load all", AutoSize = true, Enabled = false, TabStop = false };

    /// <summary>Pick every row of the list (in the header row).</summary>
    public Button SelectAllButton { get; } = new RoundButton { Text = "Select all", AutoSize = true, Enabled = false, TabStop = false };

    /// <summary>Shuffle a whole list: its id.</summary>
    public event Action<string>? ShuffleRequested;

    /// <summary>A phone is connected (the Shuffle button works only then).</summary>
    public bool Connected { get; set; }

    /// <summary>Wants positions of a list from the phone (list id, first, last).</summary>
    public event Action<string, int, int>? RequestRange;

    /// <summary>Play from a list: list id, position, key, how.</summary>
    public event Action<string, int, string, PlayHow>? PlayFromList;

    /// <summary>Open a page row: list id, position, key.</summary>
    public event Action<string, int, string>? OpenPage;

    /// <summary>Show only a list's songs matching a filter ("" all): list id, filter.</summary>
    public event Action<string, string>? FilterChanged;

    public Font HeaderFont { set => _title.Font = value; }

    /// <summary>The text over an empty list ("Loading…", "No songs").</summary>
    public string EmptyText { set { _empty.Text = value; PerformLayout(); } }

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);
    private int HeaderHeight => _header ? Math.Max(_title.PreferredHeight, _count.PreferredHeight) + Px(6) : 0;

    private void Play(int pos, PlayHow how)
    {
        if (List.List is not { } l || l.ItemAt(pos) is not { } item) return;
        if (item.IsPage)
        {
            if (how == PlayHow.PlayList) OpenPage?.Invoke(l.Id, pos, item.Key); // double-click, Enter, Open
            return;
        }
        PlayFromList?.Invoke(l.Id, pos, item.Key, how);
    }

    /// <summary>The box's text to the phone as the list's filter (if it changed).</summary>
    private void ApplyFilter()
    {
        _filterTimer.Stop();
        if (List.List is not { } l) return;
        string filter = FilterBox.Text.Trim();
        if (filter == l.Filter) return;
        _tops.Remove(l.Id);
        FilterChanged?.Invoke(l.Id, filter);
    }

    /// <summary>Shows a list (its tab's title) or nothing.</summary>
    public void Show(ListSnapshot? list, string title)
    {
        if (List.List is { } old && old.Id != list?.Id)
        {
            _tops[old.Id] = List.TopIndex;
            // Leaving a list clears its filter: it shows whole when it comes back.
            if (_filterable)
            {
                _filterTimer.Stop();
                if (old.Filter.Length > 0)
                {
                    _tops.Remove(old.Id);
                    FilterChanged?.Invoke(old.Id, "");
                }
                FilterBox.Text = "";
                _filterTimer.Stop();
            }
        }
        bool other = List.List?.Id != list?.Id;
        bool otherFilter = List.List?.Filter != list?.Filter;
        List.Show(list, list is not null && _tops.TryGetValue(list.Id, out int top) ? top : 0);
        _title.Text = title;
        bool filtered = list is { Filter.Length: > 0 };
        _count.Text = list is { Known: true }
            ? filtered ? (list.Count == 1 ? "1 match" : $"{list.Count:N0} matches") : CountText(list)
            : "";
        bool empty = list is not { Known: true } || list.Count == 0;
        LoadAllButton.Enabled = list is { Known: true } && list.Items.Count < list.Count;
        SelectAllButton.Enabled = list is { Known: true, Count: > 0 };
        // Shuffle needs a phone and a list that isn't known to be empty (filtered to nothing still shuffles the whole list).
        ShuffleButton.Enabled = Connected && list is not null && !(list is { Known: true, Count: 0, Filter.Length: 0 });
        // A list of pages (Library's albums, artists, playlists; Made for you's mixes) has no songs of its own to shuffle.
        bool pages = list is not null && list.Items.Count > 0 && list.Items.Values.All(i => i.IsPage);
        bool shuffle = _header && _filterable && !pages;
        if (ShuffleButton.Visible != shuffle)
        {
            ShuffleButton.Visible = shuffle;
            PerformLayout();
        }
        _empty.Visible = empty;
        if (empty)
            _empty.Text = list is not { Known: true } ? (filtered ? "Searching…" : "Loading…")
                : filtered ? $"No songs match “{list.Filter}”." : "No songs";
        if (other || otherFilter || (list is not null && VisibleHasMissing(list))) ScheduleRequest();
        if (other || otherFilter) PerformLayout();
    }

    /// <summary>"12 songs", or for a list of pages (Library's albums, Home's mixes) what they are: "12 albums".</summary>
    private static string CountText(ListSnapshot list)
    {
        string one = "song", many = "songs";
        ListItem? first = list.Items.Count > 0 ? list.Items.MinBy(kv => kv.Key).Value : null;
        if (first is { IsPage: true } page && list.Items.Values.All(i => i.PageKind == page.PageKind))
            (one, many) = page.PageKind switch
            {
                PageKind.Album => ("album", "albums"),
                PageKind.Artist => ("artist", "artists"),
                PageKind.Playlist => ("playlist", "playlists"),
                PageKind.Podcast => ("show", "shows"),
                _ => ("item", "items"),
            };
        return list.Count == 1 ? $"1 {one}" : $"{list.Count:N0} {many}";
    }

    private bool VisibleHasMissing(ListSnapshot l)
    {
        if (!l.Known) return true;
        int top = List.TopIndex, last = Math.Min(l.Count - 1, top + List.VisibleRows);
        for (int i = top; i <= last; i++) if (!l.Items.ContainsKey(i)) return true;
        return false;
    }

    private void ScheduleRequest()
    {
        _requestTimer.Stop();
        _requestTimer.Start();
    }

    private void RequestVisible()
    {
        if (List.List is not { } l) return;
        int top = List.TopIndex;
        int last = top + List.VisibleRows + MarginRows;
        if (l.Known) last = Math.Min(l.Count - 1, last);
        if (last < 0) return;
        RequestRange?.Invoke(l.Id, Math.Max(0, top - MarginRows), last);
    }

    protected override void OnLayout(LayoutEventArgs levent)
    {
        int x = Px(14), w = Math.Max(1, Width - 2 * x), y = _header ? Px(10) : 0;
        if (_header)
        {
            var t = _title.PreferredSize;
            var c = _count.PreferredSize;
            // The Shuffle button at the row's right end; the title and count share what's left.
            var b = ShuffleButton.Visible ? ShuffleButton.GetPreferredSize(Size.Empty) : Size.Empty;
            var la = LoadAllButton.Visible ? LoadAllButton.GetPreferredSize(Size.Empty) : Size.Empty;
            var sa = SelectAllButton.Visible ? SelectAllButton.GetPreferredSize(Size.Empty) : Size.Empty;
            int buttons = (b.Width > 0 ? b.Width + Px(10) : 0) + (la.Width > 0 ? la.Width + Px(6) : 0) + (sa.Width > 0 ? sa.Width + Px(6) : 0);
            int textW = Math.Max(0, w - buttons);
            int lineH = Math.Max(Math.Max(Math.Max(t.Height, c.Height), b.Height), Math.Max(la.Height, sa.Height));
            int titleW = Math.Min(t.Width, Math.Max(0, textW - c.Width - Px(6)));
            int baseline = y + (lineH + Math.Max(t.Height, c.Height)) / 2;
            _title.SetBounds(x, baseline - t.Height, titleW, t.Height);
            _count.SetBounds(x + titleW + Px(6), baseline - c.Height, Math.Min(c.Width, Math.Max(0, textW - titleW - Px(6))), c.Height);
            // At the row's right end: Shuffle, then Select all and Load all before it.
            int right = x + w;
            if (b.Width > 0) { ShuffleButton.SetBounds(right - b.Width, y, b.Width, b.Height); right -= b.Width + Px(6); }
            if (sa.Width > 0) { SelectAllButton.SetBounds(right - sa.Width, y, sa.Width, sa.Height); right -= sa.Width + Px(6); }
            if (la.Width > 0) LoadAllButton.SetBounds(right - la.Width, y, la.Width, la.Height);
            y += lineH + Px(6);
        }
        if (_filterable)
        {
            int boxH = FilterBox.PreferredHeight;
            FilterBox.SetBounds(x, y, w, boxH);
            y += boxH + Px(6);
        }
        List.SetBounds(0, y, Width, Math.Max(0, Height - y - Px(6)));
        var e = _empty.PreferredSize;
        _empty.SetBounds(x, y + Px(6), e.Width, e.Height);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _requestTimer.Dispose();
            _filterTimer.Dispose();
            Menu.Dispose();
        }
        base.Dispose(disposing);
    }
}

/// <summary>
/// Search: a box (Enter searches, Esc clears and goes to the results), the phone's pills under it (the first one
/// picked to start with, and again whenever the search is cleared; picking one searches again with it), a line saying
/// where the search is ("Searching…", "No answer from the phone", how many found), and the results (the list "search")
/// below: songs, and for the pills that find them, pages that open.
/// </summary>
internal sealed class SearchPage : Panel
{
    private readonly Label _status = new() { AutoSize = true, UseMnemonic = false };
    private string _shownQuery = "";

    public SearchPage()
    {
        DoubleBuffered = true;
        _status.WithRole(ThemeRole.Muted);
        Box.PlaceholderText = "Search songs";
        Box.KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.Enter)
            {
                SearchRequested?.Invoke(Box.Text.Trim(), Pills.Selected);
                e.Handled = e.SuppressKeyPress = true;
            }
            else if (e.KeyCode == Keys.Escape)
            {
                if (Box.Text.Length > 0) SearchRequested?.Invoke("", null);
                Box.Text = "";
                ResetPill();
                Results.List.Focus();
                e.Handled = e.SuppressKeyPress = true;
            }
        };
        // A pill: the same query again with it (nothing typed yet: it waits for the query).
        Pills.PillPicked += pill =>
        {
            string query = Box.Text.Trim();
            if (query.Length > 0) SearchRequested?.Invoke(query, pill);
        };
        Controls.Add(Box);
        Controls.Add(Pills);
        Controls.Add(_status);
        Controls.Add(Results);
    }

    public TextBox Box { get; } = new() { BorderStyle = BorderStyle.FixedSingle };
    public PillBar Pills { get; } = new();
    public ListPage Results { get; } = new(header: false);

    /// <summary>The query to search ("" clears), and the pill picked (null: no pills, an older phone).</summary>
    public event Action<string, string?>? SearchRequested;

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);

    /// <summary>Back to the first pill, the one search starts on (as the phone opens Search on it).</summary>
    public void ResetPill() => Pills.Selected = Pills.Pills.Count > 0 ? Pills.Pills[0].Id : null;

    /// <summary>The phone's pills (from LISTS): the first is picked when there was none or the picked one went away.</summary>
    public void SetPills(IReadOnlyList<SearchPill> pills)
    {
        bool changed = !pills.SequenceEqual(Pills.Pills);
        Pills.SetPills(pills);
        if (Pills.Selected is null || !pills.Any(p => p.Id == Pills.Selected)) ResetPill();
        Pills.Visible = pills.Count > 0;
        if (changed) PerformLayout();
    }

    public void Show(SearchSnapshot? search, ListSnapshot? results)
    {
        var s = search ?? new SearchSnapshot("", SearchStatus.None);
        string status = s.Status switch
        {
            SearchStatus.None => "Type and press Enter to search the phone's songs.",
            SearchStatus.Searching => $"Searching for “{s.Query}”…",
            SearchStatus.NoAnswer => "No answer from the phone.",
            _ => results is { Known: true, Count: 0 } ? $"Nothing found for “{s.Query}”."
                : results is { Known: true } r ? $"{r.Count:N0} {(r.Count == 1 ? "result" : "results")} for “{s.Query}”" : $"Searching for “{s.Query}”…",
        };
        if (_status.Text != status)
        {
            _status.Text = status;
            PerformLayout();
        }
        // The box keeps what the user types; a search started elsewhere (none yet) would fill it.
        if (s.Query != _shownQuery && !Box.Focused && Box.Text.Length == 0) Box.Text = s.Query;
        _shownQuery = s.Query;
        Results.Show(s.Status == SearchStatus.Answered ? results : null, "Results");
        Results.EmptyText = s.Status == SearchStatus.Answered && results is { Known: true } ? "" : "";
        Results.List.Visible = s.Status == SearchStatus.Answered;
    }

    protected override void OnLayout(LayoutEventArgs levent)
    {
        int x = Px(14), w = Math.Max(1, Width - 2 * x), y = Px(10);
        int boxH = Box.PreferredHeight;
        Box.SetBounds(x, y, w, boxH);
        y += boxH + Px(8);
        int pillsH = Pills.Visible ? Pills.HeightFor(w) : 0;
        if (pillsH > 0)
        {
            Pills.SetBounds(x, y, w, pillsH);
            y += pillsH + Px(8);
        }
        var st = _status.PreferredSize;
        _status.SetBounds(x, y, Math.Min(st.Width, w), st.Height);
        y += st.Height + Px(4);
        Results.SetBounds(0, y, Width, Math.Max(0, Height - y));
    }
}

/// <summary>
/// Lyrics: plain ones as text; synced ones with the line being sung highlighted (larger, bold, the accent), lines sung
/// dimmed, the view gliding to keep the current line about a third of the way down (unless the user scrolled with
/// the wheel in the last 5 s); synced by word, karaoke: the words of the current line fill with the accent as they are
/// sung, background vocals smaller and in italics under it. Timing is the window's own clock (where the PC plays,
/// which only moves while it plays) plus the lyrics' offset. It redraws ~30 times a second only while shown and
/// playing. Clicking a synced line seeks there.
/// </summary>
internal sealed class LyricsView : Control, IDragScroller
{
    private const long UserScrollHoldMs = 5000;

    private LyricsMessage? _lyrics;
    private string _message = "";
    private long _basePositionMs;
    private bool _advancing;
    private readonly Stopwatch _since = Stopwatch.StartNew();
    private readonly Stopwatch _clock = Stopwatch.StartNew();
    private readonly System.Windows.Forms.Timer _frame = new() { Interval = 33 };
    private float _scroll;
    private bool _snapScroll = true;
    private long _userScrolledAtMs = long.MinValue / 2;
    private float _scale = 1f;
    private readonly List<Font> _fonts = new();
    private Font? _lineFont, _currentFont, _backgroundFont, _romFont, _romCurrentFont, _romBackgroundFont;
    private LyricsExtraMessage? _extra;
    private int _fontDpi;
    private float _fontScale;
    private LyricsLayout? _layout;
    private int _shownLine = -2;

    /// <summary>How far the lyrics may still scroll (they fit: 0).</summary>
    int IDragScroller.ScrollRoom => _layout is { } l ? Math.Max(0, (int)(l.Height - Height)) : 0;

    /// <summary>Middle-click scrolling: moves the lyrics and keeps the current line's glide off for a while.</summary>
    void IDragScroller.ScrollByPixels(int pixels)
    {
        if (_layout is not { } l) return;
        _scroll = Math.Clamp(_scroll + pixels, 0, Math.Max(0, l.Height - Height));
        _userScrolledAtMs = _clock.ElapsedMilliseconds;
        Invalidate();
    }

    public LyricsView()
    {
        SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint |
                 ControlStyles.ResizeRedraw, true);
        SetStyle(ControlStyles.Selectable, false);
        TabStop = false;
        _frame.Tick += (_, _) => Invalidate();
    }

    public Palette Palette { get; set; } = Theme.Light;

    /// <summary>Clicking a synced line: seek to this position (ms).</summary>
    public event Action<long>? SeekRequested;

    /// <summary>Grows with the now-playing card in a big window.</summary>
    public float SizeScale
    {
        set
        {
            float v = Math.Clamp(value, 1f, 2f);
            if (Math.Abs(v - _scale) < 0.02f) return;
            _scale = v;
            _layout = null;
            Invalidate();
        }
    }

    /// <summary>
    /// What to show: the lyrics (or null with a message: "Loading lyrics…", "No lyrics for this song", "Nothing
    /// playing"), and the clock: the position now and whether it moves.
    /// </summary>
    public void Show(LyricsMessage? lyrics, LyricsExtraMessage? extra, string message, long positionMs, bool advancing)
    {
        if (!ReferenceEquals(lyrics, _lyrics))
        {
            _lyrics = lyrics;
            _layout = null;
            _shownLine = -2;
            _scroll = 0;
            _snapScroll = true;
        }
        // Romanization and furigana (as the phone shows them): a new set lays the lines out again.
        if (!ReferenceEquals(extra, _extra))
        {
            _extra = lyrics is not null && extra?.SongId == lyrics.SongId ? extra : null;
            _layout = null;
        }
        _message = lyrics is null ? message : "";
        _basePositionMs = positionMs;
        _advancing = advancing;
        _since.Restart();
        UpdateTimer();
        Invalidate();
    }

    private bool Synced => _lyrics is { Kind: LyricsKind.SyncedByLine or LyricsKind.SyncedByWord, Lines.Count: > 0 };

    /// <summary>The frame timer runs only while shown, synced lyrics are up and the song plays.</summary>
    public void UpdateTimer()
    {
        bool run = Visible && Parent is not null && FindForm() is { Visible: true, WindowState: not FormWindowState.Minimized } && Synced && _advancing;
        if (run != _frame.Enabled) _frame.Enabled = run;
    }

    protected override void OnVisibleChanged(EventArgs e)
    {
        base.OnVisibleChanged(e);
        UpdateTimer();
    }

    /// <summary>The position now: the last one known, carried on while playing (at most 0.3 s, until the next refresh).</summary>
    private long PositionNow => _basePositionMs + (_advancing ? Math.Min(_since.ElapsedMilliseconds, 300) : 0);

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);

    private void EnsureFonts()
    {
        if (_lineFont is not null && _fontDpi == DeviceDpi && Math.Abs(_fontScale - _scale) < 0.001f) return;
        foreach (var f in _fonts) f.Dispose();
        _fonts.Clear();
        _readingFonts.Clear();
        string family = Font.FontFamily.Name;
        // Font points are drawn at the system DPI; follow the font WinForms gave this control at its DPI.
        float basePt = Font.SizeInPoints;
        Font Make(float pt, FontStyle style) { var f = new Font(family, pt, style); _fonts.Add(f); return f; }
        _lineFont = Make(basePt * 1.35f * _scale, FontStyle.Regular);
        _currentFont = Make(basePt * 1.6f * _scale, FontStyle.Bold);
        _backgroundFont = Make(basePt * 1.05f * _scale, FontStyle.Italic);
        // The romanization beside a line: about 0.6 of the line's size.
        _romFont = Make(basePt * 1.35f * 0.6f * _scale, FontStyle.Regular);
        _romCurrentFont = Make(basePt * 1.6f * 0.6f * _scale, FontStyle.Regular);
        _romBackgroundFont = Make(basePt * 1.05f * 0.6f * _scale, FontStyle.Italic);
        _fontDpi = DeviceDpi;
        _fontScale = _scale;
        _layout = null;
    }

    // ---- Layout: each line's words placed on wrapped rows, the current line in its larger font ----

    /// <summary>What a placed word is: the line's own, its backing vocals, its romanization or the romanization's backing vocals.</summary>
    private enum WordKind { Main, Background, Roman, RomanBackground, Translation }

    /// <summary>
    /// A word where it is drawn. <see cref="Index"/>: its index in its timed word list (-1: not timed by word).
    /// <see cref="PartEdges"/>: for a word timed in parts, where each part starts and ends across the drawn word (parts +
    /// 1 offsets from its left edge, measured with its font), for the fill by parts. <see cref="CharStart"/>: where the
    /// drawn (trimmed) word starts in the line's text (-1: not found), for placing furigana.
    /// </summary>
    private sealed record PlacedWord(int Index, string Text, RectangleF Box, WordKind Kind, float[]? PartEdges = null, int CharStart = -1);

    /// <summary>A furigana reading placed over its run: its text, its box (as wide as the text), its font, and the run's characters [Start, End).</summary>
    private sealed record PlacedReading(string Text, RectangleF Box, Font Font, int Start, int End);

    /// <summary>
    /// A line as drawn: its text and timed words (the romanized ones when romanization is shown instead), the romanized
    /// line shown beside it, and its furigana (none when romanization is shown instead).
    /// </summary>
    private sealed record LineModel(string Text, IReadOnlyList<LyricWord> Words, IReadOnlyList<LyricWord> Background,
        RomanizedLine? Beside, IReadOnlyList<FuriganaSpan> Furigana, bool WordSynced, string? Translation = null);

    /// <summary>
    /// A line's layout. <see cref="CharWord"/>/<see cref="CharInWord"/>: for each character of the line's text, the timed
    /// word it is in and where in that word's text (-1: none), so a reading can fill as its characters are sung.
    /// </summary>
    private sealed record LineLayout(float Top, float Height, List<PlacedWord> Words, List<PlacedReading> Readings, LineModel Model,
        int[] CharWord, int[] CharInWord);

    private sealed record LyricsLayout(int Width, int Current, List<LineLayout> Lines, float Height);

    private static string[] WordsOf(string text) => text.Split(' ', StringSplitOptions.RemoveEmptyEntries);

    /// <summary>
    /// The x offset of each part boundary in the drawn (trimmed) word: the width of the text before it, measured as
    /// the word is drawn. Null for a word without valid parts.
    /// </summary>
    private static float[]? MeasurePartEdges(Graphics g, LyricWord word, Font font, TextFormatFlags flags)
    {
        if (word.Parts is not { Count: > 0 } parts || !LyricWord.PartsFit(word.Text, parts)) return null;
        string text = word.Text;
        int lead = text.Length - text.TrimStart().Length;
        string shown = text.Trim();
        var edges = new float[parts.Count + 1];
        int index = 0;
        for (int i = 0; i <= parts.Count; i++)
        {
            int k = Math.Clamp(index - lead, 0, shown.Length);
            edges[i] = k == 0 ? 0 : TextRenderer.MeasureText(g, shown[..k], font, Size.Empty, flags).Width;
            if (i < parts.Count) index += parts[i].Length;
        }
        return edges;
    }

    /// <summary>What line <paramref name="i"/> shows, with the phone's romanization and furigana settings applied.</summary>
    private LineModel ModelOf(int i)
    {
        var lyrics = _lyrics!;
        var line = lyrics.Lines[i];
        var extra = _extra;
        var rom = extra?.RomanizedOf(i);
        bool byWord = lyrics.Kind == LyricsKind.SyncedByWord;
        // The translation (when the phone translates lyrics): beside the line, as the romanization is.
        string? translation = extra?.TranslationOf(i) is { Length: > 0 } t ? t : null;
        if (extra?.Mode == RomanizationMode.Instead && rom is not null)
            return new LineModel(rom.Text, rom.Words, rom.Background, null, Array.Empty<FuriganaSpan>(), byWord && rom.Words.Count > 0, translation);
        var beside = extra?.Mode == RomanizationMode.Beside ? rom : null;
        var furigana = extra is { Mode: not RomanizationMode.Instead } ? extra.FuriganaOf(i) : Array.Empty<FuriganaSpan>();
        return new LineModel(line.Text, line.Words, line.Background, beside, furigana, byWord && line.Words.Count > 0, translation);
    }

    private readonly Dictionary<int, Font> _readingFonts = new();

    /// <summary>A furigana font of about <paramref name="points"/> (cached in half points).</summary>
    private Font ReadingFont(float points)
    {
        int key = (int)Math.Round(points * 2);
        if (!_readingFonts.TryGetValue(key, out var f))
        {
            f = new Font(Font.FontFamily.Name, Math.Max(4f, key / 2f), FontStyle.Regular);
            _readingFonts[key] = f;
            _fonts.Add(f);
        }
        return f;
    }

    private LyricsLayout BuildLayout(Graphics g, int width, int current)
    {
        EnsureFonts();
        var lyrics = _lyrics!;
        var lines = new List<LineLayout>();
        float y = Px(16), padX = Px(18);
        float maxW = Math.Max(Px(40), width - 2 * padX);
        const TextFormatFlags measure = TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding | TextFormatFlags.SingleLine;
        for (int i = 0; i < lyrics.Lines.Count; i++)
        {
            var model = ModelOf(i);
            var line = lyrics.Lines[i];
            bool isCurrent = i == current && Synced;
            var font = isCurrent ? _currentFont! : _lineFont!;
            var romFont = isCurrent ? _romCurrentFont! : _romFont!;
            float space = TextRenderer.MeasureText(g, " ", font, Size.Empty, measure).Width * 0.6f + Px(2);
            var placed = new List<PlacedWord>();
            float top = y;

            // Words on rows that wrap at the width; each row may get room above it (for furigana).
            float PlaceRow(IReadOnlyList<string> texts, Func<int, int> index, Func<int, LyricWord?> word, Font f, WordKind kind,
                float startY, float roomAbove, float gap, Func<int, int>? charStart = null)
            {
                float rowH = f.GetHeight(g), x = 0, rowTop = startY + roomAbove;
                for (int w = 0; w < texts.Count; w++)
                {
                    float ww = TextRenderer.MeasureText(g, texts[w], f, Size.Empty, measure).Width;
                    if (x > 0 && x + ww > maxW) { x = 0; rowTop += rowH + roomAbove; }
                    var lw = word(w);
                    placed.Add(new PlacedWord(index(w), texts[w], new RectangleF(padX + x, rowTop, ww, rowH), kind,
                        lw is { } timed ? MeasurePartEdges(g, timed, f, measure) : null, charStart?.Invoke(w) ?? -1));
                    x += ww + gap;
                }
                return rowTop + rowH;
            }

            void PlaceRomanized(RomanizedLine rom)
            {
                bool timed = model.WordSynced && rom.Words.Count > 0 && lyrics.Kind == LyricsKind.SyncedByWord;
                var texts = rom.Words.Count > 0 ? rom.Words.Select(w => w.Text.Trim()).ToArray() : WordsOf(rom.Text);
                if (texts.Length == 0) return;
                float romSpace = TextRenderer.MeasureText(g, " ", romFont, Size.Empty, measure).Width * 0.6f + Px(1);
                y = PlaceRow(texts, w => timed ? w : -1, _ => null, romFont, WordKind.Roman, y, 0, romSpace);
                if (rom.Background.Count > 0)
                {
                    y += Px(1);
                    var bf = _romBackgroundFont!;
                    y = PlaceRow(rom.Background.Select(w => w.Text.Trim()).ToArray(), w => w, _ => null, bf, WordKind.RomanBackground, y, 0, romSpace * 0.8f);
                }
            }

            // The translation: its words in the romanization's size, not timed.
            void PlaceTranslation(string text)
            {
                var texts = WordsOf(text);
                if (texts.Length == 0) return;
                float trSpace = TextRenderer.MeasureText(g, " ", romFont, Size.Empty, measure).Width * 0.6f + Px(1);
                y = PlaceRow(texts, _ => -1, _ => null, romFont, WordKind.Translation, y, 0, trSpace);
            }

            // As the phone orders them. Over the line: the romanization, the translation, the line, its backing vocals.
            // Under it: the line, the romanization, the backing vocals, the translation.
            bool over = _extra?.Over == true;
            if (over && (model.Beside is not null || model.Translation is not null))
            {
                if (model.Beside is { } romOver) PlaceRomanized(romOver);
                if (model.Translation is { } trOver)
                {
                    if (model.Beside is not null) y += Px(1);
                    PlaceTranslation(trOver);
                }
                y += Px(model.Furigana.Count > 0 ? 4 : 1); // clear of the furigana under it
            }

            // The line itself: its timed words (or its text's), with room above each row for furigana.
            var mainTexts = model.WordSynced ? model.Words.Select(w => w.Text.Trim()).ToArray() : WordsOf(model.Text);
            if (mainTexts.Length == 0) mainTexts = new[] { line.Flags.HasFlag(LyricLineFlags.Gap) ? "♪" : " " };
            // Where each drawn word starts in the line's text (in order), for the furigana over it.
            var starts = new int[mainTexts.Length];
            int cursor = 0;
            for (int w = 0; w < mainTexts.Length; w++)
            {
                int at = mainTexts[w].Length == 0 ? -1 : model.Text.IndexOf(mainTexts[w], cursor, StringComparison.Ordinal);
                starts[w] = at;
                if (at >= 0) cursor = at + mainTexts[w].Length;
            }
            float readingPt = font.SizeInPoints * 0.45f;
            float roomAbove = model.Furigana.Count > 0 ? ReadingFont(readingPt).GetHeight(g) + Px(1) : 0;
            int firstMain = placed.Count;
            y = PlaceRow(mainTexts, w => model.WordSynced ? w : -1, w => model.WordSynced ? model.Words[w] : null, font, WordKind.Main,
                y, roomAbove, space, w => starts[w]);
            var mainWords = placed.GetRange(firstMain, placed.Count - firstMain);

            // Each character of the text: the timed word it's in (for a reading's fill).
            var charWord = new int[model.Text.Length];
            var charInWord = new int[model.Text.Length];
            Array.Fill(charWord, -1);
            if (model.WordSynced)
            {
                for (int w = 0; w < mainWords.Count; w++)
                {
                    var pw = mainWords[w];
                    if (pw.CharStart < 0 || pw.Index < 0) continue;
                    int lead = model.Words[pw.Index].Text.Length - model.Words[pw.Index].Text.TrimStart().Length;
                    for (int k = 0; k < pw.Text.Length && pw.CharStart + k < charWord.Length; k++)
                    {
                        charWord[pw.CharStart + k] = pw.Index;
                        charInWord[pw.CharStart + k] = lead + k;
                    }
                }
            }

            // Furigana: each reading over its run, on the row (or rows) the run lands on, shrunk to fit its width.
            var readings = new List<PlacedReading>();
            foreach (var span in model.Furigana)
            {
                if (span.End <= span.Start || span.End > model.Text.Length || span.Reading.Length == 0) continue;
                // The run's pieces in the drawn words, grouped by row.
                var pieces = new List<(float Row, float X0, float X1, int From, int To, Font F)>();
                foreach (var pw in mainWords)
                {
                    if (pw.CharStart < 0) continue;
                    int a = Math.Max(span.Start, pw.CharStart), b = Math.Min(span.End, pw.CharStart + pw.Text.Length);
                    if (a >= b) continue;
                    float Width(int k) => k <= 0 ? 0 : TextRenderer.MeasureText(g, pw.Text[..k], font, Size.Empty, measure).Width;
                    pieces.Add((pw.Box.Y, pw.Box.X + Width(a - pw.CharStart), pw.Box.X + Width(b - pw.CharStart), a, b, font));
                }
                if (pieces.Count == 0) continue;
                var rows = pieces.GroupBy(p => p.Row).ToList();
                int total = span.End - span.Start, given = 0;
                for (int r = 0; r < rows.Count; r++)
                {
                    var row = rows[r];
                    float x0 = row.Min(p => p.X0), x1 = row.Max(p => p.X1);
                    int from = row.Min(p => p.From), to = row.Max(p => p.To);
                    // A run split over rows: its reading split in proportion to the characters on each.
                    int take = r == rows.Count - 1 ? span.Reading.Length - given
                        : (int)Math.Round(span.Reading.Length * (double)(to - from) / total);
                    take = Math.Clamp(take, 0, span.Reading.Length - given);
                    if (take == 0) continue;
                    string text = span.Reading.Substring(given, take);
                    given += take;
                    var rf = ReadingFont(readingPt);
                    float tw = TextRenderer.MeasureText(g, text, rf, Size.Empty, measure).Width;
                    float fit = 0.92f * Math.Max(1, x1 - x0);
                    if (tw > fit)
                    {
                        rf = ReadingFont(Math.Max(readingPt * 0.55f, readingPt * fit / tw));
                        tw = TextRenderer.MeasureText(g, text, rf, Size.Empty, measure).Width;
                    }
                    float rh = rf.GetHeight(g);
                    float cx = (x0 + x1) / 2;
                    readings.Add(new PlacedReading(text, new RectangleF(cx - tw / 2, row.Key - rh - Px(1), tw, rh), rf, from, to));
                }
            }

            // The romanization under the line.
            if (model.Beside is { } under && !over)
            {
                y += Px(1);
                PlaceRomanized(under);
            }

            // Backing vocals under the line.
            if (model.Background.Count > 0)
            {
                y += Px(2);
                y = PlaceRow(model.Background.Select(w => w.Text.Trim()).ToArray(), w => w, w => model.Background[w], _backgroundFont!,
                    WordKind.Background, y, 0, space * 0.8f);
            }

            // The translation under it all.
            if (model.Translation is { } trUnder && !over)
            {
                y += Px(2);
                PlaceTranslation(trUnder);
            }

            lines.Add(new LineLayout(top, y - top, placed, readings, model, charWord, charInWord));
            y += Px(i == current ? 14 : 10);
        }
        return new LyricsLayout(width, current, lines, y + Px(16));
    }

    // ---- Drawing ----

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        var p = Palette;
        g.Clear(BackColor);
        if (_lyrics is null || _lyrics.Kind == LyricsKind.None || _lyrics.Lines.Count == 0)
        {
            string text = _lyrics is null ? _message : "No lyrics for this song";
            TextRenderer.DrawText(g, text, Font, new Rectangle(Px(18), Px(16), Math.Max(1, Width - Px(36)), Height), p.Muted,
                TextFormatFlags.NoPrefix | TextFormatFlags.WordBreak);
            return;
        }

        long position = PositionNow;
        var at = LyricsTiming.At(_lyrics, position);
        int current = Synced ? at.Line : -1;
        if (_layout is null || _layout.Width != Width || _layout.Current != current)
            _layout = BuildLayout(g, Width, current);
        var layout = _layout;

        // Glide to keep the current line about a third of the way down, unless the user is scrolling.
        float maxScroll = Math.Max(0, layout.Height - Height);
        if (Synced && current >= 0 && _clock.ElapsedMilliseconds - _userScrolledAtMs > UserScrollHoldMs)
        {
            float target = Math.Clamp(layout.Lines[current].Top - Height / 3f, 0, maxScroll);
            _scroll = _snapScroll || current != _shownLine && Math.Abs(target - _scroll) > Height ? target : _scroll + (target - _scroll) * 0.18f;
            _snapScroll = false;
        }
        _scroll = Math.Clamp(_scroll, 0, maxScroll);
        _shownLine = current;

        g.TextRenderingHint = System.Drawing.Text.TextRenderingHint.ClearTypeGridFit;
        const TextFormatFlags flags = TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding | TextFormatFlags.SingleLine;
        long t = position - _lyrics.OffsetMs;
        bool byWord = _lyrics.Kind == LyricsKind.SyncedByWord;
        for (int i = 0; i < layout.Lines.Count; i++)
        {
            var ll = layout.Lines[i];
            float top = ll.Top - _scroll;
            if (top > Height || top + ll.Height < 0) continue;
            bool isCurrent = i == current;
            bool sung = Synced && current >= 0 && (i < current || isCurrent && at.InGap);
            bool filling = isCurrent && !at.InGap && byWord; // karaoke on this line now
            var model = ll.Model;
            Color baseColor = !Synced ? p.Text : sung ? Theme.Blend(p.Muted, BackColor, 0.55) : isCurrent ? p.Text : p.Muted;
            if (isCurrent && !at.InGap && _lyrics.Kind == LyricsKind.SyncedByLine) baseColor = p.Accent;
            // The romanization: the secondary colour (dimmer once sung).
            Color romColor = sung ? Theme.Blend(p.Muted, BackColor, 0.5) : p.Muted;
            var font = isCurrent && Synced ? _currentFont! : _lineFont!;
            var romFont = isCurrent && Synced ? _romCurrentFont! : _romFont!;
            foreach (var w in ll.Words)
            {
                var box = w.Box;
                box.Offset(0, -_scroll);
                var r = Rectangle.Round(box);
                (Font f, Color c, IReadOnlyList<LyricWord>? timed, Color accent) = w.Kind switch
                {
                    WordKind.Background => (_backgroundFont!, Theme.Blend(baseColor, BackColor, 0.7), model.Background, Theme.Blend(p.Accent, BackColor, 0.75)),
                    WordKind.Roman => (romFont, romColor, model.Beside?.Words, p.Accent),
                    WordKind.RomanBackground => (_romBackgroundFont!, Theme.Blend(romColor, BackColor, 0.7), model.Beside?.Background, Theme.Blend(p.Accent, BackColor, 0.75)),
                    // The translation: smaller and muted, not filled.
                    WordKind.Translation => (romFont, Theme.Blend(romColor, BackColor, 0.85), null, p.Accent),
                    _ => (font, baseColor, model.Words, p.Accent),
                };
                TextRenderer.DrawText(g, w.Text, f, r, c, flags);
                // Karaoke: the sung part of each word of the current line, in the accent (the romanization by its own words).
                if (!filling || w.Index < 0 || timed is null || w.Index >= timed.Count) continue;
                if (w.PartEdges is { } edges)
                {
                    // Timed in parts (Japanese, Chinese): each part's own characters fill as that part is sung.
                    var progress = LyricsTiming.PartProgress(timed[w.Index], t);
                    for (int k = 0; k < progress.Count && k + 1 < edges.Length; k++)
                    {
                        float fr = progress[k].Fraction;
                        if (fr <= 0) continue;
                        float x0 = edges[k], x1 = edges[k + 1];
                        FillClipped(g, w.Text, f, r, accent, flags, new RectangleF(r.X + x0, r.Y, (x1 - x0) * fr, r.Height));
                    }
                    continue;
                }
                float fraction = LyricsTiming.WordFraction(timed[w.Index], t);
                if (fraction <= 0) continue;
                FillClipped(g, w.Text, f, r, accent, flags, new RectangleF(r.X, r.Y, r.Width * fraction, r.Height));
            }

            // Furigana over their runs: the line's colour, filling as the run's characters are sung.
            foreach (var reading in ll.Readings)
            {
                var box = reading.Box;
                box.Offset(0, -_scroll);
                var r = Rectangle.Round(box);
                r.Width += 1; // the measured width, rounded down, must not clip the last character
                TextRenderer.DrawText(g, reading.Text, reading.Font, r, Theme.Blend(baseColor, BackColor, 0.85), flags);
                if (!filling) continue;
                float sungChars = 0;
                for (int c = reading.Start; c < reading.End; c++)
                {
                    int word = ll.CharWord[c];
                    if (word >= 0 && word < model.Words.Count) sungChars += LyricsTiming.CharacterFill(model.Words[word], ll.CharInWord[c], t);
                }
                float fill = sungChars / Math.Max(1, reading.End - reading.Start);
                if (fill > 0) FillClipped(g, reading.Text, reading.Font, r, p.Accent, flags, new RectangleF(r.X, r.Y, r.Width * fill, r.Height));
            }
        }

        // A thin scroll mark at the right when the lyrics are longer than the view.
        if (maxScroll > 0)
        {
            float frac = Height / layout.Height;
            float h = Math.Max(Px(24), Height * frac), y = (Height - h) * (_scroll / maxScroll);
            using var mark = new SolidBrush(Theme.Blend(p.Muted, BackColor, 0.4));
            g.FillRectangle(mark, Width - Px(5), y, Px(3), h);
        }
    }

    /// <summary>The word drawn again in <paramref name="color"/>, only inside <paramref name="area"/> (the sung part).</summary>
    private static void FillClipped(Graphics g, string text, Font font, Rectangle at, Color color, TextFormatFlags flags, RectangleF area)
    {
        if (area.Width <= 0) return;
        var state = g.Save();
        g.SetClip(new Rectangle((int)Math.Floor(area.X), at.Y, (int)Math.Ceiling(area.Right) - (int)Math.Floor(area.X), at.Height));
        // TextRenderer ignores the Graphics clip unless told to keep it: without this the whole word would turn accent.
        TextRenderer.DrawText(g, text, font, at, color, flags | TextFormatFlags.PreserveGraphicsClipping);
        g.Restore(state);
    }

    protected override void OnMouseWheel(MouseEventArgs e)
    {
        base.OnMouseWheel(e);
        _scroll -= e.Delta / 120f * Px(60);
        _userScrolledAtMs = _clock.ElapsedMilliseconds;
        Invalidate();
        if (e is HandledMouseEventArgs h) h.Handled = true;
    }

    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        if (e.Button != MouseButtons.Left || !Synced || _layout is null) return;
        float y = e.Y + _scroll;
        for (int i = 0; i < _layout.Lines.Count; i++)
        {
            var ll = _layout.Lines[i];
            if (y >= ll.Top && y < ll.Top + ll.Height)
            {
                _userScrolledAtMs = long.MinValue / 2; // follow the song again from there
                SeekRequested?.Invoke(LyricsTiming.LineStartMs(_lyrics!, i));
                return;
            }
        }
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        base.OnMouseMove(e);
        Cursor = Synced ? Cursors.Hand : Cursors.Default;
    }

    protected override void OnResize(EventArgs e)
    {
        base.OnResize(e);
        _layout = null;
    }

    protected override void OnDpiChangedAfterParent(EventArgs e)
    {
        base.OnDpiChangedAfterParent(e);
        _layout = null;
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _frame.Dispose();
            foreach (var f in _fonts) f.Dispose();
        }
        base.Dispose(disposing);
    }
}

/// <summary>
/// The tabs under the card (beside it in a landscape window): Queue | Lyrics | Search | the phone's own lists (Songs,
/// Downloads, Local files, by their titles from LISTS) | Playlists ▾. Playlists can be many, so they share one tab whose
/// dropdown lists them all; once one is picked the tab shows its name. In the window's column it takes the height left
/// over (a few rows at least).
/// </summary>
internal sealed class LibrarySection : Panel, IColumnFill
{
    private const string QueueKey = "queue", LyricsKey = "lyrics", SearchKey = "search", PlaylistsKey = "playlists";
    private const string HomeKey = "home", LibraryKey = "library";
    private const string ListPrefix = "list:";
    private const int MinRows = 4, OpeningRows = 8;

    private readonly ContextMenuStrip _playlistMenu = new();
    // Home and Library: one tab each, their lists as pills (in LISTS order), each remembering the pill picked.
    private readonly PillTab _home = new(ListKind.HomeSection), _libraryPills = new(ListKind.LibraryPill);
    private string _selected = QueueKey;
    private string? _playlistId;
    private CatalogSnapshot? _catalog;
    private int _queueCount = -1;

    public LibrarySection(QueueSection queue)
    {
        DoubleBuffered = true;
        Queue = queue;
        Tabs.WithRole(ThemeRole.Surface);
        Controls.Add(Tabs);
        Controls.Add(Queue);
        Controls.Add(Lists);
        Controls.Add(Search);
        Controls.Add(Lyrics);
        Controls.Add(LyricsTop);
        Controls.Add(Notice);
        Controls.Add(ListPills);
        Tabs.TabClicked += OnTabClicked;
        ListPills.PillPicked += id =>
        {
            if (PillTabOf(_selected) is not { } tab) return;
            tab.Pick(id);
            ShowSelectedList();
            Lists.FilterBox.Focus();
            (Parent as ColumnPanel)?.ItemChanged();
        };
        Lists.Visible = Search.Visible = Lyrics.Visible = LyricsTop.Visible = ListPills.Visible = false;
    }

    /// <summary>Home's and Library's pills, over the list (the same look as search's).</summary>
    public PillBar ListPills { get; } = new();

    private PillTab? PillTabOf(string key) => key switch
    {
        HomeKey => _home,
        LibraryKey => _libraryPills,
        _ => null,
    };

    /// <summary>The list the selected tab shows (a list tab, the playlist picked, Home's or Library's pill), or null.</summary>
    private string? CurrentListId() =>
        _selected == PlaylistsKey ? _playlistId
        : PillTabOf(_selected) is { } tab ? tab.Current(_catalog)
        : _selected.StartsWith(ListPrefix) ? _selected[ListPrefix.Length..]
        : null;

    public TabStrip Tabs { get; } = new();
    public QueueSection Queue { get; }
    public ListPage Lists { get; } = new(filterable: true);
    public SearchPage Search { get; } = new();
    public LyricsView Lyrics { get; } = new();

    /// <summary>The phone's notices, briefly, at the bottom.</summary>
    public Toast Notice { get; } = new();

    /// <summary>Over the lyrics: their source, offset and Sing.</summary>
    public LyricsHeader LyricsTop { get; } = new();

    /// <summary>The menus to theme with the window.</summary>
    private bool _singWasOn;

    public IEnumerable<ToolStrip> Menus => new ToolStrip[] { Queue.Menu, Lists.Menu, Search.Results.Menu, _playlistMenu };

    /// <summary>The lyrics tab is the one showing (lyrics wanted from the phone).</summary>
    public bool LyricsShown => _selected == LyricsKey && Visible;

    /// <summary>The selected tab's key (for tools/ScreenshotForm and tests).</summary>
    public string SelectedTab => _selected;

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);
    private int TabsHeight => Tabs.GetPreferredSize(Size.Empty).Height;

    // IColumnFill: the queue's sizes under the tabs; the other pages as tall as the space allows.
    public int MinHeight(int width) => TabsHeight + Queue.MinHeight(width);

    /// <summary>As tall as the window leaves, whichever tab: the list reaches the bottom of the window.</summary>
    public int MaxHeight(int width) => int.MaxValue / 4;

    public int OpeningHeight(int width) => TabsHeight + Queue.OpeningHeight(width);

    private int ListRows() => _selected switch
    {
        LyricsKey => 18,
        SearchKey => 12,
        _ when CurrentList() is { Known: true } l => l.Count + 1,
        _ => OpeningRows,
    };

    private ListSnapshot? CurrentList() => CurrentListId() is { } id ? _catalog?.DataOf(id) : null;

    /// <summary>Picks a tab (by key: "home", "queue", "lyrics", "search", "library", "list:&lt;id&gt;", "playlists").</summary>
    public void Select(string key)
    {
        if (key == _selected) return;
        _selected = key;
        Tabs.Selected = key;
        Queue.Visible = key == QueueKey;
        Lyrics.Visible = LyricsTop.Visible = key == LyricsKey;
        Search.Visible = key == SearchKey;
        Lists.Visible = key.StartsWith(ListPrefix) || key == PlaylistsKey || PillTabOf(key) is not null;
        ListPills.Visible = PillTabOf(key) is not null;
        ShowSelectedList();
        // The box to type in, ready: search's, or the list's own search (as the phone opens them).
        if (key == SearchKey)
        {
            if (Search.Box.Text.Length == 0) Search.ResetPill(); // a fresh search starts on the first pill
            Search.Box.Focus();
        }
        else if (Lists.Visible)
        {
            Lists.FilterBox.Focus();
        }
        (Parent as ColumnPanel)?.ItemChanged();
        PerformLayout();
        TabChanged?.Invoke();
    }

    /// <summary>
    /// The next (+1) or previous (-1) tab, wrapping (Ctrl+Tab, Ctrl+Shift+Tab). Onto Playlists with none picked yet:
    /// the first playlist.
    /// </summary>
    public void SelectRelative(int direction)
    {
        var keys = Tabs.Keys.ToList();
        if (keys.Count == 0) return;
        int i = keys.IndexOf(_selected);
        int next = ((i < 0 ? 0 : i + direction) % keys.Count + keys.Count) % keys.Count;
        string key = keys[next];
        if (key == PlaylistsKey && (_playlistId is null || !Playlists().Any(p => p.Id == _playlistId)))
        {
            var first = Playlists().FirstOrDefault();
            if (first.Id is null) return;
            SelectPlaylist(first.Id);
            return;
        }
        Select(key);
    }

    /// <summary>
    /// The next (+1) or previous (-1) pill of the tab shown, wrapping (Ctrl+`, Ctrl+Shift+`): Search's, Home's, Library's;
    /// on Playlists, the next playlist. Other tabs have none.
    /// </summary>
    public void SelectPillRelative(int direction)
    {
        if (PillTabOf(_selected) is not null) ListPills.Step(direction);
        else if (_selected == SearchKey) Search.Pills.Step(direction);
        else if (_selected == PlaylistsKey)
        {
            var ids = Playlists().Select(p => p.Id).ToList();
            if (ids.Count == 0) return;
            int i = _playlistId is null ? -1 : ids.IndexOf(_playlistId);
            SelectPlaylist(ids[i < 0 ? 0 : ((i + direction) % ids.Count + ids.Count) % ids.Count]);
        }
    }

    /// <summary>The tab changed (the window refreshes lyrics wanted and the like at once).</summary>
    public event Action? TabChanged;

    /// <summary>For tools/ScreenshotForm: Home's or Library's tab ("home", "library") on a pill (null: the one it's on).</summary>
    internal void SelectPill(string tabKey, string? id)
    {
        if (PillTabOf(tabKey) is not { } tab) return;
        if (id is not null) tab.Pick(id);
        if (_selected == tabKey) ShowSelectedList();
        else Select(tabKey);
    }

    /// <summary>For tools/ScreenshotForm: picks a playlist as if from the dropdown.</summary>
    internal void SelectPlaylist(string id)
    {
        _playlistId = id;
        Select(PlaylistsKey);
        ShowSelectedList();
        UpdateTabs();
    }

    private void OnTabClicked(string key, Rectangle screen)
    {
        if (key != PlaylistsKey)
        {
            Select(key);
            return;
        }
        // Playlists: the dropdown under the tab, the one showing checked.
        _playlistMenu.Items.Clear();
        foreach (var pl in Playlists())
        {
            string count = pl.Count == ListEntry.UnknownCount ? "" : $"   ({pl.Count:N0})";
            var item = new ToolStripMenuItem(pl.Title.Replace("&", "&&") + count) { Checked = pl.Id == _playlistId && _selected == PlaylistsKey };
            string id = pl.Id;
            item.Click += (_, _) => SelectPlaylist(id);
            _playlistMenu.Items.Add(item);
        }
        if (_playlistMenu.Items.Count == 0) return;
        _playlistMenu.Show(new Point(screen.Left, screen.Bottom));
    }

    private IEnumerable<ListEntry> Playlists() =>
        _catalog?.Lists.Where(l => l.Kind == ListKind.Playlist) ?? Enumerable.Empty<ListEntry>();

    private void UpdateTabs()
    {
        // Home | Queue | Lyrics | Search | Library | the phone's lists | Playlists ▾. Home and Library only when the
        // phone sends their lists (an older one doesn't).
        var tabs = new List<TabStrip.Tab>();
        if (_home.PillsOf(_catalog).Count > 0) tabs.Add(new TabStrip.Tab(HomeKey, "Home"));
        tabs.Add(new TabStrip.Tab(QueueKey, "Queue"));
        tabs.Add(new TabStrip.Tab(LyricsKey, "Lyrics"));
        tabs.Add(new TabStrip.Tab(SearchKey, "Search"));
        if (_libraryPills.PillsOf(_catalog).Count > 0) tabs.Add(new TabStrip.Tab(LibraryKey, "Library"));
        if (_catalog is { } c)
        {
            // The phone's own lists in its order, and a page opened from search (one at a time).
            foreach (var l in c.Lists.Where(l => l.Kind is ListKind.LibrarySongs or ListKind.Downloads or ListKind.LocalFiles or ListKind.OpenedPage))
                tabs.Add(new TabStrip.Tab(ListPrefix + l.Id, string.IsNullOrWhiteSpace(l.Title) ? DefaultTitle(l.Kind) : l.Title));
            var playlists = Playlists().ToList();
            if (playlists.Count > 0)
            {
                string? name = playlists.FirstOrDefault(p => p.Id == _playlistId).Title;
                tabs.Add(new TabStrip.Tab(PlaylistsKey, name ?? "Playlists", Dropdown: true));
            }
        }
        Tabs.SetTabs(tabs);
        // A list that went away: back to the queue.
        if (!tabs.Any(t => t.Key == _selected)) Select(QueueKey);
        if (_selected == PlaylistsKey && _playlistId is not null && !Playlists().Any(p => p.Id == _playlistId)) Select(QueueKey);
    }

    private static string DefaultTitle(ListKind kind) => kind switch
    {
        ListKind.LibrarySongs => "Songs",
        ListKind.Downloads => "Downloads",
        ListKind.LocalFiles => "Local files",
        ListKind.OpenedPage => "Page",
        _ => "List",
    };

    private int _seenOpenSerial;

    private void ShowSelectedList()
    {
        if (!Lists.Visible) return;
        if (PillTabOf(_selected) is { } tab)
        {
            // The tab's pills, titled by the phone; the one showing picked.
            var pills = tab.PillsOf(_catalog).Select(l => new SearchPill(l.Id, string.IsNullOrWhiteSpace(l.Title) ? l.Id : l.Title)).ToList();
            bool changed = !pills.SequenceEqual(ListPills.Pills);
            ListPills.SetPills(pills);
            ListPills.Selected = tab.Current(_catalog);
            if (changed) PerformLayout();
        }
        string? id = CurrentListId();
        var entry = _catalog?.Lists.FirstOrDefault(l => l.Id == id);
        var data = id is null ? null : _catalog?.DataOf(id) ?? new ListSnapshot(id, false, 0, -1, System.Collections.Immutable.ImmutableDictionary<int, ListItem>.Empty, 0);
        Lists.Show(data, entry?.Title is { Length: > 0 } t ? t : DefaultTitle(entry?.Kind ?? ListKind.Playlist));
    }

    /// <summary>The latest state, with each status refresh.</summary>
    public void ShowState(BridgeSnapshot snap)
    {
        _catalog = snap.Connected ? snap.Lists : null;
        Lists.Connected = snap.Connected;
        UpdateTabs();
        if (_catalog is { } cat)
        {
            Search.SetPills(cat.Pills);
            // A page the user opened (OPEN) is announced: show it.
            if (cat.OpenSerial != _seenOpenSerial)
            {
                _seenOpenSerial = cat.OpenSerial;
                var opened = cat.Lists.FirstOrDefault(l => l.Kind == ListKind.OpenedPage);
                if (opened.Id is not null) Select(ListPrefix + opened.Id);
            }
        }
        else
        {
            Search.SetPills(Array.Empty<SearchPill>());
        }
        Queue.Show(snap.Connected ? snap.Queue : null);
        int queueCount = snap.Connected ? snap.Queue?.Count ?? 0 : 0;
        if (queueCount != _queueCount)
        {
            _queueCount = queueCount;
            (Parent as ColumnPanel)?.ItemChanged();
        }
        ShowSelectedList();
        Search.Show(_catalog?.Search, _catalog?.DataOf(ListCatalog.SearchListId));

        var np = snap.Connected ? snap.NowPlaying : null;
        var lyrics = snap.Connected ? snap.Lyrics : null;
        string songId = np?.Message.SongId ?? "";
        bool matches = lyrics is not null && (songId.Length == 0 || lyrics.SongId == songId);
        string message = np is null || np.Message.IsEmpty ? "Nothing playing" : "Loading lyrics…";
        Lyrics.Show(matches ? lyrics : null, matches ? snap.LyricsExtra : null, message, np?.PositionMs ?? 0, np?.Advancing == true);
        int headerBefore = LyricsTop.GetPreferredSize(new Size(Math.Max(1, Width), 0)).Height;
        LyricsTop.Show(np?.Message, snap.Connected ? snap.LyricsSources : null);
        LyricsTop.FallbackSource = matches ? lyrics!.Source : "";
        if (_selected == LyricsKey && LyricsTop.GetPreferredSize(new Size(Math.Max(1, Width), 0)).Height != headerBefore) PerformLayout();
        // Sing turned on (here or on the phone): the lyrics, as the phone opens them.
        bool singOn = np?.Message.SingOn == true;
        if (singOn && !_singWasOn) Select(LyricsKey);
        _singWasOn = singOn;
    }

    protected override void OnVisibleChanged(EventArgs e)
    {
        base.OnVisibleChanged(e);
        Lyrics.UpdateTimer();
    }

    protected override void OnLayout(LayoutEventArgs levent)
    {
        int th = TabsHeight;
        Tabs.SetBounds(0, 0, Width, th);
        var area = new Rectangle(0, th, Width, Math.Max(0, Height - th));
        foreach (Control page in new Control[] { Queue, Search }) page.Bounds = area;
        // The lyrics under their header (its groups wrap in a narrow tab).
        int headerH = _selected == LyricsKey ? LyricsTop.GetPreferredSize(new Size(Math.Max(1, Width), 0)).Height : 0;
        LyricsTop.SetBounds(0, th, Width, headerH);
        Lyrics.SetBounds(0, th + headerH, Width, Math.Max(0, Height - th - headerH));
        // A notice: centred near the bottom, over whatever shows.
        var ns = Notice.PreferredSizeFor(Width);
        Notice.SetBounds((Width - ns.Width) / 2, Math.Max(th, Height - ns.Height - Px(14)), ns.Width, ns.Height);
        // Home and Library: their pills over the list.
        int pillsH = PillTabOf(_selected) is not null ? ListPills.HeightFor(Math.Max(1, Width - 2 * Px(14))) : 0;
        if (pillsH > 0)
        {
            ListPills.SetBounds(Px(14), th + Px(10), Math.Max(1, Width - 2 * Px(14)), pillsH);
            int top = th + Px(10) + pillsH + Px(2);
            Lists.SetBounds(0, top, Width, Math.Max(0, Height - top));
        }
        else
        {
            Lists.Bounds = area;
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _playlistMenu.Dispose();
        base.Dispose(disposing);
    }
}
