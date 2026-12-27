package android.icu.text

/**
 * Desktop stand-in for Android's own transliterator, the shared Romanizer's last resort without Google: a computer has
 * none, so such a line stays as it is and is asked for again another time.
 */
class Transliterator private constructor() {
    @Suppress("UNUSED_PARAMETER")
    fun transliterate(text: String): String = ""

    companion object {
        fun getInstance(id: String): Transliterator = throw UnsupportedOperationException("no transliterator here: $id")
    }
}
