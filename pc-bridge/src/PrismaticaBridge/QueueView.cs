using System.Diagnostics;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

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
                    TopIndex = Math.Clamp(top, 0, count - 1);
                    if (selected >= 0 && selected < count && old?.Version == queue!.Version) SelectedIndex = selected;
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

    protected override void OnKeyDown(KeyEventArgs e)
    {
        base.OnKeyDown(e);
        if (e.KeyCode == Keys.Enter && SelectedIndex >= 0)
        {
            PlayRequested?.Invoke(SelectedIndex);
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
        if (e.Button == MouseButtons.Left && i >= 0 && i < Items.Count) PlayRequested?.Invoke(i);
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
        bool current = q is not null && e.Index == q.Current;
        bool played = q is not null && q.Current >= 0 && e.Index < q.Current;
        bool selected = (e.State & DrawItemState.Selected) != 0;

        Color back = current ? p.AccentTint : selected ? (p.Dark ? p.ButtonHover : Theme.Blend(Color.Black, p.Surface, 0.06)) : p.Surface;
        using (var b = new SolidBrush(back)) g.FillRectangle(b, r);
        if (current)
            using (var bar = new SolidBrush(p.Accent)) g.FillRectangle(bar, r.X, r.Y + Px(4), Px(3), r.Height - Px(8));

        const TextFormatFlags flags = TextFormatFlags.SingleLine | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPrefix |
                                      TextFormatFlags.EndEllipsis | TextFormatFlags.NoPadding;
        // Measured without the ellipsis: with it (and no width) the measure is the ellipsis itself.
        const TextFormatFlags measure = TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding;
        int left = r.X + Px(12), right = r.Right - Px(10);
        var item = q?.ItemAt(e.Index);
        if (item is not { } it)
        {
            TextRenderer.DrawText(g, "…", Font, new Rectangle(left, r.Y, right - left, r.Height), Theme.Blend(p.Muted, back, 0.7), flags);
            return;
        }

        Color title = played ? Theme.Blend(p.Text, back, 0.5) : p.Text;
        Color muted = played ? Theme.Blend(p.Muted, back, 0.6) : p.Muted;

        if (it.DurationMs > 0)
        {
            string duration = MainForm.FormatTime(it.DurationMs);
            int w = TextRenderer.MeasureText(g, duration, Font, Size.Empty, measure).Width;
            TextRenderer.DrawText(g, duration, Font, new Rectangle(right - w, r.Y, w, r.Height), muted, flags | TextFormatFlags.Right);
            right -= w + Px(12);
        }
        if (right <= left) return;

        var font = current ? BoldFont() : Font;
        string text = string.IsNullOrWhiteSpace(it.Title) ? "(untitled)" : it.Title;
        int titleWidth = Math.Min(TextRenderer.MeasureText(g, text, font, Size.Empty, measure).Width, right - left);
        TextRenderer.DrawText(g, text, font, new Rectangle(left, r.Y, titleWidth, r.Height), title, flags);
        int x = left + titleWidth;
        if (!string.IsNullOrWhiteSpace(it.Artist) && right - x > Px(24))
            TextRenderer.DrawText(g, " — " + it.Artist, Font, new Rectangle(x, r.Y, right - x, r.Height), muted, flags);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _bold?.Dispose();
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
        List.PlayRequested += pos =>
        {
            if (List.Queue?.ItemAt(pos) is { } item) PlayQueued?.Invoke(item.QueueIndex, item.Uid);
        };
        _requestTimer.Tick += (_, _) =>
        {
            _requestTimer.Stop();
            RequestVisible();
        };
    }

    public QueueList List { get; } = new();

    /// <summary>Wants these positions from the phone (first, last).</summary>
    public event Action<int, int>? RequestRange;

    /// <summary>Plays a song: its queue index and uid.</summary>
    public event Action<uint, string>? PlayQueued;

    /// <summary>The header's font (bold, set by the form).</summary>
    public Font HeaderFont { set => _header.Font = value; }

    private int Px(float logical) => (int)Math.Round(logical * DeviceDpi / 96f);
    private int PadX => Px(14);
    private int PadTop => Px(10);
    private int PadBottom => Px(6);
    private int HeaderHeight => Math.Max(_header.PreferredHeight, _count.PreferredHeight) + Px(6);
    private int Chrome => PadTop + HeaderHeight + PadBottom;

    public int MinHeight(int width) => Chrome + MinRows * List.RowHeight;

    public int MaxHeight(int width) => Chrome + Math.Max(MinRows, List.Items.Count) * List.RowHeight;

    public int OpeningHeight(int width) => Chrome + OpeningRows * List.RowHeight;

    /// <summary>The latest queue (null: none), called with each status refresh.</summary>
    public void Show(QueueSnapshot? queue)
    {
        List.Show(queue);
        int count = queue?.Count ?? 0;
        _count.Text = queue is null ? "" : count == 1 ? "1 song" : $"{count:N0} songs";
        _empty.Visible = count == 0;
        if (count != _shownCount)
        {
            _shownCount = count;
            (Parent as ColumnPanel)?.ItemChanged(); // its maximum height follows the length
            PerformLayout();
        }

        int current = queue?.Current ?? -1;
        bool versionChanged = queue?.Version != _shownVersion;
        if (current != _shownCurrent || versionChanged)
        {
            bool first = _shownCurrent == -2 || versionChanged;
            _shownCurrent = current;
            _shownVersion = queue?.Version;
            // The song changed: keep it in view, unless the user is looking elsewhere right now.
            if (current >= 0 && (first || _sw.ElapsedMilliseconds - _userScrolledAtMs > UserScrollHoldMs))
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
        y += HeaderHeight;
        // The rows go edge to edge of the card (their own padding inside), the scrollbar at its right edge.
        List.SetBounds(0, y, Width, Math.Max(0, Height - y - PadBottom));
        var e = _empty.PreferredSize;
        _empty.SetBounds(x, y + Px(6), e.Width, e.Height);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _requestTimer.Dispose();
        base.Dispose(disposing);
    }
}
