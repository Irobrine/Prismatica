package desktop.ui.theme

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import com.prism.music.FONT_FILES
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ColorSource
import com.prism.music.data.prefs.ContrastLevel
import com.prism.music.data.prefs.CoverShape
import com.prism.music.data.prefs.DesignLanguage
import com.prism.music.data.prefs.FontChoice
import com.prism.music.data.prefs.MaterialPalette
import com.prism.music.data.prefs.SchemeFamily
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.data.prefs.TitleSize
import com.prism.music.ui.theme.AppFonts
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.MaterialYou
import com.prism.music.ui.theme.PrismTokens
import com.prism.music.ui.theme.PrismUi
import com.prism.music.ui.theme.Schemes
import com.prism.music.ui.theme.SpectrumPresets
import com.prism.music.ui.theme.ThemeColors
import com.prism.music.ui.theme.contrastRatio
import com.prism.music.ui.theme.seedFor
import com.prism.music.ui.theme.solidIsDark
import com.prism.music.ui.theme.solidScheme
import com.prism.music.ui.theme.themeColors
import desktop.test.TestSettings
import desktop.ui.shared.LocalDesktopThemeParts
import desktop.ui.shared.solidPageTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The desktop's theme follows the real settings, through the phone's own theme code. */
class ThemeTokensTest {
    @get:Rule val rule = createComposeRule()

    private fun hue(c: Color): Float = FloatArray(3).also { ColorUtils.colorToHSL(c.toArgb(), it) }[0]

    /** Degrees between two hues, the short way round. */
    private fun hueGap(a: Float, b: Float): Float = kotlin.math.abs(((a - b + 540f) % 360f) - 180f)

    private fun SettingsRepository.readsBack(ok: (AppSettings) -> Boolean) = runBlocking { withTimeout(5_000) { flow.first(ok) } }

