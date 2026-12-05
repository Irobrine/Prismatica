using System.Diagnostics;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>
/// A song row's text, shared by the queue and the lists: "Title — Artist" on one line (title in
/// <paramref name="titleFont"/>, artist muted, an ellipsis where it doesn't fit) and the duration on the right; a row
/// not loaded yet shows "…". Played rows are dimmed.
/// </summary>
internal static class SongRowPainter
{
    private const TextFormatFlags Flags = TextFormatFlags.SingleLine | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPrefix |
                                          TextFormatFlags.EndEllipsis | TextFormatFlags.NoPadding;
    // Measured without the ellipsis: with it (and no width) the measure is the ellipsis itself.
    private const TextFormatFlags Measure = TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding;

    public static void DrawText(Graphics g, Rectangle r, Font font, Font titleFont, Palette p, Color back, bool played, int dpi,
        (string Title, string Artist, uint DurationMs)? song, string? badge = null)
    {
        int Px(float logical) => (int)Math.Round(logical * dpi / 96f);
        int left = r.X + Px(12), right = r.Right - Px(10);
        if (song is not { } it)
        {
            TextRenderer.DrawText(g, "…", font, new Rectangle(left, r.Y, Math.Max(0, right - left), r.Height), Theme.Blend(p.Muted, back, 0.7), Flags);
            return;
        }

        Color title = played ? Theme.Blend(p.Text, back, 0.5) : p.Text;
        Color muted = played ? Theme.Blend(p.Muted, back, 0.6) : p.Muted;

        if (it.DurationMs > 0)
        {
            string duration = MainForm.FormatTime(it.DurationMs);
            int w = TextRenderer.MeasureText(g, duration, font, Size.Empty, Measure).Width;
            TextRenderer.DrawText(g, duration, font, new Rectangle(right - w, r.Y, w, r.Height), muted, Flags | TextFormatFlags.Right);
            right -= w + Px(12);
        }
        if (!string.IsNullOrEmpty(badge))
        {
            // A small muted mark before the duration (e.g. "E" for explicit).
            int w = TextRenderer.MeasureText(g, badge, font, Size.Empty, Measure).Width;
            if (right - w > left + Px(60))
            {
                TextRenderer.DrawText(g, badge, font, new Rectangle(right - w, r.Y, w, r.Height), muted, Flags);
                right -= w + Px(10);
            }
        }
        if (right <= left) return;

        string text = string.IsNullOrWhiteSpace(it.Title) ? "(untitled)" : it.Title;
        int titleWidth = Math.Min(TextRenderer.MeasureText(g, text, titleFont, Size.Empty, Measure).Width, right - left);
        TextRenderer.DrawText(g, text, titleFont, new Rectangle(left, r.Y, titleWidth, r.Height), title, Flags);
        int x = left + titleWidth;
        if (!string.IsNullOrWhiteSpace(it.Artist) && right - x > Px(24))
            TextRenderer.DrawText(g, " — " + it.Artist, font, new Rectangle(x, r.Y, right - x, r.Height), muted, Flags);
    }
}

/// <summary>
/// The queue's rows: an owner-drawn list box with one fixed-height row per position, so thousands of songs cost no
/// controls (an item is just its position; what it shows comes from <see cref="Queue"/>). A row shows "Title — Artist"
/// on one line with an ellipsis and the duration on the right; played rows are dimmed, the current one has an accent bar,
/// a tint and a bold title, and a row not loaded yet shows "…". Double-click or Enter plays a row.
/// </summary>
internal sealed class QueueList : ListBox
{
    private const int WmVScroll = 0x0115, WmMouseWheel = 0x020A;
    private Font? _boldBase;
    private Font? _bold;

    public QueueList()
    {
        DrawMode = DrawMode.OwnerDrawFixed;
        IntegralHeight = false;
        BorderStyle = BorderStyle.None;
        SelectionMode = SelectionMode.One;
        DoubleBuffered = true;
        // Set here and on a DPI change only: changing it on a live list makes Windows rebuild it, losing the scroll.
        ItemHeight = Math.Min(255, RowHeight);
    }

    public QueueSnapshot? Queue { get; private set; }
    public Palette Palette { get; set; } = Theme.Light;

    // ---- Several rows picked together (Ctrl-click, Shift-click, Ctrl+A); a plain click picks one again ----

    private readonly SortedSet<int> _picked = new();
    private int _anchor = -1;

    /// <summary>The rows picked together, in order: empty while there's only the one selected.</summary>
    public IReadOnlyList<int> Picked => _picked.Count > 1 ? _picked.ToList() : Array.Empty<int>();

