using System.ComponentModel;
using System.Diagnostics.CodeAnalysis;
using System.Collections.ObjectModel;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;

namespace PrismaticaBridge;

/// <summary>Rounded-rectangle paths, antialiased drawing helpers.</summary>
internal static class Rounded
{
    /// <summary>A rounded rectangle; the radius is clamped to half the shorter side.</summary>
    public static GraphicsPath Path(RectangleF r, float radius)
    {
        var path = new GraphicsPath();
        float d = Math.Min(radius * 2, Math.Min(r.Width, r.Height));
        if (d <= 0.5f)
        {
            path.AddRectangle(r);
            return path;
        }
        path.AddArc(r.X, r.Y, d, d, 180, 90);
        path.AddArc(r.Right - d, r.Y, d, d, 270, 90);
        path.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
        path.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }

    public static void Fill(Graphics g, RectangleF r, float radius, Color color)
    {
        using var path = Path(r, radius);
        using var brush = new SolidBrush(color);
        g.FillPath(brush, path);
    }

    public static void Stroke(Graphics g, RectangleF r, float radius, Color color, float width = 1f)
    {
        using var path = Path(r, radius);
        using var pen = new Pen(color, width);
        g.DrawPath(pen, path);
    }
}

/// <summary>
/// A button drawn as an antialiased rounded rectangle: its <see cref="Control.BackColor"/> the fill (a toggle that's
/// on sets it to the accent tint, the play button to the accent), hover and pressed a step off it, an optional 1 px
/// border, the text or glyph centred, and a rounded focus ring for the keyboard. <see cref="OuterColor"/> is what's
/// around the corners (the surface it sits on). Colours are set by <see cref="Theme"/>.
/// </summary>
internal sealed class RoundButton : Button
{
    private bool _hover, _pressed;

    public RoundButton()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                 ControlStyles.ResizeRedraw | ControlStyles.SupportsTransparentBackColor, true);
        FlatStyle = FlatStyle.Flat;
        FlatAppearance.BorderSize = 0;
        UseVisualStyleBackColor = false;
    }

    /// <summary>The corner radius at 96 DPI (scaled with the control's DPI).</summary>
    [DefaultValue(8f)]
    public float Radius { get; set; } = 8f;

    /// <summary>The colour around the rounded corners (the parent's surface).</summary>
    public Color OuterColor { get; set; } = Color.Empty;

    /// <summary>A 1 px edge (Empty: none).</summary>
    public Color BorderColor { get; set; } = Color.Empty;

    /// <summary>Mixed into the fill for hover and pressed (the text colour; white over the accent).</summary>
    public Color TintColor { get; set; } = Color.Black;

    /// <summary>An accent-filled button: lighter on hover, darker when pressed.</summary>
    public bool AccentFill { get; set; }

    /// <summary>The text when disabled.</summary>
    public Color DisabledForeColor { get; set; } = SystemColors.GrayText;

    /// <summary>The keyboard focus ring.</summary>
    public Color FocusColor { get; set; } = Color.Black;

    private float Px(float logical) => logical * DeviceDpi / 96f;

    protected override void OnMouseEnter(EventArgs e) { _hover = true; Invalidate(); base.OnMouseEnter(e); }
    protected override void OnMouseLeave(EventArgs e) { _hover = false; _pressed = false; Invalidate(); base.OnMouseLeave(e); }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        if (e.Button == MouseButtons.Left) { _pressed = true; Invalidate(); }
        base.OnMouseDown(e);
    }

    protected override void OnMouseUp(MouseEventArgs e)
    {
        _pressed = false;
        Invalidate();
        base.OnMouseUp(e);
    }

    protected override void OnEnabledChanged(EventArgs e)
    {
        if (!Enabled) _hover = _pressed = false;
        Invalidate();
        base.OnEnabledChanged(e);
    }

    protected override void OnGotFocus(EventArgs e) { Invalidate(); base.OnGotFocus(e); }
    protected override void OnLostFocus(EventArgs e) { Invalidate(); base.OnLostFocus(e); }

    /// <summary>Space held down shows pressed, as a system button does.</summary>
    protected override void OnKeyDown(KeyEventArgs e)
    {
        if (e.KeyCode == Keys.Space) { _pressed = true; _hover = true; Invalidate(); }
        base.OnKeyDown(e);
    }

    protected override void OnKeyUp(KeyEventArgs e)
    {
        if (e.KeyCode == Keys.Space) { _pressed = false; _hover = ClientRectangle.Contains(PointToClient(Cursor.Position)); Invalidate(); }
        base.OnKeyUp(e);
    }

    /// <summary>The fill now: hover and pressed a step off the button's own colour.</summary>
    internal Color FillNow
    {
        get
        {
            Color back = BackColor;
            if (!Enabled) return back;
            if (AccentFill)
                return _pressed ? Theme.Blend(Color.Black, back, 0.14) : _hover ? Theme.Blend(Color.White, back, 0.14) : back;
            return _pressed ? Theme.Blend(TintColor, back, 0.15) : _hover ? Theme.Blend(TintColor, back, 0.08) : back;
        }
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        Color outer = OuterColor.IsEmpty ? Parent?.BackColor ?? SystemColors.Control : OuterColor;
        g.Clear(outer);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
        float radius = Px(Radius);
        var box = new RectangleF(0.5f, 0.5f, Width - 1f, Height - 1f);
        Color fill = FillNow;
        if (fill.ToArgb() != outer.ToArgb() || !BorderColor.IsEmpty) Rounded.Fill(g, box, radius, fill);
        if (!BorderColor.IsEmpty) Rounded.Stroke(g, box, radius, Enabled ? BorderColor : Theme.Blend(BorderColor, outer, 0.6));
        if (Focused && ShowFocusCues)
        {
            // The ring as Windows 11 draws it: 2 px around the button, just inside its edge.
            float inset = Px(1.5f);
            var ring = RectangleF.Inflate(box, -inset, -inset);
            Rounded.Stroke(g, ring, Math.Max(1, radius - inset), FocusColor, Math.Max(1.5f, Px(1.6f)));
        }
        g.SmoothingMode = SmoothingMode.None;

        var flags = TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine |
                    TextFormatFlags.EndEllipsis;
        flags |= !UseMnemonic ? TextFormatFlags.NoPrefix : ShowKeyboardCues ? 0 : TextFormatFlags.HidePrefix;
        var text = Rectangle.Inflate(ClientRectangle, -Padding.Horizontal / 2, 0);
        TextRenderer.DrawText(g, Text, Font, text, Enabled ? ForeColor : DisabledForeColor, fill, flags);
    }
}

