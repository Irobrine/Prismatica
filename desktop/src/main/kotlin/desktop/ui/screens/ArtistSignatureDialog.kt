package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.components.Eyebrow
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.theme.ArtistType
import com.prism.music.ui.theme.ArtistTypography
import desktop.ui.components.DesktopSignatureSample
import desktop.ui.components.desktopArtistAudience
import desktop.ui.components.desktopArtistFor
import desktop.ui.components.desktopArtistType
import com.prism.music.ui.theme.PrismIcons

/** Test tags of [ArtistSignatureDialog]. */
object ArtistSignatureTags {
    const val DIALOG = "artist_signature_dialog"
    const val LIST = "artist_signature_list"
    const val AUTO = "artist_signature_option_auto"
    fun style(key: String) = "artist_signature_option_$key"
}

/**
 * Pick how an artist's name is set on their page (the phone's SignatureSheet): Automatic (Prism picks by genre and
 * audience) and every style in ArtistTypography.all, each drawn as a sample in its own desktop typeface. [onPick] gets
 * the style key, or null for Automatic; the dialog closes once a style is picked.
 */
@Composable
fun ArtistSignatureDialog(
    artistId: String,
    name: String,
    genre: String? = null,
    subscribers: String? = null,
    selected: String? = null,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val auto = remember(artistId, genre, subscribers) {
        desktopArtistFor(artistId, genre, desktopArtistAudience(subscribers))
    }
    val styles = remember { ArtistTypography.all.map(::desktopArtistType) }
    PrismSheet(onDismiss = onDismiss) { close ->
        Column(Modifier.fillMaxWidth().testTag(ArtistSignatureTags.DIALOG)) {
            Column(Modifier.padding(horizontal = 22.dp)) {
                Text(tr(R.string.signature), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium)
                Text(
                    tr(R.string.how_s_name_is_set_on, name),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 560.dp).testTag(ArtistSignatureTags.LIST),
                contentPadding = PaddingValues(bottom = 28.dp),
            ) {
                item("auto") {
                    SignatureOption(
                        name = name,
                        label = tr(R.string.automatic, auto.label),
                        type = auto,
                        selected = selected == null,
                        tag = ArtistSignatureTags.AUTO,
                    ) {
                        onPick(null)
                        close {}
                    }
                }
                items(styles, key = { it.key }) { type ->
                    SignatureOption(
                        name = name,
                        label = type.label,
                        type = type,
                        selected = selected == type.key,
                        tag = ArtistSignatureTags.style(type.key),
                    ) {
                        onPick(type.key)
                        close {}
                    }
                }
            }
        }
    }
}

@Composable
private fun SignatureOption(name: String, label: String, type: ArtistType, selected: Boolean, tag: String, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    Row(
        Modifier.fillMaxWidth()
            .testTag(tag)
            .clickable(onClick = onClick)
            .background(if (selected) accent.copy(alpha = 0.10f) else Color.Transparent)
            .padding(horizontal = 22.dp, vertical = 10.dp)
            .semantics { this.selected = selected },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Eyebrow(label)
            DesktopSignatureSample(name, type, Modifier.padding(top = 2.dp))
        }
        if (selected) Icon(PrismIcons.Check, tr(R.string.chosen), tint = accent)
    }
}