    /// <summary>The rows an action is for: those picked together, else the selected one.</summary>
    public IReadOnlyList<int> Targets => _picked.Count > 1 ? _picked.ToList() : SelectedIndex >= 0 ? new[] { SelectedIndex } : Array.Empty<int>();

    /// <summary>Picks every row of the queue.</summary>
    public void PickAll()
    {
        _picked.Clear();
        for (int i = 0; i < Items.Count; i++) _picked.Add(i);
        Invalidate();
    }

    public void ClearPicked()
    {
        if (_picked.Count == 0) return;
        _picked.Clear();
        Invalidate();
    }

    private void Pick(int row, bool ctrl, bool shift)
    {
        if (row < 0 || row >= Items.Count) return;
        if (_picked.Count == 0 && SelectedIndex >= 0) _picked.Add(SelectedIndex);
        if (shift && _anchor >= 0)
        {
            if (!ctrl) _picked.Clear();
            for (int i = Math.Min(_anchor, row); i <= Math.Max(_anchor, row); i++) _picked.Add(i);
        }
        else
        {
            if (!_picked.Remove(row)) _picked.Add(row);
            _anchor = row;
        }
        Invalidate();
    }

    /// <summary>A row to play (double-click, Enter): its position.</summary>
    public event Action<int>? PlayRequested;

