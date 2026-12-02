// Generated from app/src/main/java/com/prism/music/data/prefs/SchemeFamily.kt (the phone's color schemes): every
// scheme but Prism, with the phone's exact palettes, names and default variants. Don't edit by hand: generate again.
namespace PrismaticaBridge.Core.Theming;

public static partial class ColorSchemes
{
    // Catppuccin
    public const string CatppuccinId = "catppuccin";
    public static readonly SchemeVariant CatppuccinLatte = new("latte", "Latte", false,
        Background: ColorMath.Rgb(0xEFF1F5), SurfaceLow: ColorMath.Rgb(0xE6E9EF), SurfaceHigh: ColorMath.Rgb(0xCCD0DA), Foreground: ColorMath.Rgb(0x4C4F69), Subtext: ColorMath.Rgb(0x5C5F77), Outline: ColorMath.Rgb(0xACB0BE), Accent: ColorMath.Rgb(0x8839EF), Accent2: ColorMath.Rgb(0x1E66F5), Accent3: ColorMath.Rgb(0x40A02B), Error: ColorMath.Rgb(0xD20F39));
    public static readonly SchemeVariant CatppuccinFrappe = new("frappe", "Frappé", true,
        Background: ColorMath.Rgb(0x303446), SurfaceLow: ColorMath.Rgb(0x292C3C), SurfaceHigh: ColorMath.Rgb(0x414559), Foreground: ColorMath.Rgb(0xC6D0F5), Subtext: ColorMath.Rgb(0xB5BFE2), Outline: ColorMath.Rgb(0x626880), Accent: ColorMath.Rgb(0xCA9EE6), Accent2: ColorMath.Rgb(0x8CAAEE), Accent3: ColorMath.Rgb(0xA6D189), Error: ColorMath.Rgb(0xE78284));
    public static readonly SchemeVariant CatppuccinMacchiato = new("macchiato", "Macchiato", true,
        Background: ColorMath.Rgb(0x24273A), SurfaceLow: ColorMath.Rgb(0x1E2030), SurfaceHigh: ColorMath.Rgb(0x363A4F), Foreground: ColorMath.Rgb(0xCAD3F5), Subtext: ColorMath.Rgb(0xB8C0E0), Outline: ColorMath.Rgb(0x5B6078), Accent: ColorMath.Rgb(0xC6A0F6), Accent2: ColorMath.Rgb(0x8AADF4), Accent3: ColorMath.Rgb(0xA6DA95), Error: ColorMath.Rgb(0xED8796));
    public static readonly SchemeVariant CatppuccinMocha = new("mocha", "Mocha", true,
        Background: ColorMath.Rgb(0x1E1E2E), SurfaceLow: ColorMath.Rgb(0x181825), SurfaceHigh: ColorMath.Rgb(0x313244), Foreground: ColorMath.Rgb(0xCDD6F4), Subtext: ColorMath.Rgb(0xBAC2DE), Outline: ColorMath.Rgb(0x585B70), Accent: ColorMath.Rgb(0xCBA6F7), Accent2: ColorMath.Rgb(0x89B4FA), Accent3: ColorMath.Rgb(0xA6E3A1), Error: ColorMath.Rgb(0xF38BA8));
    public static readonly ColorScheme Catppuccin = new(CatppuccinId, "Catppuccin", new[] { CatppuccinLatte.AsVariant() }, new[] { CatppuccinMocha.AsVariant(), CatppuccinFrappe.AsVariant(), CatppuccinMacchiato.AsVariant() });