    @Test
    fun themeModeAndAccentInTheSettingsChangeTheDrawnColors() {
        val repo = TestSettings.fresh()
        var drawn: PrismDesktopColors? = null
        var dark: Boolean? = null
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = false) {
                drawn = PrismDesktopTheme.colors
                dark = PrismDesktopTheme.isDark
            }
        }
        rule.waitForIdle()
        // Prism's defaults: System (Windows light here), Prism's blue.
        assertEquals(false, dark)
        assertTrue("a light page", drawn!!.material.background.luminance() > 0.8f)
        assertTrue("Prism's blue", hueGap(hue(drawn!!.material.primary), hue(Color(0xFF3A86FF))) < 12f)

        repo.setThemeMode(ThemeMode.DARK)
        rule.waitUntil(5_000) { dark == true }
        assertTrue("a dark page", drawn!!.material.background.luminance() < 0.05f)
        assertTrue("the window and player bar follow", drawn!!.windowGradientMid.luminance() < 0.05f && drawn!!.playerBarBg.luminance() < 0.1f)

        repo.setAccent(0xFFFF3B5C.toInt())
        rule.waitUntil(5_000) { hueGap(hue(drawn!!.material.primary), hue(Color(0xFFFF3B5C))) < 12f }
        assertEquals("the play button is the accent", drawn!!.material.primary, drawn!!.playButtonBg)
        // The full player's field grows from the accent's hue too.
        assertTrue(hueGap(hue(drawn!!.fullPlayerGlowWarm), hue(Color(0xFFFF3B5C))) < 12f)
    }

    @Test
    fun systemFollowsWindowsDarkMode() {
        var dark: Boolean? = null
        rule.setContent {
            PrismDesktopTheme(settings = AppSettings(), systemDark = true) { dark = PrismDesktopTheme.isDark }
        }
        rule.waitForIdle()
        assertEquals(true, dark)
        assertEquals(true, isDesktopDark(AppSettings().copy(themeMode = ThemeMode.SYSTEM), systemDark = true))
        assertEquals(false, isDesktopDark(AppSettings().copy(themeMode = ThemeMode.LIGHT), systemDark = true))
    }

    @Test
    fun theCoversColorIsTheAccentWhenTheAccentFollowsTheArtwork() {
        var drawn: PrismDesktopColors? = null
        val green = Color(0xFF2EC27E)
        rule.setContent {
            PrismDesktopTheme(settings = AppSettings().copy(colorSource = ColorSource.ARTWORK), artworkColor = green, systemDark = false) {
                drawn = PrismDesktopTheme.colors
            }
        }
        rule.waitForIdle()
        assertTrue(hueGap(hue(drawn!!.material.primary), hue(green)) < 12f)
    }

    @Test
    fun windowsAccentStandsInForTheWallpaper() {
        val before = androidx.compose.material3.WindowsAccent.override
        androidx.compose.material3.WindowsAccent.override = { Color(0xFFE056FD) }
        try {
            val s = AppSettings().copy(colorSource = ColorSource.DYNAMIC)
            val dynamic = desktopDynamicSchemes(s)
            assertNotNull("the desktop takes the wallpaper path", dynamic)
            val scheme = themeColors(s, false, Color(s.accent), dynamic).scheme
            assertTrue(hueGap(hue(scheme.primary), hue(Color(0xFFE056FD))) < 12f)
        } finally {
            androidx.compose.material3.WindowsAccent.override = before
        }
        // The registry stores 0xAABBGGRR.
        assertEquals(Color(0xFF3A86FF), androidx.compose.material3.WindowsAccent.fromAbgr(0xFFFF863A.toInt()))
    }

    @Test
    fun cornersCoverShapesFontsAndTitleSizeFollowTheSettings() {
        val sharp = PrismDesktopShapes(PrismUi.from(AppSettings().copy(corners = com.prism.music.data.prefs.Corners.SHARP)))
        val round = PrismDesktopShapes(PrismUi.from(AppSettings()))
        assertTrue(sharp.cornerScale < round.cornerScale)

        val circles = AppSettings().let { it.copy(shapes = it.shapes.copy(songs = CoverShape.CIRCLE)) }
        assertEquals(CircleShape, PrismDesktopShapes(PrismUi.from(circles)).smallArt)

        val mono = AppSettings().copy(fontChoice = FontChoice.MONO)
        assertEquals(AppFonts.family(FontChoice.MONO), desktopTypography(mono).bodyLarge.fontFamily)
        assertNotEquals(AppFonts.family(FontChoice.PRISM), AppFonts.family(FontChoice.MONO))

        assertEquals(36.sp, desktopTypography(AppSettings()).displaySmall.fontSize)
        assertEquals(22.sp, desktopTypography(AppSettings().copy(titleSize = TitleSize.SMALL)).displaySmall.fontSize)
    }

    @Test
    fun everyPhoneTypefaceIsPackedAndReadable() {
        assertEquals(10, FONT_FILES.size)
        for (name in FONT_FILES) {
            val bytes = javaClass.classLoader.getResourceAsStream("fonts/$name")?.use { it.readBytes() }
            assertNotNull("fonts/$name is packed", bytes)
            assertNotNull("Skia reads $name", org.jetbrains.skia.FontMgr.default.makeFromData(org.jetbrains.skia.Data.makeFromBytes(bytes!!)))
        }
        // Each of the phone's choices builds a family on the desktop (none falls back to the system's).
        for (choice in FontChoice.entries.filter { it != FontChoice.SYSTEM && it != FontChoice.CUSTOM }) {
            assertNotEquals("$choice", androidx.compose.ui.text.font.FontFamily.Default, AppFonts.family(choice))
        }
    }

    @Test
    fun theSettingsReachThePhonesLocals() {
        val s = AppSettings().copy(themeMode = ThemeMode.DARK, accent = 0xFF2EC27E.toInt())
        var seen: AppSettings? = null
        var phoneDark: Boolean? = null
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                seen = com.prism.music.ui.theme.LocalAppSettings.current
                phoneDark = com.prism.music.ui.theme.LocalIsDark.current
            }
        }
        rule.waitForIdle()
        assertEquals(s, seen)
        assertEquals(true, phoneDark)
    }

    @Test
    fun materialYouSetsTokensAndTones() {
        val s = AppSettings().copy(
            themeMode = ThemeMode.LIGHT, accent = 0xFF2E7D32.toInt(),
            shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU),
        )
        var scheme: ColorScheme? = null
        var theme: ThemeColors? = null
        var ui: PrismUi? = null
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                scheme = MaterialTheme.colorScheme
                theme = LocalDesktopThemeParts.current?.theme
                ui = LocalUi.current
            }
        }
        rule.waitForIdle()
        val sc = scheme!!
        val th = theme!!
        assertTrue(PrismTokens.material)
        assertTrue(PrismTokens.white)
        assertEquals(sc.primary, PrismTokens.whiteAccent?.now)
        assertEquals(
            listOf(sc.primary, sc.secondary, sc.tertiary, sc.primaryContainer, sc.secondaryContainer, sc.tertiaryContainer, sc.outlineVariant),
            PrismTokens.materialHues,
        )
        assertEquals(
            listOf(sc.onPrimary, sc.onSecondary, sc.onTertiary, sc.onPrimaryContainer, sc.onSecondaryContainer, sc.onTertiaryContainer, sc.onSurfaceVariant),
            PrismTokens.materialOnHues,
        )
        assertEquals(sc.tertiary, PrismTokens.materialTertiary)
        assertEquals(sc.primary, PrismTokens.hue(0))
        assertEquals(sc.secondary, PrismTokens.hue(1))
        assertEquals(sc.tertiary, PrismTokens.hue(2))
        assertEquals(sc.onPrimary, PrismTokens.onHue(0))
        assertEquals(listOf(0f to sc.primary, 1f to sc.primary), PrismTokens.spectrumColors(true))
        assertEquals(sc.primary, PrismTokens.spectrumAt(0f))
        assertEquals(sc.tertiary, PrismTokens.spectrumAt(1f))
        assertTrue(th.material)
        assertEquals(sc.onSurfaceVariant, th.ink2)
        assertEquals(sc.onSurfaceVariant, th.ink3)
        assertEquals(sc.outlineVariant, th.line)
        assertEquals(true, ui!!.material)
        // The desktop's own tokens are Material's roles, not Prism's translucent ink.
        assertEquals(sc.background, th.scheme.background)
        val colors = desktopColorsOf(th, Color(s.accent))
        assertEquals(sc.onSurfaceVariant, colors.navText)
        assertEquals(sc.secondaryContainer, colors.navActiveBg)
        assertEquals(sc.onSecondaryContainer, colors.navActiveText)
        assertEquals(sc.secondaryContainer, colors.chipActiveBg)
        assertEquals(sc.onSecondaryContainer, colors.chipActiveText)
        assertEquals(sc.primary, colors.likeActive)
    }

    @Test
    fun namedSchemeLightAndWhiteFollowScheme() {
        val variant = SchemeFamily.CATPPUCCIN.forMode(true, "mocha")!!
        val s = AppSettings().copy(
            themeMode = ThemeMode.DARK, accent = variant.accent.toInt(),
            shapes = AppSettings().shapes.copy(design = DesignLanguage.PRISM, scheme = SchemeFamily.CATPPUCCIN, schemeVariant = "mocha"),
        )
        var scheme: ColorScheme? = null
        var theme: ThemeColors? = null
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                scheme = MaterialTheme.colorScheme
                theme = LocalDesktopThemeParts.current?.theme
            }
        }
        rule.waitForIdle()
        val expectedLight = Schemes.light(variant)
        val th = theme!!
        assertFalse(PrismTokens.material)
        assertFalse(PrismTokens.white)
        assertNull(PrismTokens.whiteAccent)
        assertEquals(expectedLight.colors, PrismTokens.light.colors)
        assertEquals(expectedLight.ring, PrismTokens.light.ring)
        assertEquals(Color(variant.background.toInt()), th.scheme.background)
        assertEquals(Color(variant.background.toInt()), scheme!!.background)
        assertEquals(expectedLight.colors.map { it.second }, PrismTokens.spectrumColors(true).map { it.second })
        assertNotEquals(SpectrumPresets.PRISM_LIGHT.colors, PrismTokens.light.colors)
        assertFalse(th.white)
        // Named scheme inside Material You: Material shapes/type with the scheme's own pages, ink and light.
        assertFalse(PrismTokens.material)
    }

    @Test
    fun namedSchemeInsideMaterialYouKeepsNamedColors() {
        val variant = SchemeFamily.CATPPUCCIN.forMode(true, "mocha")!!
        val s = AppSettings().copy(
            themeMode = ThemeMode.DARK, accent = variant.accent.toInt(),
            shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU, scheme = SchemeFamily.CATPPUCCIN, schemeVariant = "mocha"),
        )
        var scheme: ColorScheme? = null
        var theme: ThemeColors? = null
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                scheme = MaterialTheme.colorScheme
                theme = LocalDesktopThemeParts.current?.theme
            }
        }
        rule.waitForIdle()
        val expectedLight = Schemes.light(variant)
        val th = theme!!
        assertTrue(PrismTokens.material)
        assertTrue(th.material)
        assertFalse(PrismTokens.white)
        assertFalse(th.white)
        assertNull(PrismTokens.whiteAccent)
        assertEquals(expectedLight.colors, PrismTokens.light.colors)
        assertEquals(Color(variant.background.toInt()), scheme!!.background)
        assertEquals(expectedLight.colors.map { it.second }, PrismTokens.spectrumColors(true).map { it.second })
        assertEquals(
            listOf(scheme!!.primary, scheme!!.secondary, scheme!!.tertiary, scheme!!.primaryContainer, scheme!!.secondaryContainer, scheme!!.tertiaryContainer, scheme!!.outlineVariant),
            PrismTokens.materialHues,
        )
    }

    @Test
    fun materialYouTypographyAndShapeSwitchImmediately() {
        val state = mutableStateOf(AppSettings().copy(themeMode = ThemeMode.LIGHT))
        var bodySize: TextUnit? = null
        var bodyLine: TextUnit? = null
        var materialFlag: Boolean? = null
        var cardShape: Shape? = null
        var tokensMaterial: Boolean? = null
        rule.setContent {
            PrismDesktopTheme(settings = state.value, systemDark = false) {
                val t = MaterialTheme.typography
                bodySize = t.bodyLarge.fontSize
                bodyLine = t.bodyLarge.lineHeight
                materialFlag = LocalUi.current.material
                cardShape = PrismDesktopTheme.shapes.card
                tokensMaterial = PrismTokens.material
            }
        }
        rule.waitForIdle()
        assertEquals(22.sp, bodyLine)
        assertEquals(false, materialFlag)
        assertEquals(false, tokensMaterial)
        val prismCard = PrismUi.from(state.value).card
        assertEquals(prismCard, cardShape)

        state.value = state.value.copy(shapes = state.value.shapes.copy(design = DesignLanguage.MATERIAL_YOU))
        rule.waitForIdle()
        assertEquals(true, materialFlag)
        assertEquals(true, tokensMaterial)
        // Material 3's type scale: bodyLarge is 16 sp on 24 sp (Prism's is on 22 sp until the design changes).
        val materialType = MaterialYou.typography(AppFonts.family(FontChoice.PRISM))
        assertEquals(materialType.bodyLarge.fontSize, bodySize)
        assertEquals(materialType.bodyLarge.lineHeight, bodyLine)
        assertEquals(24.sp, bodyLine)
        val materialUi = PrismUi.from(state.value)
        assertEquals(materialUi.card, cardShape)
        assertEquals(RoundedCornerShape(materialUi.m(16.dp)), cardShape)

        state.value = state.value.copy(shapes = state.value.shapes.copy(design = DesignLanguage.PRISM))
        rule.waitForIdle()
        assertEquals(false, materialFlag)
        assertEquals(22.sp, bodyLine)
        assertEquals(prismCard, cardShape)
    }

    @Test
    fun coverLightUpdatesThemeWithoutNewSeed() {
        val before = SpectrumPresets.coverStops
        try {
            SpectrumPresets.coverStops = emptyList()
            val s = AppSettings().copy(
                themeMode = ThemeMode.DARK, colorSource = ColorSource.CUSTOM, accent = 0xFF3A86FF.toInt(),
                spectrumPreset = SpectrumPresets.COVER,
            )
            var spectrum: List<Color>? = null
            rule.setContent {
                PrismDesktopTheme(settings = s, systemDark = false) { spectrum = PrismDesktopTheme.colors.spectrum }
            }
            rule.waitForIdle()
            val initialLight = PrismTokens.light
            val initialSpectrum = spectrum!!.toList()
            val stops = listOf(0xFFFF0000.toInt(), 0xFF0000FF.toInt())
            SpectrumPresets.coverStops = stops
            rule.waitUntil(5_000) { PrismTokens.light.colors != initialLight.colors }
            rule.waitUntil(5_000) { spectrum!!.toList() != initialSpectrum }
            val expected = SpectrumPresets.light("CUSTOM", stops, false)
            assertEquals(expected.colors, PrismTokens.light.colors)
            assertEquals(expected.colors.map { it.second }, spectrum!!.take(expected.colors.size).map { it })
        } finally {
            SpectrumPresets.coverStops = before
        }
    }

    @Test
    fun solidPagePreservesMaterialRoles() {
        val s = AppSettings().copy(shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU))
        val base = themeColors(s, false, Color(s.accent), null)
        val solid = Color(0xFF102030)
        val scheme = solidScheme(base.scheme, solid, 4.5f)
        val solidTheme = solidPageTheme(base, scheme, solidIsDark(solid))
        assertTrue(solidTheme.material)
        assertEquals(solid, solidTheme.scheme.background)
        assertEquals(base.light, solidTheme.light)
        assertEquals(base.white, solidTheme.white)
        assertEquals(base.settings, solidTheme.settings)
        assertNotNull(solidTheme.whiteAccent)
        assertEquals(scheme.primary, solidTheme.whiteAccent?.now)
        // A named scheme's light survives the swap too.
        val named = AppSettings().copy(shapes = s.shapes.copy(scheme = SchemeFamily.CATPPUCCIN, schemeVariant = "latte"))
        val namedBase = themeColors(named, false, Color(named.accent), null)
        val kept = solidPageTheme(namedBase, scheme, solidIsDark(solid))
        assertTrue(kept.material)
        assertEquals(namedBase.light, kept.light)
        assertEquals(scheme.primary, kept.whiteAccent?.now)
        // Prism design with a named scheme keeps no Material accent (its named light survives).
        val prismNamed = AppSettings().copy(shapes = s.shapes.copy(design = DesignLanguage.PRISM, scheme = SchemeFamily.CATPPUCCIN, schemeVariant = "latte"))
        val prismBase = themeColors(prismNamed, false, Color(prismNamed.accent), null)
        val prismKept = solidPageTheme(prismBase, scheme, solidIsDark(solid))
        assertFalse(prismKept.material)
        assertEquals(prismBase.light, prismKept.light)
        assertNull(prismKept.whiteAccent)
    }

    @Test
    fun materialYouAndNamedSchemesKeepReadableContrast() {
        val cases = listOf(
            AppSettings().copy(themeMode = ThemeMode.LIGHT, shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU)),
            AppSettings().copy(themeMode = ThemeMode.DARK, shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU)),
            // Picking a named scheme also sets its signature accent (SettingsRepository.setScheme).
            AppSettings().copy(
                themeMode = ThemeMode.LIGHT, accent = SchemeFamily.CATPPUCCIN.forMode(false, "latte")!!.accent.toInt(),
                shapes = AppSettings().shapes.copy(scheme = SchemeFamily.CATPPUCCIN, schemeVariant = "latte"),
            ),
            AppSettings().copy(
                themeMode = ThemeMode.DARK, accent = SchemeFamily.CATPPUCCIN.forMode(true, "mocha")!!.accent.toInt(),
                shapes = AppSettings().shapes.copy(scheme = SchemeFamily.CATPPUCCIN, schemeVariant = "mocha"),
            ),
            AppSettings().copy(
                themeMode = ThemeMode.DARK, contrast = ContrastLevel.HIGH,
                shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU, palette = MaterialPalette.VIBRANT),
            ),
        )
        for (s in cases) {
            val dark = s.themeMode == ThemeMode.DARK
            val theme = themeColors(s, dark, Color(s.accent), null)
            val c = desktopColorsOf(theme, Color(s.accent))
            val label = "${s.shapes.design}/${s.shapes.scheme}/${s.themeMode}/${s.contrast}"
            val bg = c.material.background
            fun ok(name: String, fg: Color, on: Color, min: Float = 4.5f) =
                assertTrue("$label $name: ${contrastRatio(fg, on)}", contrastRatio(fg, on) >= min)
            ok("titleBarText", c.titleBarText, bg)
            ok("searchPlaceholder", c.searchPlaceholder, c.searchFieldBg)
            ok("keycapText", c.keycapText, c.searchFieldBg)
            ok("sectionEyebrow", c.sectionEyebrow, bg)
            ok("navText", c.navText, bg)
            ok("navActiveText", c.navActiveText, c.navActiveBg)
            ok("chipActiveText", c.chipActiveText, c.chipActiveBg)
            ok("fullPlayerOnBg", c.fullPlayerOnBg, c.fullPlayerBg)
            ok("fullPlayerMuted", c.fullPlayerMuted, c.fullPlayerBg)
            ok("miniPlayerOnBg", c.miniPlayerOnBg, c.miniPlayerBgStart)
            ok("playButtonIcon", c.playButtonIcon, c.playButtonBg)
        }
    }

    @Test
    fun dynamicColorSchemeIsMaterialTonalFromWindowsAccent() {
        val before = androidx.compose.material3.WindowsAccent.override
        val accent = Color(0xFFE056FD)
        androidx.compose.material3.WindowsAccent.override = { accent }
        try {
            val context = android.content.Context()
            // ColorScheme is not a data class (identity equality): compare its roles through toString.
            assertEquals(MaterialYou.tonalScheme(accent, false, MaterialPalette.TONAL_SPOT).toString(), dynamicLightColorScheme(context).toString())
            assertEquals(MaterialYou.tonalScheme(accent, true, MaterialPalette.TONAL_SPOT).toString(), dynamicDarkColorScheme(context).toString())
            // Material You + wallpaper uses Windows' accent in the picked palette variant (VIBRANT here), not always
            // TONAL_SPOT; contrast still firms the roles once and pure black keeps black pages.
            val s = AppSettings().copy(
                themeMode = ThemeMode.LIGHT, colorSource = ColorSource.DYNAMIC,
                shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU, palette = MaterialPalette.VIBRANT),
            )
            val dynamic = desktopDynamicSchemes(s)
            assertNotNull(dynamic)
            val scheme = themeColors(s, false, Color(s.accent), dynamic).scheme
            assertEquals(MaterialYou.tonalScheme(accent, false, MaterialPalette.VIBRANT).toString(), scheme.toString())
            assertNotEquals(MaterialYou.tonalScheme(accent, false, MaterialPalette.TONAL_SPOT).toString(), scheme.toString())
            val high = s.copy(contrast = ContrastLevel.HIGH)
            val firmed = themeColors(high, false, Color(high.accent), desktopDynamicSchemes(high)).scheme
            assertNotEquals(scheme.toString(), firmed.toString())
            // Contrast is applied once by the shared MaterialYou.scheme, not baked into desktopDynamicSchemes.
            val once = MaterialYou.scheme(high, false, Color(high.accent), { d -> MaterialYou.tonalScheme(accent, d, MaterialPalette.VIBRANT, 0f) })
            assertEquals(once.toString(), firmed.toString())
            val black = s.copy(themeMode = ThemeMode.DARK, pureBlack = true)
            val pure = themeColors(black, true, Color(black.accent), desktopDynamicSchemes(black)).scheme
            assertEquals(Color.Black, pure.background)
            assertEquals(Color.Black, pure.surfaceContainerLowest)
            assertNotEquals(MaterialYou.tonalScheme(Color(0xFF3A86FF), false, MaterialPalette.TONAL_SPOT).toString(), scheme.toString())
            // Prism design + wallpaper keeps TONAL_SPOT (Material's baseline dynamic palette), as before.
            val prism = s.copy(shapes = s.shapes.copy(design = DesignLanguage.PRISM))
            val prismScheme = themeColors(prism, false, Color(prism.accent), desktopDynamicSchemes(prism)).scheme
            assertEquals(MaterialYou.tonalScheme(accent, false, MaterialPalette.TONAL_SPOT).toString(), prismScheme.toString())
        } finally {
            androidx.compose.material3.WindowsAccent.override = before
        }
    }

    @Test
    fun materialYouPalettePreviewMatchesTheActualTheme() {
        val before = androidx.compose.material3.WindowsAccent.override
        val accent = Color(0xFFE056FD)
        androidx.compose.material3.WindowsAccent.override = { accent }
        try {
            for (palette in MaterialPalette.entries) {
                for (dark in listOf(false, true)) {
                    val s = AppSettings().copy(
                        themeMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT,
                        colorSource = ColorSource.DYNAMIC, accent = 0xFF3A86FF.toInt(),
                        shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU, palette = palette),
                    )
                    val actual = themeColors(s, dark, seedFor(s, dark, null), desktopDynamicSchemes(s)).scheme
                    val preview = desktopPalettePreviewScheme(s, palette, dark)
                    assertEquals("preview matches actual for $palette dark=$dark", actual.toString(), preview.toString())
                    if (palette != MaterialPalette.MONOCHROME) {
                        assertTrue("Windows' accent seeds the preview under wallpaper", hueGap(hue(preview.primary), hue(accent)) < 12f)
                    }
                }
            }
            // Picked accent (not wallpaper) and contrast: the preview follows the same shared path too.
            val picked = AppSettings().copy(
                themeMode = ThemeMode.LIGHT, colorSource = ColorSource.CUSTOM, accent = 0xFF2E7D32.toInt(),
                contrast = ContrastLevel.HIGH,
                shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU, palette = MaterialPalette.EXPRESSIVE),
            )
            val actual = themeColors(picked, false, seedFor(picked, false, null), desktopDynamicSchemes(picked)).scheme
            assertEquals(actual.toString(), desktopPalettePreviewScheme(picked, MaterialPalette.EXPRESSIVE, false).toString())
            // A named scheme worn under Material You + Wallpaper also previews exactly as the theme draws it.
            val variant = SchemeFamily.CATPPUCCIN.forMode(false, "latte")!!
            val named = AppSettings().copy(
                themeMode = ThemeMode.LIGHT, colorSource = ColorSource.DYNAMIC, accent = variant.accent.toInt(),
                shapes = AppSettings().shapes.copy(
                    design = DesignLanguage.MATERIAL_YOU, palette = MaterialPalette.TONAL_SPOT,
                    scheme = SchemeFamily.CATPPUCCIN, schemeVariant = "latte",
                ),
            )
            val namedActual = themeColors(named, false, seedFor(named, false, null), desktopDynamicSchemes(named)).scheme
            assertEquals(
                namedActual.toString(),
                desktopPalettePreviewScheme(named, MaterialPalette.TONAL_SPOT, false).toString(),
            )
        } finally {
            androidx.compose.material3.WindowsAccent.override = before
        }
    }

    @Test
    fun dynamicThemeUsesPickedMaterialYouPaletteVariant() {
        val before = androidx.compose.material3.WindowsAccent.override
        val accent = Color(0xFFE056FD)
        androidx.compose.material3.WindowsAccent.override = { accent }
        try {
            val s = AppSettings().copy(
                themeMode = ThemeMode.LIGHT, colorSource = ColorSource.DYNAMIC,
                shapes = AppSettings().shapes.copy(design = DesignLanguage.MATERIAL_YOU, palette = MaterialPalette.VIBRANT),
            )
            var scheme: ColorScheme? = null
            rule.setContent {
                PrismDesktopTheme(settings = s, systemDark = false) { scheme = MaterialTheme.colorScheme }
            }
            rule.waitForIdle()
            assertEquals(desktopPalettePreviewScheme(s, MaterialPalette.VIBRANT, false).toString(), scheme!!.toString())
        } finally {
            androidx.compose.material3.WindowsAccent.override = before
        }
    }

    @Test
    fun desktopTypographyFollowsTheActiveLanguageForJoinedLetters() {
        val ar = com.prism.music.Strings.withLanguage("ar") { desktopTypography(AppSettings()) }
        assertTrue(ar.displayLarge.letterSpacing.value >= 0f)
        val en = com.prism.music.Strings.withLanguage("en") { desktopTypography(AppSettings()) }
        assertTrue(en.displayLarge.letterSpacing.value < 0f)
    }
}