    /// <summary>The user scrolled (scroll bar, wheel, page keys): auto-scrolling holds off for a while.</summary>
    public event Action? UserScrolled;

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);

    public int RowHeight => Px(30);

    /// <summary>Rows fully or partly visible.</summary>
    public int VisibleRows => Math.Max(1, (ClientSize.Height + RowHeight - 1) / RowHeight);

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        // The native items are added after this returns: try once they're there.
        if (_pendingBringIntoView >= 0) BeginInvoke(BringPendingIntoView);
    }

    protected override void OnDpiChangedAfterParent(EventArgs e)
    {
        base.OnDpiChangedAfterParent(e);
        int top = TopIndex;
        ItemHeight = Math.Min(255, RowHeight);
        if (Items.Count > 0) TopIndex = Math.Min(top, Items.Count - 1);
    }

    /// <summary>Shows a queue: its length (rows are positions), and a redraw when anything in it changed.</summary>
    public void Show(QueueSnapshot? queue)
    {
        var old = Queue;
        Queue = queue;
        int count = queue?.Count ?? 0;
        // Positions are another queue's after a change to the list itself: what was picked goes.
        if (old?.Version != queue?.Version) ClearPicked();
        if (Items.Count != count)
        {
            int top = TopIndex;
            int selected = SelectedIndex;
            BeginUpdate();
            try
            {
                Items.Clear();
                if (count > 0) Items.AddRange(Enumerable.Range(0, count).Select(i => (object)i).ToArray());
                if (count > 0)
                {
                    // SelectedIndex scrolls the list to the row it picks, so it comes before TopIndex (and only when
                    // it changed): the kept scroll position is what stays.
                    if (selected >= 0 && selected < count && old?.Version == queue!.Version && SelectedIndex != selected)
                        SelectedIndex = selected;
                    TopIndex = Math.Clamp(top, 0, count - 1);
                }
            }
            finally
            {
                EndUpdate();
            }
        }
        else if (old?.Revision != queue?.Revision)
        {
            Invalidate();
        }
    }

    /// <summary>Scrolls so <paramref name="position"/> is in view (a third of the way down), if it isn't already.</summary>
    public void BringIntoView(int position)
    {
        if (position < 0 || position >= Items.Count) return;
        _pendingBringIntoView = position;
        BringPendingIntoView();
    }

    /// <summary>
    /// Wanted in view and not done yet: until the list has its window, its items and its real height, setting
    /// TopIndex doesn't stick (it reads back 0), so the wish is kept and tried again (handle made, resized).
    /// </summary>
    private int _pendingBringIntoView = -1;

    private void BringPendingIntoView()
    {
        int position = _pendingBringIntoView;
        if (position < 0) return;
        if (position >= Items.Count) { _pendingBringIntoView = -1; return; }
        if (!IsHandleCreated || ClientSize.Height < RowHeight) return;
        int rows = Math.Max(1, ClientSize.Height / RowHeight);
        if (position >= TopIndex && position < TopIndex + rows)
        {
            _pendingBringIntoView = -1;
            return;
        }
        TopIndex = Math.Max(0, position - rows / 3);
        if (position >= TopIndex && position < TopIndex + rows)
        {
            _pendingBringIntoView = -1;
            _placed = position;
        }
    }

    /// <summary>Placed by the code (not the user) since the last scroll: re-placed when the list's height changes.</summary>
    private int _placed = -1;

    protected override void OnResize(EventArgs e)
    {
        base.OnResize(e);
        if (_placed >= 0 && _placed < Items.Count && IsHandleCreated && ClientSize.Height >= RowHeight)
        {
            int rows = Math.Max(1, ClientSize.Height / RowHeight);
            TopIndex = Math.Max(0, _placed - rows / 3);
        }
        BringPendingIntoView();
    }

    protected override void WndProc(ref Message m)
    {
        base.WndProc(ref m);
        if (m.Msg is WmVScroll or WmMouseWheel)
        {
            _placed = -1;
            UserScrolled?.Invoke();
        }
    }

    protected override bool IsInputKey(Keys keyData) => keyData == Keys.Enter || base.IsInputKey(keyData);

    /// <summary>Move the song at the first position into the second's place (a drag, Alt+Up/Down, the menu).</summary>
    public event Action<int, int>? MoveRequested;

    /// <summary>A row that can be moved, or be moved onto: a song still to come (after the current one), loaded.</summary>
    public bool IsMovable(int position) =>
        Queue is { } q && position > q.Highlighted && position < q.Count && q.Items.ContainsKey(position);

    protected override void OnKeyDown(KeyEventArgs e)
    {
        if (_dragFrom >= 0 && e.KeyCode == Keys.Escape)
        {
            EndDrag(commit: false);
            e.Handled = e.SuppressKeyPress = true;
            return;
        }
        // Alt+Up / Alt+Down: the selected song one place, among the songs to come.
        if (e.Alt && e.KeyCode is Keys.Up or Keys.Down && SelectedIndex >= 0)
        {
            int from = SelectedIndex, to = from + (e.KeyCode == Keys.Up ? -1 : 1);
            if (IsMovable(from) && IsMovable(to))
            {
                MoveRequested?.Invoke(from, to);
                SelectedIndex = to;
            }
            e.Handled = e.SuppressKeyPress = true;
            return;
        }
        if (e.KeyCode == Keys.A && e.Control)
        {
            PickAll();
            e.Handled = e.SuppressKeyPress = true;
            return;
        }
        if (e.KeyCode is Keys.Up or Keys.Down or Keys.PageUp or Keys.PageDown or Keys.Home or Keys.End && !e.Shift) ClearPicked();
        base.OnKeyDown(e);
        if (e.KeyCode == Keys.Enter && SelectedIndex >= 0)
        {
            PlayRequested?.Invoke(SelectedIndex);
            e.Handled = true;
        }
        else if (e.KeyCode == Keys.Delete && Targets.Count > 0)
        {
            // Delete: the selected songs out of the queue (those still to come).
            if (Targets.Count > 1) RemoveManyRequested?.Invoke(Targets.Where(IsRemovable).ToList());
            else if (IsRemovable(SelectedIndex)) RemoveRequested?.Invoke(SelectedIndex);
            e.Handled = true;
        }
        else if (e.KeyCode is Keys.PageUp or Keys.PageDown or Keys.Home or Keys.End)
        {
            _placed = -1;
            UserScrolled?.Invoke();
        }
    }

    protected override void OnMouseDoubleClick(MouseEventArgs e)
    {
        base.OnMouseDoubleClick(e);
        int i = IndexFromPoint(e.Location);
        if (RowChips.HitTest(ChipsOf(i), e.Location) >= 0) return; // a quick second click on a chip
        if (e.Button == MouseButtons.Left && i >= 0 && i < Items.Count) PlayRequested?.Invoke(i);
    }

    // ---- Dragging a song to another place among the songs to come ----

    private int _dragFrom = -1, _dragTo = -1;
    private int _pressed = -1;
    private Point _pressedAt;
    private readonly System.Windows.Forms.Timer _dragScroll = new() { Interval = 60 };

    /// <summary>A drag is under way (or shown, for the screenshot tool): from where, and where it would drop now.</summary>
    public (int From, int To)? Drag => _dragFrom >= 0 ? (_dragFrom, _dragTo) : null;

    /// <summary>For tools/ScreenshotForm: the look of dragging the row at <paramref name="from"/> over <paramref name="to"/>.</summary>
    internal void PreviewDrag(int from, int to)
    {
        _dragFrom = from;
        _dragTo = to;
        Invalidate();
    }

    // ---- The ⋯ and ✕ on a hovered row ----

    private int _hover = -1, _hotChip = -1, _chipDown = -1;

    /// <summary>The ⋯ of a row was clicked: the row, and where to open its menu.</summary>
    public event Action<int, Point>? MoreRequested;

    /// <summary>Remove the song at this position from the queue (✕, Delete).</summary>
    public event Action<int>? RemoveRequested;

    /// <summary>Remove the songs picked together from the queue (Delete): their positions.</summary>
    public event Action<IReadOnlyList<int>>? RemoveManyRequested;

    /// <summary>A song that can be removed: one still to come, loaded (never the one playing).</summary>
    public bool IsRemovable(int position) =>
        Queue is { } q && position > q.Highlighted && position < q.Count && q.Items.ContainsKey(position);

    /// <summary>The chips a row shows: ⋯ for a loaded song, and ✕ for one still to come.</summary>
    private int ChipCount(int row) =>
        row < 0 || row >= Items.Count || Queue?.ItemAt(row) is null || _dragFrom >= 0 ? 0 : IsRemovable(row) ? 2 : 1;

    private Rectangle[] ChipsOf(int row)
    {
        int n = ChipCount(row);
        return n == 0 ? Array.Empty<Rectangle>() : RowChips.Layout(GetItemRectangle(row), n, DeviceDpi);
    }

    private void InvalidateRow(int row)
    {
        if (row >= 0 && row < Items.Count) Invalidate(GetItemRectangle(row));
    }

    protected override void OnMouseLeave(EventArgs e)
    {
        base.OnMouseLeave(e);
        InvalidateRow(_hover);
        _hover = _hotChip = -1;
    }

    /// <summary>For tools/ScreenshotForm: the mouse over a row, and over one of its chips (0 ⋯, 1 ✕; -1 none).</summary>
    internal void PreviewHover(int row, int chip)
    {
        _hover = row;
        _hotChip = chip;
        Invalidate();
    }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        int i = IndexFromPoint(e.Location);
        bool row = i >= 0 && i < Items.Count;
        bool onChip = e.Button == MouseButtons.Left && RowChips.HitTest(ChipsOf(i), e.Location) >= 0;
        _chipDown = onChip ? i : -1;
        // The menu (a right-click, a ⋯) acts on this row, or on all those picked when it's one of them.
        if ((e.Button == MouseButtons.Right || onChip) && row)
        {
            if (!_picked.Contains(i)) { ClearPicked(); SelectedIndex = i; }
            if (e.Button == MouseButtons.Right) return;
        }
        // Ctrl and Shift pick rows together (and don't start a drag); a plain click picks one again.
        if (e.Button == MouseButtons.Left && !onChip && row && (ModifierKeys & (Keys.Control | Keys.Shift)) != 0)
        {
            Pick(i, (ModifierKeys & Keys.Control) != 0, (ModifierKeys & Keys.Shift) != 0);
            return;
        }
        if (e.Button == MouseButtons.Left && !onChip)
        {
            ClearPicked();
            if (row) _anchor = i;
        }
        base.OnMouseDown(e);
        _pressed = e.Button == MouseButtons.Left && !onChip && IsMovable(i) ? i : -1; // a chip isn't a drag handle
        _pressedAt = e.Location;
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        base.OnMouseMove(e);
        if (_dragFrom < 0 && (MouseButtons & MouseButtons.Left) == 0)
        {
            int row = IndexFromPoint(e.Location);
            if (row < 0 || row >= Items.Count || !GetItemRectangle(row).Contains(e.Location)) row = -1;
            int chip = RowChips.HitTest(ChipsOf(row), e.Location);
            if (row != _hover || chip != _hotChip)
            {
                InvalidateRow(_hover);
                _hover = row;
                _hotChip = chip;
                InvalidateRow(_hover);
            }
        }
        if (_dragFrom < 0)
        {
            if (_pressed < 0 || (MouseButtons & MouseButtons.Left) == 0) return;
            var slop = SystemInformation.DragSize;
            if (Math.Abs(e.X - _pressedAt.X) < slop.Width && Math.Abs(e.Y - _pressedAt.Y) < slop.Height) return;
            _dragFrom = _dragTo = _pressed;
            Capture = true;
            _dragScroll.Tick -= DragScrollTick;
            _dragScroll.Tick += DragScrollTick;
            _dragScroll.Start();
        }
        UpdateDragTarget(e.Y);
    }

    /// <summary>The drop target follows the row under the cursor, only among the songs to come (and loaded).</summary>
    private void UpdateDragTarget(int y)
    {
        if (_dragFrom < 0 || Queue is not { } q) return;
        int row = TopIndex + (int)Math.Floor((double)y / RowHeight);
        row = Math.Clamp(row, q.Highlighted + 1, q.Count - 1);
        if (row != _dragTo && (row == _dragFrom || IsMovable(row)))
        {
            _dragTo = row;
            Invalidate();
        }
    }

    /// <summary>Near the top or bottom edge while dragging: scroll a row at a time.</summary>
    private void DragScrollTick(object? sender, EventArgs e)
    {
        if (_dragFrom < 0) { _dragScroll.Stop(); return; }
        int y = PointToClient(Cursor.Position).Y, edge = Px(24);
        int step = y < edge ? -1 : y > ClientSize.Height - edge ? 1 : 0;
        if (step == 0) return;
        int top = Math.Clamp(TopIndex + step, 0, Math.Max(0, Items.Count - 1));
        if (top == TopIndex) return;
        TopIndex = top;
        UserScrolled?.Invoke();
        UpdateDragTarget(y);
    }

    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        _pressed = -1;
        if (_dragFrom >= 0 && e.Button == MouseButtons.Left)
        {
            EndDrag(commit: true);
            return;
        }
        int i = IndexFromPoint(e.Location);
        var chips = ChipsOf(i);
        int chip = RowChips.HitTest(chips, e.Location);
        if (e.Button == MouseButtons.Left && _chipDown >= 0 && i == _chipDown && chip >= 0)
        {
            if (!_picked.Contains(i)) SelectedIndex = i;
            if (chip == 0) MoreRequested?.Invoke(i, new Point(chips[0].Left, chips[0].Bottom));
            else RemoveRequested?.Invoke(i);
        }
        _chipDown = -1;
    }

    protected override void OnMouseCaptureChanged(EventArgs e)
    {
        base.OnMouseCaptureChanged(e);
        // Capture taken away mid-drag (Alt+Tab, a dialog): nothing was dropped.
        if (_dragFrom >= 0 && !Capture && (MouseButtons & MouseButtons.Left) != 0) EndDrag(commit: false);
    }

    private void EndDrag(bool commit)
    {
        int from = _dragFrom, to = _dragTo;
        _dragFrom = _dragTo = -1;
        _dragScroll.Stop();
        Capture = false;
        Invalidate();
        if (commit && from >= 0 && to >= 0 && to != from) // dropped on itself: nothing to do
        {
            MoveRequested?.Invoke(from, to);
            SelectedIndex = to;
        }
    }

    /// <summary>While dragging, the row drawn at <paramref name="row"/>: the others make room for the dragged one.</summary>
    private int SourceOf(int row)
    {
        int from = _dragFrom, to = _dragTo;
        if (from < 0 || from == to) return row;
        if (row == to) return from;
        if (from < to) return row >= from && row < to ? row + 1 : row;
        return row > to && row <= from ? row - 1 : row;
    }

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

    protected override void OnDrawItem(DrawItemEventArgs e)
    {
        if (e.Index < 0) return;
        var p = Palette;
        var q = Queue;
        var g = e.Graphics;
        var r = e.Bounds;
        bool dragging = _dragFrom >= 0;
        bool lifted = dragging && e.Index == _dragTo;
        int source = SourceOf(e.Index);
        bool current = q is not null && e.Index == q.Highlighted;
        bool played = q is not null && q.Highlighted >= 0 && e.Index < q.Highlighted;
        // While dragging, the list's own selection follows the mouse: not shown, the lifted row is.
        bool selected = !dragging && ((e.State & DrawItemState.Selected) != 0 || _picked.Contains(e.Index));

        Color back = current ? p.AccentTint : selected ? (p.Dark ? p.ButtonHover : Theme.Blend(Color.Black, p.Surface, 0.06)) : p.Surface;
        if (lifted)
        {
            // The dragged song, lifted where it would drop: a soft shadow, a raised face and an accent outline.
            back = p.Dark ? Theme.Blend(Color.White, p.Surface, 0.08) : Color.White;
            using (var under = new SolidBrush(p.Surface)) g.FillRectangle(under, r);
            using (var shadow = new SolidBrush(Theme.Blend(Color.Black, p.Surface, p.Dark ? 0.45 : 0.12)))
                g.FillRectangle(shadow, r.X + Px(4), r.Y + Px(3), r.Width - Px(6), r.Height - Px(3));
            var face = new Rectangle(r.X + Px(2), r.Y + Px(1), r.Width - Px(6), r.Height - Px(4));
            using (var b = new SolidBrush(back)) g.FillRectangle(b, face);
            using (var outline = new Pen(p.Accent, Math.Max(1, Px(1.5f))))
                g.DrawRectangle(outline, face.X, face.Y, face.Width - 1, face.Height - 1);
        }
        else
        {
            using (var b = new SolidBrush(back)) g.FillRectangle(b, r);
        }
        if (current)
            using (var bar = new SolidBrush(p.Accent)) g.FillRectangle(bar, r.X, r.Y + Px(4), Px(3), r.Height - Px(8));

        var item = q?.ItemAt(source);
        SongRowPainter.DrawText(g, r, Font, current ? BoldFont() : Font, p, back, played, DeviceDpi,
            item is { } it ? (it.Title, it.Artist, it.DurationMs) : null);
        if (e.Index == _hover && !dragging && ChipCount(e.Index) is int n and > 0)
        {
            var chips = ChipsOf(e.Index);
            RowChips.Draw(g, r, chips, n == 2 ? new[] { Icons.More, Icons.Remove } : new[] { Icons.More },
                n == 2 ? new[] { "…", "✕" } : new[] { "…" }, _hotChip, p, back, DeviceDpi);
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _bold?.Dispose();
            _dragScroll.Dispose();
        }
        base.Dispose(disposing);
    }
}