    // Tokyo Night
    public const string TokyoNightId = "tokyo_night";
    public static readonly SchemeVariant TokyoNightDay = new("day", "Day", false,
        Background: ColorMath.Rgb(0xE1E2E7), SurfaceLow: ColorMath.Rgb(0xD0D5E3), SurfaceHigh: ColorMath.Rgb(0xC4C8DA), Foreground: ColorMath.Rgb(0x3760BF), Subtext: ColorMath.Rgb(0x6172B0), Outline: ColorMath.Rgb(0xA8AECB), Accent: ColorMath.Rgb(0x2E7DE9), Accent2: ColorMath.Rgb(0x9854F1), Accent3: ColorMath.Rgb(0x587539), Error: ColorMath.Rgb(0xF52A65));
    public static readonly SchemeVariant TokyoNightNight = new("night", "Night", true,
        Background: ColorMath.Rgb(0x1A1B26), SurfaceLow: ColorMath.Rgb(0x16161E), SurfaceHigh: ColorMath.Rgb(0x292E42), Foreground: ColorMath.Rgb(0xC0CAF5), Subtext: ColorMath.Rgb(0xA9B1D6), Outline: ColorMath.Rgb(0x3B4261), Accent: ColorMath.Rgb(0x7AA2F7), Accent2: ColorMath.Rgb(0xBB9AF7), Accent3: ColorMath.Rgb(0x9ECE6A), Error: ColorMath.Rgb(0xF7768E));
    public static readonly SchemeVariant TokyoNightStorm = new("storm", "Storm", true,
        Background: ColorMath.Rgb(0x24283B), SurfaceLow: ColorMath.Rgb(0x1F2335), SurfaceHigh: ColorMath.Rgb(0x292E42), Foreground: ColorMath.Rgb(0xC0CAF5), Subtext: ColorMath.Rgb(0xA9B1D6), Outline: ColorMath.Rgb(0x3B4261), Accent: ColorMath.Rgb(0x7AA2F7), Accent2: ColorMath.Rgb(0xBB9AF7), Accent3: ColorMath.Rgb(0x9ECE6A), Error: ColorMath.Rgb(0xF7768E));
    public static readonly SchemeVariant TokyoNightMoon = new("moon", "Moon", true,
        Background: ColorMath.Rgb(0x222436), SurfaceLow: ColorMath.Rgb(0x1E2030), SurfaceHigh: ColorMath.Rgb(0x2F334D), Foreground: ColorMath.Rgb(0xC8D3F5), Subtext: ColorMath.Rgb(0x828BB8), Outline: ColorMath.Rgb(0x3B4261), Accent: ColorMath.Rgb(0x82AAFF), Accent2: ColorMath.Rgb(0xC099FF), Accent3: ColorMath.Rgb(0xC3E88D), Error: ColorMath.Rgb(0xFF757F));
    public static readonly ColorScheme TokyoNight = new(TokyoNightId, "Tokyo Night", new[] { TokyoNightDay.AsVariant() }, new[] { TokyoNightNight.AsVariant(), TokyoNightStorm.AsVariant(), TokyoNightMoon.AsVariant() });

    // Rosé Pine
    public const string RosePineId = "rose_pine";
    public static readonly SchemeVariant RosePineDawn = new("dawn", "Dawn", false,
        Background: ColorMath.Rgb(0xFAF4ED), SurfaceLow: ColorMath.Rgb(0xFFFAF3), SurfaceHigh: ColorMath.Rgb(0xF2E9E1), Foreground: ColorMath.Rgb(0x464261), Subtext: ColorMath.Rgb(0x797593), Outline: ColorMath.Rgb(0x9893A5), Accent: ColorMath.Rgb(0x907AA9), Accent2: ColorMath.Rgb(0xD7827E), Accent3: ColorMath.Rgb(0x56949F), Error: ColorMath.Rgb(0xB4637A));
    public static readonly SchemeVariant RosePineMain = new("main", "Main", true,
        Background: ColorMath.Rgb(0x191724), SurfaceLow: ColorMath.Rgb(0x1F1D2E), SurfaceHigh: ColorMath.Rgb(0x26233A), Foreground: ColorMath.Rgb(0xE0DEF4), Subtext: ColorMath.Rgb(0x908CAA), Outline: ColorMath.Rgb(0x6E6A86), Accent: ColorMath.Rgb(0xC4A7E7), Accent2: ColorMath.Rgb(0xEBBCBA), Accent3: ColorMath.Rgb(0x9CCFD8), Error: ColorMath.Rgb(0xEB6F92));
    public static readonly SchemeVariant RosePineMoon = new("moon", "Moon", true,
        Background: ColorMath.Rgb(0x232136), SurfaceLow: ColorMath.Rgb(0x2A273F), SurfaceHigh: ColorMath.Rgb(0x393552), Foreground: ColorMath.Rgb(0xE0DEF4), Subtext: ColorMath.Rgb(0x908CAA), Outline: ColorMath.Rgb(0x6E6A86), Accent: ColorMath.Rgb(0xC4A7E7), Accent2: ColorMath.Rgb(0xEA9A97), Accent3: ColorMath.Rgb(0x9CCFD8), Error: ColorMath.Rgb(0xEB6F92));
    public static readonly ColorScheme RosePine = new(RosePineId, "Rosé Pine", new[] { RosePineDawn.AsVariant() }, new[] { RosePineMain.AsVariant(), RosePineMoon.AsVariant() });

