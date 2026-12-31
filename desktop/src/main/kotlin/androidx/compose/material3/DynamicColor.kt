package androidx.compose.material3

import android.content.Context
import androidx.compose.ui.graphics.Color
import com.prism.music.data.prefs.MaterialPalette
import com.prism.music.ui.theme.MaterialYou

// Desktop stand-ins for Android 12's wallpaper colors ("Color source: wallpaper" in the shared Theme.kt). Windows has
// no wallpaper palette, but it has an accent color the listener picks (Settings → Personalization → Colors): the
// scheme is Material 3's tonal palette grown from that, the way the phone's grows from the wallpaper's. Without one,
// Material's baseline purple (#6750A4).

fun dynamicDarkColorScheme(@Suppress("UNUSED_PARAMETER") context: Context): ColorScheme =
    MaterialYou.tonalScheme(WindowsAccent.color() ?: WindowsAccent.FALLBACK, dark = true, MaterialPalette.TONAL_SPOT)

fun dynamicLightColorScheme(@Suppress("UNUSED_PARAMETER") context: Context): ColorScheme =
    MaterialYou.tonalScheme(WindowsAccent.color() ?: WindowsAccent.FALLBACK, dark = false, MaterialPalette.TONAL_SPOT)

/** Windows' accent color (HKCU\Software\Microsoft\Windows\DWM\AccentColor, stored as 0xAABBGGRR), read, never written. */
object WindowsAccent {
    val FALLBACK = Color(0xFF6750A4)

    /** Tests set this to stand in for Windows' answer. */
    @Volatile var override: (() -> Color?)? = null

    fun color(): Color? = override?.invoke() ?: runCatching {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) return null
        val abgr = com.sun.jna.platform.win32.Advapi32Util.registryGetIntValue(
            com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, "Software\\Microsoft\\Windows\\DWM", "AccentColor",
        )
        fromAbgr(abgr)
    }.getOrNull()

    /** 0xAABBGGRR (the registry's order) as an opaque color. */
    fun fromAbgr(abgr: Int): Color {
        val r = abgr and 0xFF
        val g = (abgr shr 8) and 0xFF
        val b = (abgr shr 16) and 0xFF
        return Color(r, g, b)
    }
}
