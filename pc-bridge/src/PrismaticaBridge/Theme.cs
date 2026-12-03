global using PrismaticaBridge.Core.Theming;
using System.Runtime.InteropServices;
using Microsoft.Win32;

namespace PrismaticaBridge;

/// <summary>How <see cref="Theme.Apply"/> treats a control beyond its type (stored in <see cref="Control.Tag"/>).</summary>
internal enum ThemeRole
{
    Default,
    /// <summary>Secondary text.</summary>
    Muted,
    /// <summary>A raised panel (the now-playing card) and everything on it.</summary>
    Surface,
    /// <summary>A borderless glyph button on the surface (transport controls).</summary>
    IconButton,
    /// <summary>The main transport button: accent filled.</summary>
    AccentButton,
}

/// <summary>
/// Light and dark looks, following Windows' app theme (Settings → Personalization → Colors → "Choose your app mode"),
/// in the colour scheme chosen (<see cref="Scheme"/>; the palettes are data in Core's ColorSchemes). Applied
/// recursively to a control tree, to the title bar (DWM) and to context menus.
/// </summary>
internal static class Theme
{
    /// <summary>Prism's light palette (a control's look before the window themes it).</summary>
    public static Palette Light => ColorSchemes.Prism.Light;

    /// <summary>Prism's dark palette.</summary>
    public static Palette Dark => ColorSchemes.Prism.DarkVariants[0].Palette;

    /// <summary>Overrides Windows' setting (tools/ScreenshotForm draws both looks).</summary>
    public static bool? ForcedDark { get; set; }

    /// <summary>The colour scheme (and dark variant) chosen in the settings.</summary>
    public static ColorSchemeChoice Scheme { get; set; } = new();

    /// <summary>Whether the app is dark now (Windows' app mode, unless forced).</summary>
    public static bool IsDark => ForcedDark ?? WindowsUsesDarkApps();

    /// <summary>The palette for Windows' current app mode in the chosen scheme.</summary>
    public static Palette Current => ColorSchemes.PaletteFor(Scheme, IsDark);

