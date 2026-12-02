using System.Drawing;
using System.Text.Json;
using PrismaticaBridge.Core.Theming;

namespace PrismaticaBridge.Tests;

public class ColorSchemeSettingsTests
{
    /// <summary>The shape of settings.json around the scheme (AppSettings uses the default serializer).</summary>
    private sealed class SettingsFile
    {
        public int? VolumePercent { get; set; }
        public ColorSchemeChoice Colors { get; set; } = new();
    }

    [Fact]
    public void Default_IsPrism()
    {
        var c = new ColorSchemeChoice().Sanitized();
        Assert.Equal("prism", c.Scheme);
        Assert.Same(ColorSchemes.Prism, c.SchemeInfo);
        Assert.Equal(ColorSchemes.Prism.Light, ColorSchemes.PaletteFor(c, dark: false));
        Assert.Equal(ColorSchemes.Prism.DarkVariants[0].Palette, ColorSchemes.PaletteFor(c, dark: true));
    }

    [Fact]
    public void RoundTrip_WithTheDarkVariant()
    {
        var json = JsonSerializer.Serialize(new SettingsFile { VolumePercent = 40, Colors = new ColorSchemeChoice { Scheme = "kanagawa", DarkVariant = "dragon" } });
        Assert.Contains("\"Scheme\":\"kanagawa\"", json);
        var back = JsonSerializer.Deserialize<SettingsFile>(json)!.Colors.Sanitized();
        Assert.Equal(("kanagawa", "dragon"), (back.Scheme, back.DarkVariant));
        Assert.Equal(ColorSchemes.KanagawaDragon.ToPalette(), ColorSchemes.PaletteFor(back, dark: true));
        Assert.Equal(ColorSchemes.KanagawaLotus.ToPalette(), ColorSchemes.PaletteFor(back, dark: false)); // light: Lotus
    }

    [Fact]
    public void AnOlderFile_WithoutTheScheme_IsPrism()
    {
        var back = JsonSerializer.Deserialize<SettingsFile>("{\"VolumePercent\": 12}")!;
        Assert.Equal("prism", back.Colors.Sanitized().Scheme);
    }

    [Fact]
    public void UnknownValues_FallBack()
    {
        var unknownScheme = new ColorSchemeChoice { Scheme = "monokai", DarkVariant = "dragon" }.Sanitized();
        Assert.Equal(("prism", "dark"), (unknownScheme.Scheme, unknownScheme.DarkVariant));
        var unknownVariant = new ColorSchemeChoice { Scheme = "kanagawa", DarkVariant = "abyss" }.Sanitized();
        Assert.Equal(("kanagawa", "wave"), (unknownVariant.Scheme, unknownVariant.DarkVariant)); // Wave: the default dark
        var nulls = JsonSerializer.Deserialize<SettingsFile>("{\"Colors\": {\"Scheme\": null, \"DarkVariant\": null}}")!;
        Assert.Equal("prism", nulls.Colors.Sanitized().Scheme);
    }

    [Fact]
    public void Schemes_AreListedPrismFirst_WithUniqueIds()
    {
        Assert.Equal(new[] { "prism", "catppuccin", "tokyo_night", "rose_pine", "everforest", "gruvbox", "nord", "dracula", "kanagawa", "solarized", "ayu" }, ColorSchemes.All.Select(s => s.Id));
        Assert.Equal(new[] { "wave", "dragon" }, ColorSchemes.Kanagawa.DarkVariants.Select(v => v.Id));
        Assert.All(ColorSchemes.All, s =>
        {
            Assert.All(s.LightVariants, v => Assert.False(v.Palette.Dark));
            Assert.All(s.DarkVariants, v => Assert.True(v.Palette.Dark));
        });
    }
}