/// <summary>
/// A check box in Windows 11's look, like the rounded buttons and dropdowns: a rounded square, outlined when off and
/// filled with the accent and a tick when on (hover and pressed a step off), the text beside it, and the buttons' focus
/// ring for the keyboard. Colours from <see cref="Palette"/>.
/// </summary>
internal sealed class RoundCheckBox : CheckBox
{
    private bool _hover, _pressed;

    public RoundCheckBox()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                 ControlStyles.ResizeRedraw | ControlStyles.SupportsTransparentBackColor, true);
    }

    public Palette Palette { get; set; } = Theme.Light;

    private float Px(float logical) => logical * DeviceDpi / 96f;
    private int BoxSize => (int)Math.Round(Px(20));
    private int Gap => (int)Math.Round(Px(8));

    public override Size GetPreferredSize(Size proposedSize)
    {
        var t = TextRenderer.MeasureText(Text, Font, Size.Empty, TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix);
        return new Size(BoxSize + Gap + t.Width + (int)Px(2), Math.Max(BoxSize, t.Height) + (int)Px(8));
    }

    protected override void OnMouseEnter(EventArgs e) { _hover = true; Invalidate(); base.OnMouseEnter(e); }
    protected override void OnMouseLeave(EventArgs e) { _hover = _pressed = false; Invalidate(); base.OnMouseLeave(e); }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        if (e.Button == MouseButtons.Left) { _pressed = true; Invalidate(); }
        base.OnMouseDown(e);
    }

    protected override void OnMouseUp(MouseEventArgs e) { _pressed = false; Invalidate(); base.OnMouseUp(e); }
    protected override void OnGotFocus(EventArgs e) { Invalidate(); base.OnGotFocus(e); }
    protected override void OnLostFocus(EventArgs e) { Invalidate(); base.OnLostFocus(e); }
    protected override void OnCheckedChanged(EventArgs e) { Invalidate(); base.OnCheckedChanged(e); }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        var p = Palette;
        Color back = BackColor;
        g.Clear(back);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
        float s = BoxSize - 1f;
        var box = new RectangleF(0.5f, (Height - BoxSize) / 2f + 0.5f, s, s);
        float radius = Px(4);
        if (Checked)
        {
            Color fill = !Enabled ? Theme.Blend(p.Accent, back, 0.45)
                : _pressed ? Theme.Blend(Color.Black, p.Accent, 0.14)
                : _hover ? Theme.Blend(Color.White, p.Accent, 0.12) : p.Accent;
            Rounded.Fill(g, box, radius, fill);
            using var pen = new Pen(p.OnAccent, Math.Max(1.5f, Px(1.8f))) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round };
            g.DrawLines(pen, new[]
            {
                new PointF(box.X + s * 0.26f, box.Y + s * 0.52f),
                new PointF(box.X + s * 0.43f, box.Y + s * 0.68f),
                new PointF(box.X + s * 0.75f, box.Y + s * 0.34f),
            });
        }
        else
        {
            Color fill = !Enabled ? back : _pressed ? Theme.Blend(p.Text, p.ButtonBack, 0.12) : _hover ? Theme.Blend(p.Text, p.ButtonBack, 0.06) : p.ButtonBack;
            Rounded.Fill(g, box, radius, fill);
            Rounded.Stroke(g, box, radius, Enabled ? Theme.Blend(p.Text, back, 0.55) : Theme.Blend(p.Muted, back, 0.5), Math.Max(1f, Px(1f)));
        }
        if (Focused && ShowFocusCues)
        {
            float o = Px(2.5f);
            Rounded.Stroke(g, RectangleF.Inflate(box, o, o), radius + o, p.Text, Math.Max(1.5f, Px(1.6f)));
        }
        g.SmoothingMode = SmoothingMode.None;
        var text = new Rectangle(BoxSize + Gap, 0, Math.Max(1, Width - BoxSize - Gap), Height);
        TextRenderer.DrawText(g, Text, Font, text, Enabled ? ForeColor : p.Muted, back,
            TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
    }
}

