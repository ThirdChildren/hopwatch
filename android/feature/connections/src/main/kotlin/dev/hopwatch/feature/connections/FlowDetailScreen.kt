// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Shows [flowId] (also after a rotation: the id is saved by the caller) and collects the state while visible. */
@Composable
fun FlowDetailRoute(
    viewModel: FlowDetailViewModel,
    flowId: Long,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(flowId) { viewModel.show(flowId) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    FlowDetailScreen(state = state, onBack = onBack, modifier = modifier)
}

@Composable
fun FlowDetailScreen(
    state: FlowDetailUiState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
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
                Text(text = stringResource(R.string.connections_back))
            }
            Text(
                text = stringResource(R.string.flow_detail_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading() },
            )
            when (state) {
                FlowDetailUiState.Loading -> {
                    Text(
                        text = stringResource(R.string.connections_loading),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }

                FlowDetailUiState.NotFound -> {
                    Text(
                        text = stringResource(R.string.flow_detail_not_found),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }

                is FlowDetailUiState.Ready -> {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Detail(detail = state.detail)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Detail(detail: FlowDetailModel) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        AppIcon(icon = detail.icon, initial = detail.appInitial)
        Column {
            Text(
                text = detail.title,
                style = MaterialTheme.typography.titleLarge,
                fontStyle = if (detail.encryptedName) FontStyle.Italic else FontStyle.Normal,
            )
            Text(text = detail.app, style = MaterialTheme.typography.bodyLarge)
        }
    }
    if (detail.unknownApp) {
        Text(text = stringResource(R.string.flow_detail_unknown_app_text), style = MaterialTheme.typography.bodyMedium)
    }
    NamesCard(detail = detail)
    detail.sections.forEach { section ->
        SectionCard(title = section.title) {
            section.rows.forEach { row -> Field(label = row.label, value = row.value) }
        }
    }
    SectionCard(title = R.string.flow_detail_section_dns) {
        Text(text = stringResource(R.string.flow_detail_dns_hint), style = MaterialTheme.typography.bodySmall)
        if (detail.dnsQueries.isEmpty()) {
            Text(text = stringResource(R.string.flow_detail_dns_empty), style = MaterialTheme.typography.bodyMedium)
        }
        if (detail.dnsTruncated) {
            Text(
                text =
                    pluralStringResource(
                        R.plurals.flow_detail_dns_truncated,
                        detail.dnsQueries.size,
                        detail.dnsQueries.size,
                    ),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        detail.dnsQueries.forEach { query ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = query.title, style = MaterialTheme.typography.bodyLarge)
                Text(text = query.details, style = MaterialTheme.typography.bodySmall)
                Text(text = query.answers, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Every name of the flow with its source (ADR-075); the ECH front is always listed, never as proof (finding 30). */
@Composable
private fun NamesCard(detail: FlowDetailModel) {
    SectionCard(title = R.string.flow_detail_section_name) {
        if (detail.names.isEmpty()) {
            Text(text = stringResource(R.string.flow_detail_no_name), style = MaterialTheme.typography.bodyMedium)
        }
        if (detail.encryptedName) {
            Text(
                text = stringResource(R.string.flow_detail_explain_encrypted),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (detail.namesDisagree) {
            Text(text = stringResource(R.string.flow_detail_candidates), style = MaterialTheme.typography.bodyMedium)
        }
        detail.names.forEach { candidate ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = candidate.name, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = stringResource(candidate.source),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                candidate.explanation?.let { Text(text = it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        if (detail.ech) {
            Text(text = stringResource(R.string.flow_detail_explain_ech), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SectionCard(
    @StringRes title: Int,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            content()
        }
    }
}

/** One label and its value, read together by TalkBack. */
@Composable
private fun Field(
    @StringRes label: Int,
    value: String,
) {
    Column(modifier = Modifier.semantics(mergeDescendants = true) {}) {
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Preview
@Composable
private fun FlowDetailPreview() {
    MaterialTheme {
        FlowDetailScreen(
            state =
                FlowDetailUiState.Ready(
                    FlowDetailModel(
                        title = "example.org",
                        nameKind = NameKind.UNCERTAIN,
                        app = "Vanadium",
                        appInitial = "V",
                        icon = null,
                        unknownApp = false,
                        names =
                            listOf(
                                NameCandidateModel("example.org", R.string.flow_detail_source_ech_outer, null),
                                NameCandidateModel("cdn.example", R.string.flow_detail_source_dns, null),
                            ),
                        namesDisagree = true,
                        encryptedName = false,
                        ech = true,
                        sections =
                            listOf(
                                DetailSection(
                                    R.string.flow_detail_section_connection,
                                    listOf(DetailRow(R.string.flow_detail_src_port, "48211")),
                                ),
                            ),
                        dnsQueries = emptyList(),
                    ),
                ),
            onBack = {},
        )
    }
}