    // Everforest
    public const string EverforestId = "everforest";
    public static readonly SchemeVariant EverforestLight = new("light", "Light", false,
        Background: ColorMath.Rgb(0xFDF6E3), SurfaceLow: ColorMath.Rgb(0xF4F0D9), SurfaceHigh: ColorMath.Rgb(0xEFEBD4), Foreground: ColorMath.Rgb(0x5C6A72), Subtext: ColorMath.Rgb(0x829181), Outline: ColorMath.Rgb(0xBDC3AF), Accent: ColorMath.Rgb(0x8DA101), Accent2: ColorMath.Rgb(0x35A77C), Accent3: ColorMath.Rgb(0xDFA000), Error: ColorMath.Rgb(0xF85552));
    public static readonly SchemeVariant EverforestDark = new("dark", "Dark", true,
        Background: ColorMath.Rgb(0x2D353B), SurfaceLow: ColorMath.Rgb(0x343F44), SurfaceHigh: ColorMath.Rgb(0x3D484D), Foreground: ColorMath.Rgb(0xD3C6AA), Subtext: ColorMath.Rgb(0x859289), Outline: ColorMath.Rgb(0x475258), Accent: ColorMath.Rgb(0xA7C080), Accent2: ColorMath.Rgb(0x83C092), Accent3: ColorMath.Rgb(0xDBBC7F), Error: ColorMath.Rgb(0xE67E80));
    public static readonly ColorScheme Everforest = new(EverforestId, "Everforest", new[] { EverforestLight.AsVariant() }, new[] { EverforestDark.AsVariant() });

    // Gruvbox
    public const string GruvboxId = "gruvbox";
    public static readonly SchemeVariant GruvboxLight = new("light", "Light", false,
        Background: ColorMath.Rgb(0xFBF1C7), SurfaceLow: ColorMath.Rgb(0xEBDBB2), SurfaceHigh: ColorMath.Rgb(0xD5C4A1), Foreground: ColorMath.Rgb(0x3C3836), Subtext: ColorMath.Rgb(0x7C6F64), Outline: ColorMath.Rgb(0xBDAE93), Accent: ColorMath.Rgb(0xAF3A03), Accent2: ColorMath.Rgb(0x427B58), Accent3: ColorMath.Rgb(0xB57614), Error: ColorMath.Rgb(0x9D0006));
    public static readonly SchemeVariant GruvboxDark = new("dark", "Dark", true,
        Background: ColorMath.Rgb(0x282828), SurfaceLow: ColorMath.Rgb(0x3C3836), SurfaceHigh: ColorMath.Rgb(0x504945), Foreground: ColorMath.Rgb(0xEBDBB2), Subtext: ColorMath.Rgb(0xA89984), Outline: ColorMath.Rgb(0x665C54), Accent: ColorMath.Rgb(0xFE8019), Accent2: ColorMath.Rgb(0x8EC07C), Accent3: ColorMath.Rgb(0xFABD2F), Error: ColorMath.Rgb(0xFB4934));
    public static readonly ColorScheme Gruvbox = new(GruvboxId, "Gruvbox", new[] { GruvboxLight.AsVariant() }, new[] { GruvboxDark.AsVariant() });

    // Nord
    public const string NordId = "nord";
    public static readonly SchemeVariant NordLight = new("light", "Nord Light", false,
        Background: ColorMath.Rgb(0xECEFF4), SurfaceLow: ColorMath.Rgb(0xE5E9F0), SurfaceHigh: ColorMath.Rgb(0xD8DEE9), Foreground: ColorMath.Rgb(0x2E3440), Subtext: ColorMath.Rgb(0x4C566A), Outline: ColorMath.Rgb(0xB0B8C6), Accent: ColorMath.Rgb(0x5E81AC), Accent2: ColorMath.Rgb(0x81A1C1), Accent3: ColorMath.Rgb(0x8FBCBB), Error: ColorMath.Rgb(0xBF616A));
    public static readonly SchemeVariant NordNord = new("nord", "Nord", true,
        Background: ColorMath.Rgb(0x2E3440), SurfaceLow: ColorMath.Rgb(0x3B4252), SurfaceHigh: ColorMath.Rgb(0x434C5E), Foreground: ColorMath.Rgb(0xD8DEE9), Subtext: ColorMath.Rgb(0xA5ABB6), Outline: ColorMath.Rgb(0x4C566A), Accent: ColorMath.Rgb(0x88C0D0), Accent2: ColorMath.Rgb(0x81A1C1), Accent3: ColorMath.Rgb(0xA3BE8C), Error: ColorMath.Rgb(0xBF616A));
    public static readonly ColorScheme Nord = new(NordId, "Nord", new[] { NordLight.AsVariant() }, new[] { NordNord.AsVariant() });

