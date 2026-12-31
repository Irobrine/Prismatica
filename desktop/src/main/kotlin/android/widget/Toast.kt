package android.widget

/**
 * Where the desktop shows the notes shared code sends through Android's Toast (for example PlayerLyrics' "translation
 * unavailable right now"). The shell sets [show] to its status-line notice; headless/test runs fall back to stderr.
 */
object ToastSink {
    @Volatile var show: ((String) -> Unit)? = null

    fun post(text: String) {
        val sink = show
        if (sink != null) {
            runCatching { sink(text) }.onFailure { System.err.println("Prism: $text") }
        } else {
            System.err.println("Prism: $text")
        }
    }
}

/** Desktop stand-in for Android's Toast, forwarding shared user-facing notes to [ToastSink]. */
class Toast private constructor(private val text: CharSequence) {
    fun show() { ToastSink.post(text.toString()) }

    companion object {
        const val LENGTH_SHORT = 0
        const val LENGTH_LONG = 1
        @Suppress("UNUSED_PARAMETER")
        @JvmStatic fun makeText(context: android.content.Context, text: CharSequence, duration: Int): Toast = Toast(text)
    }
}