/// <summary>
/// "Queue" and how many songs, over the list. In the window's column it takes the height left over (at least a few
/// rows, at most the whole queue). It asks the phone for rows scrolled into view (plus 20 either side, 150 ms after
/// scrolling stops; the server leaves out what's loaded or already asked for) and keeps the current song in view when
/// it changes, unless the user scrolled in the last 5 s.
/// </summary>
internal sealed class QueueSection : Panel, IColumnFill
{
    private const int MarginRows = 20;
    private const long UserScrollHoldMs = 5000;
    private const int MinRows = 4;
    private const int OpeningRows = 8;

    private readonly Label _header = new() { AutoSize = true, Text = "Queue", UseMnemonic = false };
    private readonly Label _count = new() { AutoSize = true, UseMnemonic = false };
    private readonly Label _empty = new() { AutoSize = true, Text = "Nothing queued", UseMnemonic = false };
    private readonly System.Windows.Forms.Timer _requestTimer = new() { Interval = 150 };
    private readonly Stopwatch _sw = Stopwatch.StartNew();
    private long _userScrolledAtMs = long.MinValue / 2;
    private int _shownCurrent = -2;
    private uint? _shownVersion;
    private int _shownCount = -1;

    public QueueSection()
    {
        DoubleBuffered = true;
        List.WithRole(ThemeRole.Surface);
        _count.WithRole(ThemeRole.Muted);
        _empty.WithRole(ThemeRole.Muted);
        Controls.Add(_header);
        Controls.Add(_count);
        Controls.Add(List);
        Controls.Add(_empty);
        _empty.BringToFront();
        List.UserScrolled += () =>
        {
            _userScrolledAtMs = _sw.ElapsedMilliseconds;
            ScheduleRequest();
        };
        List.Resize += (_, _) => ScheduleRequest();
        List.PlayRequested += Play;
        List.MoveRequested += (from, to) => MoveQueued?.Invoke(from, to);
        _requestTimer.Tick += (_, _) =>
        {
            _requestTimer.Stop();
            RequestVisible();
        };

        // A row's menu: play it, move it to play next, or to the end, remove it; then the song menu.
        _menuPlay = new ToolStripMenuItem("Play", null, (_, _) => Play(List.SelectedIndex));
        _menuNext = new ToolStripMenuItem("Move to next", null, (_, _) => MoveSelected(toNext: true));
        _menuEnd = new ToolStripMenuItem("Move to end", null, (_, _) => MoveSelected(toNext: false));
        _menuRemove = new ToolStripMenuItem("Remove from queue", null, (_, _) =>
        {
            if (List.Targets.Count > 1) RemoveRows(List.Targets);
            else Remove(List.SelectedIndex);
        }) { ShortcutKeyDisplayString = "Del" };
        Menu.Items.AddRange(new ToolStripItem[] { _menuPlay, new ToolStripSeparator(), _menuNext, _menuEnd, _menuRemove });
        Menu.Opening += (_, e) =>
        {
            int row = List.SelectedIndex;
            var q = List.Queue;
            if (q is null || row < 0 || row >= q.Count) { e.Cancel = true; return; }
            // Several songs: removing them together, and the song menu's group actions; moving and playing are one's.
            int many = List.Targets.Count;
            _menuPlay.Visible = _menuNext.Visible = _menuEnd.Visible = many <= 1;
            int removable = List.Targets.Count(List.IsRemovable);
            _menuRemove.Text = many > 1 ? $"Remove from queue ({removable} songs)" : "Remove from queue";
            if (many > 1) { _menuRemove.Enabled = removable > 0; return; }
            _menuPlay.Enabled = q.ItemAt(row) is not null;
            _menuNext.Enabled = NextTarget(row) >= 0;
            _menuEnd.Enabled = EndTarget(row) >= 0;
            _menuRemove.Enabled = List.IsRemovable(row);
        };
        // A queued song's actions name it by its queue index and uid.
        SongMenu = new SongMenu(Menu, () =>
            List.Queue?.ItemAt(List.SelectedIndex) is { } item
                ? new SongTarget(SongActionMessage.QueueListId, (int)item.QueueIndex, item.Uid)
                : null,
            many: () => List.Targets.Select(r => List.Queue?.ItemAt(r)).Where(i => i is not null)
                .Select(i => new SongTarget(SongActionMessage.QueueListId, (int)i!.Value.QueueIndex, i.Value.Uid)).ToList());
        List.ContextMenuStrip = Menu;
        List.MoreRequested += (_, at) => Menu.Show(List, at);
        List.RemoveRequested += Remove;
        List.RemoveManyRequested += RemoveRows;

        // Select all: every song of the queue, loading those not loaded yet.
        _selectAll.Click += (_, _) =>
        {
            if (List.Queue is { Count: > 0 } q) RequestRange?.Invoke(0, q.Count - 1);
            List.PickAll();
            List.Focus();
        };
        Controls.Add(_selectAll);

        // Clear: the songs after the one playing (as Up next's Clear).
        _clear.Click += (_, _) => ClearRequested?.Invoke();
        Controls.Add(_clear);
    }

