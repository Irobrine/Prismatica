using System.Drawing.Drawing2D;

namespace PrismaticaBridge;

/// <summary>
/// A thin rounded bar in Prismatica's look (the slider's track and accent): how far a download or a job is. Not
/// interactive. <see cref="Value"/> null draws a short segment moving along (something is happening, its end unknown).
/// </summary>
internal sealed class ProgressLine : Control
{
    private double? _value;
    private Color _track = Color.LightGray;
    private Color _fill = Color.MediumSlateBlue;
    private readonly System.Windows.Forms.Timer _sweep = new() { Interval = 40 };
    private double _phase;

    public ProgressLine()
    {
        SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint |
                 ControlStyles.ResizeRedraw, true);
        SetStyle(ControlStyles.Selectable, false);
        TabStop = false;
        Height = 6;
        _sweep.Tick += (_, _) => { _phase = (_phase + 0.02) % 1.3; Invalidate(); };
    }

    /// <summary>0–1, or null: under way, how far unknown.</summary>
    public double? Value
    {
        get => _value;
        set
        {
            double? v = value is { } d && double.IsFinite(d) ? Math.Clamp(d, 0, 1) : null;
            if (v == _value && (_value is not null || _sweep.Enabled == Visible)) return;
            _value = v;
            _sweep.Enabled = v is null && Visible;
            Invalidate();
        }
    }

    public Color TrackColor { get => _track; set { _track = value; Invalidate(); } }
    public Color FillColor { get => _fill; set { _fill = value; Invalidate(); } }

    protected override void OnVisibleChanged(EventArgs e)
    {
        base.OnVisibleChanged(e);
        _sweep.Enabled = _value is null && Visible;
    }

    protected override Size DefaultSize => new(200, 6);

    /// <summary>Its row in the window's column: the column's width, 8 px tall at 100 % (the bar is 4).</summary>
    public override Size GetPreferredSize(Size proposedSize) => new(proposedSize.Width, LogicalToDeviceUnits(8));

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.Clear(BackColor);
        float h = Math.Max(2, LogicalToDeviceUnits(4));
        float y = (Height - h) / 2f;
        using (var track = new SolidBrush(_track)) Fill(g, track, 0, y, Width, h);
        float from, to;
        if (_value is { } v) { from = 0; to = (float)(Width * v); }
        else
        {
            // A fifth of the width sweeping across.
            from = (float)((_phase - 0.3) * Width);
            to = from + Width * 0.3f;
            from = Math.Max(0, from);
            to = Math.Min(Width, to);
        }
        if (to - from >= 1)
            using (var fill = new SolidBrush(_fill)) Fill(g, fill, from, y, to - from, h);
    }

    private static void Fill(Graphics g, Brush b, float x, float y, float w, float h)
    {
        float r = Math.Min(h, w);
        using var path = new GraphicsPath();
        if (w <= h) { g.FillEllipse(b, x, y, w, h); return; }
        path.AddArc(x, y, r, h, 90, 180);
        path.AddArc(x + w - r, y, r, h, 270, 180);
        path.CloseFigure();
        g.FillPath(b, path);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _sweep.Dispose();
        base.Dispose(disposing);
    }
}
