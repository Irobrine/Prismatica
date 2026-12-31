package com.prism.music

import java.util.Locale
import kotlin.math.abs

/**
 * Desktop strings: reads the phone's `values[-*]/strings.xml` (English + 31 translations, copied read-only at build time)
 * alongside the desktop's own `values[-*]/desktop_strings.xml` (`d_`-prefixed ids).
 *
 * Picks the language from `-Dprism.lang` (override for tests/checks) or Windows' user UI language
 * (`Locale.getDefault(Locale.Category.DISPLAY)`), loading only the active language lazily and falling back to English
 * when a key is missing or the language isn't supported.
 */
object Strings {
    private const val STRING_BASE = 0x7f100000
    private const val PLURAL_BASE = 0x7f110000

    /**
     * Phone string ids used inside shared `app/` files (such as `Settings.kt` enum labels) whose phone wording doesn't
     * fit a computer; redirected to desktop `d_*` strings so `app/` stays untouched.
     */
    internal val DESKTOP_OVERRIDES: Map<String, String> = mapOf(
        "a_big_cover_tap_it_for" to "d_override_big_cover_click",
        "as_now_they_come_back_when" to "d_override_bars_come_back",
        "lyrics_and_the_queue_get_the" to "d_override_immersive_controls",
        "lyrics_you_synced_on_this_phone" to "d_override_lyrics_synced_here",
        "the_phone_s_volume" to "d_override_system_volume",
        // desktop/finish-m4: the self-test's words for a computer (the checks themselves are shared), Customize Home's pin hint.
        "selftest_info" to "d_override_selftest_info",
        "selftest_fix_online" to "d_override_selftest_fix_online",
        "selftest_fix_solver" to "d_override_selftest_fix_solver",
        "to_pin_an_album_playlist_artist" to "d_override_to_pin_section",
        // 1.9.1 N3: Offline mode info names this computer rather than a phone.
        "offline_mode_info" to "d_override_offline_mode_info",
        // desktop/theming: Windows wording for Material You and custom fonts.
        "material_you_info" to "d_override_material_you_info",
        "wallpaper" to "d_override_wallpaper",
        "use_a_font_from_your_phone" to "d_override_use_a_font_from_your_phone",
        "tap_to_pick_a_different_ttf" to "d_override_tap_to_pick_a_different_ttf",
        "that_isn_t_a_font_file" to "d_override_that_isn_t_a_font_file",
        // desktop/offline: kept playlists' info words (no Wi-Fi-only download row on a computer).
        "new_songs_in_these_playlists_download" to "d_override_new_songs_in_these_playlists_download",
        // desktop/analysis: computer wording for the analysis group's info lines.
        "analysis_group_info" to "d_override_analysis_group_info",
        "analysis_background_info" to "d_override_analysis_background_info",
        "analysis_tagger_info" to "d_override_analysis_tagger_info",
        // desktop/scans: computer wording for the scans, measure and video walk rows.
        "full_scan_info" to "d_override_full_scan_info",
        "measure_songs_now_info" to "d_override_measure_songs_now_info",
        "scans_lyrics_info" to "d_override_scans_lyrics_info",
        "update_music_videos_info" to "d_override_update_music_videos_info",
        "analysis_now_info" to "d_override_analysis_now_info",
        "sleep_scores_info" to "d_override_sleep_scores_info",
        "measure_songs_stopped_at" to "d_override_measure_songs_stopped_at",
        "analysis_stopped_at" to "d_override_analysis_stopped_at",
        "videos_stopped_at" to "d_override_videos_stopped_at",
        // desktop/scans: duplicate songs' info line (tap -> click).
        "scans_dedup_hide_info" to "d_override_scans_dedup_hide_info",
        // wave 5: installed Windows fonts (the phone mentions Android and phone fonts).
        "installed_fonts" to "d_override_installed_fonts",
        "installed_fonts_for_lyrics" to "d_override_installed_fonts_for_lyrics",
        "installed_fonts_detail" to "d_override_installed_fonts_detail",
        "installed_fonts_note" to "d_override_installed_fonts_note",
        "no_installed_fonts" to "d_override_no_installed_fonts",
        "installed_fonts_info" to "d_override_installed_fonts_info",
        "how_s_name_is_set_on" to "d_override_how_s_name_is_set_on",
        // wave 5: Prism Account, welcome/set-up and artist picker wording for a computer.
        "kept_on_this_phone_no_email" to "d_override_kept_on_this_phone_no_email",
        "who_you_are_in_prism_kept" to "d_override_who_you_are_in_prism_kept",
        "only_your_name_and_picture_go" to "d_override_only_your_name_and_picture_go",
        "home_greets_you_by_it_blend" to "d_override_home_greets_you_by_it_blend",
        "they_shape_your_daily_mixes_and" to "d_override_they_shape_your_daily_mixes_and",
        "your_phone_s_language" to "d_setup_computer_language",
        "on_this_phone" to "d_override_on_this_phone",
        // wave 5: Home offers/offline note, feed, player and settings wording for a computer.
        "home_shows_the_music_on_this" to "d_home_offline_note_body",
        "make_prism_lighter_on_this_phone" to "d_home_performance_offer_title",
        "feed_failed" to "d_feed_failed_desktop",
        "feed_setting_info" to "d_feed_setting_info_desktop",
        "imp_remind_info" to "d_override_imp_remind_info_desktop",
        "saved_while_playing_info" to "d_override_saved_while_playing_info_desktop",
        "saved_while_playing_none_body" to "d_saved_while_playing_none_body",
        "your_lossless_files_stay_on_the" to "d_offline_delete_all_lossless_stay",
        "your_own_song_files_stay" to "d_offline_delete_all_own_stay",
        "lossless_from_your_phone_s_music" to "d_offline_lossless_count",
        "rm_animated_covers_clear_what" to "d_rm_animated_covers_clear_what",
        "metadata_leave_blank" to "d_metadata_leave_blank",
        "more_from_nothing_offline" to "d_more_from_nothing_on_device",
        "artist_nothing_on_phone" to "d_artist_nothing_on_device",
    )