    // Dracula
    public const string DraculaId = "dracula";
    public static readonly SchemeVariant DraculaAlucard = new("alucard", "Alucard", false,
        Background: ColorMath.Rgb(0xFFFBEB), SurfaceLow: ColorMath.Rgb(0xF5F1E3), SurfaceHigh: ColorMath.Rgb(0xEAE6D8), Foreground: ColorMath.Rgb(0x1F1F1F), Subtext: ColorMath.Rgb(0x6C664B), Outline: ColorMath.Rgb(0xCFCFDE), Accent: ColorMath.Rgb(0x644AC9), Accent2: ColorMath.Rgb(0x036A96), Accent3: ColorMath.Rgb(0x14710A), Error: ColorMath.Rgb(0xCB3A2A));
    public static readonly SchemeVariant DraculaDracula = new("dracula", "Dracula", true,
        Background: ColorMath.Rgb(0x282A36), SurfaceLow: ColorMath.Rgb(0x44475A), SurfaceHigh: ColorMath.Rgb(0x4E5166), Foreground: ColorMath.Rgb(0xF8F8F2), Subtext: ColorMath.Rgb(0x6272A4), Outline: ColorMath.Rgb(0x44475A), Accent: ColorMath.Rgb(0xBD93F9), Accent2: ColorMath.Rgb(0x8BE9FD), Accent3: ColorMath.Rgb(0x50FA7B), Error: ColorMath.Rgb(0xFF5555));
    public static readonly ColorScheme Dracula = new(DraculaId, "Dracula", new[] { DraculaAlucard.AsVariant() }, new[] { DraculaDracula.AsVariant() });

    // Kanagawa
    public const string KanagawaId = "kanagawa";
    public static readonly SchemeVariant KanagawaLotus = new("lotus", "Lotus", false,
        Background: ColorMath.Rgb(0xF2ECBC), SurfaceLow: ColorMath.Rgb(0xE7DBA0), SurfaceHigh: ColorMath.Rgb(0xE4D794), Foreground: ColorMath.Rgb(0x545464), Subtext: ColorMath.Rgb(0x716E61), Outline: ColorMath.Rgb(0xA09CAC), Accent: ColorMath.Rgb(0x4D699B), Accent2: ColorMath.Rgb(0xB35B79), Accent3: ColorMath.Rgb(0x6F894E), Error: ColorMath.Rgb(0xE82424));
    public static readonly SchemeVariant KanagawaWave = new("wave", "Wave", true,
        Background: ColorMath.Rgb(0x1F1F28), SurfaceLow: ColorMath.Rgb(0x2A2A37), SurfaceHigh: ColorMath.Rgb(0x363646), Foreground: ColorMath.Rgb(0xDCD7BA), Subtext: ColorMath.Rgb(0xC8C093), Outline: ColorMath.Rgb(0x54546D), Accent: ColorMath.Rgb(0x7E9CD8), Accent2: ColorMath.Rgb(0xD27E99), Accent3: ColorMath.Rgb(0x98BB6C), Error: ColorMath.Rgb(0xE82424));
    public static readonly SchemeVariant KanagawaDragon = new("dragon", "Dragon", true,
        Background: ColorMath.Rgb(0x181616), SurfaceLow: ColorMath.Rgb(0x282727), SurfaceHigh: ColorMath.Rgb(0x393836), Foreground: ColorMath.Rgb(0xC5C9C5), Subtext: ColorMath.Rgb(0xA6A69C), Outline: ColorMath.Rgb(0x625E5A), Accent: ColorMath.Rgb(0x8BA4B0), Accent2: ColorMath.Rgb(0xA292A3), Accent3: ColorMath.Rgb(0x87A987), Error: ColorMath.Rgb(0xE82424));
    public static readonly ColorScheme Kanagawa = new(KanagawaId, "Kanagawa", new[] { KanagawaLotus.AsVariant() }, new[] { KanagawaWave.AsVariant(), KanagawaDragon.AsVariant() });

