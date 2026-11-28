// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hopwatch.R
import dev.hopwatch.core.engine.EngineErrorCode
import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.ui.theme.HopWatchTheme
import dev.hopwatch.vpn.VpnError
import dev.hopwatch.vpn.VpnState

/**
 * Stateful entry point: collects the ViewModel state while the screen is at
 * least STARTED (so the counters are polled only while visible) and hands it
 * to [HomeScreen].
 */
@Composable
fun HomeRoute(
    viewModel: HomeViewModel,
    onOpenAbout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HomeScreen(
        state = state,
        onStart = viewModel::onStartClicked,
        onStop = viewModel::onStopClicked,
        onOpenAppSettings = viewModel::onOpenAppSettingsClicked,
        onOpenAbout = onOpenAbout,
        modifier = modifier,
    )
}

@Composable
fun HomeScreen(
    state: HomeUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenAbout: () -> Unit,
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
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.home_tagline),
                style = MaterialTheme.typography.bodyLarge,
            )
            VpnCard(state = state, onStart = onStart, onStop = onStop, onOpenAppSettings = onOpenAppSettings)
            state.stats?.let { StatsCard(stats = it) }
            EngineCard(status = state.engine)
            LimitsCard()
            TextButton(onClick = onOpenAbout) {
                Text(text = stringResource(R.string.home_about))
            }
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
private fun VpnCard(
    state: HomeUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    SectionCard(title = R.string.home_vpn_title) {
        val (text, color) = vpnStatusText(state.vpn)
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (state.showStop) {
            Button(onClick = onStop, enabled = state.canStop) {
                Text(text = stringResource(R.string.home_vpn_stop))
            }
        } else {
            Button(onClick = onStart, enabled = state.canStart) {
                Text(text = stringResource(R.string.home_vpn_start))
            }
        }
        if (state.alwaysOn) Note(R.string.home_vpn_always_on)
        if (state.lockdown) Note(R.string.home_vpn_lockdown, MaterialTheme.colorScheme.error)
        if (state.consentDenied) Note(R.string.home_vpn_consent_denied, MaterialTheme.colorScheme.error)
        if (state.networkPermissionDenied) Note(R.string.home_vpn_network_denied, MaterialTheme.colorScheme.error)
        if (state.localNetworkDenied) Note(R.string.home_vpn_local_network_denied, MaterialTheme.colorScheme.error)
        if (state.networkPermissionDenied || state.localNetworkDenied) {
            OutlinedButton(onClick = onOpenAppSettings) {
                Text(text = stringResource(R.string.home_vpn_open_app_settings))
            }
        }
    }
}

@Composable
private fun Note(
    @StringRes text: Int,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Text(text = stringResource(text), style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
private fun vpnStatusText(vpn: VpnState): Pair<String, Color> {
    val normal = MaterialTheme.colorScheme.onSurface
    val error = MaterialTheme.colorScheme.error
    return when (vpn) {
        VpnState.Off -> stringResource(R.string.home_vpn_off) to normal
        VpnState.Starting -> stringResource(R.string.home_vpn_starting) to normal
        is VpnState.On -> stringResource(R.string.home_vpn_on) to normal
        VpnState.Stopping -> stringResource(R.string.home_vpn_stopping) to normal
        is VpnState.Error -> stringResource(errorText(vpn)) to error
    }
}

@StringRes
private fun errorText(error: VpnState.Error): Int =
    when (error.reason) {
        VpnError.CONSENT_MISSING -> R.string.vpn_error_consent
        VpnError.NETWORK_PERMISSION_DENIED -> R.string.vpn_error_network_permission
        VpnError.TUN_FAILED -> R.string.vpn_error_tun
        VpnError.ENGINE_INCOMPATIBLE -> R.string.vpn_error_incompatible
        VpnError.ENGINE_UNAVAILABLE -> R.string.vpn_error_unavailable
        VpnError.ENGINE_START_FAILED -> R.string.vpn_error_start
        VpnError.ENGINE_FAILED ->
            when (error.engineCode) {
                EngineErrorCode.TUN_READ, EngineErrorCode.TUN_WRITE -> R.string.vpn_error_engine_tun
                else -> R.string.vpn_error_engine
            }
    }

@Composable
private fun StatsCard(stats: EngineStats) {
    SectionCard(title = R.string.home_stats_title) {
        val context = LocalContext.current
        Text(
            text = stringResource(R.string.home_stats_connections, stats.tcpActive, stats.udpActive),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text =
                stringResource(
                    R.string.home_stats_bytes,
                    Formatter.formatShortFileSize(context, stats.bytesUp),
                    Formatter.formatShortFileSize(context, stats.bytesDown),
                ),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (stats.protectErrors > 0) {
            Text(
                text = stringResource(R.string.home_stats_protect_errors, stats.protectErrors),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun EngineCard(status: EngineStatus) {
    SectionCard(title = R.string.home_engine_title) {
        val (text, color) =
            when (status) {
                EngineStatus.Loading ->
                    stringResource(R.string.home_engine_loading) to MaterialTheme.colorScheme.onSurfaceVariant
                is EngineStatus.Ready ->
                    stringResource(R.string.home_engine_version, status.engineVersion) to
                        MaterialTheme.colorScheme.onSurface
                is EngineStatus.Incompatible ->
                    stringResource(
                        R.string.home_engine_incompatible,
                        status.engineVersion,
                        status.requiredApiLevel,
                    ) to
                        MaterialTheme.colorScheme.error
                EngineStatus.Unavailable ->
                    stringResource(R.string.home_engine_unavailable) to MaterialTheme.colorScheme.error
            }
        Text(text = text, style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

private val limits =
    listOf(
        R.string.home_limits_connectivity_check,
        R.string.home_limits_profiles,
        R.string.home_limits_before_start,
        R.string.home_limits_carrier,
        R.string.home_limits_dns,
        R.string.home_limits_ping,
    )

@Composable
private fun LimitsCard() {
    SectionCard(title = R.string.home_limits_title) {
        limits.forEach {
            Text(
                text = stringResource(R.string.list_item, stringResource(it)),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenOnPreview() {
    HopWatchTheme(dynamicColor = false) {
        HomeScreen(
            state =
                HomeUiState(
                    engine = EngineStatus.Ready(engineVersion = "engine/0.1.0+api.1"),
                    vpn = VpnState.On(alwaysOn = true, lockdown = true),
                    stats = EngineStats(tcpActive = 12, udpActive = 3, bytesUp = 1_048_576, bytesDown = 8_388_608),
                ),
            onStart = {},
            onStop = {},
            onOpenAppSettings = {},
            onOpenAbout = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenErrorPreview() {
    HopWatchTheme(dynamicColor = false) {
        HomeScreen(
            state =
                HomeUiState(
                    engine = EngineStatus.Ready(engineVersion = "engine/0.1.0+api.1"),
                    vpn = VpnState.Error(VpnError.ENGINE_FAILED, EngineErrorCode.TUN_READ),
                    networkPermissionDenied = true,
                ),
            onStart = {},
            onStop = {},
            onOpenAppSettings = {},
            onOpenAbout = {},
        )
    }
}
