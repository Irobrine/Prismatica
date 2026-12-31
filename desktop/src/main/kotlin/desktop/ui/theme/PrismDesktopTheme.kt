package desktop.ui.theme

import androidx.compose.animation.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ColorSource
import com.prism.music.data.prefs.DesignLanguage
import com.prism.music.data.prefs.FontChoice
import com.prism.music.data.prefs.MaterialPalette
import com.prism.music.data.prefs.SchemeFamily
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.data.prefs.TitleSize
import com.prism.music.ui.theme.AppFonts
import com.prism.music.ui.theme.InkLevels
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalArtworkColor
import com.prism.music.ui.theme.LocalIsDark
import com.prism.music.ui.theme.LocalLyricsFont
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.MaterialYou
import com.prism.music.ui.theme.PrismTokens
import com.prism.music.ui.theme.PrismUi
import com.prism.music.ui.theme.Schemes
import com.prism.music.ui.theme.SpectrumPresets
import com.prism.music.ui.theme.ThemeColors
import com.prism.music.ui.theme.appTypography
import com.prism.music.ui.theme.dynamicSchemes
import com.prism.music.ui.theme.isNeutralSeed
import com.prism.music.ui.theme.seedFor
import com.prism.music.ui.theme.themeColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Prism Desktop's colors, type, shapes and spacing, made from the phone's own theme (ui/theme/Theme.kt, Tokens.kt,
 * Spectrum.kt, shared) and the live [AppSettings]: the theme mode, the accent and where it comes from (picked, the
 * playing cover, Windows' accent for "wallpaper"), the light, contrast, background tint, pure black, the font and title
 * size, corners, cover shapes and density. A Look applied on the desktop changes these at once.
 *
 * Screens read [PrismDesktopTheme.colors], [PrismDesktopTheme.shapes], [PrismDesktopTheme.spacing] and
 * [MaterialTheme.typography]; the desktop-only layout (sidebar, player bar, title bar) keeps its own design, in these
 * colors and shapes. The phone's locals (LocalAppSettings, LocalIsDark, LocalUi…) are provided too, so shared drawing
 * code reads what it reads on the phone.
 */
@Immutable
data class PrismDesktopColors(
    val material: ColorScheme,
    val windowGradientStart: Color,
    val windowGradientMid: Color,
    val windowGradientEnd: Color,
    val titleBarText: Color,
    val sidebarBorder: Color,
    val searchFieldBg: Color,
    val searchPlaceholder: Color,
    val keycapBorder: Color,
    val keycapText: Color,
    val navActiveBg: Color,
    val navText: Color,
    val navActiveText: Color,
    val sectionEyebrow: Color,
    val tileSurface: Color,
    val playerBarBg: Color,
    val playerBarBorder: Color,
    val playButtonBg: Color,
    val playButtonIcon: Color,
    val trackUnfilled: Color,
    val volumeFilled: Color,
    val chipBorder: Color,
    val chipActiveBg: Color,
    val chipActiveText: Color,
    val likeActive: Color,
    val hintPillBg: Color,
    val hintPillText: Color,
    /** The light across a line on this page (Spectrum.kt's run): progress, the play ring, Prism's own covers. */
    val spectrum: List<Color>,
    val replayCardGradient: List<Color>,
    val fullPlayerBg: Color,
    val fullPlayerGlowWarm: Color,
    val fullPlayerGlowCool: Color,
    val fullPlayerOnBg: Color,
    val fullPlayerMuted: Color,
    val fullPlayerSubtle: Color,
    val fullPlayerPanelBg: Color,
    val fullPlayerPanelBorder: Color,
    val fullPlayerActiveRow: Color,
    val fullPlayerButtonBg: Color,
    val fullPlayerButtonIcon: Color,
    val miniPlayerBgStart: Color,
    val miniPlayerBgEnd: Color,
    val miniPlayerOnBg: Color,
    val placeholderSwatches: List<List<Color>>,
)

/**
 * Corners and cover shapes from the phone's [PrismUi] (Settings → Icons & shapes: corners, songs', albums' and artists'
 * cover shapes, buttons). The desktop's own pieces keep their designed radii, scaled by the same corner setting.
 */
@Immutable
data class PrismDesktopShapes(
    val ui: PrismUi = PrismUi(),
) {
    val cornerScale: Float get() = ui.corner
    fun r(base: Dp): Dp = ui.r(base)
    fun rounded(base: Dp): RoundedCornerShape = ui.shape(base)

    // Material You takes Material 3's shape scale (see PrismUi.m); Prism keeps its designed radii.
    private fun r(base: Dp, material: Dp): RoundedCornerShape = if (ui.material) RoundedCornerShape(ui.m(material)) else rounded(base)
    val window: Shape get() = r(12.dp, 16.dp)
    val tile: RoundedCornerShape get() = if (ui.material) ui.tile else rounded(16.dp)
    val card: RoundedCornerShape get() = if (ui.material) ui.card else rounded(22.dp)
    /** An album's or playlist's cover (the phone's albumArt). */
    val art: Shape get() = ui.albumArt
    /** A song's cover in a list or the player bar (the phone's songArt). */
    val smallArt: Shape get() = ui.songArt
    /** A small playlist cover (sidebar, menus): an album cover's shape. */
    val playlistArt: Shape get() = if (ui.material) ui.albumArt else com.prism.music.ui.theme.CoverShapes.of(ui.albumShape, r(7.dp))
    /** An artist's picture (the phone's artistArt; a circle unless picked otherwise). */
    val artistArt: Shape get() = ui.artistArt
    /** Prism's buttons: a pill, rounded, or square-cornered (the phone's button shape). */
    val button: Shape get() = ui.button
    val navItem: RoundedCornerShape get() = r(11.dp, 12.dp)
    val searchBox: RoundedCornerShape get() = r(12.dp, 12.dp)
    val keycap: RoundedCornerShape get() = r(5.dp, 4.dp)
    val pill: Shape get() = CircleShape
    val hintPill: RoundedCornerShape get() = r(9.dp, 8.dp)
    val miniPlayer: RoundedCornerShape get() = r(16.dp, 12.dp)

    val materialShapes: Shapes get() = ui.materialShapes
}

@Immutable
data class PrismDesktopSpacing(
    val density: Float = 1f,
    val titleBarHeight: Dp = 36.dp,
    val sidebarWidth: Dp = 232.dp,
    val playerBarHeight: Dp = 84.dp,
    val xs: Dp = 4.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 14.dp,
    val lg: Dp = 22.dp,
    val xl: Dp = 34.dp,
) {
    fun gap(base: Dp): Dp = base * density
}

private val PlaceholderGradients = listOf(
    listOf(Color(0xFFC0392B), Color(0xFFF39C12)),
    listOf(Color(0xFF355C7D), Color(0xFF6C5B7B)),
    listOf(Color(0xFFF8B195), Color(0xFFF67280)),
    listOf(Color(0xFF2A9D8F), Color(0xFFE9C46A)),
    listOf(Color(0xFF264653), Color(0xFF2A9D8F)),
    listOf(Color(0xFF1E3C72), Color(0xFF2A5298)),
    listOf(Color(0xFF6A3093), Color(0xFFA044FF)),
    listOf(Color(0xFF0F2027), Color(0xFF2C5364)),
    listOf(Color(0xFFC94B4B), Color(0xFF4B134F)),
    listOf(Color(0xFF134E5E), Color(0xFF71B280)),
)

private val ReplayGradient = listOf(Color(0xFF7B4BD6), Color(0xFFB65A7D), Color(0xFFA49A33))

/**
 * The desktop's colors for the phone's [theme] (one set of settings on one kind of page) and the accent's [seed]:
 * every desktop token is a role of the phone's scheme or its light, so they move together.
 */
fun desktopColorsOf(theme: ThemeColors, seed: Color): PrismDesktopColors {
    val s = theme.scheme
    val dark = theme.dark
    val contrast = theme.contrast
    val ink = s.onBackground
    val material = theme.material
    // Named schemes carry their own opaque ink and panels; like Material You, their secondary text and lines are
    // roles rather than translucent ink that can fall under a readable contrast on a dark or light palette.
    val roles = material || theme.settings?.shapes?.scheme?.let { it != SchemeFamily.PRISM } == true
    val ink2 = if (roles) s.onSurfaceVariant else ink.copy(alpha = InkLevels.secondary[contrast])
    val ink3 = if (roles) s.onSurfaceVariant else ink.copy(alpha = InkLevels.quiet[contrast])
    val line = if (roles) s.outlineVariant else ink.copy(alpha = InkLevels.line[contrast] * if (dark) 0.9f else 0.6f)
    val pureBlack = dark && theme.settings?.pureBlack == true

    // The full player and the mini window sit on a dark field grown from the accent's hue (the cover's, with the
    // accent from the artwork), whatever the page's theme: as the phone's player sits on its cover. Material You
    // draws its dark tonal roles instead.
    val hsl = FloatArray(3).also { androidx.core.graphics.ColorUtils.colorToHSL(seed.toArgb(), it) }
    val neutral = isNeutralSeed(seed.toArgb())
    val h = hsl[0]
    val sat = if (neutral) 0f else hsl[1].coerceIn(0.30f, 0.85f)
    fun field(hue: Float, s: Float, l: Float) = Color.hsl(((hue % 360f) + 360f) % 360f, s.coerceIn(0f, 1f), l)
    val fieldBg = if (pureBlack) Color.Black else field(h, sat * 0.35f, 0.075f)
    val glowWarm = field(h, sat * 0.85f, 0.30f)
    val glowCool = field(h + 40f, sat * 0.6f, 0.20f)
    val tonal = if (material) MaterialYou.tonalScheme(
        s.primary, dark = true, palette = theme.settings?.shapes?.palette ?: MaterialPalette.TONAL_SPOT,
    ) else null

    return PrismDesktopColors(
        material = s,
        windowGradientStart = if (dark) s.surfaceContainer else s.surfaceContainerHigh,
        windowGradientMid = s.background,
        windowGradientEnd = s.surfaceContainerLow.takeUnless { pureBlack } ?: Color.Black,
        titleBarText = s.onSurfaceVariant,
        sidebarBorder = line,
        searchFieldBg = if (material) s.surfaceContainerHigh else if (dark) s.surfaceContainerHigh else s.surfaceContainerLowest.copy(alpha = 0.75f),
        searchPlaceholder = s.onSurfaceVariant,
        keycapBorder = s.outlineVariant,
        keycapText = if (roles) ink3 else ink.copy(alpha = InkLevels.quiet[contrast]),
        navActiveBg = if (material) s.secondaryContainer else if (roles) s.surfaceContainerHighest else if (dark) s.surfaceContainerHighest else s.surfaceContainerLowest,
        navText = if (roles) ink2 else ink.copy(alpha = 0.82f),
        navActiveText = if (material) s.onSecondaryContainer else ink,
        sectionEyebrow = if (roles) ink2 else ink.copy(alpha = InkLevels.quiet[contrast] + 0.08f),
        tileSurface = if (material) s.surfaceContainerLow else if (dark) s.surfaceContainerHigh else s.surfaceContainerLowest.copy(alpha = 0.8f),
        playerBarBg = if (material) s.surfaceContainerHigh else if (dark) s.surfaceContainerLow.copy(alpha = 0.92f) else s.surfaceContainerLowest.copy(alpha = 0.85f),
        playerBarBorder = line,
        playButtonBg = s.primary,
        playButtonIcon = s.onPrimary,
        trackUnfilled = if (material) s.surfaceVariant else ink.copy(alpha = 0.12f),
        volumeFilled = if (material) s.primary else s.onSurfaceVariant,
        chipBorder = s.outlineVariant,
        chipActiveBg = if (material) s.secondaryContainer else ink,
        chipActiveText = if (material) s.onSecondaryContainer else s.background,
        likeActive = if (roles) s.primary else if (dark) Color(0xFFFF5C72) else Color(0xFFE0475B),
        hintPillBg = s.inverseSurface.copy(alpha = 0.92f),
        hintPillText = s.inverseOnSurface,
        spectrum = theme.run.map { it.second }.let { if (it.size >= 2) it else List(2) { _ -> it.firstOrNull() ?: s.primary } },
        replayCardGradient = if (roles) listOf(s.primary, s.tertiary, s.secondary) else ReplayGradient,
        fullPlayerBg = tonal?.let { if (pureBlack) Color.Black else it.background } ?: fieldBg,
        fullPlayerGlowWarm = tonal?.primaryContainer ?: glowWarm,
        fullPlayerGlowCool = tonal?.tertiaryContainer ?: glowCool,
        fullPlayerOnBg = tonal?.onSurface ?: Color.White,
        fullPlayerMuted = tonal?.onSurfaceVariant ?: Color.White.copy(alpha = 0.65f),
        fullPlayerSubtle = tonal?.outline ?: Color.White.copy(alpha = 0.28f),
        fullPlayerPanelBg = tonal?.surfaceContainerHigh ?: Color.White.copy(alpha = 0.07f),
        fullPlayerPanelBorder = tonal?.outlineVariant ?: Color.White.copy(alpha = 0.08f),
        fullPlayerActiveRow = tonal?.secondaryContainer ?: Color.White.copy(alpha = 0.10f),
        fullPlayerButtonBg = tonal?.primary ?: Color.White,
        fullPlayerButtonIcon = tonal?.onPrimary ?: fieldBg,
        miniPlayerBgStart = if (material) s.surfaceContainerHigh else glowWarm.copy(alpha = 0.92f),
        miniPlayerBgEnd = if (material) s.surfaceContainerHigh else lerp(fieldBg, glowCool, 0.5f).copy(alpha = 0.92f),
        miniPlayerOnBg = if (material) s.onSurface else Color.White,
        placeholderSwatches = if (roles) materialSwatches(s) else PlaceholderGradients,
    )
}

/** Ten tonal pairs from [s]'s roles for Prism's placeholder covers under Material You and named schemes. */
private fun materialSwatches(s: ColorScheme): List<List<Color>> = listOf(
    listOf(s.primary, s.primaryContainer),
    listOf(s.secondary, s.secondaryContainer),
    listOf(s.tertiary, s.tertiaryContainer),
    listOf(s.primaryContainer, s.tertiaryContainer),
    listOf(s.secondaryContainer, s.primaryContainer),
    listOf(s.tertiary, s.primary),
    listOf(s.primary, s.secondary),
    listOf(s.tertiaryContainer, s.surfaceContainerHighest),
    listOf(s.primaryContainer, s.secondary),
    listOf(s.secondary, s.tertiary),
)

/** Whether [settings] draw dark, Windows' own mode standing for the phone's under "System". */
fun isDesktopDark(settings: AppSettings, systemDark: Boolean): Boolean = when (settings.themeMode) {
    ThemeMode.SYSTEM -> systemDark
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

/**
 * The phone's type ([appTypography]: the font, titles' font, weight, spacing, Classic type) with Title size applied to
 * the desktop's page titles (displaySmall, headlineLarge), as the phone's pageTitleStyle picks them.
 */
fun desktopTypography(settings: AppSettings, language: String = com.prism.music.Strings.activeLocale().language): Typography {
    val t = appTypography(settings, language)
    val pageTitle = when (settings.titleSize) {
        TitleSize.LARGE -> return t
        TitleSize.MEDIUM -> t.headlineMedium
        TitleSize.SMALL -> t.titleLarge.copy(fontWeight = FontWeight.Normal)
    }
    return t.copy(displaySmall = pageTitle, headlineLarge = pageTitle)
}

object PrismDesktopFonts {
    /** Outfit, Prism's own typeface (the phone's AppFonts). */
    val outfit: FontFamily get() = AppFonts.family(FontChoice.PRISM)
}

val LocalPrismDesktopColors = staticCompositionLocalOf { desktopColorsOf(themeColors(AppSettings(), false, Color(AppSettings().accent), null), Color(AppSettings().accent)) }
val LocalPrismDesktopShapes = staticCompositionLocalOf { PrismDesktopShapes() }
val LocalPrismDesktopSpacing = staticCompositionLocalOf { PrismDesktopSpacing() }
val LocalPrismIsDark = staticCompositionLocalOf { false }
/** The data-folder context for importing/previewing the listener's own font files (shared AppFonts). */
val LocalDesktopFontContext = staticCompositionLocalOf<android.content.Context?> { null }

object PrismDesktopTheme {
    val colors: PrismDesktopColors
        @Composable @ReadOnlyComposable get() = LocalPrismDesktopColors.current

    val shapes: PrismDesktopShapes
        @Composable @ReadOnlyComposable get() = LocalPrismDesktopShapes.current

    val spacing: PrismDesktopSpacing
        @Composable @ReadOnlyComposable get() = LocalPrismDesktopSpacing.current

    val isDark: Boolean
        @Composable @ReadOnlyComposable get() = LocalPrismIsDark.current

    /** The settings drawn with (the phone's LocalAppSettings). */
    val settings: AppSettings
        @Composable @ReadOnlyComposable get() = LocalAppSettings.current

    fun spectrumBrush(colors: PrismDesktopColors): Brush = Brush.horizontalGradient(colors.spectrum)
}

/** Prism's default look in light or dark mode (tests, previews): the phone's defaults with the mode fixed. */
@Composable
fun PrismDesktopTheme(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit,
) = PrismDesktopTheme(
    settings = remember(darkTheme) { AppSettings().copy(themeMode = if (darkTheme) ThemeMode.DARK else ThemeMode.LIGHT) },
    content = content,
)

/**
 * Prism's theme for [settings] (the live settings: `SettingsRepository.flow`), with [artworkColor] the playing cover's
 * color ([rememberArtworkColor]) and [systemDark] Windows' dark mode. Mirrors the phone's PrismTheme.
 *
 * [inWindow] false is for the app level, above the windows (Main.kt): there is no window to measure yet, and each
 * window puts its own density back, so every window's content is wrapped in [PrismWindowLocals] instead. [seen] false:
 * no window can be seen (the tray, minimized), so a new accent is simply there instead of fading in.
 */
@Composable
fun PrismDesktopTheme(
    settings: AppSettings,
    artworkColor: Color? = null,
    systemDark: Boolean = isSystemInDarkTheme(),
    inWindow: Boolean = true,
    seen: Boolean = true,
    /** The data-folder context whose `fonts/` holds imported fonts and initialises AppFonts (Main.kt). */
    fontContext: android.content.Context? = null,
    content: @Composable () -> Unit,
) {
    val dark = isDesktopDark(settings, systemDark)
    // The phone's Spectrum tokens are app-wide state its drawing reads (PrismTheme sets them the same way).
    val material = settings.shapes.design == DesignLanguage.MATERIAL_YOU
    if (PrismTokens.material != material) PrismTokens.material = material
    // From the cover or a named color scheme: the split light's own colors, worked out once per change (the phone's
    // PrismTheme). A named scheme lights progress and rings in its palette; Material You uses the primary accent.
    val coverStops = if (settings.spectrumPreset == SpectrumPresets.COVER) SpectrumPresets.coverStops else null
    val schemeLight = remember(settings.shapes.scheme, settings.shapes.schemeVariant, settings.themeMode, dark) {
        Schemes.current(settings, dark)?.let { Schemes.light(it) }
    }
    val presetLight = remember(settings.spectrumPreset, settings.spectrumStops, settings.spectrumBands, coverStops) {
        SpectrumPresets.light(settings.spectrumPreset, settings.spectrumStops, settings.spectrumBands)
    }
    val light = schemeLight ?: presetLight
    if (PrismTokens.light !== light) PrismTokens.light = light
    val contrastStep = settings.contrast.ordinal
    if (PrismTokens.contrast != contrastStep) PrismTokens.contrast = contrastStep

    val seedTarget = seedFor(settings, dark, artworkColor)
    val fadeMs = if (settings.reduceMotion || !seen) 0 else if (settings.colorSource == ColorSource.ARTWORK) settings.artworkChange.ms else 900
    val seed by if (inWindow) animateColorAsState(seedTarget, tween(fadeMs), label = "seed") else rememberPacedColor(seedTarget, fadeMs)
    val context = LocalContext.current
    val fontHost = fontContext ?: LocalDesktopFontContext.current
    remember(fontHost) { if (fontHost != null) AppFonts.init(fontHost) }
    val dynamic = dynamicSchemes(settings, context)
    val theme = remember(settings, seed, dark, light) { themeColors(settings, dark, seed, dynamic, light) }
    syncPrismTokens(theme)
    val colors = remember(theme, seed) { desktopColorsOf(theme, seed) }
    val parts = remember(theme, seed) { desktop.ui.shared.DesktopThemeParts(theme, seed) }

    val ui = remember(settings.corners, settings.shapes, settings.uiDensity, settings.cardSize, settings.titleSize, settings.reduceMotion) { PrismUi.from(settings) }
    val shapes = remember(ui) { PrismDesktopShapes(ui) }
    val spacing = remember(ui.density) { PrismDesktopSpacing(density = ui.density) }
    val language = com.prism.music.Strings.activeLocale().language
    val typography = remember(settings.fontChoice, settings.fontStamp, settings.type, settings.titleSize, settings.shapes.design, language) {
        desktopTypography(settings, language)
    }
    val lyricsFont = remember(settings.lyrics.font, settings.fontStamp, settings.shapes.design) {
        when (settings.lyrics.font) {
            "" -> null
            FontChoice.CUSTOM.name -> AppFonts.custom(AppFonts.FontSlot.LYRICS)
            else -> FontChoice.entries.firstOrNull { it.name == settings.lyrics.font }?.let(AppFonts::family)
        }
    }
    val configuration = remember(systemDark) { android.content.res.Configuration(uiModeOf(systemDark)) }

    CompositionLocalProvider(
        LocalPrismDesktopColors provides colors,
        desktop.ui.shared.LocalDesktopThemeParts provides parts,
        LocalPrismDesktopShapes provides shapes,
        LocalPrismDesktopSpacing provides spacing,
        LocalPrismIsDark provides dark,
        LocalAppSettings provides settings,
        LocalIsDark provides dark,
        LocalUi provides ui,
        LocalLyricsFont provides lyricsFont,
        LocalArtworkColor provides artworkColor,
        LocalConfiguration provides configuration,
        LocalDesktopFontContext provides fontHost,
    ) {
        MaterialTheme(colorScheme = colors.material, typography = typography, shapes = shapes.materialShapes) {
            CompositionLocalProvider(LocalContentColor provides colors.material.onBackground) {
                if (inWindow) PrismWindowLocals(content) else content()
            }
        }
    }
}

/**
 * Mirrors the phone's PrismTheme (Theme.kt): the shared PrismTokens (split light, white light, Material You tones)
 * follow the [theme] worked out from the settings, so shared drawing, the player and the chrome all draw the same
 * scheme as the phone. Kept in step with PrismTheme; the phone and desktop both call the same contract.
 */
private fun syncPrismTokens(theme: ThemeColors) {
    val scheme = theme.scheme
    if (PrismTokens.material != theme.material) PrismTokens.material = theme.material
    if (PrismTokens.white != theme.white) PrismTokens.white = theme.white
    val whiteAccent = theme.whiteAccent
    if (PrismTokens.whiteAccent?.now != whiteAccent?.now || (PrismTokens.whiteAccent == null) != (whiteAccent == null)) {
        PrismTokens.whiteAccent = whiteAccent
    }
    if (theme.material) {
        // Material You's seven Settings hues are its tonal roles (the same palette, not a rainbow beside it).
        val hues = listOf(
            scheme.primary, scheme.secondary, scheme.tertiary,
            scheme.primaryContainer, scheme.secondaryContainer, scheme.tertiaryContainer, scheme.outlineVariant,
        )
        val onHues = listOf(
            scheme.onPrimary, scheme.onSecondary, scheme.onTertiary,
            scheme.onPrimaryContainer, scheme.onSecondaryContainer, scheme.onTertiaryContainer, scheme.onSurfaceVariant,
        )
        if (PrismTokens.materialHues != hues) PrismTokens.materialHues = hues
        if (PrismTokens.materialOnHues != onHues) PrismTokens.materialOnHues = onHues
        if (PrismTokens.materialTertiary != scheme.tertiary) PrismTokens.materialTertiary = scheme.tertiary
    }
}

/**
 * [target], faded to over [fadeMs] as animateColorAsState does, for the app level: there Compose's frames wait for no
 * screen (its application clock only yields), so an animation ran as fast as the computer could, making the whole theme
 * again each time, a core's worth of work for as long as each song's fade. Here a step waits for the last to be shown.
 */
@Composable
internal fun rememberPacedColor(target: Color, fadeMs: Int, stepMs: Long = 8): State<Color> {
    val color = remember { Animatable(target) }
    LaunchedEffect(target, fadeMs <= 0) {
        if (fadeMs <= 0) color.snapTo(target)
        else if (color.value != target) withContext(PacedFrames(stepMs)) { color.animateTo(target, tween(fadeMs)) }
    }
    return color.asState()
}

/** A frame every [stepMs] (or as often as Windows' timer allows), for animations with no window's screen to wait for. */
private class PacedFrames(private val stepMs: Long) : MonotonicFrameClock {
    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
        delay(stepMs)
        return onFrame(System.nanoTime())
    }
}

private fun uiModeOf(systemDark: Boolean) =
    if (systemDark) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO

/**
 * What only a window knows, put in place inside one: Prism's own text size on top of Windows' scaling (as on the
 * phone), and the window's size in dp for the phone's code that reads the screen's (pick sheets, the window's shape,
 * the lyrics). Every Window's content goes in this; [PrismDesktopTheme] does it itself when drawn inside a window.
 */
@Composable
fun PrismWindowLocals(content: @Composable () -> Unit) {
    val textScale = LocalAppSettings.current.textScale
    val density = LocalDensity.current
    val scaled = remember(density, textScale) { Density(density.density, density.fontScale * textScale) }
    val windowPx = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    val windowDp = with(scaled) { androidx.compose.ui.unit.IntSize(windowPx.width.toDp().value.toInt(), windowPx.height.toDp().value.toInt()) }
    val uiMode = LocalConfiguration.current.uiMode
    val rest = remember(windowPx) { desktop.ui.shared.FrameRest.between() }
    val configuration = remember(uiMode, windowDp) {
        android.content.res.Configuration(
            uiMode,
            screenHeightDp = windowDp.height.takeIf { it > 0 } ?: 800,
            screenWidthDp = windowDp.width.takeIf { it > 0 } ?: 1280,
        )
    }
    CompositionLocalProvider(
        LocalConfiguration provides configuration, LocalDensity provides scaled,
        com.prism.music.ui.components.LocalFrameRest provides rest, content = content,
    )
}