/// <summary>
/// A drop-down list in the look of Windows 11's ComboBox: closed, a rounded field (a 1 px edge a little off its raised
/// fill) with the choice and a thin chevron; open, a rounded popup list on a raised layer with tall items, the one
/// under the mouse or keyboard filled with the accent. Keyboard: Up/Down/Home/End choose while closed, Alt+Down, F4,
/// Space or Enter open; in the list Up/Down/Home/End/PageUp/PageDown move, Enter picks, Esc closes; typing a letter
/// jumps to the next item starting with it. The subset of ComboBox's API the window uses (Items, SelectedIndex,
/// SelectedItem, SelectedIndexChanged). Colours from <see cref="Palette"/>.
/// </summary>
internal sealed class ThemedComboBox : Control
{
    private int _selected = -1;
    private bool _hover;
    private DropDownPopup? _popup;
    private long _closedAtMs;

    public ThemedComboBox()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                 ControlStyles.ResizeRedraw | ControlStyles.Selectable | ControlStyles.StandardClick, true);
        TabStop = true;
        Items = new ItemCollection(this);
        Size = new Size(190, 32);
        AccessibleRole = AccessibleRole.ComboBox;
    }

    /// <summary>The items; their ToString() is what's shown.</summary>
    public ItemCollection Items { get; }

    public sealed class ItemCollection : Collection<object>
    {
        private readonly ThemedComboBox _owner;
        public ItemCollection(ThemedComboBox owner) => _owner = owner;

        protected override void InsertItem(int index, object item)
        {
            base.InsertItem(index, item);
            if (_owner._selected >= index) _owner._selected++;
            _owner.Invalidate();
        }

        protected override void RemoveItem(int index)
        {
            base.RemoveItem(index);
            if (_owner._selected == index) _owner.SelectedIndex = -1;
            else if (_owner._selected > index) _owner._selected--;
            _owner.Invalidate();
        }

        protected override void ClearItems()
        {
            base.ClearItems();
            _owner.SelectedIndex = -1;
            _owner.Invalidate();
        }

        protected override void SetItem(int index, object item)
        {
            base.SetItem(index, item);
            _owner.Invalidate();
        }
    }

    public Palette Palette { get; set; } = Theme.Light;

    /// <summary>The colour around the rounded corners (the parent's surface).</summary>
    public Color OuterColor { get; set; } = Color.Empty;

    public event EventHandler? SelectedIndexChanged;

    [Browsable(false), DesignerSerializationVisibility(DesignerSerializationVisibility.Hidden)]
    public int SelectedIndex
    {
        get => _selected;
        set
        {
            if (value < -1 || value >= Items.Count) throw new ArgumentOutOfRangeException(nameof(value));
            if (value == _selected) return;
            _selected = value;
            AccessibilityNotifyClients(AccessibleEvents.ValueChange, -1);
            Invalidate();
            SelectedIndexChanged?.Invoke(this, EventArgs.Empty);
        }
    }

    [Browsable(false), DesignerSerializationVisibility(DesignerSerializationVisibility.Hidden)]
    public object? SelectedItem => _selected >= 0 && _selected < Items.Count ? Items[_selected] : null;

    /// <summary>What's shown: the selected item's text (its <see cref="IDropDownItem.Text"/>), after <see cref="Caption"/>.</summary>
    [AllowNull]
    public override string Text
    {
        get => Caption + (SelectedItem is IDropDownItem d ? d.Text : SelectedItem?.ToString() ?? Placeholder);
        set { }
    }

    /// <summary>Shown before the choice when closed ("Source: "), or "".</summary>
    public string Caption { get; set; } = "";

    /// <summary>Shown when nothing is chosen.</summary>
    public string Placeholder { get; set; } = "";

    /// <summary>The list is about to open (e.g. to ask for fresh choices).</summary>
    public event EventHandler? DropDownOpening;

    /// <summary>The items changed while the list is open: it shows them (and resizes).</summary>
    public void RefreshDropDown() => _popup?.Refit();

    public bool DroppedDown => _popup?.Visible == true;

    private float Px(float logical) => logical * DeviceDpi / 96f;

    // ---- Closed ----

    protected override void OnMouseEnter(EventArgs e) { _hover = true; Invalidate(); base.OnMouseEnter(e); }
    protected override void OnMouseLeave(EventArgs e) { _hover = false; Invalidate(); base.OnMouseLeave(e); }
    protected override void OnGotFocus(EventArgs e) { Invalidate(); base.OnGotFocus(e); }
    protected override void OnLostFocus(EventArgs e) { Invalidate(); base.OnLostFocus(e); }
    protected override void OnEnabledChanged(EventArgs e) { Invalidate(); base.OnEnabledChanged(e); }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        base.OnMouseDown(e);
        if (e.Button != MouseButtons.Left || !Enabled) return;
        Focus();
        // The click that closed the popup (on this field) must not open it again.
        if (Environment.TickCount64 - _closedAtMs < 250) return;
        if (DroppedDown) CloseDropDown();
        else OpenDropDown();
    }

    protected override bool IsInputKey(Keys keyData) =>
        (keyData & Keys.KeyCode) is Keys.Up or Keys.Down or Keys.Home or Keys.End or Keys.Enter || base.IsInputKey(keyData);

    protected override void OnKeyDown(KeyEventArgs e)
    {
        base.OnKeyDown(e);
        if (e.Handled || Items.Count == 0) return;
        if (e.KeyCode == Keys.F4 || e.Alt && e.KeyCode is Keys.Down or Keys.Up || e.KeyCode is Keys.Enter or Keys.Space)
        {
            OpenDropDown();
            e.Handled = e.SuppressKeyPress = true;
            return;
        }
        int to = e.KeyCode switch
        {
            Keys.Up => Math.Max(0, _selected - 1),
            Keys.Down => Math.Min(Items.Count - 1, _selected + 1),
            Keys.Home => 0,
            Keys.End => Items.Count - 1,
            _ => -2,
        };
        if (to == -2) return;
        SelectedIndex = to;
        e.Handled = e.SuppressKeyPress = true;
    }

    protected override void OnKeyPress(KeyPressEventArgs e)
    {
        base.OnKeyPress(e);
        if (char.IsLetterOrDigit(e.KeyChar) && FindByLetter(e.KeyChar, _selected) is int i and >= 0)
        {
            SelectedIndex = i;
            e.Handled = true;
        }
    }

    /// <summary>The next item after <paramref name="after"/> whose text starts with the letter (wrapping), or -1.</summary>
    internal int FindByLetter(char c, int after)
    {
        for (int k = 1; k <= Items.Count; k++)
        {
            int i = ((after + k) % Items.Count + Items.Count) % Items.Count;
            string? s = Items[i]?.ToString();
            if (!string.IsNullOrEmpty(s) && char.ToUpperInvariant(s[0]) == char.ToUpperInvariant(c)) return i;
        }
        return -1;
    }

    public override Size GetPreferredSize(Size proposedSize) => new(Width, (int)Math.Round(Math.Max(Px(32), Font.Height + Px(14))));

    protected override void OnFontChanged(EventArgs e)
    {
        base.OnFontChanged(e);
        Height = GetPreferredSize(Size.Empty).Height;
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        var p = Palette;
        Color outer = OuterColor.IsEmpty ? Parent?.BackColor ?? p.Surface : OuterColor;
        g.Clear(outer);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
        var box = new RectangleF(0.5f, 0.5f, Width - 1f, Height - 1f);
        float radius = Px(6);
        Color fill = !Enabled ? Theme.Blend(p.ButtonBack, outer, 0.5)
            : DroppedDown ? Theme.Blend(p.Text, p.ButtonBack, 0.04)
            : _hover ? Theme.Blend(p.Text, p.ButtonBack, 0.05) : p.ButtonBack;
        Rounded.Fill(g, box, radius, fill);
        Rounded.Stroke(g, box, radius, Enabled ? p.FieldBorder : Theme.Blend(p.FieldBorder, outer, 0.5));
        // Open: Windows 11's accent line along the bottom, inside the rounded edge. Not once it's closed again (it keeps
        // the focus, and the line stayed under the choice); the keyboard's focus shows as the buttons' ring instead.
        if (DroppedDown)
        {
            using var clip = Rounded.Path(box, radius);
            var state = g.Save();
            g.SetClip(clip);
            using var line = new SolidBrush(p.Accent);
            float h = Math.Max(1.5f, Px(1.5f));
            g.FillRectangle(line, 0, Height - h - 0.5f, Width, h + 1);
            g.Restore(state);
        }
        else if (Focused && ShowFocusCues)
        {
            float inset = Px(1.5f);
            Rounded.Stroke(g, RectangleF.Inflate(box, -inset, -inset), Math.Max(1, radius - inset), p.Text, Math.Max(1.5f, Px(1.6f)));
        }

        // The chevron: a thin "˅" at the right.
        Color text = Enabled ? p.Text : Theme.Blend(p.Muted, outer, 0.6);
        float cx = Width - Px(18), cy = Height / 2f + Px(1), w = Px(4.5f), h2 = Px(2.6f);
        using (var pen = new Pen(Enabled ? Theme.Blend(p.Text, fill, 0.8) : text, Math.Max(1f, Px(1.2f))) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round })
            g.DrawLines(pen, new[] { new PointF(cx - w, cy - h2), new PointF(cx, cy + h2), new PointF(cx + w, cy - h2) });
        g.SmoothingMode = SmoothingMode.None;

        int padL = (int)Px(12), padR = (int)Px(34);
        var textBox = new Rectangle(padL, 0, Math.Max(1, Width - padL - padR), Height);
        TextRenderer.DrawText(g, Text, Font, textBox, text, fill,
            TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
    }

    // ---- Open ----

    public void OpenDropDown()
    {
        if (DroppedDown || !Enabled) return;
        DropDownOpening?.Invoke(this, EventArgs.Empty);
        if (Items.Count == 0) return;
        _popup?.Dispose();
        _popup = new DropDownPopup(this);
        _popup.Closed += (_, _) =>
        {
            _closedAtMs = Environment.TickCount64;
            Invalidate();
        };
        _popup.ShowUnder();
        Invalidate();
    }

    public void CloseDropDown() => _popup?.Close();

    /// <summary>The popup picked an item.</summary>
    internal void Pick(int index)
    {
        if (index >= 0 && index < Items.Count) SelectedIndex = index;
        CloseDropDown();
        Focus();
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _popup?.Dispose();
        base.Dispose(disposing);
    }

    /// <summary>For tools/ScreenshotForm: the popup, open.</summary>
    internal DropDownPopup? Popup => _popup;

    /// <summary>
    /// The open list: a ToolStripDropDown (it doesn't take the window's activation and closes on a click elsewhere)
    /// holding one owner-drawn control. Rounded by DWM on Windows 11 (antialiased, with its shadow); a rounded region
    /// on older Windows.
    /// </summary>
    internal sealed class DropDownPopup : ToolStripDropDown
    {
        private readonly ThemedComboBox _owner;
        private readonly ItemsView _view;
        private readonly ToolStripControlHost _host;

        public DropDownPopup(ThemedComboBox owner)
        {
            _owner = owner;
            _view = new ItemsView(owner, this);
            _host = new ToolStripControlHost(_view) { Margin = Padding.Empty, Padding = Padding.Empty, AutoSize = false };
            Padding = Padding.Empty;
            Margin = Padding.Empty;
            AutoSize = false;
            DropShadowEnabled = true;
            Renderer = new BackRenderer(owner.Palette.Raised);
            Items.Add(_host);
        }

        public ItemsView View => _view;

        /// <summary>The items changed while open: measured again, same place.</summary>
        public void Refit()
        {
            if (!Visible) return;
            var size = _view.Measure();
            _host.Size = size;
            Size = size;
            _view.Invalidate();
        }

        public void ShowUnder()
        {
            var size = _view.Measure();
            _host.Size = size;
            Size = size;
            var screen = Screen.FromControl(_owner).WorkingArea;
            var below = _owner.PointToScreen(new Point(0, _owner.Height + (int)_owner.Px(2)));
            var at = below;
            if (below.Y + size.Height > screen.Bottom)
                at = _owner.PointToScreen(new Point(0, -size.Height - (int)_owner.Px(2))); // no room under: over it
            at.X = Math.Clamp(at.X, screen.Left, Math.Max(screen.Left, screen.Right - size.Width));
            Show(at);
            _view.Focus();
        }

        protected override void OnOpened(EventArgs e)
        {
            base.OnOpened(e);
            RoundCorners();
        }

        private void RoundCorners()
        {
            const int DwmwaWindowCornerPreference = 33, DwmwcpRound = 2;
            int pref = DwmwcpRound;
            bool dwm = false;
            try { dwm = DwmSetWindowAttribute(Handle, DwmwaWindowCornerPreference, ref pref, sizeof(int)) == 0; }
            catch (Exception) { /* no DWM API */ }
            if (dwm && Environment.OSVersion.Version.Build >= 22000) return;
            // Windows 10: a rounded region (not antialiased, but round).
            using var path = Rounded.Path(new RectangleF(0, 0, Width, Height), _owner.Px(8));
            Region = new Region(path);
        }

        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

        protected override bool ProcessDialogKey(Keys keyData)
        {
            if (_view.HandleKey(keyData)) return true;
            return base.ProcessDialogKey(keyData);
        }

        private sealed class BackRenderer : ToolStripRenderer
        {
            private readonly Color _back;
            public BackRenderer(Color back) => _back = back;

            protected override void OnRenderToolStripBackground(ToolStripRenderEventArgs e)
            {
                using var brush = new SolidBrush(_back);
                e.Graphics.FillRectangle(brush, e.AffectedBounds);
            }

            protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs e) { }
        }
    }

    /// <summary>The popup's list: tall rows on the raised layer, an inner margin, the hot row an accent rounded box.</summary>
    internal sealed class ItemsView : Control
    {
        private const int MaxRows = 10;
        private readonly ThemedComboBox _owner;
        private readonly DropDownPopup _popup;
        private int _hot;
        private int _top;

        public ItemsView(ThemedComboBox owner, DropDownPopup popup)
        {
            _owner = owner;
            _popup = popup;
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                     ControlStyles.ResizeRedraw | ControlStyles.Selectable, true);
            Font = owner.Font;
            _hot = Math.Max(0, owner.SelectedIndex);
            AccessibleRole = AccessibleRole.List;
        }

        private float Px(float logical) => _owner.Px(logical);
        private int RowHeight => (int)Math.Round(Px(40));
        private int Margin6 => (int)Math.Round(Px(6));
        private int Count => _owner.Items.Count;
        private int Rows => Math.Min(MaxRows, Count);

        /// <summary>The hot row (under the mouse or moved to by the keyboard).</summary>
        public int Hot => _hot;

        public Size Measure()
        {
            int widest = 0;
            using (var g = _owner.CreateGraphics())
                foreach (var item in _owner.Items)
                    widest = Math.Max(widest, MeasureItem(g, item));
            int w = Math.Max(_owner.Width, widest + (int)Px(12 + 12) + 2 * Margin6 + (Count > MaxRows ? (int)Px(8) : 0));
            int h = Rows * RowHeight + 2 * Margin6;
            Size = new Size(w, h);
            ScrollTo(_hot);
            return Size;
        }

        private const TextFormatFlags ItemFlags = TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine |
                                                  TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix;

        /// <summary>An item's width: its text, and for an <see cref="IDropDownItem"/> its badge and its detail.</summary>
        private int MeasureItem(Graphics g, object? item)
        {
            if (item is not IDropDownItem d)
                return TextRenderer.MeasureText(g, item?.ToString() ?? "", _owner.Font, Size.Empty, TextFormatFlags.NoPrefix).Width;
            int w = TextRenderer.MeasureText(g, d.Text, _owner.Font, Size.Empty, TextFormatFlags.NoPrefix).Width;
            if (!string.IsNullOrEmpty(d.Badge)) w += (int)Px(8) + BadgeWidth(g, d.Badge);
            if (!string.IsNullOrEmpty(d.Detail)) w += (int)Px(24) + TextRenderer.MeasureText(g, d.Detail, _owner.Font, Size.Empty, TextFormatFlags.NoPrefix).Width;
            return w;
        }

        private Font BadgeFont => _badgeFont ??= new Font(_owner.Font.FontFamily, _owner.Font.SizeInPoints * 0.8f);
        private Font? _badgeFont;

        private int BadgeWidth(Graphics g, string badge) =>
            TextRenderer.MeasureText(g, badge, BadgeFont, Size.Empty, TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding).Width + (int)Px(12);

        /// <summary>The text at the left; a badge (a small rounded outline) after it; the detail at the right, muted.</summary>
        private void DrawItem(Graphics g, object? item, Rectangle r, Color fore, Color fill, bool hot, Palette p)
        {
            if (item is not IDropDownItem d)
            {
                TextRenderer.DrawText(g, item?.ToString() ?? "", Font, r, fore, fill, ItemFlags | TextFormatFlags.Left);
                return;
            }
            Color soft = hot ? Theme.Blend(fore, fill, 0.8) : p.Muted;
            int right = r.Right;
            if (!string.IsNullOrEmpty(d.Detail))
            {
                int dw = TextRenderer.MeasureText(g, d.Detail, Font, Size.Empty, TextFormatFlags.NoPrefix).Width;
                TextRenderer.DrawText(g, d.Detail, Font, new Rectangle(right - dw, r.Y, dw, r.Height), soft, fill, ItemFlags | TextFormatFlags.Right);
                right -= dw + (int)Px(16);
            }
            int badgeW = string.IsNullOrEmpty(d.Badge) ? 0 : BadgeWidth(g, d.Badge) + (int)Px(8);
            int textW = Math.Min(TextRenderer.MeasureText(g, d.Text, Font, Size.Empty, TextFormatFlags.NoPrefix).Width, Math.Max(1, right - r.X - badgeW));
            TextRenderer.DrawText(g, d.Text, Font, new Rectangle(r.X, r.Y, textW, r.Height), fore, fill, ItemFlags | TextFormatFlags.Left);
            if (badgeW > 0)
            {
                int bw = badgeW - (int)Px(8), bh = (int)Px(18);
                var box = new RectangleF(r.X + textW + Px(8) + 0.5f, r.Y + (r.Height - bh) / 2f + 0.5f, bw - 1, bh - 1);
                g.SmoothingMode = SmoothingMode.AntiAlias;
                Rounded.Stroke(g, box, bh / 2f, soft);
                g.SmoothingMode = SmoothingMode.None;
                TextRenderer.DrawText(g, d.Badge, BadgeFont, Rectangle.Round(box), soft, fill,
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix);
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing) _badgeFont?.Dispose();
            base.Dispose(disposing);
        }

        private void ScrollTo(int row)
        {
            if (row < _top) _top = row;
            else if (row >= _top + Rows) _top = row - Rows + 1;
            _top = Math.Clamp(_top, 0, Math.Max(0, Count - Rows));
        }

        private int RowAt(Point pt)
        {
            if (pt.Y < Margin6 || pt.Y >= Height - Margin6) return -1;
            int row = _top + (pt.Y - Margin6) / RowHeight;
            return row < Count ? row : -1;
        }

        protected override void OnMouseMove(MouseEventArgs e)
        {
            base.OnMouseMove(e);
            int row = RowAt(e.Location);
            if (row >= 0 && row != _hot) { _hot = row; Invalidate(); }
        }

        protected override void OnMouseUp(MouseEventArgs e)
        {
            base.OnMouseUp(e);
            if (e.Button == MouseButtons.Left && RowAt(e.Location) is int row and >= 0) _owner.Pick(row);
        }

        protected override void OnMouseWheel(MouseEventArgs e)
        {
            base.OnMouseWheel(e);
            _top = Math.Clamp(_top - Math.Sign(e.Delta) * 2, 0, Math.Max(0, Count - Rows));
            Invalidate();
        }

        /// <summary>The popup's keys. True when handled.</summary>
        public bool HandleKey(Keys keyData)
        {
            int to;
            switch (keyData & Keys.KeyCode)
            {
                case Keys.Escape:
                    _popup.Close(ToolStripDropDownCloseReason.Keyboard);
                    _owner.Focus();
                    return true;
                case Keys.Enter:
                case Keys.Space:
                    _owner.Pick(_hot);
                    return true;
                case Keys.Up: to = Math.Max(0, _hot - 1); break;
                case Keys.Down: to = Math.Min(Count - 1, _hot + 1); break;
                case Keys.Home: to = 0; break;
                case Keys.End: to = Count - 1; break;
                case Keys.PageUp: to = Math.Max(0, _hot - Rows + 1); break;
                case Keys.PageDown: to = Math.Min(Count - 1, _hot + Rows - 1); break;
                case Keys.Tab:
                    _owner.Pick(_hot);
                    return false;
                default:
                    return false;
            }
            MoveHot(to);
            return true;
        }

        protected override void OnKeyPress(KeyPressEventArgs e)
        {
            base.OnKeyPress(e);
            if (char.IsLetterOrDigit(e.KeyChar) && _owner.FindByLetter(e.KeyChar, _hot) is int i and >= 0)
            {
                MoveHot(i);
                e.Handled = true;
            }
        }

        private void MoveHot(int to)
        {
            _hot = to;
            ScrollTo(_hot);
            Invalidate();
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            var g = e.Graphics;
            var p = _owner.Palette;
            Color back = p.Raised;
            g.Clear(back);
            int m = Margin6, rh = RowHeight;
            int padL = (int)Px(12);
            for (int k = 0; k < Rows; k++)
            {
                int i = _top + k;
                var row = new Rectangle(m, m + k * rh, Width - 2 * m - (Count > MaxRows ? (int)Px(6) : 0), rh);
                bool hot = i == _hot;
                Color fore = p.Text, fill = back;
                if (hot)
                {
                    g.SmoothingMode = SmoothingMode.AntiAlias;
                    g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                    var r = new RectangleF(row.X + 0.5f, row.Y + Px(1) + 0.5f, row.Width - 1f, row.Height - Px(2) - 1f);
                    Rounded.Fill(g, r, Px(4), p.Accent);
                    g.SmoothingMode = SmoothingMode.None;
                    fore = p.OnAccent;
                    fill = p.Accent;
                }
                else if (i == _owner.SelectedIndex)
                {
                    // The chosen one, when the hot row is another: a small accent mark at its start.
                    g.SmoothingMode = SmoothingMode.AntiAlias;
                    Rounded.Fill(g, new RectangleF(row.X + Px(3), row.Y + rh / 2f - Px(8), Px(3), Px(16)), Px(1.5f), p.Accent);
                    g.SmoothingMode = SmoothingMode.None;
                }
                var text = new Rectangle(row.X + padL, row.Y, Math.Max(1, row.Width - 2 * padL), row.Height);
                DrawItem(g, _owner.Items[i], text, fore, fill, hot, p);
            }
            // More than fit: a thin mark of where the list is.
            if (Count > MaxRows)
            {
                float track = Height - 2 * m, h = Math.Max(Px(16), track * Rows / Count);
                float y = m + (track - h) * _top / Math.Max(1, Count - Rows);
                g.SmoothingMode = SmoothingMode.AntiAlias;
                Rounded.Fill(g, new RectangleF(Width - m - Px(3), y, Px(3), h), Px(1.5f), Theme.Blend(p.Muted, back, 0.5));
            }
        }
    }
}

