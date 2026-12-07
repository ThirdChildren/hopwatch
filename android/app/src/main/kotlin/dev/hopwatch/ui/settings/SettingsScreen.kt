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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hopwatch.R
import dev.hopwatch.core.data.erase.EraseSummary
import dev.hopwatch.core.data.settings.DnsResolver
import dev.hopwatch.core.engine.DotServer
import dev.hopwatch.core.engine.DotServerError
import dev.hopwatch.ui.about.LinkText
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
        custom = CustomDotText(name = viewModel.customName, addresses = viewModel.customAddresses),
        actions =
            SettingsActions(
                onBack = onBack,
                onRetentionSelected = viewModel::onRetentionSelected,
                onForegroundAppsToggled = viewModel::onForegroundAppsToggled,
                onOpenUsageAccessSettings = viewModel::onOpenUsageAccessSettings,
                onInterceptDnsToggled = viewModel::onInterceptDnsToggled,
                onDnsResolverSelected = viewModel::onDnsResolverSelected,
                onCustomEdit = viewModel::onCustomEdit,
                onCustomNameChanged = viewModel::onCustomNameChanged,
                onCustomAddressesChanged = viewModel::onCustomAddressesChanged,
                onCustomSaved = viewModel::onCustomSaved,
                onCustomCancelled = viewModel::onCustomCancelled,
                onDnsFallbackToggled = viewModel::onDnsFallbackToggled,
                onErase = viewModel::onEraseClicked,
                onEraseConfirmed = viewModel::onEraseConfirmed,
                onEraseDismissed = viewModel::onEraseDismissed,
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
    val onDnsResolverSelected: (DnsResolver) -> Unit = {},
    val onCustomEdit: () -> Unit = {},
    val onCustomNameChanged: (String) -> Unit = {},
    val onCustomAddressesChanged: (String) -> Unit = {},
    val onCustomSaved: () -> Unit = {},
    val onCustomCancelled: () -> Unit = {},
    val onDnsFallbackToggled: (Boolean) -> Unit = {},
    val onErase: () -> Unit = {},
    val onEraseConfirmed: () -> Unit = {},
    val onEraseDismissed: () -> Unit = {},
)

/** What is typed in the form of the custom resolver (Compose state of the ViewModel). */
data class CustomDotText(
    val name: String = "",
    val addresses: String = "",
)

@Composable
fun SettingsScreen(
    state: SettingsUiState,
    actions: SettingsActions,
    modifier: Modifier = Modifier,
    custom: CustomDotText = CustomDotText(),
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
                DnsCard(state = state, custom = custom, actions = actions)
            }
            StorageCard(size = state.databaseSize)
            EraseCard(state = state, onErase = actions.onErase)
        }
    }
    state.eraseConfirm?.let { EraseDialog(summary = it, actions = actions) }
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

/**
 * Settings → DNS (ADR-039, ADR-051): "Intercept DNS" and, with it on, where
 * the names go. Every choice is saved at once and the running VPN follows
 * without a restart; the texts say what each one shows to whom.
 */
@Composable
private fun DnsCard(
    state: SettingsUiState,
    custom: CustomDotText,
    actions: SettingsActions,
) {
    SectionCard(title = R.string.settings_dns_title) {
        SwitchRow(
            label = R.string.settings_dns_switch,
            checked = state.interceptDns,
            onToggled = actions.onInterceptDnsToggled,
        )
        Text(text = stringResource(R.string.settings_dns_text), style = MaterialTheme.typography.bodyMedium)
        if (state.interceptDns) ResolverSection(state = state, custom = custom, actions = actions)
    }
}

