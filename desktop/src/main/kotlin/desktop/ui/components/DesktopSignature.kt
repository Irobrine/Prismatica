package desktop.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import com.prism.music.data.prefs.FontChoice
import com.prism.music.ui.theme.AppFonts
import com.prism.music.ui.theme.ArtistType
import com.prism.music.ui.theme.ArtistTypography
import com.prism.music.ui.theme.LocalIsDark
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.SignatureEffect
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The desktop's ArtistTypography: the phone's styles (shared ui/theme/ArtistType.kt) with each style's typeface mapped
 * to one of Prism's bundled AppFonts families instead of Android's /system/fonts (which don't exist on Windows). The
 * everyday "standard" signature is drawn in the app's own picked font by [desktopSignatureStyle], as on the phone.
 */
fun desktopArtistType(type: ArtistType): ArtistType {
    val family = AppFonts.family(
        when (type.key) {
            "condensed", "smallcaps" -> FontChoice.GEOMETRIC
            "extended", "outline" -> FontChoice.CLEAN
            "poster", "standard" -> FontChoice.PRISM
            "serif", "elegant", "italic", "slab", "gradient", "autograph" -> FontChoice.SERIF
            "rounded", "neon" -> FontChoice.ROUNDED
            "typewriter" -> FontChoice.MONO
            else -> FontChoice.PRISM
        },
    )
    return type.copy(
        family = family,
        // The bundled serif has no italic face: the autograph style still asks for the slanted look.
        italic = type.italic || type.key == "autograph",
    )
}

/** The desktop's mapped style for a saved signature key (null when the key isn't one of Prism's). */
fun desktopArtistTypeFor(key: String?): ArtistType? = ArtistTypography.byKey(key)?.let(::desktopArtistType)

/** The listener's pick for this artist (mapped for desktop), else a headliner's genre style or standard. */
fun desktopArtistFor(id: String, genre: String?, audience: Long, chosen: String? = null): ArtistType =
    desktopArtistType(ArtistTypography.forArtist(id, genre, audience, chosen))

/** The audience number in a YouTube subscriber string ("1.2M subscribers"), as ArtistTypography reads it. */
fun desktopArtistAudience(subscribers: String?): Long = ArtistTypography.parseAudience(subscribers)

/** The artist's genre for their signature, given at most 1.5 s (the phone's ArtistScreen timeout), null on failure. */
suspend fun resolveArtistGenre(name: String, genre: (suspend (String) -> String?)?): String? =
    if (genre == null) null else withTimeoutOrNull(1_500) { runCatching { genre(name) }.getOrNull() }

/** The text style for a signature at [sizeSp], with its effect (outline, glow, gradient) in the page's accent. */
@Composable
fun desktopSignatureStyle(type: ArtistType, sizeSp: Float, align: TextAlign = TextAlign.Center): TextStyle {
    val accent = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onSurface
    val dark = LocalIsDark.current
    val density = LocalDensity.current
    // Standard is the plain headline, so it's in the font picked for Prism (the phone's #139).
    val appFont = MaterialTheme.typography.headlineLarge.fontFamily
    val base = TextStyle(
        fontFamily = if (type.key == ArtistTypography.standard.key && appFont != null) appFont else type.family,
        fontWeight = type.weight,
        fontStyle = if (type.italic) FontStyle.Italic else FontStyle.Normal,
        fontSize = sizeSp.sp,
        lineHeight = (sizeSp * type.lineHeight).sp,
        letterSpacing = type.tracking.em,
        textAlign = align,
        color = ink,
        shadow = when (type.effect) {
            SignatureEffect.GLOW -> Shadow(accent.copy(alpha = 0.95f), blurRadius = sizeSp * 0.9f)
            else -> Shadow(Color.Black.copy(alpha = if (dark) 0.32f else 0f), blurRadius = 18f)
        },
        drawStyle = if (type.effect == SignatureEffect.OUTLINE) {
            Stroke(width = with(density) { (sizeSp * 0.03f).sp.toPx() }.coerceAtLeast(2f), join = StrokeJoin.Round)
        } else null,
    )
    return if (type.effect == SignatureEffect.GRADIENT) {
        // The accent, drifting a little round the color wheel.
        val hsl = FloatArray(3).also { ColorUtils.colorToHSL(accent.toArgb(), it) }
        val second = Color(
            ColorUtils.HSLToColor(
                floatArrayOf((hsl[0] + 48f) % 360f, hsl[1], (hsl[2] + if (dark) 0.08f else -0.06f).coerceIn(0.2f, 0.85f)),
            ),
        )
        base.copy(brush = Brush.linearGradient(listOf(accent, second, ink.copy(alpha = 0.9f))))
    } else base
}

/**
 * An artist's name in their signature: shrunk until it fits in two lines, then written on from left to right once
 * [ready] (the typeface depends on the genre, which may take a moment). Long-pressing it calls [onLongPress].
 */
@Composable
fun DesktopArtistSignature(
    name: String,
    type: ArtistType,
    ready: Boolean,
    modifier: Modifier = Modifier,
    onLongPress: (() -> Unit)? = null,
) {
    val reduceMotion = LocalUi.current.reduceMotion
    var scale by remember(name, type) { mutableFloatStateOf(1f) }
    var fits by remember(name, type) { mutableStateOf(false) }
    var inkLeft by remember(name, type) { mutableFloatStateOf(0f) }
    var inkRight by remember(name, type) { mutableFloatStateOf(0f) }
    val reveal = remember(name, type.key) { Animatable(0f) }
    LaunchedEffect(ready, fits, type.key) {
        if (!ready || !fits) return@LaunchedEffect
        if (reduceMotion) reveal.snapTo(1f) else reveal.animateTo(1f, tween(1_300, easing = FastOutSlowInEasing))
    }
    val text = if (type.caps) name.uppercase() else name
    Text(
        text,
        modifier
            .then(if (onLongPress != null) Modifier.pointerInput(onLongPress) { detectTapGestures(onLongPress = { onLongPress() }) } else Modifier)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                if (!fits) return@drawWithContent
                drawContent()
                val r = reveal.value
                if (r < 1f) {
                    val edge = size.width * 0.16f
                    val from = inkLeft - edge
                    val x = from + (inkRight + edge - from) * r
                    drawRect(
                        Brush.horizontalGradient(0f to Color.Black, 1f to Color.Transparent, startX = x - edge, endX = x),
                        blendMode = BlendMode.DstIn,
                    )
                }
            },
        maxLines = 2,
        softWrap = true,
        style = desktopSignatureStyle(type, type.size * scale),
        onTextLayout = { r ->
            if ((r.hasVisualOverflow || r.lineCount > 2 || (r.lineCount == 2 && name.length < 12)) && scale > 0.45f) scale *= 0.9f
            else {
                inkLeft = (0 until r.lineCount).minOfOrNull { r.getLineLeft(it) } ?: 0f
                inkRight = (0 until r.lineCount).maxOfOrNull { r.getLineRight(it) } ?: 0f
                fits = true
            }
        },
    )
}

/** A one-line sample of a signature, for the style picker. */
@Composable
fun DesktopSignatureSample(name: String, type: ArtistType, modifier: Modifier = Modifier) {
    val size = (type.size * 0.62f).coerceAtMost(34f)
    Text(
        if (type.caps) name.uppercase() else name,
        modifier,
        style = desktopSignatureStyle(type, size, TextAlign.Start).let { if (type.effect == SignatureEffect.GLOW) it else it.copy(shadow = null) },
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