    /** Supported canonical keys mapped to Android resource folder names. */
    private val FOLDER_BY_KEY: Map<String, String> = mapOf(
        "en" to "values",
        "ar" to "values-ar",
        "bn" to "values-bn",
        "cs" to "values-cs",
        "de" to "values-de",
        "el" to "values-el",
        "es" to "values-es",
        "fa" to "values-fa",
        "fil" to "values-b+fil",
        "fr" to "values-fr",
        "he" to "values-iw",
        "hi" to "values-hi",
        "hu" to "values-hu",
        "id" to "values-in",
        "it" to "values-it",
        "ja" to "values-ja",
        "ko" to "values-ko",
        "ms" to "values-ms",
        "nl" to "values-nl",
        "pl" to "values-pl",
        "pt-BR" to "values-pt-rBR",
        "pt-PT" to "values-pt-rPT",
        "ro" to "values-ro",
        "ru" to "values-ru",
        "sv" to "values-sv",
        "th" to "values-th",
        "tr" to "values-tr",
        "uk" to "values-uk",
        "ur" to "values-ur",
        "vi" to "values-vi",
        "zh-Hans" to "values-zh-rCN",
        "zh-Hant" to "values-zh-rTW",
    )

    private data class Bundle(
        val key: String,
        val folder: String,
        val locale: Locale,
        val strings: Map<String, String>,
        val plurals: Map<String, Map<String, String>>,
    )

    @Volatile private var testLanguageOverride: String? = null
    @Volatile private var activeBundle: Bundle? = null
    private val englishBundle: Bundle by lazy { loadBundle("en", "values", Locale.US) }
    private val allBundles: List<Bundle> by lazy {
        FOLDER_BY_KEY.entries.map { (key, folder) ->
            if (folder == "values") englishBundle else loadBundle(key, folder, Locale.forLanguageTag(key))
        }
    }

    /** Overrides the active language for tests (pass null to restore `-Dprism.lang` / system default). */
    fun setLanguageForTest(tag: String?) {
        testLanguageOverride = tag
    }

    /** Runs [block] with the active language set to [tag], restoring the previous override afterward. */
    inline fun <T> withLanguage(tag: String?, block: () -> T): T {
        val prev = currentLanguageOverride()
        setLanguageForTest(tag)
        return try {
            block()
        } finally {
            setLanguageForTest(prev)
        }
    }

    @PublishedApi
    internal fun currentLanguageOverride(): String? = testLanguageOverride

    /** Canonical language key for the currently selected language (e.g. `"de"`, `"pt-BR"`, `"zh-Hant"`, `"en"`). */
    fun activeLanguageKey(): String = currentBundle().key

