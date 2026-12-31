package desktop.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismOutlinedButton
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.theme.PrismIcons

/** Tags for tests. */
object WelcomeTags {
    const val SCREEN = "welcome"
    const val ACCOUNT = "welcome_account"
    const val SIGN_IN = "welcome_sign_in"
    const val SKIP = "welcome_skip"
    const val RESTORE = "welcome_restore"
}

/**
 * The welcome screen for an install that was there before and isn't set up (the phone's WelcomeScreen): a Prism
 * Account first (all on this computer, no sign-in anywhere), Google's sign-in for the YouTube Music library, Skip,
 * and restoring a backup. [onRestore] hides the restore button when null.
 */
@Composable
fun WelcomeScreen(
    onSignIn: () -> Unit,
    onAccount: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
    onRestore: (() -> Unit)? = null,
) {
    Box(modifier.fillMaxSize().background(Color(0xFF07060C)).testTag(WelcomeTags.SCREEN)) {
        Canvas(Modifier.fillMaxSize()) {
            val cols = listOf(Color(0xFF7C5CFF), Color(0xFFFF3B5C), Color(0xFF00B4D8), Color(0xFFFFB627))
            cols.forEachIndexed { i, col ->
                val p = Offset(size.width * (0.5f + 0.35f * kotlin.math.cos(i * 1.6f)), size.height * (0.35f + 0.22f * kotlin.math.sin(i * 2.08f)))
                drawCircle(
                    Brush.radialGradient(listOf(col.copy(alpha = 0.55f), Color.Transparent), p, size.width * 0.7f),
                    size.width * 0.7f, p,
                )
            }
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color(0xFF07060C)), startY = size.height * 0.35f))
        }
        val scroll = rememberScrollState()
        Column(
            Modifier.align(Alignment.Center).widthIn(max = 480.dp).fillMaxWidth().verticalScroll(scroll)
                .padding(28.dp),
            verticalArrangement = Arrangement.Bottom,
        ) {
            Text(tr(R.string.app_name), color = Color.White, style = MaterialTheme.typography.displayLarge)
            Text(
                tr(R.string.your_music_refracted), color = Color.White.copy(alpha = 0.8f),
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(Modifier.height(28.dp))
            Feature(PrismIcons.Play, tr(R.string.welcome_line_music))
            Feature(PrismIcons.Lyrics, tr(R.string.welcome_line_lyrics))
            Feature(PrismIcons.Palette, tr(R.string.welcome_line_looks))
            Spacer(Modifier.height(32.dp))
            // A Prism Account first: it's all on this computer, no sign-in anywhere. Google's for YouTube Music.
            PrismButton(
                onClick = onAccount,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(WelcomeTags.ACCOUNT),
                shape = RoundedCornerShape(18.dp),
            ) { Text(tr(R.string.make_a_prism_account), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center) }
            Text(
                tr(R.string.kept_on_this_phone_no_email),
                color = Color.White.copy(alpha = 0.62f), style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
            PrismOutlinedButton(
                onClick = onSignIn,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 52.dp).testTag(WelcomeTags.SIGN_IN),
                shape = RoundedCornerShape(18.dp),
            ) { Text(tr(R.string.sign_in_with_google), color = Color.White, textAlign = TextAlign.Center) }
            PrismTextButton(
                onClick = onSkip,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag(WelcomeTags.SKIP),
            ) { Text(tr(R.string.skip_for_now), color = Color.White.copy(alpha = 0.8f)) }
            if (onRestore != null) PrismTextButton(
                onClick = onRestore,
                modifier = Modifier.fillMaxWidth().testTag(WelcomeTags.RESTORE),
            ) { Text(tr(R.string.restore_from_a_backup), color = Color.White.copy(alpha = 0.8f)) }
        }
    }
}

@Composable
private fun Feature(icon: ImageVector, text: String) {
    Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(34.dp).background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(18.dp)) }
        Spacer(Modifier.width(14.dp))
        Text(text, color = Color.White, style = MaterialTheme.typography.bodyLarge)
    }
}
