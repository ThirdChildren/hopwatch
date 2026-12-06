// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.hopwatch.R

/**
 * The state of the GeoIP databases with their release months, and what the
 * country means (finding 26). Shown in the Home and in Informazioni.
 */
@Composable
fun GeoSummaryText(
    geo: GeoSummary,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val (text, color) =
            when (geo) {
                GeoSummary.Loading -> {
                    stringResource(R.string.home_geo_loading) to MaterialTheme.colorScheme.onSurfaceVariant
                }

                is GeoSummary.Ready -> {
                    stringResource(
                        R.string.home_geo_ready,
                        monthText(geo.countryMonth, shipped = geo.countryShipped),
                        monthText(geo.asnMonth, shipped = geo.asnShipped),
                    ) to MaterialTheme.colorScheme.onSurface
                }

                GeoSummary.Absent -> {
                    stringResource(R.string.home_geo_absent) to MaterialTheme.colorScheme.onSurface
                }

                GeoSummary.Unavailable -> {
                    stringResource(R.string.home_geo_unavailable) to MaterialTheme.colorScheme.error
                }
            }
        Text(text = text, style = MaterialTheme.typography.bodyMedium, color = color)
        if (geo is GeoSummary.Ready && geo.countryShipped) {
            Text(
                text = stringResource(R.string.home_geo_country_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun monthText(
    month: String?,
    shipped: Boolean,
): String =
    when {
        !shipped -> stringResource(R.string.home_geo_not_shipped)
        month == null -> stringResource(R.string.home_geo_month_unknown)
        else -> month
    }