/** Shown only with "Intercept DNS" on: without it the queries do not go through HopWatch. */
@Composable
private fun ResolverSection(
    state: SettingsUiState,
    custom: CustomDotText,
    actions: SettingsActions,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.settings_dns_resolver_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() },
        )
        val resolver = state.dotResolverName
        Text(
            text =
                when {
                    state.customSavedInvalid -> stringResource(R.string.settings_dns_custom_invalid_text)
                    resolver == null -> stringResource(R.string.settings_dns_network_text)
                    else -> stringResource(R.string.settings_dns_dot_text, resolver)
                },
            style = MaterialTheme.typography.bodyMedium,
            color = if (state.customSavedInvalid) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
        Column(modifier = Modifier.selectableGroup()) {
            for (choice in DnsResolver.entries) {
                ResolverRow(
                    choice = choice,
                    selected = choice == state.dnsResolver,
                    onSelected = actions.onDnsResolverSelected,
                )
            }
        }
        when {
            state.showCustomForm -> {
                CustomDotForm(state = state, custom = custom, actions = actions)
            }

            state.showCustomSummary -> {
                state.customDot?.let {
                    CustomDotSummary(
                        server = it,
                        onEdit = actions.onCustomEdit,
                    )
                }
            }
        }
        privacyPolicy(state.dnsResolver)?.let { (label, url) ->
            LinkText(label = stringResource(label), url = stringResource(url))
        }
        if (state.showFallback) {
            SwitchRow(
                label = R.string.settings_dns_fallback_switch,
                checked = state.dnsFallback,
                onToggled = actions.onDnsFallbackToggled,
            )
            Text(
                text = stringResource(R.string.settings_dns_fallback_text),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(text = stringResource(R.string.settings_dns_captive), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ResolverRow(
    choice: DnsResolver,
    selected: Boolean,
    onSelected: (DnsResolver) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .selectable(selected = selected, onClick = { onSelected(choice) }, role = Role.RadioButton)
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.padding(start = 12.dp)) {
            val (label, description) = resolverTexts(choice)
            Text(text = stringResource(label), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = stringResource(description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun resolverTexts(choice: DnsResolver): Pair<Int, Int> =
    when (choice) {
        DnsResolver.QUAD9 -> {
            R.string.settings_dns_quad9 to R.string.settings_dns_quad9_text
        }

        DnsResolver.QUAD9_UNFILTERED -> {
            R.string.settings_dns_quad9_unfiltered to
                R.string.settings_dns_quad9_unfiltered_text
        }

        DnsResolver.CLOUDFLARE -> {
            R.string.settings_dns_cloudflare to R.string.settings_dns_cloudflare_text
        }

        DnsResolver.CUSTOM -> {
            R.string.settings_dns_custom to R.string.settings_dns_custom_text
        }

        DnsResolver.NETWORK -> {
            R.string.settings_dns_network to R.string.settings_dns_network_choice_text
        }
    }

/** The privacy policy of a preset resolver: a link opened by the browser on tap, nothing loaded by the app. */
private fun privacyPolicy(choice: DnsResolver): Pair<Int, Int>? =
    when (choice) {
        DnsResolver.QUAD9, DnsResolver.QUAD9_UNFILTERED -> {
            R.string.settings_dns_privacy_quad9 to
                R.string.url_privacy_quad9
        }

        DnsResolver.CLOUDFLARE -> {
            R.string.settings_dns_privacy_cloudflare to R.string.url_privacy_cloudflare
        }

        DnsResolver.CUSTOM, DnsResolver.NETWORK -> {
            null
        }
    }

@Composable
private fun CustomDotSummary(
    server: DotServer,
    onEdit: () -> Unit,
) {
    Text(
        text = stringResource(R.string.settings_dns_custom_saved, server.name, server.addrs.joinToString(", ")),
        style = MaterialTheme.typography.bodyMedium,
    )
    OutlinedButton(onClick = onEdit) {
        Text(text = stringResource(R.string.settings_dns_custom_edit))
    }
}

@Composable
private fun CustomDotForm(
    state: SettingsUiState,
    custom: CustomDotText,
    actions: SettingsActions,
) {
    val error = state.customError
    OutlinedTextField(
        value = custom.name,
        onValueChange = actions.onCustomNameChanged,
        label = { Text(text = stringResource(R.string.settings_dns_custom_name)) },
        supportingText = { Text(text = stringResource(R.string.settings_dns_custom_name_hint)) },
        isError = error == DotServerError.NAME,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = custom.addresses,
        onValueChange = actions.onCustomAddressesChanged,
        label = { Text(text = stringResource(R.string.settings_dns_custom_addresses)) },
        supportingText = { Text(text = stringResource(R.string.settings_dns_custom_addresses_hint)) },
        isError = error != null && error != DotServerError.NAME,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
    val errorText =
        when {
            error != null -> stringResource(customErrorText(error))
            state.customSavedInvalid -> stringResource(R.string.settings_dns_custom_saved_invalid)
            else -> null
        }
    errorText?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = actions.onCustomSaved) {
            Text(text = stringResource(R.string.settings_dns_custom_save))
        }
        // Nothing to go back to while the saved resolver is not valid: another choice above closes the form.
        if (!state.customSavedInvalid) {
            TextButton(onClick = actions.onCustomCancelled) {
                Text(text = stringResource(R.string.settings_dns_custom_cancel))
            }
        }
    }
}

private fun customErrorText(error: DotServerError): Int =
    when (error) {
        DotServerError.NAME -> R.string.settings_dns_custom_error_name
        DotServerError.NO_ADDRESS -> R.string.settings_dns_custom_error_no_address
        DotServerError.TOO_MANY_ADDRESSES -> R.string.settings_dns_custom_error_too_many
        DotServerError.ADDRESS -> R.string.settings_dns_custom_error_address
        DotServerError.ADDRESS_NOT_ALLOWED -> R.string.settings_dns_custom_error_not_allowed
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

/** "Delete all data" (finding 42): only with the VPN off, after a confirmation that lists what goes. */
@Composable
private fun EraseCard(
    state: SettingsUiState,
    onErase: () -> Unit,
) {
    SectionCard(title = R.string.settings_erase_title) {
        Text(text = stringResource(R.string.settings_erase_text), style = MaterialTheme.typography.bodyMedium)
        if (state.vpnActive) {
            Text(text = stringResource(R.string.settings_erase_vpn_on), style = MaterialTheme.typography.bodyMedium)
        }
        if (state.erasing) {
            val busy = stringResource(R.string.settings_erase_running)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().semantics { contentDescription = busy })
        }
        state.eraseOutcome?.let { outcome ->
            Text(text = stringResource(outcome.text()), style = MaterialTheme.typography.bodyMedium)
        }
        OutlinedButton(
            onClick = onErase,
            enabled = !state.vpnActive && !state.erasing && !state.loading,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
            Text(text = stringResource(R.string.settings_erase_button))
        }
    }
}

@Composable
private fun EraseDialog(
    summary: EraseSummary,
    actions: SettingsActions,
) {
    AlertDialog(
        onDismissRequest = actions.onEraseDismissed,
        title = { Text(text = stringResource(R.string.settings_erase_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(text = stringResource(R.string.settings_erase_dialog_text))
                if (summary.recordingActive) Text(text = stringResource(R.string.settings_erase_dialog_recording))
                if (summary.snapshots > 0) {
                    val n = summary.snapshots.toInt()
                    Text(text = pluralStringResource(R.plurals.settings_erase_dialog_snapshots, n, n))
                }
                Text(text = stringResource(R.string.settings_erase_dialog_kept))
            }
        },
        confirmButton = {
            TextButton(onClick = actions.onEraseConfirmed) {
                Text(
                    text = stringResource(R.string.settings_erase_dialog_confirm),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = actions.onEraseDismissed) {
                Text(text = stringResource(R.string.settings_erase_dialog_cancel))
            }
        },
    )
}

private fun SettingsUiState.EraseOutcome.text(): Int =
    when (this) {
        SettingsUiState.EraseOutcome.DONE -> R.string.settings_erase_done
        SettingsUiState.EraseOutcome.DONE_NOT_COMPACTED -> R.string.settings_erase_done_not_compacted
        SettingsUiState.EraseOutcome.VPN_ACTIVE -> R.string.settings_erase_vpn_active
        SettingsUiState.EraseOutcome.FAILED -> R.string.settings_erase_failed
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