/// <summary>
/// A song's cover with rounded corners (antialiased), or a placeholder (a note on a raised fill) when there's none.
/// <see cref="OuterColor"/> is what's around the corners.
/// </summary>
internal sealed class CoverView : Control
{
    private Image? _image;
    private string? _key;

    public CoverView()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                 ControlStyles.ResizeRedraw, true);
        SetStyle(ControlStyles.Selectable, false);
        TabStop = false;
        AccessibleRole = AccessibleRole.Graphic;
        AccessibleName = "Cover";
    }

    public Palette Palette { get; set; } = Theme.Light;
    public Color OuterColor { get; set; } = Color.Empty;

    /// <summary>The placeholder's glyph font (an icon font), or null for a drawn note.</summary>
    public string? IconFamily { get; set; }

    /// <summary>The corner radius at 96 DPI.</summary>
    public float Radius { get; set; } = 8f;

    /// <summary>The image shown (null: the placeholder).</summary>
    public Image? Image => _image;

    /// <summary>
    /// Shows a JPEG (decoded once per <paramref name="key"/>, e.g. the song id); null or undecodable: the placeholder.
    /// </summary>
    public void SetCover(string? key, ReadOnlyMemory<byte> jpeg)
    {
        if (key == _key && (_image is not null || jpeg.IsEmpty)) return;
        _key = key;
        var old = _image;
        _image = null;
        if (!jpeg.IsEmpty)
        {
            try
            {
                using var ms = new MemoryStream(jpeg.ToArray());
                using var decoded = Image.FromStream(ms);
                _image = new Bitmap(decoded); // a copy that doesn't need the stream
            }
            catch (Exception)
            {
                _image = null; // not an image: the placeholder
            }
        }
        old?.Dispose();
        Invalidate();
    }

    public void ClearCover()
    {
        _key = null;
        _image?.Dispose();
        _image = null;
        Invalidate();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        var p = Palette;
        Color outer = OuterColor.IsEmpty ? Parent?.BackColor ?? p.Surface : OuterColor;
        g.Clear(outer);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
        g.InterpolationMode = InterpolationMode.HighQualityBicubic;
        float radius = Radius * DeviceDpi / 96f;
        var box = new RectangleF(0, 0, Width, Height);
        using var path = Rounded.Path(box, radius);
        if (_image is { } img)
        {
            // Fill the square (a non-square image is cropped to its middle).
            float scale = Math.Max(box.Width / img.Width, box.Height / img.Height);
            float w = img.Width * scale, h = img.Height * scale;
            var state = g.Save();
            g.SetClip(path);
            g.DrawImage(img, (box.Width - w) / 2, (box.Height - h) / 2, w, h);
            g.Restore(state);
            // The clip is aliased: smooth the corners with an edge in the outer colour.
            using var edge = new Pen(outer, 1.5f);
            g.DrawPath(edge, path);
            return;
        }
        Color fill = Theme.Blend(p.Text, p.ButtonBack, p.Dark ? 0.05 : 0.04);
        using (var brush = new SolidBrush(fill)) g.FillPath(brush, path);
        Color glyph = Theme.Blend(p.Muted, fill, 0.55);
        g.SmoothingMode = SmoothingMode.None;
        if (IconFamily is not null)
        {
            using var font = new Font(IconFamily, Math.Max(6f, Height * 0.32f), GraphicsUnit.Pixel);
            TextRenderer.DrawText(g, "", font, Rectangle.Round(box), glyph, fill,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine);
        }
        else
        {
            using var font = new Font(FontFamily.GenericSansSerif, Math.Max(6f, Height * 0.4f), GraphicsUnit.Pixel);
            TextRenderer.DrawText(g, "♪", font, Rectangle.Round(box), glyph, fill,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine);
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _image?.Dispose();
        base.Dispose(disposing);
    }
}

