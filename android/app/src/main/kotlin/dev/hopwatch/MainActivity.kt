// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.hopwatch.feature.connections.ConnectionsViewModel
import dev.hopwatch.feature.connections.FlowDetailViewModel
import dev.hopwatch.feature.snapshot.SnapshotViewModel
import dev.hopwatch.ui.HopWatchApp
import dev.hopwatch.ui.home.HomeEffect
import dev.hopwatch.ui.home.HomeViewModel
import dev.hopwatch.ui.settings.SettingsEffect
import dev.hopwatch.ui.settings.SettingsViewModel
import dev.hopwatch.ui.theme.HopWatchTheme
import dev.hopwatch.vpn.HopVpnService
import dev.hopwatch.vpn.NetworkAccess
import kotlinx.coroutines.launch

/**
 * Hosts the Compose UI and runs the effects that need an Activity: the VPN
 * consent dialog, the runtime permissions (POST_NOTIFICATIONS on API 33+,
 * ACCESS_LOCAL_NETWORK on API 37+, after the app's explanation), the service
 * intents and the Settings pages (docs/plans/M0.md, P6a: prepare → consent →
 * permissions → startService), and the system pages the settings link to
 * ("Usage access"). Decisions are taken by [HomeViewModel] and
 * [SettingsViewModel].
 */
class MainActivity : ComponentActivity() {
    // checkSelfPermission alone misses the GrapheneOS revocation (ADR-037).
    private val networkAccess by lazy { NetworkAccess(permissionGranted = { isGranted(Manifest.permission.INTERNET) }) }

    private val homeViewModel: HomeViewModel by viewModels {
        HomeViewModel.factory(
            graph = (application as HopWatchApplication).graph,
            hasNetworkPermission = { !networkAccess.isDenied() },
            hasLocalNetworkPermission = {
                Build.VERSION.SDK_INT < API_LOCAL_NETWORK_PERMISSION || isGranted(PERMISSION_ACCESS_LOCAL_NETWORK)
            },
        )
    }

    private val settingsViewModel: SettingsViewModel by viewModels {
        SettingsViewModel.factory(graph = (application as HopWatchApplication).graph)
    }

    private val connectionsViewModel: ConnectionsViewModel by viewModels {
        val graph = (application as HopWatchApplication).graph
        ConnectionsViewModel.factory(repository = graph.flowRepository, icons = graph.appIcons)
    }

    private val flowDetailViewModel: FlowDetailViewModel by viewModels {
        val graph = (application as HopWatchApplication).graph
        FlowDetailViewModel.factory(repository = graph.flowRepository, icons = graph.appIcons)
    }

    private val snapshotViewModel: SnapshotViewModel by viewModels {
        (application as HopWatchApplication).graph.snapshotViewModelFactory()
    }

    private val vpnConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            homeViewModel.onConsentResult(granted = result.resultCode == RESULT_OK)
        }

    // The VPN starts whatever the answer: without notifications it is silent,
    // without local network access LAN destinations fail (the Home says so).
    private val runtimePermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            homeViewModel.refreshPermissions()
            startVpnService()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HopWatchTheme {
                HopWatchApp(
                    homeViewModel = homeViewModel,
                    settingsViewModel = settingsViewModel,
                    connectionsViewModel = { connectionsViewModel },
                    flowDetailViewModel = { flowDetailViewModel },
                    snapshotViewModel = { snapshotViewModel },
                )
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                homeViewModel.effects.collect(::handle)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                settingsViewModel.effects.collect(::handle)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        homeViewModel.onResumed()
        settingsViewModel.onResumed()
    }

    private fun handle(effect: SettingsEffect) {
        when (effect) {
            SettingsEffect.OpenUsageAccessSettings -> openUsageAccessSettings()
        }
    }

    /** The page of HopWatch when the system supports it, the list of apps otherwise. */
    private fun openUsageAccessSettings() {
        val forApp = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.fromParts("package", packageName, null))
        try {
            startActivity(forApp)
        } catch (_: ActivityNotFoundException) {
            openSettings(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
    }

    private fun handle(effect: HomeEffect) {
        when (effect) {
            HomeEffect.StartVpn -> {
                val consent = VpnService.prepare(this)
                if (consent == null) {
                    homeViewModel.onConsentResult(granted = true)
                } else {
                    try {
                        vpnConsent.launch(consent)
                    } catch (_: ActivityNotFoundException) {
                        homeViewModel.onConsentResult(false)
                    }
                }
            }

            HomeEffect.StopVpn -> {
                startService(vpnIntent(HopVpnService.ACTION_STOP))
            }

            HomeEffect.RefreshVpn -> {
                startService(vpnIntent(HopVpnService.ACTION_REFRESH))
            }

            HomeEffect.OpenAppSettings -> {
                openAppSettings()
            }

            HomeEffect.OpenVpnSettings -> {
                openSettings(Intent(Settings.ACTION_VPN_SETTINGS))
            }

            is HomeEffect.RequestPermissions -> {
                requestPermissionsThenStart(effect.includeLocalNetwork)
            }
        }
    }

    private fun requestPermissionsThenStart(includeLocalNetwork: Boolean) {
        val missing =
            buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
                if (includeLocalNetwork && Build.VERSION.SDK_INT >= API_LOCAL_NETWORK_PERMISSION) {
                    add(PERMISSION_ACCESS_LOCAL_NETWORK)
                }
            }.filterNot(::isGranted)
        if (missing.isEmpty()) startVpnService() else runtimePermissions.launch(missing.toTypedArray())
    }

    private fun isGranted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun startVpnService() {
        // startService, not startForegroundService: the service enters the
        // foreground only after checking consent (ADR-011).
        startService(vpnIntent(HopVpnService.ACTION_START).putExtra(HopVpnService.EXTRA_FROM_APP, true))
    }

    private fun vpnIntent(action: String) = Intent(this, HopVpnService::class.java).setAction(action)

    /** GrapheneOS: the Network permission is toggled in the app details page. */
    private fun openAppSettings() {
        openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun openSettings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // Nothing to open: the explanation stays on screen.
        }
    }

    private companion object {
        /**
         * Android 17 (API 37) enforces local network protection for apps
         * targeting it: the engine's upstream sockets need ACCESS_LOCAL_NETWORK
         * to reach LAN addresses on behalf of the other apps.
         */
        const val API_LOCAL_NETWORK_PERMISSION = 37
        const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}
