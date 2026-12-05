using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;

namespace PrismaticaBridge;

/// <summary>
/// Scrolling the way Firefox's middle-click autoscroll works: a middle click puts the round scroll icon where it was
/// clicked and starts scrolling; the pointer stays free and the further it is from the icon, the faster the scrolling
/// (in that direction); a click (middle, left or Esc) ends it. What scrolls is what was under the icon: a list (by
/// rows) or the page (by the pixel). It works over every control of the window through a message filter and draws the
/// icon in a small click-through window of its own, so nothing has to be wired per control.
/// </summary>
/// <summary>A view that keeps its own scroll offset and can be moved by pixels (the lyrics).</summary>
internal interface IDragScroller
{
    /// <summary>How far it may still scroll (0: it fits).</summary>
    int ScrollRoom { get; }

    /// <summary>Moves the content by <paramref name="pixels"/> (positive: further down).</summary>
    void ScrollByPixels(int pixels);
}

internal sealed class MiddleDragScroll : IMessageFilter, IDisposable
{
    private const int WmKeyDown = 0x0100;
    private const int WmLeftButtonDown = 0x0201;
    private const int WmLeftButtonDoubleClick = 0x0203;
    private const int WmMiddleButtonDown = 0x0207;
    private const int WmMiddleButtonUp = 0x0208;
    private const int WmMiddleButtonDoubleClick = 0x0209;
    private const int HoldMs = 280; // longer than this between press and release: it was held, not clicked
    private const int WmRightButtonDown = 0x0204;
    private const int VkEscape = 0x1B;
    private const int DeadZone = 14;          // pixels from the icon before anything moves
    private const double PixelsPerTickPerPixel = 0.11;
    private const double MaxPixelsPerTick = 34;

    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 15 };
    private GlyphWindow? _icon;
    private Control? _target;
    private Point _anchor;
    private double _leftover;
    private bool _active;
    private long _pressedAtMs;

    public MiddleDragScroll()
    {
        _timer.Tick += (_, _) => Tick();
    }

    /// <summary>Whether the scroll mode is on (the window's menus ignore the middle button then).</summary>
    public bool Active => _active;

    public bool PreFilterMessage(ref Message m)
    {
        switch (m.Msg)
        {
            case WmMiddleButtonDown or WmMiddleButtonDoubleClick:
                if (_active) Stop(consume: true);
                else Begin(Control.FromHandle(m.HWnd));
                return _active;

            case WmMiddleButtonUp when _active && _pressedAtMs >= 0:
                Released();
                return true;

            case WmLeftButtonDown or WmLeftButtonDoubleClick or WmRightButtonDown when _active:
                Stop(consume: true);
                return true;

            case WmKeyDown when _active && (int)m.WParam == VkEscape:
                Stop(consume: true);
                return true;
        }
        return false;
    }

    private void Begin(Control? under)
    {
        var target = ScrollTarget(under);
        if (target is null) return;
        _target = target;
        _anchor = Cursor.Position;
        _pressedAtMs = Environment.TickCount64;
        _leftover = 0;
        _active = true;
        _icon = new GlyphWindow();
        _icon.ShowAt(new Point(_anchor.X - GlyphWindow.SizePx / 2, _anchor.Y - GlyphWindow.SizePx / 2));
        _timer.Start();
    }

    private void Tick()
    {
        if (_target is null) return;
        // The button may be let go outside this window, where its mouse-up never arrives: look at it directly.
        if (_pressedAtMs >= 0 && !Native.MiddleButtonDown()) Released();
        var p = Cursor.Position;
        int dx = p.X - _anchor.X, dy = p.Y - _anchor.Y;
        double sx = Speed(dx), sy = Speed(dy);
        if (dx == 0) sx = 0;
        if (dy == 0) sy = 0;
        Scroll(sx, sy);
    }

    /// <summary>Pixels this tick for a distance from the icon: nothing within the dead zone, then faster and faster.</summary>
    private static double Speed(int distance)
    {
        int over = Math.Abs(distance) - DeadZone;
        if (over <= 0) return 0;
        double px = Math.Min(MaxPixelsPerTick, over * PixelsPerTickPerPixel);
        return Math.Sign(distance) * px;
    }

    private void Scroll(double dx, double dy)
    {
        if (_target is IDragScroller own)
        {
            _leftover += dy;
            int step = (int)_leftover;
            if (step == 0) return;
            _leftover -= step;
            own.ScrollByPixels(step);
            return;
        }
        if (_target is ListBox list)
        {
            if (list.ItemHeight <= 0 || list.Items.Count == 0) return;
            // A list box moves in whole rows: keep the fraction until it adds up to one.
            _leftover += dy;
            int rows = (int)(_leftover / list.ItemHeight);
            if (rows == 0) return;
            _leftover -= rows * (double)list.ItemHeight;
            int top = Math.Clamp(list.TopIndex + rows, 0, Math.Max(0, list.Items.Count - 1));
            if (top != list.TopIndex) list.TopIndex = top;
        }
        else if (_target is ScrollableControl s)
        {
            int max = Math.Max(0, s.VerticalScroll.Maximum - s.ClientSize.Height);
            if (max == 0) return;
            _leftover += dy;
            int step = (int)_leftover;
            if (step == 0) return;
            _leftover -= step;
            int y = Math.Clamp(-s.AutoScrollPosition.Y + step, 0, max);
            s.AutoScrollPosition = new Point(-s.AutoScrollPosition.X, y);
        }
    }

    /// <summary>The middle button came up: held, it stops with the button; a quick click leaves the mode on.</summary>
    private void Released()
    {
        long took = Environment.TickCount64 - _pressedAtMs;
        _pressedAtMs = -1;
        if (took > HoldMs) Stop(consume: true);
    }

    private void Stop(bool consume)
    {
        _timer.Stop();
        _active = false;
        _target = null;
        _leftover = 0;
        _icon?.Close();
        _icon?.Dispose();
        _icon = null;
    }

    /// <summary>What the wheel was clicked over: a list with more rows than fit, else the nearest panel that scrolls.</summary>
    private static class Native
    {
        private const int VkMiddleButton = 0x04;

        [DllImport("user32.dll")]
        private static extern short GetAsyncKeyState(int key);

        /// <summary>The mouse's middle button, right now (it can be let go while the pointer is in another window).</summary>
        internal static bool MiddleButtonDown() => (GetAsyncKeyState(VkMiddleButton) & 0x8000) != 0;
    }

    private static Control? ScrollTarget(Control? under)
    {
        Control? scrollable = null;
        for (var c = under; c is not null; c = c.Parent)
        {
            if (c is IDragScroller own && own.ScrollRoom > 0) return own as Control;
            if (c is ListBox list && list.ItemHeight > 0 &&
                list.Items.Count > Math.Max(1, list.ClientSize.Height / list.ItemHeight))
                return list;
            if (c is ScrollableControl { AutoScroll: true } s && scrollable is null) scrollable = s;
        }
        return scrollable;
    }

    public void Dispose()
    {
        Stop(consume: false);
        _timer.Dispose();
    }

    /// <summary>
    /// The icon itself: a small, click-through, never-activated window drawn with per-pixel transparency (a layered
    /// window), so the disc's soft edge shows the window behind it rather than a coloured fringe.
    /// </summary>
    private sealed class GlyphWindow : Form
    {
        public const int SizePx = 32;

        public GlyphWindow()
        {
            FormBorderStyle = FormBorderStyle.None;
            StartPosition = FormStartPosition.Manual;
            ShowInTaskbar = false;
            TopMost = true;
            Size = new Size(SizePx, SizePx);
            SetStyle(ControlStyles.Opaque, true);
        }

        protected override bool ShowWithoutActivation => true;

        protected override CreateParams CreateParams
        {
            get
            {
                var cp = base.CreateParams;
                cp.ExStyle |= 0x00000080; // WS_EX_TOOLWINDOW: no taskbar entry, no Alt+Tab
                cp.ExStyle |= 0x00000020; // WS_EX_TRANSPARENT: the mouse goes straight through it
                cp.ExStyle |= 0x00080000; // WS_EX_LAYERED: drawn with per-pixel transparency
                cp.ExStyle |= 0x08000000; // WS_EX_NOACTIVATE
                return cp;
            }
        }

        public void ShowAt(Point screen)
        {
            Location = screen;
            Show();
            PaintLayered();
        }

        protected override void OnPaintBackground(PaintEventArgs e) { /* the layered picture is the whole window */ }

        protected override void OnPaint(PaintEventArgs e) { /* likewise */ }

        private void PaintLayered()
        {
            using var image = Draw();
            IntPtr screen = Native.GetDC(IntPtr.Zero);
            IntPtr memory = Native.CreateCompatibleDC(screen);
            IntPtr bitmap = image.GetHbitmap(Color.FromArgb(0));
            IntPtr old = Native.SelectObject(memory, bitmap);
            try
            {
                var size = new Native.Size(image.Width, image.Height);
                var from = new Native.Point(0, 0);
                var at = new Native.Point(Location.X, Location.Y);
                var blend = new Native.Blend { Alpha = 255 }; // AC_SRC_OVER, AC_SRC_ALPHA
                Native.UpdateLayeredWindow(Handle, screen, ref at, ref size, memory, ref from, 0, ref blend, 2);
            }
            finally
            {
                Native.SelectObject(memory, old);
                Native.DeleteObject(bitmap);
                Native.DeleteDC(memory);
                Native.ReleaseDC(IntPtr.Zero, screen);
            }
        }

        private static Bitmap Draw()
        {
            // Premultiplied, as a layered window's pixels must be.
            var bmp = new Bitmap(SizePx, SizePx, System.Drawing.Imaging.PixelFormat.Format32bppPArgb);
            using var g = Graphics.FromImage(bmp);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);
            using var disc = new SolidBrush(Color.FromArgb(235, 214, 214, 214));
            g.FillEllipse(disc, 1.5f, 1.5f, SizePx - 3f, SizePx - 3f);
            using var ink = new Pen(Color.FromArgb(255, 46, 46, 46), 2.6f)
            {
                StartCap = LineCap.Round,
                EndCap = LineCap.Round,
                LineJoin = LineJoin.Round,
            };
            g.DrawLines(ink, new[] { new PointF(10.5f, 13.5f), new PointF(16f, 8f), new PointF(21.5f, 13.5f) });
            g.DrawLines(ink, new[] { new PointF(10.5f, 18.5f), new PointF(16f, 24f), new PointF(21.5f, 18.5f) });
            using var dot = new SolidBrush(Color.FromArgb(255, 46, 46, 46));
            g.FillEllipse(dot, 14.4f, 14.4f, 3.2f, 3.2f);
            return bmp;
        }

        private static class Native
        {
            [StructLayout(LayoutKind.Sequential)]
            internal struct Point(int x, int y)
            {
                public int X = x, Y = y;
            }

            [StructLayout(LayoutKind.Sequential)]
            internal struct Size(int w, int h)
            {
                public int Width = w, Height = h;
            }

            [StructLayout(LayoutKind.Sequential, Pack = 1)]
            internal struct Blend
            {
                public byte Op;
                public byte Flags;
                public byte Alpha;
                public byte Format;

                public Blend()
                {
                    Op = 0;      // AC_SRC_OVER
                    Flags = 0;
                    Alpha = 255;
                    Format = 1;  // AC_SRC_ALPHA
                }
            }

            [DllImport("user32.dll")]
            internal static extern IntPtr GetDC(IntPtr hwnd);

            [DllImport("user32.dll")]
            internal static extern int ReleaseDC(IntPtr hwnd, IntPtr dc);

            [DllImport("user32.dll", SetLastError = true)]
            [return: MarshalAs(UnmanagedType.Bool)]
            internal static extern bool UpdateLayeredWindow(IntPtr hwnd, IntPtr dstDc, ref Point dst, ref Size size,
                IntPtr srcDc, ref Point src, int key, ref Blend blend, int flags);

            [DllImport("gdi32.dll")]
            internal static extern IntPtr CreateCompatibleDC(IntPtr dc);

            [DllImport("gdi32.dll")]
            [return: MarshalAs(UnmanagedType.Bool)]
            internal static extern bool DeleteDC(IntPtr dc);

            [DllImport("gdi32.dll")]
            internal static extern IntPtr SelectObject(IntPtr dc, IntPtr obj);

            [DllImport("gdi32.dll")]
            [return: MarshalAs(UnmanagedType.Bool)]
            internal static extern bool DeleteObject(IntPtr obj);
        }
    }
}
