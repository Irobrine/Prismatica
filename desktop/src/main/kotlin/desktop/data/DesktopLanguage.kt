package desktop.data

import android.content.Context
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.tr
import java.io.File
import java.text.Collator
import java.util.Locale

/**
 * The language Prism speaks on this computer (the phone's AppLanguage, for a window): Windows' language by default, or
 * one picked in set-up or Settings, kept in `<data>/prefs/language.json` (the phone's `language` preference file, key
 * `tag`; "" follows the computer). The app's text reads `-Dprism.lang` first (Strings.kt), so [applyAtStart] puts the
 * picked tag there before anything is drawn. A change takes effect at the next start (the caller asks for a relaunch).
 */
object DesktopLanguage {
    /** Follow the computer (the phone's `AppLanguage.PHONE`). */
    const val PHONE = ""

    /** The languages Prism has (each one's values-xx folder; English first), as the phone lists them. */
    val available: List<String> = listOf(
        "en", "es", "pt-BR", "pt-PT", "fr", "de", "it", "nl", "sv", "pl", "cs", "ro", "hu", "el", "ru", "uk", "tr",
        "ar", "fa", "he", "hi", "bn", "ur", "id", "ms", "vi", "th", "fil", "ja", "ko", "zh-CN", "zh-TW",
    )

    /** One row of the language picker: its tag, its own name, and the same language as this computer writes it. */
    data class Choice(val tag: String, val label: String, val second: String?)

    private fun prefs(dataDir: File) =
        DesktopSettings.prefsContext(dataDir).getSharedPreferences("language", Context.MODE_PRIVATE)

    /** The picked language's tag ("es", "pt-BR"), or [PHONE] to follow the computer. */
    fun picked(dataDir: File = DesktopPaths.dataDir): String =
        prefs(dataDir).getString("tag", PHONE).orEmpty()

    /** Saves [tag] ([PHONE] to follow the computer). Takes effect at the next start ([applyAtStart]). */
    fun save(tag: String, dataDir: File = DesktopPaths.dataDir) {
        val clean = tag.trim()
        prefs(dataDir).edit().apply {
            if (clean.isEmpty()) remove("tag") else putString("tag", clean)
        }.apply()
    }

    /** Puts the saved language where Strings.kt reads it, before the first text is drawn. */
    fun applyAtStart(dataDir: File = DesktopPaths.dataDir, publish: (String) -> Unit = { System.setProperty("prism.lang", it) }) {
        val tag = picked(dataDir)
        if (tag.isNotEmpty()) publish(tag)
    }

    /** A language's name in itself ("Español", "日本語"), as the phone's AppLanguage.nativeName writes it. */
    fun nativeName(tag: String): String {
        val l = Locale.forLanguageTag(
            when (tag) {
                "zh-CN" -> "zh-Hans"
                "zh-TW" -> "zh-Hant"
                else -> tag
            },
        )
        return l.getDisplayName(l).replaceFirstChar { if (it.isLowerCase()) it.titlecase(l) else it.toString() }
    }

    /** [tag]'s language as this computer writes it ("Spanish"), or null when that is already its own name. */
    fun computerName(tag: String): String? {
        if (tag == PHONE) return null
        val own = nativeName(tag)
        val name = Locale.forLanguageTag(tag).getDisplayName(Locale.getDefault(Locale.Category.DISPLAY))
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        return name.takeIf { it != own }
    }

    /** The computer's own language, as a row's second line ("English (United States)"). */
    fun computerLanguageName(): String {
        val locale = Locale.getDefault(Locale.Category.DISPLAY)
        return locale.getDisplayName(locale).replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
    }

    /** The picker's rows: following the computer first, then every language Prism has, sorted by its own name. */
    fun choices(): List<Choice> {
        val collator = Collator.getInstance(Locale.ROOT)
        val rest = available.sortedWith(compareBy(collator) { nativeName(it) }).map { tag ->
            Choice(tag, nativeName(tag), computerName(tag))
        }
        return listOf(Choice(PHONE, tr(R.string.your_phone_s_language), computerLanguageName())) + rest
    }

    /** The tag as Prism's bundled language keys write it (delegates to Strings' own canonicalizer). */
    internal fun canonical(tag: String): String = Strings.canonicalKey(tag)
}