public class PaletteMappingTests
{
    private static Color Rgb(int rgb) => Color.FromArgb(255, (rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);

    [Fact]
    public void Wave_MapsOntoTheRoles()
    {
        var p = ColorSchemes.KanagawaWave.ToPalette();
        Assert.True(p.Dark);
        Assert.Equal(Rgb(0x1F1F28), p.Background);    // the window
        Assert.Equal(Rgb(0x2A2A37), p.Surface);       // cards, lists
        Assert.Equal(Rgb(0x363646), p.ButtonBack);    // buttons, fields
        Assert.Equal(Rgb(0xDCD7BA), p.Text);
        Assert.Equal(Rgb(0xC8C093), p.Muted);
        Assert.Equal(Rgb(0x54546D), p.Border);
        Assert.Equal(Rgb(0x54546D), p.Track);
        Assert.Equal(Rgb(0x7E9CD8), p.Accent);        // selection, karaoke, sliders, pills
    }

    [Fact]
    public void Lotus_IsTheLightVariant_WithItsValues()
    {
        var p = ColorSchemes.Kanagawa.Light;
        Assert.False(p.Dark);
        Assert.Equal((Rgb(0xF2ECBC), Rgb(0xE7DBA0), Rgb(0xE4D794)), (p.Background, p.Surface, p.ButtonBack));
        Assert.Equal((Rgb(0x545464), Rgb(0x716E61), Rgb(0xA09CAC), Rgb(0x4D699B)), (p.Text, p.Muted, p.Border, p.Accent));
    }

    [Fact]
    public void Dragon_HasItsOwnValues()
    {
        var p = ColorSchemes.Kanagawa.DarkVariantOf("dragon").Palette;
        Assert.Equal((Rgb(0x181616), Rgb(0x282727), Rgb(0x393836)), (p.Background, p.Surface, p.ButtonBack));
        Assert.Equal((Rgb(0xC5C9C5), Rgb(0xA6A69C), Rgb(0x625E5A), Rgb(0x8BA4B0)), (p.Text, p.Muted, p.Border, p.Accent));
    }

    [Fact]
    public void HoverAndPressed_StepAwayFromTheButtonFill_TowardsTheText()
    {
        foreach (var v in new[] { ColorSchemes.KanagawaLotus, ColorSchemes.KanagawaWave, ColorSchemes.KanagawaDragon })
        {
            var p = v.ToPalette();
            double Dist(Color a, Color b) => Math.Abs(a.R - b.R) + Math.Abs(a.G - b.G) + Math.Abs(a.B - b.B);
            Assert.True(Dist(p.ButtonHover, p.Text) < Dist(p.ButtonBack, p.Text));
            Assert.True(Dist(p.ButtonPressed, p.Text) < Dist(p.ButtonHover, p.Text));
        }
    }

    [Fact]
    public void TextOnTheAccent_IsTheMoreReadableOfWhiteAndTheBackground()
    {
        foreach (var v in new[] { ColorSchemes.KanagawaLotus, ColorSchemes.KanagawaWave, ColorSchemes.KanagawaDragon })
        {
            var p = v.ToPalette();
            var other = p.OnAccent.ToArgb() == Color.White.ToArgb() ? v.Background : Color.White;
            Assert.True(ColorMath.Contrast(p.OnAccent, p.Accent) >= ColorMath.Contrast(other, p.Accent));
        }
        // Wave's light blue accent: dark text on it; Lotus' deep blue: white.
        Assert.Equal(Rgb(0x1F1F28), ColorSchemes.KanagawaWave.ToPalette().OnAccent);
        Assert.Equal(Color.White.ToArgb(), ColorSchemes.KanagawaLotus.ToPalette().OnAccent.ToArgb());
    }

    [Fact]
    public void Prism_KeepsTodaysColours()
    {
        Assert.Equal(Color.FromArgb(0x63, 0x45, 0xE6), ColorSchemes.Prism.Light.Accent);
        Assert.Equal(Color.FromArgb(0x20, 0x20, 0x20), ColorSchemes.Prism.DarkVariants[0].Palette.Background);
        Assert.Equal(Color.FromArgb(0x7C, 0x5C, 0xFF), ColorSchemes.Prism.DarkVariants[0].Palette.Accent);
    }

    [Fact]
    public void PhoneSchemes_HaveThePhonesDefaultsAndValues()
    {
        Assert.Equal("mocha", ColorSchemes.Catppuccin.DarkVariants[0].Id);
        Assert.Equal("latte", ColorSchemes.Catppuccin.LightVariants[0].Id);
        Assert.Equal("day", ColorSchemes.TokyoNight.LightVariants[0].Id);
        Assert.Equal("night", ColorSchemes.TokyoNight.DarkVariants[0].Id);
        Assert.Equal("dracula", ColorSchemes.Dracula.DarkVariants[0].Id);
        Assert.Equal("alucard", ColorSchemes.Dracula.LightVariants[0].Id);
        Assert.Equal(ColorMath.Rgb(0x1E1E2E), ColorSchemes.CatppuccinMocha.Background);
        Assert.Equal(ColorMath.Rgb(0xCBA6F7), ColorSchemes.CatppuccinMocha.Accent);
        Assert.Equal(27, ColorSchemes.All.Skip(1).Sum(s => s.LightVariants.Count + s.DarkVariants.Count));
    }

    [Fact]
    public void LightVariant_IsKept_AndUnknownFallsBack()
    {
        var c = new ColorSchemeChoice { Scheme = ColorSchemes.TokyoNightId, LightVariant = "nope", DarkVariant = "storm" }.Sanitized();
        Assert.Equal("day", c.LightVariant);
        Assert.Equal("storm", c.DarkVariant);
        Assert.Equal(ColorSchemes.TokyoNightStorm.ToPalette(), ColorSchemes.PaletteFor(c, dark: true));
        Assert.Equal(ColorSchemes.TokyoNightDay.ToPalette(), ColorSchemes.PaletteFor(c, dark: false));
    }
}