    // Solarized
    public const string SolarizedId = "solarized";
    public static readonly SchemeVariant SolarizedLight = new("light", "Light", false,
        Background: ColorMath.Rgb(0xFDF6E3), SurfaceLow: ColorMath.Rgb(0xEEE8D5), SurfaceHigh: ColorMath.Rgb(0xE4DCC3), Foreground: ColorMath.Rgb(0x657B83), Subtext: ColorMath.Rgb(0x586E75), Outline: ColorMath.Rgb(0x93A1A1), Accent: ColorMath.Rgb(0x268BD2), Accent2: ColorMath.Rgb(0x2AA198), Accent3: ColorMath.Rgb(0x859900), Error: ColorMath.Rgb(0xDC322F));
    public static readonly SchemeVariant SolarizedDark = new("dark", "Dark", true,
        Background: ColorMath.Rgb(0x002B36), SurfaceLow: ColorMath.Rgb(0x073642), SurfaceHigh: ColorMath.Rgb(0x0B3B48), Foreground: ColorMath.Rgb(0x839496), Subtext: ColorMath.Rgb(0x586E75), Outline: ColorMath.Rgb(0x586E75), Accent: ColorMath.Rgb(0x268BD2), Accent2: ColorMath.Rgb(0x2AA198), Accent3: ColorMath.Rgb(0x859900), Error: ColorMath.Rgb(0xDC322F));
    public static readonly ColorScheme Solarized = new(SolarizedId, "Solarized", new[] { SolarizedLight.AsVariant() }, new[] { SolarizedDark.AsVariant() });

    // Ayu
    public const string AyuId = "ayu";
    public static readonly SchemeVariant AyuLight = new("light", "Light", false,
        Background: ColorMath.Rgb(0xFCFCFC), SurfaceLow: ColorMath.Rgb(0xF8F9FA), SurfaceHigh: ColorMath.Rgb(0xEBEEF0), Foreground: ColorMath.Rgb(0x5C6166), Subtext: ColorMath.Rgb(0x8A9199), Outline: ColorMath.Rgb(0xDDE2E7), Accent: ColorMath.Rgb(0xF29718), Accent2: ColorMath.Rgb(0x22A4E6), Accent3: ColorMath.Rgb(0x86B300), Error: ColorMath.Rgb(0xE65050));
    public static readonly SchemeVariant AyuDark = new("dark", "Dark", true,
        Background: ColorMath.Rgb(0x0D1017), SurfaceLow: ColorMath.Rgb(0x10141C), SurfaceHigh: ColorMath.Rgb(0x141821), Foreground: ColorMath.Rgb(0xB3B1AD), Subtext: ColorMath.Rgb(0x5C6773), Outline: ColorMath.Rgb(0x1B1F29), Accent: ColorMath.Rgb(0xE6B450), Accent2: ColorMath.Rgb(0x59C2FF), Accent3: ColorMath.Rgb(0xAAD94C), Error: ColorMath.Rgb(0xD95757));
    public static readonly SchemeVariant AyuMirage = new("mirage", "Mirage", true,
        Background: ColorMath.Rgb(0x1F2430), SurfaceLow: ColorMath.Rgb(0x242936), SurfaceHigh: ColorMath.Rgb(0x282E3B), Foreground: ColorMath.Rgb(0xCCCAC2), Subtext: ColorMath.Rgb(0x6E7C8F), Outline: ColorMath.Rgb(0x171B24), Accent: ColorMath.Rgb(0xFFCC66), Accent2: ColorMath.Rgb(0x73D0FF), Accent3: ColorMath.Rgb(0xD5FF80), Error: ColorMath.Rgb(0xFF6666));
    public static readonly ColorScheme Ayu = new(AyuId, "Ayu", new[] { AyuLight.AsVariant() }, new[] { AyuDark.AsVariant(), AyuMirage.AsVariant() });

    /// <summary>The phone's schemes after Prism, in its order.</summary>
    private static readonly ColorScheme[] PhoneSchemes = { Catppuccin, TokyoNight, RosePine, Everforest, Gruvbox, Nord, Dracula, Kanagawa, Solarized, Ayu };
}