    /** Active `Locale` used for formatting numbers and strings. */
    fun activeLocale(): Locale = currentBundle().locale

    /** Normalizes any BCP-47, Java, or Android qualifier tag into Prism's canonical language key. */
    internal fun canonicalKey(tag: String): String {
        val cleaned = tag.trim()
            .let { if (it.startsWith("b+")) it.drop(2).replace('+', '-') else it }
            .replace('_', '-')
            .replace(Regex("^([A-Za-z]{2,3})-r([A-Za-z]{2})$"), "$1-$2")
        if (cleaned.isEmpty()) return "en"
        val l = Locale.forLanguageTag(cleaned)
        val lang = when (val x = l.language.lowercase(Locale.ROOT)) {
            "iw" -> "he"
            "in" -> "id"
            "ji" -> "yi"
            "tl" -> "fil"
            else -> x
        }
        val region = l.country.uppercase(Locale.ROOT)
        return when (lang) {
            "zh" -> "zh-" + when {
                l.script.isNotEmpty() -> l.script.lowercase(Locale.ROOT).replaceFirstChar { it.uppercaseChar() }
                region in setOf("TW", "HK", "MO") -> "Hant"
                else -> "Hans"
            }
            "pt" -> if (region.isEmpty() || region == "BR") "pt-BR" else "pt-PT"
            else -> lang.ifEmpty { "en" }
        }
    }

    /** Maps a language tag to its Android resource folder (`values`, `values-de`, `values-b+fil`, etc.). */
    internal fun folderFor(tag: String): String = FOLDER_BY_KEY[canonicalKey(tag)] ?: "values"

    private fun desiredTag(): String {
        testLanguageOverride?.let { return it }
        System.getProperty("prism.lang")?.takeIf { it.isNotBlank() }?.let { return it }
        return Locale.getDefault(Locale.Category.DISPLAY).toLanguageTag()
    }

    private fun currentBundle(): Bundle {
        val tag = desiredTag()
        val key = canonicalKey(tag)
        val folder = FOLDER_BY_KEY[key] ?: "values"
        val resolvedKey = if (folder == "values") "en" else key
        if (folder == "values") return englishBundle
        activeBundle?.takeIf { it.folder == folder }?.let { return it }
        val locale = Locale.forLanguageTag(resolvedKey)
        return loadBundle(resolvedKey, folder, locale).also { activeBundle = it }
    }

    private fun loadBundle(key: String, folder: String, locale: Locale): Bundle {
        val strings = LinkedHashMap<String, String>()
        val plurals = LinkedHashMap<String, Map<String, String>>()
        readXml("/$folder/strings.xml")?.let { parseXml(it, strings, plurals) }
        readXml("/$folder/desktop_strings.xml")?.let { parseXml(it, strings, plurals) }
        return Bundle(key, folder, locale, strings, plurals)
    }

    private fun readXml(resourcePath: String): String? =
        Strings::class.java.getResourceAsStream(resourcePath)?.use { it.readBytes().decodeToString() }

    private val STRING_TAG = Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
    private val PLURALS_TAG = Regex("<plurals name=\"([^\"]+)\"[^>]*>(.*?)</plurals>", RegexOption.DOT_MATCHES_ALL)
    private val ITEM_TAG = Regex("<item quantity=\"(\\w+)\">(.*?)</item>", RegexOption.DOT_MATCHES_ALL)

    internal fun parseXml(
        xml: String,
        stringsOut: MutableMap<String, String>,
        pluralsOut: MutableMap<String, Map<String, String>>,
    ) {
        for (m in STRING_TAG.findAll(xml)) {
            stringsOut[m.groupValues[1]] = unescape(m.groupValues[2])
        }
        for (p in PLURALS_TAG.findAll(xml)) {
            val forms = LinkedHashMap<String, String>()
            for (item in ITEM_TAG.findAll(p.groupValues[2])) {
                forms[item.groupValues[1]] = unescape(item.groupValues[2])
            }
            if (forms.isNotEmpty()) pluralsOut[p.groupValues[1]] = forms
        }
    }

