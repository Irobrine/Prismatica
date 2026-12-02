using System.Drawing;
using System.Text.Json.Serialization;

namespace PrismaticaBridge.Core.Theming;

/// <summary>
/// The colours every control is drawn with (its roles). A colour scheme gives one per variant: its light one and its
/// dark ones; the app's light/dark mode picks which.
/// </summary>
public sealed record Palette(
    bool Dark,
    Color Background,
    Color Surface,
    Color Text,
    Color Muted,
    Color Accent,
    Color OnAccent,
    Color Border,
    Color ButtonBack,
    Color ButtonHover,
    Color ButtonPressed,
    Color Track)
{
    /// <summary>The accent mixed over the surface: a toggle that is on.</summary>
    public Color AccentTint => ColorMath.Blend(Accent, Surface, Dark ? 0.28 : 0.16);

    /// <summary>A dropdown's popup and similar raised layers: a step lighter than the card (darker in light mode).</summary>
    public Color Raised => Dark ? ColorMath.Blend(Color.White, Surface, 0.05) : ColorMath.Blend(Color.White, Surface, 0.6);

    /// <summary>The 1 px edge of a dropdown or a field: a little off its fill.</summary>
    public Color FieldBorder => ColorMath.Blend(Text, ButtonBack, Dark ? 0.14 : 0.16);
}

public static class ColorMath
{
    public static Color Blend(Color top, Color bottom, double amount) => Color.FromArgb(
        (int)Math.Round(top.R * amount + bottom.R * (1 - amount)),
        (int)Math.Round(top.G * amount + bottom.G * (1 - amount)),
        (int)Math.Round(top.B * amount + bottom.B * (1 - amount)));

