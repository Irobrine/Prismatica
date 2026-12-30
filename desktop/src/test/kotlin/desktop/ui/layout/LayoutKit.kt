package desktop.ui.layout

import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertTrue
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext

/** A window of [width] × [height] dp drawn off screen (no window is opened), and where its texts ended up. */
class Drawn(val width: Int, val height: Int, content: @Composable () -> Unit) : AutoCloseable {
    // What the window's own coroutines resume is run here, between frames: by default it runs on whichever thread woke it.
    private val queued = ConcurrentLinkedQueue<Runnable>()
    private val here = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) { queued += block }
    }
    private val scene = ImageComposeScene(width, height, Density(1f), here, content)
    private var t = 0L

    private fun run() { while (true) (queued.poll() ?: return).run() }

    fun frames(count: Int = 20) = repeat(count) { run(); scene.render(t).close(); t += 50_000_000L; Thread.sleep(10) }

    fun waitFor(found: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!found() && System.currentTimeMillis() < end) frames(1)
        frames()
        assertTrue("never drawn", found())
    }

    private fun all(): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun walk(n: SemanticsNode) { out += n; n.children.forEach(::walk) }
        scene.semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
        return out
    }

    fun tag(tag: String): SemanticsNode? = all().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    private fun says(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    fun find(text: String): SemanticsNode? = all().firstOrNull { says(it) == text }

    fun text(text: String): SemanticsNode = requireNotNull(find(text)) { "\"$text\" isn't drawn" }

    fun click(tag: String) {
        requireNotNull(requireNotNull(tag(tag)) { tag }.config.getOrNull(SemanticsActions.OnClick)?.action).invoke()
        frames()
    }

    fun picture(file: File) {
        file.parentFile.mkdirs()
        scene.render(t).use { img -> img.encodeToData(EncodedImageFormat.PNG)!!.use { file.writeBytes(it.bytes) } }
    }

    override fun close() = scene.close()

    /** The whole of [n] as laid out, whether or not it is scrolled out of sight. */
    fun laid(n: SemanticsNode): Rect = IntSize(n.size.width, n.size.height).toSize().toRect().translate(n.positionInWindow)

    /** [n] is all there: nothing of it is cut off by the window or by a part that scrolls. */
    fun whole(n: SemanticsNode, what: String) {
        val box = laid(n)
        val seen = n.boundsInWindow
        assertTrue("$what is cut off: $box, seen $seen in ${width}x$height", seen.width >= box.width - 1 && seen.height >= box.height - 1 && box.width > 0)
    }

    fun insideAcross(n: SemanticsNode, what: String) {
        val box = laid(n)
        assertTrue("$what leaves the window: $box in ${width}x$height", box.left >= 0 && box.right <= width)
    }

    private fun layout(n: SemanticsNode): TextLayoutResult {
        val out = ArrayList<TextLayoutResult>()
        n.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(out)
        return out.first()
    }

    /** No word is broken between two lines (the "one letter per line" fault), and no more lines than [lines]. */
    fun reads(text: String, lines: Int = 3) {
        val node = text(text)
        val l = layout(node)
        assertTrue("\"$text\" takes ${l.lineCount} lines in ${width}x$height", l.lineCount <= lines)
        for (i in 0 until l.lineCount - 1) {
            val end = l.getLineEnd(i)
            assertTrue("\"$text\" is broken inside a word in ${width}x$height", text[end - 1] == ' ' || text[end - 1] == '-' || text.getOrNull(end) == ' ')
        }
        // By the lines themselves: the layout's own overflow flags compare against the room offered, not the text.
        val fits = (0 until l.lineCount).all { !l.isLineEllipsized(it) && l.getLineRight(it) - l.getLineLeft(it) <= node.size.width + 1f }
        assertTrue("\"$text\" doesn't fit its box in ${width}x$height: ${node.size}", fits && l.getLineBottom(l.lineCount - 1) <= node.size.height + 1f)
        // One line: the box holds the whole of it, not a clipped start.
        if (lines == 1) assertTrue("\"$text\" is clipped in ${width}x$height: ${node.size}", l.multiParagraph.maxIntrinsicWidth <= node.size.width + 1f)
        insideAcross(node, "\"$text\"")
    }

    fun apart(a: SemanticsNode, b: SemanticsNode, what: String) =
        assertTrue("$what overlap: ${laid(a)} and ${laid(b)} in ${width}x$height", !laid(a).overlaps(laid(b)))
}

/** [block] in [language], then as before. */
fun <T> inLanguage(language: String?, block: () -> T): T {
    val before = com.prism.music.Strings.currentLanguageOverride()
    com.prism.music.Strings.setLanguageForTest(language)
    try { return block() } finally { com.prism.music.Strings.setLanguageForTest(before) }
}

val shots = File("build/shots/layout-fixes")