    /** Unescapes XML entities and Android resource escapes as `aapt2` does. */
    internal fun unescape(raw: String): String {
        val decoded = raw
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\\\"")
            .replace("&apos;", "\\'")
            .replace("&amp;", "&")
        return compile(decoded)
    }

    /**
     * Android `aapt2` string compilation: unescapes `\'`, `\"`, `\n`, `\t`, `\uXXXX`, `\\`; preserves whitespace inside
     * `"quoted"` spans while collapsing unquoted whitespace runs to a single space and trimming edges.
     */
    internal fun compile(raw: String): String {
        val out = StringBuilder(raw.length)
        var quoted = false
        var space = false
        fun put(c: Char) {
            if (space && out.isNotEmpty()) out.append(' ')
            space = false
            out.append(c)
        }
        var i = 0
        while (i < raw.length) {
            val c = raw[i++]
            when {
                !quoted && c in " \t\n\u000B\u000C\r" -> space = true
                c == '"' -> quoted = !quoted
                c == '\\' && i < raw.length -> when (val e = raw[i++]) {
                    'n' -> put('\n')
                    't' -> put('\t')
                    'u' -> {
                        val hex = raw.substring(i, minOf(i + 4, raw.length)).takeWhile { it.isLetterOrDigit() }
                        hex.toIntOrNull(16)?.let { put(it.toChar()); i += hex.length } ?: put('u')
                    }
                    else -> put(e)
                }
                c == '\\' -> Unit
                else -> put(c)
            }
        }
        return out.toString()
    }

    /** CLDR cardinal plural category for integer [count] in Prism's canonical language [langKey]. */
    internal fun pluralCategory(langKey: String, count: Int): String {
        val n = abs(count)
        val n10 = n % 10
        val n100 = n % 100
        return when (langKey) {
            "ja", "ko", "zh-Hans", "zh-Hant", "th", "vi", "id", "ms" -> "other"
            "ar" -> when {
                n == 0 -> "zero"
                n == 1 -> "one"
                n == 2 -> "two"
                n100 in 3..10 -> "few"
                n100 in 11..99 -> "many"
                else -> "other"
            }
            "he" -> when (n) {
                1 -> "one"
                2 -> "two"
                else -> "other"
            }
            "fr", "pt-BR", "hi", "bn", "fa" -> if (n == 0 || n == 1) "one" else "other"
            "fil" -> if (n in 0..3 || (n10 != 4 && n10 != 6 && n10 != 9)) "one" else "other"
            "cs" -> when {
                n == 1 -> "one"
                n in 2..4 -> "few"
                else -> "other"
            }
            "pl" -> when {
                n == 1 -> "one"
                n10 in 2..4 && n100 !in 12..14 -> "few"
                (n != 1 && n10 in 0..1) || n10 in 5..9 || n100 in 12..14 -> "many"
                else -> "other"
            }
            "ro" -> when {
                n == 1 -> "one"
                n == 0 || n100 in 1..19 -> "few"
                else -> "other"
            }
            "ru", "uk" -> when {
                n10 == 1 && n100 != 11 -> "one"
                n10 in 2..4 && n100 !in 12..14 -> "few"
                n10 == 0 || n10 in 5..9 || n100 in 11..14 -> "many"
                else -> "other"
            }
            else -> if (n == 1) "one" else "other"
        }
    }

    /** The plural [id] for [n] in the active language (falling back to English), with [args] substituted. */
    fun plural(id: Int, n: Int, args: Array<out Any?>): String {
        val name = PLURAL_NAMES.getOrNull(id - PLURAL_BASE) ?: return "$n"
        val bundle = currentBundle()
        val forms = bundle.plurals[name]
        val (resolvedForms, langKey, locale) = if (forms != null) {
            Triple(forms, bundle.key, bundle.locale)
        } else {
            val enForms = englishBundle.plurals[name] ?: return "$n"
            Triple(enForms, "en", englishBundle.locale)
        }
        val cat = pluralCategory(langKey, n)
        val template = resolvedForms[cat] ?: resolvedForms["other"] ?: resolvedForms.values.firstOrNull() ?: return "$n"
        val formatArgs: Array<out Any?> = if (args.isEmpty()) arrayOf(n) else args
        return runCatching { String.format(locale, template, *formatArgs) }.getOrDefault(template)
    }

    /**
     * Every rendering of [id] across the supported languages (English included). Used where a value that crossed from
     * a phone in another UI language must still be recognised, such as a settings deep link's `?find=` group title.
     */
    fun translations(id: Int): Set<String> {
        val rawName = STRING_NAMES.getOrNull(id - STRING_BASE) ?: return emptySet()
        val name = DESKTOP_OVERRIDES[rawName] ?: rawName
        val out = LinkedHashSet<String>()
        for (bundle in allBundles) bundle.strings[name]?.let { out += it }
        englishBundle.strings[name]?.let { out += it }
        return out
    }

    /** The string [id] in the active language (falling back to English), with optional [args] substituted. */
    fun get(id: Int, args: Array<out Any?> = emptyArray()): String {
        val rawName = STRING_NAMES.getOrNull(id - STRING_BASE) ?: return "#$id"
        val name = DESKTOP_OVERRIDES[rawName] ?: rawName
        val bundle = currentBundle()
        val fromActive = bundle.strings[name]
        val (template, locale) = if (fromActive != null) {
            fromActive to bundle.locale
        } else {
            (englishBundle.strings[name] ?: name) to englishBundle.locale
        }
        return if (args.isEmpty()) template else runCatching { String.format(locale, template, *args) }.getOrDefault(template)
    }
}