    private readonly ToolStripMenuItem _menuRemove;
    private readonly Button _clear = new RoundButton { Text = "Clear", AutoSize = true, TabStop = false, Enabled = false };

    /// <summary>The song items of the rows' menu (wired by the window).</summary>
    public SongMenu SongMenu { get; }

    /// <summary>Remove a queued song: its queue index and uid (one still to come).</summary>
    public event Action<uint, string>? RemoveQueued;

    /// <summary>Clear the queue after the song playing.</summary>
    public event Action? ClearRequested;

    /// <summary>Several songs out of the queue at once (those still to come and loaded).</summary>
    private void RemoveRows(IReadOnlyList<int> rows)
    {
        var refs = rows.Where(List.IsRemovable).Select(r => List.Queue?.ItemAt(r)).Where(i => i is not null)
            .Select(i => new SongRef(i!.Value.QueueIndex, i.Value.Uid)).ToList();
        if (refs.Count > 0) RemoveManyQueued?.Invoke(refs);
        List.ClearPicked();
    }

    /// <summary>Remove several queued songs at once: their queue indexes and uids.</summary>
    public event Action<IReadOnlyList<SongRef>>? RemoveManyQueued;

    private readonly Button _selectAll = new RoundButton { Text = "Select all", AutoSize = true, TabStop = false, Enabled = false };

