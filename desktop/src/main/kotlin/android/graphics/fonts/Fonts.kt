package android.graphics.fonts

import java.io.File

// Desktop stand-ins for Android's font classes the shared AppFonts touches (ui/theme/Tokens.kt). The desktop doesn't
// list the PC's installed fonts yet (a settings-page task), so SystemFonts is empty; Font.Builder checks a file the way
// Android does, through Skia.

object SystemFonts {
    @JvmStatic fun getAvailableFonts(): Set<Font> = emptySet()
}

class FontStyle(val weight: Int = 400, val slant: Int = FONT_SLANT_UPRIGHT) {
    companion object {
        const val FONT_SLANT_UPRIGHT = 0
    }
}

class Font private constructor(val file: File?, val style: FontStyle) {
    class Builder(private val file: File) {
        /** Throws, as Android's does, when the file isn't a font Skia can read. */
        fun build(): Font {
            // Validate from bytes: Skia's makeFromFile keeps the file mapped/open on Windows, which stopped
            // AppFonts.remove from deleting an imported font (and left the font "available").
            val data = org.jetbrains.skia.Data.makeFromBytes(file.readBytes())
            org.jetbrains.skia.FontMgr.default.makeFromData(data) ?: error("Not a font: ${file.name}")
            return Font(file, FontStyle())
        }
    }
}

class FontFamily private constructor() {
    class Builder(@Suppress("UNUSED_PARAMETER") font: Font) {
        fun build(): FontFamily = FontFamily()
    }
}