    /// <summary>HKCU\...\Themes\Personalize AppsUseLightTheme = 0 means dark. Missing or unreadable: light.</summary>
    public static bool WindowsUsesDarkApps()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize");
            return key?.GetValue("AppsUseLightTheme") is int v && v == 0;
        }
        catch (Exception)
        {
            return false;
        }
    }

    public static ThemeRole RoleOf(Control c) => c.Tag is ThemeRole r ? r : ThemeRole.Default;

    public static T WithRole<T>(this T control, ThemeRole role) where T : Control
    {
        control.Tag = role;
        return control;
    }

    public static Color Blend(Color top, Color bottom, double amount) => ColorMath.Blend(top, bottom, amount);

    /// <summary>Colours <paramref name="root"/> and everything in it.</summary>
    public static void Apply(Control root, Palette p) => Apply(root, p, onSurface: false);

    private static void Apply(Control c, Palette p, bool onSurface)
    {
        var role = RoleOf(c);
        if (role == ThemeRole.Surface) onSurface = true;
        Color back = onSurface ? p.Surface : p.Background;

        switch (c)
        {
            case Form f:
                f.BackColor = p.Background;
                f.ForeColor = p.Text;
                break;
            case Button b:
                StyleButton(b, p, role, back);
                break;
            case RoundCheckBox rcb:
                rcb.Palette = p;
                rcb.BackColor = back;
                rcb.ForeColor = p.Text;
                rcb.Invalidate();
                break;
            case CheckBox cb:
                cb.BackColor = back;
                cb.ForeColor = p.Text;
                // The system (visual styles) check box is always light; a flat one takes the palette.
                cb.FlatStyle = p.Dark ? FlatStyle.Flat : FlatStyle.Standard;
                cb.FlatAppearance.BorderColor = p.Muted;
                cb.FlatAppearance.CheckedBackColor = p.ButtonBack;
                cb.FlatAppearance.MouseOverBackColor = p.ButtonHover;
                cb.FlatAppearance.MouseDownBackColor = p.ButtonPressed;
                break;
            case ProgressLine bar:
                bar.BackColor = back;
                bar.TrackColor = p.Track;
                bar.FillColor = p.Accent;
                break;
            case PrismSlider slider:
                slider.BackColor = back;
                slider.TrackColor = p.Track;
                slider.FillColor = p.Accent;
                slider.DisabledFillColor = p.Muted;
                break;
            case QueueList list:
                // Owner-drawn rows take the palette; the scrollbar is Windows' (dark Explorer look in dark mode).
                list.Palette = p;
                list.BackColor = back;
                list.ForeColor = p.Text;
                ApplyScrollBars(list, p.Dark);
                list.Invalidate();
                break;
            case SongList songs:
                songs.Palette = p;
                songs.BackColor = back;
                songs.ForeColor = p.Text;
                ApplyScrollBars(songs, p.Dark);
                songs.Invalidate();
                break;
            case PillBar pills:
                pills.Palette = p;
                pills.BackColor = back;
                pills.ForeColor = p.Text;
                pills.Invalidate();
                break;
            case TabStrip tabs:
                tabs.Palette = p;
                tabs.BackColor = back;
                tabs.ForeColor = p.Text;
                tabs.Invalidate();
                break;
            case LyricsView lyrics:
                lyrics.Palette = p;
                lyrics.BackColor = back;
                lyrics.ForeColor = p.Text;
                lyrics.Invalidate();
                break;
            case Toast toast:
                toast.Palette = p;
                toast.OuterColor = back;
                toast.BackColor = back;
                toast.Invalidate();
                break;
            case CoverView cover:
                cover.Palette = p;
                cover.OuterColor = back;
                cover.BackColor = back;
                cover.Invalidate();
                break;
            case ThemedComboBox dropdown:
                dropdown.Palette = p;
                dropdown.OuterColor = back;
                dropdown.BackColor = back;
                dropdown.ForeColor = p.Text;
                dropdown.Invalidate();
                break;
            case ComboBox combo:
                // The system's drop-down is light; a flat one takes the palette.
                combo.FlatStyle = p.Dark ? FlatStyle.Flat : FlatStyle.Standard;
                combo.BackColor = p.Dark ? p.ButtonBack : SystemColors.Window;
                combo.ForeColor = p.Dark ? p.Text : SystemColors.WindowText;
                break;
            case TextBox box:
                // A flat box: a step off the surface it sits on, with the palette's text.
                box.BackColor = p.Dark ? Blend(Color.White, back, 0.06) : Blend(Color.White, p.ButtonBack, 0.5);
                box.ForeColor = p.Text;
                box.BorderStyle = BorderStyle.FixedSingle;
                break;
            case LinkLabel link:
                // Links in the accent (Windows' blue doesn't read on a dark card).
                link.BackColor = back;
                link.ForeColor = p.Muted;
                link.LinkColor = link.VisitedLinkColor = p.Accent;
                link.ActiveLinkColor = Blend(p.Text, p.Accent, 0.3);
                break;
            case Label l:
                l.BackColor = back;
                l.ForeColor = role == ThemeRole.Muted ? p.Muted : p.Text;
                break;
            default:
                c.BackColor = back;
                c.ForeColor = p.Text;
                break;
        }
        // A scrolling panel's scrollbar is drawn by Windows: its dark Explorer look in dark mode.
        if (c is ScrollableControl { AutoScroll: true }) ApplyScrollBars(c, p.Dark);

        foreach (Control child in c.Controls) Apply(child, p, onSurface);
        // After its children (which the loop above restyles): the lyrics header's toggle shows its state in the accent.
        if (c is LyricsHeader header) header.ApplyPalette(p);
    }

    private static void StyleButton(Button b, Palette p, ThemeRole role, Color back)
    {
        if (b is RoundButton rb)
        {
            StyleRoundButton(rb, p, role, back);
            return;
        }
        switch (role)
        {
            case ThemeRole.IconButton:
                b.FlatStyle = FlatStyle.Flat;
                b.FlatAppearance.BorderSize = 0;
                b.UseVisualStyleBackColor = false;
                b.BackColor = back;
                b.ForeColor = p.Text;
                b.FlatAppearance.MouseOverBackColor = p.Dark ? p.ButtonHover : Blend(Color.Black, back, 0.06);
                b.FlatAppearance.MouseDownBackColor = p.Dark ? p.ButtonPressed : Blend(Color.Black, back, 0.12);
                break;
            case ThemeRole.AccentButton:
                b.FlatStyle = FlatStyle.Flat;
                b.FlatAppearance.BorderSize = 0;
                b.UseVisualStyleBackColor = false;
                b.BackColor = b.Enabled ? p.Accent : p.ButtonBack;
                b.ForeColor = p.OnAccent;
                b.FlatAppearance.MouseOverBackColor = Blend(Color.White, p.Accent, 0.14);
                b.FlatAppearance.MouseDownBackColor = Blend(Color.Black, p.Accent, 0.14);
                break;
            default:
                if (p.Dark)
                {
                    b.FlatStyle = FlatStyle.Flat;
                    b.UseVisualStyleBackColor = false;
                    b.BackColor = p.ButtonBack;
                    b.ForeColor = p.Text;
                    b.FlatAppearance.BorderSize = 1;
                    b.FlatAppearance.BorderColor = p.Border;
                    b.FlatAppearance.MouseOverBackColor = p.ButtonHover;
                    b.FlatAppearance.MouseDownBackColor = p.ButtonPressed;
                }
                else
                {
                    b.FlatStyle = FlatStyle.Standard;
                    b.UseVisualStyleBackColor = true;
                    b.ForeColor = SystemColors.ControlText;
                }
                break;
        }
    }

    /// <summary>
    /// A rounded button: transport glyphs on the surface (hover a rounded step off it), the accent-filled play button
    /// (rounder), and the plain ones raised with a 1 px edge, all in the palette (light mode too).
    /// </summary>
    private static void StyleRoundButton(RoundButton b, Palette p, ThemeRole role, Color back)
    {
        b.OuterColor = back;
        b.FocusColor = p.Text;
        b.DisabledForeColor = Blend(p.Muted, back, 0.6);
        switch (role)
        {
            case ThemeRole.IconButton:
                b.Radius = 8;
                b.BackColor = back;
                b.ForeColor = p.Text;
                b.TintColor = p.Text;
                b.BorderColor = Color.Empty;
                b.AccentFill = false;
                break;
            case ThemeRole.AccentButton:
                b.Radius = 12;
                b.BackColor = b.Enabled ? p.Accent : p.ButtonBack;
                b.ForeColor = p.OnAccent;
                b.TintColor = p.OnAccent;
                b.BorderColor = Color.Empty;
                b.AccentFill = true;
                break;
            default:
                b.Radius = 8;
                b.BackColor = p.ButtonBack;
                b.ForeColor = p.Text;
                b.TintColor = p.Text;
                b.BorderColor = p.Border;
                b.AccentFill = false;
                break;
        }
        b.Invalidate();
    }

    // ---- Title bar ----

    private const int DwmwaUseImmersiveDarkMode = 20;
    private const int DwmwaUseImmersiveDarkModeBefore20H1 = 19;

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    private const int DwmwaCaptionColor = 35, DwmwaTextColor = 36;
    private const int DwmwaColorDefault = unchecked((int)0xFFFFFFFF);

    /// <summary>Dark or light title bar (Windows 10 1809+; ignored where unsupported). Needs the window's handle.</summary>
    public static void ApplyTitleBar(Form form, bool dark) => ApplyTitleBar(form, dark, null);

    /// <summary>
    /// Dark or light title bar; with a palette other than Prism's, in its window colour and text (Windows 11; older
    /// Windows keep the plain dark or light one).
    /// </summary>
    public static void ApplyTitleBar(Form form, bool dark, Palette? palette)
    {
        if (!form.IsHandleCreated) return;
        int on = dark ? 1 : 0;
        try
        {
            if (DwmSetWindowAttribute(form.Handle, DwmwaUseImmersiveDarkMode, ref on, sizeof(int)) != 0)
                DwmSetWindowAttribute(form.Handle, DwmwaUseImmersiveDarkModeBefore20H1, ref on, sizeof(int));
            bool own = palette is not null && palette != Light && palette != Dark;
            int caption = own ? ColorRef(palette!.Background) : DwmwaColorDefault;
            int text = own ? ColorRef(palette!.Text) : DwmwaColorDefault;
            DwmSetWindowAttribute(form.Handle, DwmwaCaptionColor, ref caption, sizeof(int));
            DwmSetWindowAttribute(form.Handle, DwmwaTextColor, ref text, sizeof(int));
        }
        catch (Exception)
        {
            // dwmapi missing or the attribute unknown: keep the default title bar.
        }
    }

    /// <summary>A COLORREF (0x00BBGGRR).</summary>
    private static int ColorRef(Color c) => c.R | (c.G << 8) | (c.B << 16);

    // ---- Scrollbars ----

    [DllImport("uxtheme.dll", CharSet = CharSet.Unicode)]
    private static extern int SetWindowTheme(IntPtr hwnd, string? subAppName, string? subIdList);

    /// <summary>Dark or light scrollbars on <paramref name="c"/> (Windows 10 1809+), now and whenever its handle is made again.</summary>
    private static void ApplyScrollBars(Control c, bool dark)
    {
        void Set()
        {
            try { SetWindowTheme(c.Handle, dark ? "DarkMode_Explorer" : "Explorer", null); }
            catch (Exception) { /* uxtheme missing: the default scrollbar */ }
        }
        if (c.IsHandleCreated) Set();
        c.HandleCreated -= ScrollHandleCreated;
        c.HandleCreated += ScrollHandleCreated;
        ScrollDark[c] = dark;
        if (c.IsHandleCreated) c.Invalidate(true);
    }

    private static readonly Dictionary<Control, bool> ScrollDark = new();

    private static void ScrollHandleCreated(object? sender, EventArgs e)
    {
        if (sender is Control c && ScrollDark.TryGetValue(c, out bool dark))
        {
            try { SetWindowTheme(c.Handle, dark ? "DarkMode_Explorer" : "Explorer", null); }
            catch (Exception) { }
        }
    }

    // ---- Menus ----

    public static void ApplyMenu(ToolStrip menu, Palette p)
    {
        menu.Renderer = p.Dark ? new MenuRenderer(p) : new ToolStripProfessionalRenderer();
        menu.BackColor = p.Dark ? p.Surface : SystemColors.Menu;
        menu.ForeColor = p.Dark ? p.Text : SystemColors.MenuText;
        foreach (ToolStripItem item in menu.Items) item.ForeColor = menu.ForeColor;
    }

    private sealed class MenuRenderer : ToolStripProfessionalRenderer
    {
        private readonly Palette _p;

        public MenuRenderer(Palette p) : base(new MenuColors(p))
        {
            _p = p;
            RoundedEdges = false;
        }

        protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
        {
            e.TextColor = e.Item.Enabled ? _p.Text : Blend(_p.Muted, _p.Surface, 0.7);
            base.OnRenderItemText(e);
        }

        protected override void OnRenderArrow(ToolStripArrowRenderEventArgs e)
        {
            e.ArrowColor = _p.Text;
            base.OnRenderArrow(e);
        }
    }

    private sealed class MenuColors : ProfessionalColorTable
    {
        private readonly Palette _p;
        public MenuColors(Palette p) { _p = p; UseSystemColors = false; }

        private Color Hover => _p.ButtonHover;
        public override Color ToolStripDropDownBackground => _p.Surface;
        public override Color MenuBorder => _p.Border;
        public override Color MenuItemBorder => Hover;
        public override Color MenuItemSelected => Hover;
        public override Color MenuItemSelectedGradientBegin => Hover;
        public override Color MenuItemSelectedGradientEnd => Hover;
        public override Color MenuItemPressedGradientBegin => _p.ButtonPressed;
        public override Color MenuItemPressedGradientMiddle => _p.ButtonPressed;
        public override Color MenuItemPressedGradientEnd => _p.ButtonPressed;
        public override Color ImageMarginGradientBegin => _p.Surface;
        public override Color ImageMarginGradientMiddle => _p.Surface;
        public override Color ImageMarginGradientEnd => _p.Surface;
        public override Color SeparatorDark => _p.Border;
        public override Color SeparatorLight => _p.Surface;
        public override Color CheckBackground => Hover;
        public override Color CheckSelectedBackground => _p.ButtonPressed;
        public override Color CheckPressedBackground => _p.ButtonPressed;
    }
}