    private void Remove(int row)
    {
        if (List.IsRemovable(row) && List.Queue?.ItemAt(row) is { } item) RemoveQueued?.Invoke(item.QueueIndex, item.Uid);
    }

    public QueueList List { get; } = new();

    /// <summary>The rows' context menu (themed by the form).</summary>
    public ContextMenuStrip Menu { get; } = new();

    private readonly ToolStripMenuItem _menuPlay, _menuNext, _menuEnd;

    private void Play(int pos)
    {
        if (List.Queue?.ItemAt(pos) is { } item) PlayQueued?.Invoke(item.QueueIndex, item.Uid, pos);
    }

    /// <summary>"Move to next": the place right after the current song, unless the row is already there.</summary>
    private int NextTarget(int row)
    {
        if (List.Queue is not { } q) return -1;
        int target = q.Highlighted + 1;
        return row != target && List.IsMovable(row) && List.IsMovable(target) ? target : -1;
    }

    /// <summary>"Move to end": the queue's last place, only when its last song is loaded (its uid is needed).</summary>
    private int EndTarget(int row)
    {
        if (List.Queue is not { } q) return -1;
        int target = q.Count - 1;
        return row != target && List.IsMovable(row) && List.IsMovable(target) ? target : -1;
    }

    private void MoveSelected(bool toNext)
    {
        int row = List.SelectedIndex;
        int target = toNext ? NextTarget(row) : EndTarget(row);
        if (target < 0) return;
        MoveQueued?.Invoke(row, target);
        List.SelectedIndex = target;
    }

