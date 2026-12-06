// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import dev.hopwatch.ui.theme.HopWatchTheme
import dev.hopwatch.vpn.DnsStatus
import dev.hopwatch.vpn.PrivateDnsState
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
    onOpenSettings: () -> Unit,
    onOpenConnections: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSnapshot: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HomeScreen(
        state = state,
        actions =
            HomeActions(
                onStart = viewModel::onStartClicked,
                onStop = viewModel::onStopClicked,
                onOpenAppSettings = viewModel::onOpenAppSettingsClicked,
                onOpenVpnSettings = viewModel::onOpenVpnSettingsClicked,
                onLocalNetworkRationaleAnswered = viewModel::onLocalNetworkRationaleAnswered,
                onOpenAbout = onOpenAbout,
                onOpenSettings = onOpenSettings,
                onOpenConnections = onOpenConnections,
                onOpenSnapshot = onOpenSnapshot,
            ),
        modifier = modifier,
    )
}

/** The user actions of the Home, all forwarded to [HomeViewModel] (or to navigation). */
data class HomeActions(
    val onStart: () -> Unit = {},
    val onStop: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
    val onOpenVpnSettings: () -> Unit = {},
    val onLocalNetworkRationaleAnswered: (proceed: Boolean) -> Unit = {},
    val onOpenAbout: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onOpenConnections: () -> Unit = {},
    val onOpenSnapshot: () -> Unit = {},
)

@Composable
fun HomeScreen(
    state: HomeUiState,
    actions: HomeActions,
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
            if (state.debugBuild) DebugBuildBanner()
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.home_tagline),
                style = MaterialTheme.typography.bodyLarge,
            )
            VpnCard(state = state, actions = actions)
            state.stats?.let { StatsCard(stats = it) }
            state.dns?.let { DnsCard(status = it) }
            OutlinedButton(onClick = actions.onOpenConnections, modifier = Modifier.fillMaxWidth()) {
                Text(text = stringResource(R.string.home_connections))
            }
            EngineCard(status = state.engine)
            GeoCard(geo = state.geo)
            LimitsCard()
            TextButton(onClick = actions.onOpenSnapshot) {
                Text(text = stringResource(R.string.home_snapshot))
            }
            TextButton(onClick = actions.onOpenSettings) {
                Text(text = stringResource(R.string.home_settings))
            }
            TextButton(onClick = actions.onOpenAbout) {
                Text(text = stringResource(R.string.home_about))
            }
        }
    }
    if (state.localNetworkRationale) {
        LocalNetworkRationaleDialog(onAnswer = actions.onLocalNetworkRationaleAnswered)
    }
}

/** ADR-052: always shown in `debuggable` builds, cannot be dismissed. */
@Composable
private fun DebugBuildBanner() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
    ) {
        Text(
            text = stringResource(R.string.home_debug_banner),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(16.dp),
        )
    }
}

/**
 * Shown before the system asks for ACCESS_LOCAL_NETWORK: its text talks about
 * the position of nearby devices, while HopWatch needs it only to forward the
 * other apps' LAN connections. Back and a tap outside mean "Not now".
 */
