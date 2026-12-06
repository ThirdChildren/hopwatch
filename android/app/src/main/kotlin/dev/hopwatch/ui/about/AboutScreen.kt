// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.about

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.hopwatch.R
import dev.hopwatch.ui.home.GeoSummary
import dev.hopwatch.ui.home.GeoSummaryText
import dev.hopwatch.ui.theme.HopWatchTheme

/** A credit with optional links (label, URL), all string resources; [titleUrl] makes the title a link. */
private data class Credit(
    @StringRes val title: Int?,
    @StringRes val titleUrl: Int? = null,
    @StringRes val body: Int?,
    val links: List<Pair<Int, Int>> = emptyList(),
)

private data class Section(
    @StringRes val title: Int,
    val credits: List<Credit>,
)

/**
 * Attributions required by the datasets and the licenses (docs/DATA_SOURCES.md).
 * They are shown even when a build does not contain the GeoIP databases. The
 * links open in the browser on tap; the app itself downloads nothing.
 */
private val sections =
    listOf(
        Section(
            title = R.string.about_project_title,
            credits =
                listOf(
                    Credit(
                        title = null,
                        body = R.string.about_project_body,
                        links =
                            listOf(
                                R.string.about_project_source to R.string.url_source,
                                R.string.about_project_license to R.string.url_gpl3,
                            ),
                    ),
                    Credit(title = null, body = R.string.about_privacy),
                ),
        ),
        Section(
            title = R.string.about_data_title,
            credits =
                listOf(
                    // Exact texts agreed in P4 (CC BY 4.0 attribution, docs/DATA_SOURCES.md).
                    Credit(
                        title = R.string.about_dbip_title,
                        titleUrl = R.string.url_dbip,
                        body = R.string.about_dbip_body,
                        links = listOf(R.string.about_cc_by_link to R.string.url_cc_by_4),
                    ),
                    Credit(
                        title = R.string.about_natural_earth_title,
                        titleUrl = R.string.url_natural_earth,
                        body = R.string.about_natural_earth_body,
                    ),
                ),
        ),
        Section(
            title = R.string.about_components_title,
            credits =
                listOf(
                    Credit(title = null, body = R.string.about_gvisor),
                    Credit(title = null, body = R.string.about_go),
                    Credit(title = null, body = R.string.about_btree),
                    // ISC: the notice must appear in all copies (maxminddb-golang, linked since P6).
                    Credit(
                        title = R.string.about_maxminddb_title,
                        body = R.string.about_maxminddb_license,
                    ),
                    Credit(title = null, body = R.string.about_androidx),
                    Credit(title = null, body = R.string.about_kotlin),
                    Credit(
                        title = null,
                        body = null,
                        links =
                            listOf(
                                R.string.about_apache_link to R.string.url_apache2,
                                R.string.about_bsd_link to R.string.url_go_license,
                            ),
                    ),
                ),
        ),
    )

@Composable
fun AboutScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    geo: GeoSummary = GeoSummary.Loading,
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TextButton(onClick = onBack) {
                Text(text = stringResource(R.string.about_back))
            }
            Text(
                text = stringResource(R.string.about_title),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() },
            )
            sections.forEach { SectionCard(it) }
            GeoCard(geo)
        }
    }
}

@Composable
private fun SectionCard(section: Section) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(section.title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            section.credits.forEach { CreditBlock(it) }
        }
    }
}

/** The GeoIP databases of this build, with their release months (P7b, finding 26). */
@Composable
private fun GeoCard(geo: GeoSummary) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.home_geo_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            GeoSummaryText(geo)
        }
    }
}

@Composable
private fun CreditBlock(credit: Credit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        credit.title?.let { title ->
            val url = credit.titleUrl
            if (url == null) {
                Text(text = stringResource(title), style = MaterialTheme.typography.titleSmall)
            } else {
                LinkText(
                    label = stringResource(title),
                    url = stringResource(url),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
        credit.body?.let {
            Text(text = stringResource(it), style = MaterialTheme.typography.bodyMedium)
        }
        credit.links.forEach { (label, url) -> LinkText(label = stringResource(label), url = stringResource(url)) }
    }
}

@Composable
private fun LinkText(
    label: String,
    url: String,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
) {
    val linkStyle =
        TextLinkStyles(
            style = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline),
        )
    Text(
        text =
            buildAnnotatedString {
                withLink(LinkAnnotation.Url(url = url, styles = linkStyle)) { append(label) }
            },
        style = style,
    )
}

@Preview(showBackground = true)
@Composable
private fun AboutScreenPreview() {
    HopWatchTheme(dynamicColor = false) {
        AboutScreen(onBack = {}, geo = GeoSummary.Ready(countryMonth = "2026-12", asnMonth = "2026-12"))
    }
}