    /// <summary>Move the song at the first position into the second's place.</summary>
    public event Action<int, int>? MoveQueued;

    /// <summary>Wants these positions from the phone (first, last).</summary>
    public event Action<int, int>? RequestRange;

    /// <summary>Plays a song: its queue index and uid.</summary>
    public event Action<uint, string, int>? PlayQueued;

    /// <summary>The header's font (bold, set by the form).</summary>
    public Font HeaderFont { set => _header.Font = value; }

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);
    private int PadX => Px(14);
    private int PadTop => Px(10);
    private int PadBottom => Px(6);
    private int HeaderHeight => Math.Max(_header.PreferredHeight, _count.PreferredHeight) + Px(6);
    private int Chrome => PadTop + HeaderHeight + PadBottom;

    public int MinHeight(int width) => Chrome + MinRows * List.RowHeight;

    /// <summary>
    /// As tall as the window leaves: in a tall window the queue reaches the bottom (the rows' own area ending above
    /// it doesn't leave a band of empty window under the list), and its list scrolls when there are more songs than fit.
    /// </summary>
    public int MaxHeight(int width) => int.MaxValue / 4;

    public int OpeningHeight(int width) => Chrome + OpeningRows * List.RowHeight;

    /// <summary>The latest queue (null: none), called with each status refresh.</summary>
    public void Show(QueueSnapshot? queue)
    {
        List.Show(queue);
        int count = queue?.Count ?? 0;
        _count.Text = queue is null ? "" : count == 1 ? "1 song" : $"{count:N0} songs";
        _empty.Visible = count == 0;
        // Clear needs songs after the one playing.
        _clear.Enabled = queue is not null && queue.Highlighted + 1 < count;
        _selectAll.Enabled = count > 0;
        if (count != _shownCount)
        {
            _shownCount = count;
            (Parent as ColumnPanel)?.ItemChanged(); // its maximum height follows the length
            PerformLayout();
        }

        int current = queue?.Highlighted ?? -1;
        bool versionChanged = queue?.Version != _shownVersion;
        if (current != _shownCurrent || versionChanged)
        {
            // Only the very first queue takes the view to the playing song. A new version (the phone added, moved or
            // shuffled songs) is not a reason to yank the list away from where the listener just scrolled — that read
            // as the wheel "carrying on" after it stopped, since a version change also re-fetches the rows around.
            bool first = _shownCurrent == -2;
            bool moved = current != _shownCurrent && current >= 0;
            _shownCurrent = current;
            _shownVersion = queue?.Version;
            // The song changed: keep it in view, unless the user is looking elsewhere right now.
            if (current >= 0 && (first || (moved && _sw.ElapsedMilliseconds - _userScrolledAtMs > UserScrollHoldMs)))
                List.BringIntoView(current);
            ScheduleRequest();
        }
        else if (queue is not null && VisibleHasMissing(queue))
        {
            // Still placeholders in view (a request lost or timed out): ask again; the server skips pending ones.
            ScheduleRequest();
        }
    }

    private bool VisibleHasMissing(QueueSnapshot q)
    {
        int top = List.TopIndex, last = Math.Min(q.Count - 1, top + List.VisibleRows);
        for (int i = top; i <= last; i++) if (!q.Items.ContainsKey(i)) return true;
        return false;
    }

    private void ScheduleRequest()
    {
        _requestTimer.Stop();
        _requestTimer.Start();
    }

    private void RequestVisible()
    {
        var q = List.Queue;
        if (q is null || q.Count == 0) return;
        int top = List.TopIndex;
        RequestRange?.Invoke(Math.Max(0, top - MarginRows), Math.Min(q.Count - 1, top + List.VisibleRows + MarginRows));
    }

    protected override void OnLayout(LayoutEventArgs levent)
    {
        int x = PadX, w = Math.Max(1, Width - 2 * PadX);
        int y = PadTop;
        var h = _header.PreferredSize;
        var c = _count.PreferredSize;
        int lineH = Math.Max(h.Height, c.Height);
        _header.SetBounds(x, y + (lineH - h.Height), h.Width, h.Height);
        _count.SetBounds(x + h.Width + Px(6), y + (lineH - c.Height), Math.Min(c.Width, Math.Max(0, w - h.Width - Px(6))), c.Height);
        // Clear at the header's right, centred on its line.
        var cb = _clear.GetPreferredSize(Size.Empty);
        int clearH = Math.Min(cb.Height, lineH + Px(8));
        _clear.SetBounds(x + w - cb.Width, y + (lineH - clearH) / 2, cb.Width, clearH);
        // Select all before it.
        var sb = _selectAll.GetPreferredSize(Size.Empty);
        _selectAll.SetBounds(x + w - cb.Width - Px(6) - sb.Width, y + (lineH - clearH) / 2, sb.Width, clearH);
        y += HeaderHeight;
        // The rows go edge to edge of the card (their own padding inside), the scrollbar at its right edge.
        List.SetBounds(0, y, Width, Math.Max(0, Height - y - PadBottom));
        var e = _empty.PreferredSize;
        _empty.SetBounds(x, y + Px(6), e.Width, e.Height);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _requestTimer.Dispose();
            Menu.Dispose();
        }
        base.Dispose(disposing);
    }
}