@Composable
private fun LocalNetworkRationaleDialog(onAnswer: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        title = { Text(text = stringResource(R.string.local_network_rationale_title)) },
        text = { Text(text = stringResource(R.string.local_network_rationale_text)) },
        confirmButton = {
            TextButton(onClick = { onAnswer(true) }) {
                Text(text = stringResource(R.string.local_network_rationale_continue))
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(false) }) {
                Text(text = stringResource(R.string.local_network_rationale_not_now))
            }
        },
    )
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
    actions: HomeActions,
) {
    SectionCard(title = R.string.home_vpn_title) {
        val (text, color) = vpnStatusText(state.vpn, state.vpnOnDns)
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (state.showStop) {
            Button(onClick = actions.onStop, enabled = state.canStop) {
                Text(text = stringResource(R.string.home_vpn_stop))
            }
        } else {
            Button(onClick = actions.onStart, enabled = state.canStart) {
                Text(text = stringResource(R.string.home_vpn_start))
            }
        }
        if (state.stopIgnored) Note(R.string.home_vpn_stop_ignored, MaterialTheme.colorScheme.error)
        if (state.alwaysOn) Note(R.string.home_vpn_always_on)
        if (state.lockdown) {
            Note(R.string.home_vpn_lockdown, MaterialTheme.colorScheme.error)
            Note(R.string.home_vpn_lockdown_force_stop, MaterialTheme.colorScheme.error)
        }
        if (state.alwaysOn) {
            OutlinedButton(onClick = actions.onOpenVpnSettings) {
                Text(text = stringResource(R.string.home_vpn_open_vpn_settings))
            }
        }
        if (state.consentDenied) Note(R.string.home_vpn_consent_denied, MaterialTheme.colorScheme.error)
        if (state.networkPermissionDenied) Note(R.string.home_vpn_network_denied, MaterialTheme.colorScheme.error)
        if (state.localNetworkDenied) Note(R.string.home_vpn_local_network_denied, MaterialTheme.colorScheme.error)
        if (state.networkPermissionDenied || state.localNetworkDenied) {
            OutlinedButton(onClick = actions.onOpenAppSettings) {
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
private fun vpnStatusText(
    vpn: VpnState,
    dns: VpnOnDns,
): Pair<String, Color> {
    val normal = MaterialTheme.colorScheme.onSurface
    val error = MaterialTheme.colorScheme.error
    val on =
        when (dns) {
            VpnOnDns.INCLUDED -> R.string.home_vpn_on_with_dns
            VpnOnDns.EXCLUDED -> R.string.home_vpn_on_without_dns
            VpnOnDns.UNKNOWN -> R.string.home_vpn_on
        }
    return when (vpn) {
        VpnState.Off -> stringResource(R.string.home_vpn_off) to normal
        VpnState.Starting -> stringResource(R.string.home_vpn_starting) to normal
        is VpnState.On -> stringResource(on) to normal
        VpnState.Stopping -> stringResource(R.string.home_vpn_stopping) to normal
        is VpnState.Error -> stringResource(errorText(vpn)) to error
    }
}

@StringRes
private fun errorText(error: VpnState.Error): Int =
    when (error.reason) {
        VpnError.CONSENT_MISSING -> {
            R.string.vpn_error_consent
        }

        VpnError.NETWORK_PERMISSION_DENIED -> {
            R.string.vpn_error_network_permission
        }

        VpnError.TUN_FAILED -> {
            R.string.vpn_error_tun
        }

        VpnError.ENGINE_INCOMPATIBLE -> {
            R.string.vpn_error_incompatible
        }

        VpnError.ENGINE_UNAVAILABLE -> {
            R.string.vpn_error_unavailable
        }

        VpnError.ENGINE_START_FAILED -> {
            R.string.vpn_error_start
        }

        VpnError.ENGINE_FAILED -> {
            when (error.engineCode) {
                EngineErrorCode.TUN_READ, EngineErrorCode.TUN_WRITE -> R.string.vpn_error_engine_tun
                else -> R.string.vpn_error_engine
            }
        }
    }

@Composable
private fun StatsCard(stats: HomeStats) {
    SectionCard(title = R.string.home_stats_title) {
        Text(
            text = stringResource(R.string.home_stats_connections, stats.tcpActive, stats.udpActive),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text =
                stringResource(R.string.home_stats_bytes, stats.bytesUp, stats.bytesDown),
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
                EngineStatus.Loading -> {
                    stringResource(R.string.home_engine_loading) to MaterialTheme.colorScheme.onSurfaceVariant
                }

                is EngineStatus.Ready -> {
                    stringResource(R.string.home_engine_version, status.engineVersion) to
                        MaterialTheme.colorScheme.onSurface
                }

                is EngineStatus.Incompatible -> {
                    stringResource(
                        R.string.home_engine_incompatible,
                        status.engineVersion,
                        status.requiredApiLevel,
                    ) to
                        MaterialTheme.colorScheme.error
                }

                EngineStatus.Unavailable -> {
                    stringResource(R.string.home_engine_unavailable) to MaterialTheme.colorScheme.error
                }
            }
        Text(text = text, style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

/**
 * Interception and Private DNS of the running VPN (ADR-039 point 7). With
 * "Intercept DNS" on and Private DNS off or automatic, the names are seen and
 * leave in clear to the DNS servers of the network (P7b; DoT comes with P7c).
 */
@Composable
private fun DnsCard(status: DnsStatus) {
    SectionCard(title = R.string.home_dns_title) {
        val normal = MaterialTheme.colorScheme.onSurface
        val serverName =
            when (val privateDns = status.privateDns) {
                is PrivateDnsState.Strict -> privateDns.serverName
                is PrivateDnsState.StrictNotApplied -> privateDns.serverName
                else -> ""
            }
        val (text, color) =
            when (DnsNote.of(status)) {
                DnsNote.SETTINGS_UNREADABLE -> {
                    stringResource(R.string.home_dns_settings_unreadable) to MaterialTheme.colorScheme.error
                }

                DnsNote.INTERCEPT_OFF -> {
                    stringResource(R.string.home_dns_intercept_off) to normal
                }

                DnsNote.READING -> {
                    stringResource(R.string.home_dns_unknown) to normal
                }

                DnsNote.VISIBLE -> {
                    stringResource(R.string.home_dns_visible) to normal
                }

                DnsNote.STRICT -> {
                    stringResource(R.string.home_dns_strict, serverName) to normal
                }

                DnsNote.STRICT_NOT_APPLIED -> {
                    stringResource(R.string.home_dns_strict_not_applied, serverName) to MaterialTheme.colorScheme.error
                }
            }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** State of the GeoIP databases and what their country means (finding 26). */
@Composable
private fun GeoCard(geo: GeoSummary) {
    SectionCard(title = R.string.home_geo_title) {
        GeoSummaryText(geo)
    }
}

private val limits =
    listOf(
        R.string.home_limits_connectivity_check,
        R.string.home_limits_profiles,
        R.string.home_limits_before_start,
        R.string.home_limits_carrier,
        R.string.home_limits_ping,
        R.string.home_limits_multicast,
        R.string.home_limits_private_dns,
        R.string.home_limits_own_dns,
        R.string.home_limits_dns_cache,
        R.string.home_limits_dns_attribution,
        R.string.home_limits_ech,
        R.string.home_limits_quic,
        R.string.home_limits_dns_name,
        R.string.home_limits_country,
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
                    engine = EngineStatus.Ready(engineVersion = "engine/0.2.0+api.2"),
                    vpn = VpnState.On(alwaysOn = true, lockdown = true, stopIgnored = true),
                    debugBuild = true,
                    dns = DnsStatus(intercept = true, privateDns = PrivateDnsState.StrictNotApplied("dns.example")),
                    geo = GeoSummary.Ready(countryMonth = "2026-12", asnMonth = "2026-12"),
                    stats =
                        HomeStats(
                            tcpActive = 12,
                            udpActive = 3,
                            bytesUp = "1,0 MB",
                            bytesDown = "8,4 MB",
                            protectErrors = 0,
                        ),
                ),
            actions = HomeActions(),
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
                    engine = EngineStatus.Ready(engineVersion = "engine/0.2.0+api.2"),
                    vpn = VpnState.Error(VpnError.ENGINE_FAILED, EngineErrorCode.TUN_READ),
                    networkPermissionDenied = true,
                ),
            actions = HomeActions(),
        )
    }
}
