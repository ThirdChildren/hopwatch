// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hopwatch.R
import dev.hopwatch.ui.theme.HopWatchTheme

/** Collects the state while visible and forwards the actions to [SettingsViewModel]. */
@Composable
fun SettingsRoute(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SettingsScreen(
        state = state,
        actions =
            SettingsActions(
                onBack = onBack,
                onRetentionSelected = viewModel::onRetentionSelected,
                onForegroundAppsToggled = viewModel::onForegroundAppsToggled,
                onOpenUsageAccessSettings = viewModel::onOpenUsageAccessSettings,
                onInterceptDnsToggled = viewModel::onInterceptDnsToggled,
            ),
        modifier = modifier,
    )
}

data class SettingsActions(
    val onBack: () -> Unit = {},
    val onRetentionSelected: (Int) -> Unit = {},
    val onForegroundAppsToggled: (Boolean) -> Unit = {},
    val onOpenUsageAccessSettings: () -> Unit = {},
    val onInterceptDnsToggled: (Boolean) -> Unit = {},
)

@Composable
fun SettingsScreen(
    state: SettingsUiState,
    actions: SettingsActions,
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
            TextButton(onClick = actions.onBack) {
                Text(text = stringResource(R.string.settings_back))
            }
            Text(
                text = stringResource(R.string.settings_title),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() },
            )
            if (!state.loading) {
                RetentionCard(state = state, onSelected = actions.onRetentionSelected)
                ForegroundAppsCard(state = state, actions = actions)
                InterceptDnsCard(enabled = state.interceptDns, onToggled = actions.onInterceptDnsToggled)
            }
            StorageCard(size = state.databaseSize)
        }
    }
}

@Composable
private fun SectionCard(
    @StringRes title: Int,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            content()
        }
    }
}

@Composable
private fun RetentionCard(
    state: SettingsUiState,
    onSelected: (Int) -> Unit,
) {
    SectionCard(title = R.string.settings_retention_title) {
        Text(text = stringResource(R.string.settings_retention_text), style = MaterialTheme.typography.bodyMedium)
        Column(modifier = Modifier.selectableGroup()) {
            for (days in state.retentionOptions) {
                val selected = days == state.retentionDays
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = selected, onClick = { onSelected(days) }, role = Role.RadioButton)
                            .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // The row handles the click and the semantics.
                    RadioButton(selected = selected, onClick = null)
                    Text(
                        text = pluralStringResource(R.plurals.settings_retention_days, days, days),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(start = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(
    @StringRes label: Int,
    checked: Boolean,
    onToggled: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .toggleable(value = checked, onValueChange = onToggled, role = Role.Switch)
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun ForegroundAppsCard(
    state: SettingsUiState,
    actions: SettingsActions,
) {
    SectionCard(title = R.string.settings_usage_title) {
        Text(text = stringResource(R.string.settings_usage_text), style = MaterialTheme.typography.bodyMedium)
        SwitchRow(
            label = R.string.settings_usage_switch,
            checked = state.foregroundAppsEnabled,
            onToggled = actions.onForegroundAppsToggled,
        )
        val status =
            when (state.usageStatus) {
                SettingsUiState.UsageStatus.ACTIVE -> R.string.settings_usage_active
                SettingsUiState.UsageStatus.MISSING -> R.string.settings_usage_missing
                SettingsUiState.UsageStatus.UNUSED -> R.string.settings_usage_unused
                SettingsUiState.UsageStatus.OFF -> R.string.settings_usage_off
            }
        Text(text = stringResource(status), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = actions.onOpenUsageAccessSettings) {
            Text(text = stringResource(R.string.settings_usage_open))
        }
    }
}

@Composable
private fun InterceptDnsCard(
    enabled: Boolean,
    onToggled: (Boolean) -> Unit,
) {
    SectionCard(title = R.string.settings_dns_title) {
        SwitchRow(label = R.string.settings_dns_switch, checked = enabled, onToggled = onToggled)
        Text(text = stringResource(R.string.settings_dns_text), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun StorageCard(size: String?) {
    SectionCard(title = R.string.settings_storage_title) {
        Text(
            text =
                if (size == null) {
                    stringResource(R.string.settings_storage_unknown)
                } else {
                    stringResource(R.string.settings_storage_size, size)
                },
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(text = stringResource(R.string.settings_storage_text), style = MaterialTheme.typography.bodyMedium)
    }
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenPreview() {
    HopWatchTheme {
        SettingsScreen(
            state =
                SettingsUiState(
                    loading = false,
                    foregroundAppsEnabled = true,
                    usageAccessGranted = false,
                    databaseSize = "12 MB",
                ),
            actions = SettingsActions(),
        )
    }
}