fun tr(id: Int): String = Strings.get(id)
fun tr(id: Int, vararg args: Any?): String = Strings.get(id, args)

/** Plural [id] for [n] in the active language (all 32 languages supported, falling back to English). */
fun trp(id: Int, n: Int, vararg args: Any?): String = Strings.plural(id, n, args)

object BuildConfig {
    const val VERSION_CODE = 90; const val VERSION_NAME = "1.9.0-desktop-spike"; const val DEBUG = true
    /** No Last.fm key on the desktop (the phone reads one from local.properties): its extra genre tags are skipped, as on a phone built without one. */
    const val LASTFM_API_KEY = ""
    /** The phone's Last.fm secret's name, for the shared LastFm's defaults; the desktop hands its client the keys itself (desktop.services). */
    const val LASTFM_SECRET = ""
}

/** A number in the digits the language writes (Arabic's own), as a %d in a string comes out (the phone's localNumber). */
fun localNumber(n: Number): String = String.format(java.util.Locale.getDefault(), "%d", n.toLong())

/** [text] with its 0–9 in the language's digits (the phone's localDigits). */
fun localDigits(text: String): String {
    val zero = java.text.DecimalFormatSymbols.getInstance(java.util.Locale.getDefault()).zeroDigit
    return if (zero == '0') text else text.map { if (it in '0'..'9') zero + (it - '0') else it }.joinToString("")
}

/**
 * A date or time format in the listener's language from a [skeleton] of what to show (the phone's localDates, which asks
 * Android for the language's own pattern). Java 17 has no skeletons, so the few Replay uses are written out here, day
 * before month where the language writes dates that way, and the hour in 12 or 24 as the language tells time.
 */
fun localDates(skeleton: String): java.time.format.DateTimeFormatter {
    val locale = java.util.Locale.getDefault()
    val chrono = java.time.chrono.IsoChronology.INSTANCE
    val medium = java.time.format.DateTimeFormatterBuilder.getLocalizedDateTimePattern(java.time.format.FormatStyle.MEDIUM, null, chrono, locale)
    val shortTime = java.time.format.DateTimeFormatterBuilder.getLocalizedDateTimePattern(null, java.time.format.FormatStyle.SHORT, chrono, locale)
    val dayFirst = medium.trimStart().startsWith("d")
    val h24 = !shortTime.contains('a') && !shortTime.contains('B')
    val pattern = when (skeleton) {
        "MMMd" -> if (dayFirst) "d MMM" else "MMM d"
        "MMMMd" -> if (dayFirst) "d MMMM" else "MMMM d"
        "MMMEd" -> if (dayFirst) "EEE d MMM" else "EEE, MMM d"
        "yMMMd" -> if (dayFirst) "d MMM y" else "MMM d, y"
        "yMMMEd" -> if (dayFirst) "EEE d MMM y" else "EEE, MMM d, y"
        "MMMMy" -> "MMMM y"
        "j" -> if (h24) "HH" else "h a"
        "jmm" -> if (h24) "HH:mm" else "h:mm a"
        else -> skeleton.replace("j", if (h24) "H" else "h")
    }
    return java.time.format.DateTimeFormatter.ofPattern(pattern, locale).withDecimalStyle(java.time.format.DecimalStyle.of(locale))
}
