using System.Drawing.Drawing2D;

namespace PrismaticaBridge;

/// <summary>
/// A flat slider in Prismatica's look: a rounded track, the filled part in the accent and a round thumb that grows on
/// hover and while dragging. Used for the timeline and the volume. It never takes keyboard focus (the window's
/// shortcuts handle the keys), draws in device pixels from logical sizes so it stays crisp at any DPI, and reports
/// the user's changes only: <see cref="ValueChanging"/> while dragging (and per wheel notch), then
/// <see cref="ValueCommitted"/> on release. Setting <see cref="Value"/> from code raises neither.
/// </summary>
internal sealed class PrismSlider : Control
{
    private double _value;
    private double _maximum = 100;
    private bool _hover, _dragging;
    private int _wheelRemainder;
    private Color _track = Color.LightGray;
    private Color _fill = Color.MediumSlateBlue;
    private Color _disabledFill = Color.Gray;

    public PrismSlider()
    {
        SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint |
                 ControlStyles.ResizeRedraw, true);
        SetStyle(ControlStyles.Selectable, false);
        TabStop = false;
    }

    /// <summary>The user is dragging; <see cref="Value"/> is theirs until release.</summary>
    public bool IsDragging => _dragging;

    /// <summary>Change per mouse-wheel notch; 0: the wheel does nothing.</summary>
    public double WheelStep { get; set; }

    /// <summary>Values snap to multiples of this (1 for the volume's whole percents); 0: continuous.</summary>
    public double Step { get; set; }

    public double Maximum
    {
        get => _maximum;
        set
        {
            _maximum = Math.Max(0, value);
            if (!_dragging) _value = Math.Clamp(_value, 0, _maximum);
            Invalidate();
        }
    }

    public double Value
    {
        get => _value;
        set
        {
            double v = double.IsFinite(value) ? Math.Clamp(value, 0, _maximum) : 0;
            if (_dragging || v == _value) return;
            _value = v;
            Invalidate();
        }
    }

    public Color TrackColor { get => _track; set { _track = value; Invalidate(); } }
    public Color FillColor { get => _fill; set { _fill = value; Invalidate(); } }
    public Color DisabledFillColor { get => _disabledFill; set { _disabledFill = value; Invalidate(); } }

    /// <summary>The user moved it (dragging, clicking or the wheel). The argument is the new value.</summary>
    public event Action<double>? ValueChanging;

    /// <summary>The user let go (or a wheel notch): the value to act on.</summary>
    public event Action<double>? ValueCommitted;

    private float _scale = 1f;

    /// <summary>Size factor for the track, thumb and height (the now-playing card grows with a wide window).</summary>
    public float SizeScale
    {
        get => _scale;
        set
        {
            float v = Math.Clamp(value, 0.5f, 3f);
            if (Math.Abs(v - _scale) < 0.001f) return;
            _scale = v;
            Invalidate();
        }
    }

    /// <summary>Logical (96 DPI) units times <see cref="SizeScale"/>, in device pixels.</summary>
    private float Px(float logical) => logical * _scale * DeviceDpi / 96f;

    public override Size GetPreferredSize(Size proposedSize) => new((int)Px(200), (int)Math.Ceiling(Px(24)));

    private float ThumbRadius => Px(_dragging || _hover ? 8 : 6);
    private float Inset => Px(9); // room for the largest thumb at both ends

    private double ValueAt(int x)
    {
        float w = Width - 2 * Inset;
        if (w <= 0 || _maximum <= 0) return 0;
        double v = Math.Clamp((x - Inset) / w, 0, 1) * _maximum;
        return Step > 0 ? Math.Round(v / Step) * Step : v;
    }

    private void SetFromUser(double v)
    {
        v = Math.Clamp(v, 0, _maximum);
        if (v == _value) return;
        _value = v;
        Invalidate();
        ValueChanging?.Invoke(v);
    }

    /// <summary>For tools/ScreenshotForm: show the dragging look at <paramref name="fraction"/> of the track.</summary>
    internal void PreviewDrag(double fraction)
    {
        _dragging = true;
        SetFromUser(fraction * _maximum);
        Invalidate();
    }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        base.OnMouseDown(e);
        if (!Enabled || e.Button != MouseButtons.Left || _maximum <= 0) return;
        _dragging = true;
        Capture = true;
        SetFromUser(ValueAt(e.X));
        Invalidate();
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        base.OnMouseMove(e);
        if (_dragging) SetFromUser(ValueAt(e.X));
    }

    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        if (!_dragging || e.Button != MouseButtons.Left) return;
        SetFromUser(ValueAt(e.X));
        EndDrag(commit: true);
    }

    protected override void OnMouseCaptureChanged(EventArgs e)
    {
        base.OnMouseCaptureChanged(e);
        if (_dragging && !Capture) EndDrag(commit: true); // capture taken away (Alt+Tab, a dialog): keep what was chosen
    }

    private void EndDrag(bool commit)
    {
        if (!_dragging) return;
        _dragging = false;
        Capture = false;
        Invalidate();
        if (commit) ValueCommitted?.Invoke(_value);
    }

    protected override void OnMouseEnter(EventArgs e) { base.OnMouseEnter(e); _hover = true; Invalidate(); }
    protected override void OnMouseLeave(EventArgs e) { base.OnMouseLeave(e); _hover = false; Invalidate(); }

    protected override void OnMouseWheel(MouseEventArgs e)
    {
        base.OnMouseWheel(e);
        if (!Enabled || WheelStep <= 0 || _dragging) return;
        // Touchpads send fractions of a notch: add them up.
        _wheelRemainder += e.Delta;
        int notches = _wheelRemainder / 120;
        if (notches == 0) return;
        _wheelRemainder -= notches * 120;
        SetFromUser(_value + notches * WheelStep);
        ValueCommitted?.Invoke(_value);
        if (e is HandledMouseEventArgs h) h.Handled = true;
    }

    protected override void OnEnabledChanged(EventArgs e)
    {
        base.OnEnabledChanged(e);
        if (!Enabled) EndDrag(commit: false);
        Invalidate();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        g.Clear(BackColor);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
        float inset = Inset;
        float w = Width - 2 * inset;
        if (w <= 0) return;
        float h = Px(_hover || _dragging ? 5 : 4);
        float cy = Height / 2f;
        float frac = _maximum > 0 ? (float)(_value / _maximum) : 0;
        float x = inset + w * frac;

        using (var track = new SolidBrush(_track)) FillCapsule(g, track, inset, cy - h / 2, w, h);
        Color fill = Enabled ? _fill : _disabledFill;
        if (frac > 0)
            using (var brush = new SolidBrush(fill)) FillCapsule(g, brush, inset, cy - h / 2, Math.Max(x - inset, h), h);
        if (!Enabled) return;

        float r = ThumbRadius;
        using (var thumb = new SolidBrush(fill)) g.FillEllipse(thumb, x - r, cy - r, 2 * r, 2 * r);
        // A ring of the background around the thumb keeps it apart from the fill at any size.
        using var ring = new Pen(BackColor, Px(2));
        g.DrawEllipse(ring, x - r, cy - r, 2 * r, 2 * r);
    }

    private static void FillCapsule(Graphics g, Brush brush, float x, float y, float w, float h)
    {
        using var path = new GraphicsPath();
        float d = Math.Min(h, w);
        path.AddArc(x, y, d, d, 90, 180);
        path.AddArc(x + w - d, y, d, d, 270, 180);
        path.CloseFigure();
        g.FillPath(brush, path);
    }
}