/// <summary>A <see cref="ThemedComboBox"/> item with more than a name: a detail at the right and a small badge.</summary>
internal interface IDropDownItem
{
    string Text { get; }

    /// <summary>Shown at the right, muted (e.g. a lyrics source's state), or null.</summary>
    string? Detail { get; }

    /// <summary>A small outlined mark after the text (e.g. "Censored"), or null.</summary>
    string? Badge { get; }
}

/// <summary>
/// A short message at the bottom of an area (the phone's NOTICE): a rounded pill in the text colour with the
/// surface's colour for its words, shown for a few seconds. The owner places it (<see cref="PreferredSizeFor"/>).
/// </summary>
internal sealed class Toast : Control
{
    public const int ShowMs = 4000;
    private readonly System.Windows.Forms.Timer _hide = new() { Interval = ShowMs };

    public Toast()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                 ControlStyles.ResizeRedraw | ControlStyles.SupportsTransparentBackColor, true);
        SetStyle(ControlStyles.Selectable, false);
        TabStop = false;
        Visible = false;
        AccessibleRole = AccessibleRole.Alert;
        _hide.Tick += (_, _) =>
        {
            _hide.Stop();
            Visible = false;
        };
    }

    public Palette Palette { get; set; } = Theme.Light;

    /// <summary>What's around the pill.</summary>
    public Color OuterColor { get; set; } = Color.Empty;

    private float Px(float v) => v * DeviceDpi / 96f;

    /// <summary>Shows <paramref name="text"/> for a few seconds (a new one restarts the time).</summary>
    public void ShowText(string text)
    {
        Text = text;
        AccessibleName = text;
        Visible = true;
        BringToFront();
        _hide.Stop();
        _hide.Start();
        Parent?.PerformLayout();
        Invalidate();
        AccessibilityNotifyClients(AccessibleEvents.NameChange, -1);
    }

    /// <summary>Its size for an area <paramref name="width"/> wide: the text on one line (ellipsis beyond), padded.</summary>
    public Size PreferredSizeFor(int width)
    {
        int max = Math.Max(1, width - (int)Px(32));
        var text = TextRenderer.MeasureText(Text, Font, Size.Empty, TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine);
        return new Size(Math.Min(max, text.Width + (int)Px(36)), text.Height + (int)Px(18));
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        var p = Palette;
        g.Clear(OuterColor.IsEmpty ? Parent?.BackColor ?? p.Surface : OuterColor);
        g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
        Color fill = p.Dark ? Theme.Blend(Color.White, p.Text, 0.15) : Theme.Blend(Color.Black, p.Text, 0.1);
        Rounded.Fill(g, new RectangleF(0.5f, 0.5f, Width - 1, Height - 1), Height / 2f, fill);
        g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.None;
        TextRenderer.DrawText(g, Text, Font, new Rectangle((int)Px(18), 0, Math.Max(1, Width - (int)Px(36)), Height),
            p.Dark ? p.Background : p.Surface, fill,
            TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _hide.Dispose();
        base.Dispose(disposing);
    }
}
