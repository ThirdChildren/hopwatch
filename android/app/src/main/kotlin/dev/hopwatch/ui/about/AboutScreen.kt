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
import dev.hopwatch.core.data.settings.DnsResolver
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
    ownDns: OwnDns = OwnDns.Loading,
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
            SectionCard(sections.first())
            OwnConnectionsCard(ownDns)
            sections.drop(1).forEach { SectionCard(it) }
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

/**
 * The connections HopWatch opens on its own behalf (finding 48, CLAUDE.md
 * golden rule 1): they are not flows of an app, so the connection list
 * never shows them. The DNS line follows the settings, with the resolver's
 * name and, for a preset, its privacy policy.
 */
@Composable
private fun OwnConnectionsCard(dns: OwnDns) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.about_own_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(text = stringResource(R.string.about_own_text), style = MaterialTheme.typography.bodyMedium)
            Text(
                text = stringResource(R.string.list_item, stringResource(R.string.about_own_forward)),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = stringResource(R.string.list_item, ownDnsText(dns)),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (dns is OwnDns.Dot) {
                val policy =
                    when (dns.preset) {
                        DnsResolver.QUAD9, DnsResolver.QUAD9_UNFILTERED -> {
                            R.string.settings_dns_privacy_quad9 to R.string.url_privacy_quad9
                        }

                        DnsResolver.CLOUDFLARE -> {
                            R.string.settings_dns_privacy_cloudflare to R.string.url_privacy_cloudflare
                        }

                        else -> {
                            null
                        }
                    }
                policy?.let { (label, url) -> LinkText(label = stringResource(label), url = stringResource(url)) }
            }
            Text(
                text = stringResource(R.string.list_item, stringResource(R.string.about_own_nothing_else)),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun ownDnsText(dns: OwnDns): String =
    when (dns) {
        OwnDns.Loading -> {
            stringResource(R.string.about_own_dns_loading)
        }

        OwnDns.NotIntercepted -> {
            stringResource(R.string.about_own_dns_off)
        }

        OwnDns.CustomInvalid -> {
            stringResource(R.string.about_own_dns_custom_invalid)
        }

        OwnDns.Network -> {
            stringResource(R.string.about_own_dns_network)
        }

        is OwnDns.Dot -> {
            val label =
                when (dns.preset) {
                    DnsResolver.QUAD9 -> stringResource(R.string.settings_dns_quad9)
                    DnsResolver.QUAD9_UNFILTERED -> stringResource(R.string.settings_dns_quad9_unfiltered)
                    DnsResolver.CLOUDFLARE -> stringResource(R.string.settings_dns_cloudflare)
                    else -> stringResource(R.string.settings_dns_custom)
                }
            val dot = stringResource(R.string.about_own_dns_dot, dns.name, label)
            if (dns.fallback) dot + " " + stringResource(R.string.about_own_dns_fallback) else dot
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
internal fun LinkText(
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
        AboutScreen(
            onBack = {},
            geo = GeoSummary.Ready(countryMonth = "2026-12", asnMonth = "2026-12"),
            ownDns = OwnDns.Dot(name = "dns.quad9.net", preset = DnsResolver.QUAD9, fallback = false),
        )
    }
}
