package desktop.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.WindowsAccent
import androidx.compose.ui.graphics.Color
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ColorSource
import com.prism.music.data.prefs.DesignLanguage
import com.prism.music.data.prefs.MaterialPalette
import com.prism.music.ui.theme.MaterialYou
import com.prism.music.ui.theme.seedFor
import com.prism.music.ui.theme.themeColors

/**
 * Windows' accent as the seed for "Wallpaper" on the desktop, with Material's baseline purple when Windows gives none
 * (as the dynamic scheme stand-ins in androidx.compose.material3.DynamicColor.kt do).
 */
fun desktopDynamicSeed(): Color = WindowsAccent.color() ?: WindowsAccent.FALLBACK

/**
 * The desktop's stand-in for the phone's `dynamicSchemes` (shared ui/theme/Theme.kt): under [ColorSource.DYNAMIC] the
 * Material 3 scheme grows from Windows' accent. Material You honours the picked palette variant ([AppSettings.shapes]
 * palette); Prism uses Material's TONAL_SPOT. Contrast is left at 0 here because the shared MaterialYou.scheme /
 * themeColors applies the settings' contrast once (firmDynamic for a dynamic scheme, the tonal/firmed path otherwise).
 */
fun desktopDynamicSchemes(s: AppSettings): ((Boolean) -> ColorScheme)? {
    if (s.colorSource != ColorSource.DYNAMIC) return null
    val palette = if (s.shapes.design == DesignLanguage.MATERIAL_YOU) s.shapes.palette else MaterialPalette.TONAL_SPOT
    return { dark -> MaterialYou.tonalScheme(desktopDynamicSeed(), dark, palette, contrast = 0f) }
}

/**
 * The seed a Material You palette card previews for [s] on a [dark] page: Windows' accent under "Wallpaper", otherwise
 * the picked accent (its light-mode variant in light mode), exactly as the theme resolves it.
 */
fun desktopPaletteSeed(s: AppSettings, dark: Boolean): Color =
    if (s.colorSource == ColorSource.DYNAMIC) desktopDynamicSeed()
    else Color(if (!dark && s.accentLight != 0) s.accentLight else s.accent)

/**
 * The scheme a Material You palette card previews for [s] with [palette]: the same shared themeColors call
 * PrismDesktopTheme makes (effective seed, Windows' accent under Wallpaper, contrast, pure black and a named scheme
 * when one is worn), so the card shows what picking that palette actually draws.
 */
fun desktopPalettePreviewScheme(s: AppSettings, palette: MaterialPalette, dark: Boolean): ColorScheme {
    val preview = s.copy(shapes = s.shapes.copy(palette = palette))
    // seedFor is the stored pick (which a named scheme mixes its accent from); Material You's dynamic scheme uses
    // Windows' accent itself, so under Wallpaper the preview still follows Windows' accent unless a named scheme is worn.
    return themeColors(preview, dark, seedFor(preview, dark, null), desktopDynamicSchemes(preview)).scheme
}