    /// <summary>Relative luminance (sRGB, WCAG), 0 black .. 1 white.</summary>
    public static double Luminance(Color c)
    {
        static double Lin(int v)
        {
            double s = v / 255.0;
            return s <= 0.03928 ? s / 12.92 : Math.Pow((s + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * Lin(c.R) + 0.7152 * Lin(c.G) + 0.0722 * Lin(c.B);
    }

    public static double Contrast(Color a, Color b)
    {
        double la = Luminance(a), lb = Luminance(b);
        return (Math.Max(la, lb) + 0.05) / (Math.Min(la, lb) + 0.05);
    }

    /// <summary>Opaque colour from 0xRRGGBB.</summary>
    public static Color Rgb(int rgb) => Color.FromArgb(255, (rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
}

/// <summary>
/// One variant of a scheme as the phone defines it (its colours, as data): surfaces, text, outline and accents.
/// <see cref="ToPalette"/> maps it onto the app's roles.
/// </summary>
public sealed record SchemeVariant(
    string Id,
    string Name,
    bool Dark,
    Color Background,
    Color SurfaceLow,
    Color SurfaceHigh,
    Color Foreground,
    Color Subtext,
    Color Outline,
    Color Accent,
    Color Accent2,
    Color Accent3,
    Color Error)
{
    /// <summary>
    /// The roles: the window is the background, cards the low surface, buttons and fields the high surface (hover and
    /// pressed: the text mixed in a little), secondary text the subtext, borders and slider tracks the outline, and the
    /// accent as is, with white or the background on it, whichever reads better.
    /// </summary>
    public Palette ToPalette() => new(
        Dark: Dark,
        Background: Background,
        Surface: SurfaceLow,
        Text: Foreground,
        Muted: Subtext,
        Accent: Accent,
        OnAccent: ColorMath.Contrast(Color.White, Accent) >= ColorMath.Contrast(Background, Accent) ? Color.White : Background,
        Border: Outline,
        ButtonBack: SurfaceHigh,
        ButtonHover: ColorMath.Blend(Foreground, SurfaceHigh, Dark ? 0.08 : 0.07),
        ButtonPressed: ColorMath.Blend(Foreground, SurfaceHigh, Dark ? 0.16 : 0.14),
        Track: Outline);
}

/// <summary>A palette to pick for the dark mode (a scheme may have several, like Kanagawa's Wave and Dragon).</summary>
public sealed record DarkVariant(string Id, string Name, Palette Palette);

/// <summary>A colour scheme: its light palette and its dark ones (the first is the default).</summary>
public sealed record ColorScheme(string Id, string Name, Palette Light, IReadOnlyList<DarkVariant> DarkVariants)
{
    public DarkVariant DarkVariantOf(string? id) => DarkVariants.FirstOrDefault(v => v.Id == id) ?? DarkVariants[0];
}

/// <summary>The schemes the app has, as data. More are added here.</summary>
public static class ColorSchemes
{
    public const string PrismId = "prism";
    public const string KanagawaId = "kanagawa";

    /// <summary>Prism: the app's own colours (Windows 11's greys with the violet accent).</summary>
    public static readonly ColorScheme Prism = new(PrismId, "Prism",
        new Palette(
            Dark: false,
            Background: Color.FromArgb(0xF3, 0xF3, 0xF3),
            Surface: Color.White,
            Text: Color.FromArgb(0x1B, 0x1B, 0x1B),
            Muted: Color.FromArgb(0x5F, 0x5F, 0x5F),
            Accent: Color.FromArgb(0x63, 0x45, 0xE6),
            OnAccent: Color.White,
            Border: Color.FromArgb(0xD1, 0xD1, 0xD1),
            ButtonBack: Color.FromArgb(0xFB, 0xFB, 0xFB),
            ButtonHover: Color.FromArgb(0xEA, 0xEA, 0xEA),
            ButtonPressed: Color.FromArgb(0xDD, 0xDD, 0xDD),
            Track: Color.FromArgb(0xD6, 0xD6, 0xD6)),
        new[]
        {
            new DarkVariant("dark", "Dark", new Palette(
                Dark: true,
                Background: Color.FromArgb(0x20, 0x20, 0x20),
                Surface: Color.FromArgb(0x2B, 0x2B, 0x2B),
                Text: Color.FromArgb(0xF3, 0xF3, 0xF3),
                Muted: Color.FromArgb(0xA0, 0xA0, 0xA0),
                Accent: Color.FromArgb(0x7C, 0x5C, 0xFF),
                OnAccent: Color.White,
                Border: Color.FromArgb(0x5A, 0x5A, 0x5A),
                ButtonBack: Color.FromArgb(0x2D, 0x2D, 0x2D),
                ButtonHover: Color.FromArgb(0x3C, 0x3C, 0x3C),
                ButtonPressed: Color.FromArgb(0x48, 0x48, 0x48),
                Track: Color.FromArgb(0x4A, 0x4A, 0x4A))),
        });

    // Kanagawa, with the phone's exact values.
    public static readonly SchemeVariant KanagawaLotus = new("lotus", "Lotus", false,
        Background: ColorMath.Rgb(0xF2ECBC), SurfaceLow: ColorMath.Rgb(0xE7DBA0), SurfaceHigh: ColorMath.Rgb(0xE4D794),
        Foreground: ColorMath.Rgb(0x545464), Subtext: ColorMath.Rgb(0x716E61), Outline: ColorMath.Rgb(0xA09CAC),
        Accent: ColorMath.Rgb(0x4D699B), Accent2: ColorMath.Rgb(0xB35B79), Accent3: ColorMath.Rgb(0x6F894E), Error: ColorMath.Rgb(0xE82424));

    public static readonly SchemeVariant KanagawaWave = new("wave", "Wave", true,
        Background: ColorMath.Rgb(0x1F1F28), SurfaceLow: ColorMath.Rgb(0x2A2A37), SurfaceHigh: ColorMath.Rgb(0x363646),
        Foreground: ColorMath.Rgb(0xDCD7BA), Subtext: ColorMath.Rgb(0xC8C093), Outline: ColorMath.Rgb(0x54546D),
        Accent: ColorMath.Rgb(0x7E9CD8), Accent2: ColorMath.Rgb(0xD27E99), Accent3: ColorMath.Rgb(0x98BB6C), Error: ColorMath.Rgb(0xE82424));

    public static readonly SchemeVariant KanagawaDragon = new("dragon", "Dragon", true,
        Background: ColorMath.Rgb(0x181616), SurfaceLow: ColorMath.Rgb(0x282727), SurfaceHigh: ColorMath.Rgb(0x393836),
        Foreground: ColorMath.Rgb(0xC5C9C5), Subtext: ColorMath.Rgb(0xA6A69C), Outline: ColorMath.Rgb(0x625E5A),
        Accent: ColorMath.Rgb(0x8BA4B0), Accent2: ColorMath.Rgb(0xA292A3), Accent3: ColorMath.Rgb(0x87A987), Error: ColorMath.Rgb(0xE82424));

    public static readonly ColorScheme Kanagawa = new(KanagawaId, "Kanagawa", KanagawaLotus.ToPalette(), new[]
    {
        new DarkVariant(KanagawaWave.Id, KanagawaWave.Name, KanagawaWave.ToPalette()),
        new DarkVariant(KanagawaDragon.Id, KanagawaDragon.Name, KanagawaDragon.ToPalette()),
    });

    /// <summary>In the order the setting lists them; the first is the default.</summary>
    public static readonly IReadOnlyList<ColorScheme> All = new[] { Prism, Kanagawa };

    public static ColorScheme Find(string? id) => All.FirstOrDefault(s => s.Id == id) ?? Prism;

    /// <summary>The palette for a choice and the app's mode.</summary>
    public static Palette PaletteFor(ColorSchemeChoice choice, bool dark)
    {
        var scheme = Find(choice.Scheme);
        return dark ? scheme.DarkVariantOf(choice.DarkVariant).Palette : scheme.Light;
    }
}

/// <summary>The colour scheme setting (settings.json): the scheme, and which of its dark variants the dark mode uses.</summary>
public sealed class ColorSchemeChoice
{
    public string Scheme { get; set; } = ColorSchemes.PrismId;

    /// <summary>One of the scheme's dark variants (null: its first).</summary>
    public string? DarkVariant { get; set; }

    /// <summary>An unknown scheme or variant (a newer or edited file) falls back to the defaults.</summary>
    public ColorSchemeChoice Sanitized()
    {
        var scheme = ColorSchemes.Find(Scheme);
        string variant = scheme.DarkVariantOf(DarkVariant).Id;
        return new ColorSchemeChoice { Scheme = scheme.Id, DarkVariant = variant };
    }

    [JsonIgnore]
    public ColorScheme SchemeInfo => ColorSchemes.Find(Scheme);
}
