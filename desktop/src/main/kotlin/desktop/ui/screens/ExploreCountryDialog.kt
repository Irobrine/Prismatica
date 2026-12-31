package desktop.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.innertube.ChartCountry
import com.prism.music.tr
import com.prism.music.ui.theme.PrismIcons
import desktop.ui.theme.PrismDesktopTheme

/**
 * The complete country picker for Explore's charts (the phone's CountrySheet): every country YouTube offered, however
 * many, with the current one checked. Choosing one closes the dialog and asks for that country's charts.
 */
@Composable
fun ExploreCountryDialog(
    countries: List<ChartCountry>,
    selected: String?,
    onDismiss: () -> Unit,
    onPick: (ChartCountry) -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("explore_country_dialog"),
        title = { Text(tr(R.string.explore_pick_country)) },
        text = {
            if (countries.isEmpty()) {
                Text(
                    tr(R.string.explore_no_charts),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.material.onSurfaceVariant,
                    modifier = Modifier.testTag("explore_country_empty"),
                )
            } else {
                // A plain scrolling Column (not a lazy list): every country is composed, so any of them can be found
                // and scrolled to by name, however many YouTube offers.
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState())
                        .testTag("explore_country_list"),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    countries.forEach { country ->
                        val active = country.code == selected
                        Row(
                            Modifier.fillMaxWidth().clickable { onPick(country) }
                                .padding(horizontal = 8.dp, vertical = 10.dp)
                                .testTag("explore_country_option_${country.code}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // A second, inner tag keeps the old explore_country_<code> way of picking working in the dialog.
                            Row(
                                Modifier.fillMaxWidth().clickable { onPick(country) }.testTag("explore_country_${country.code}"),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    country.name,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.material.onSurface,
                                )
                                if (active) Box(
                                    Modifier.size(24.dp).testTag("explore_country_selected_${country.code}"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(Modifier.testTag("explore_country_check_${country.code}")) {
                                        Icon(
                                            PrismIcons.Check,
                                            contentDescription = tr(R.string.chosen),
                                            tint = colors.material.primary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("explore_country_close")) { Text(tr(R.string.close)) }
        },
    )
}
