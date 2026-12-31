package desktop.app

import android.content.Context
import android.widget.Toast
import android.widget.ToastSink
import org.junit.Assert.assertEquals
import org.junit.Test

/** The desktop Toast stand-in forwards shared user-facing notes to the shell's notice sink. */
class ToastSinkTest {
    @Test fun toastNotesReachTheSink() {
        val seen = ArrayList<String>()
        val prev = ToastSink.show
        try {
            ToastSink.show = { seen += it }
            Toast.makeText(Context(), "translation unavailable", Toast.LENGTH_SHORT).show()
            assertEquals(listOf("translation unavailable"), seen)
        } finally {
            ToastSink.show = prev
        }
    }
}
