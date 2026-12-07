// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hopwatch.feature.connections.ConnectionsRoute
import dev.hopwatch.feature.connections.ConnectionsViewModel
import dev.hopwatch.feature.connections.FlowDetailViewModel
import dev.hopwatch.feature.snapshot.SnapshotRoute
import dev.hopwatch.feature.snapshot.SnapshotViewModel
import dev.hopwatch.ui.about.AboutScreen
import dev.hopwatch.ui.home.HomeRoute
import dev.hopwatch.ui.home.HomeViewModel
import dev.hopwatch.ui.settings.SettingsRoute
import dev.hopwatch.ui.settings.SettingsViewModel

private enum class Destination { HOME, ABOUT, SETTINGS, CONNECTIONS, SNAPSHOT }

/**
 * Few destinations, so no navigation library: the current one is saved UI
 * state (survives rotation and process death), the back key returns home.
 */
@Composable
fun HopWatchApp(
    homeViewModel: HomeViewModel,
    settingsViewModel: SettingsViewModel,
    // Created on first use: the lists cost nothing until opened.
    connectionsViewModel: () -> ConnectionsViewModel,
    flowDetailViewModel: () -> FlowDetailViewModel,
    snapshotViewModel: () -> SnapshotViewModel,
) {
    var destination by rememberSaveable { mutableStateOf(Destination.HOME) }
    when (destination) {
        Destination.HOME -> {
            HomeRoute(
                viewModel = homeViewModel,
                onOpenAbout = { destination = Destination.ABOUT },
                onOpenSettings = { destination = Destination.SETTINGS },
                onOpenConnections = { destination = Destination.CONNECTIONS },
                onOpenSnapshot = { destination = Destination.SNAPSHOT },
            )
        }

        Destination.ABOUT -> {
            BackHandler { destination = Destination.HOME }
            val geo by homeViewModel.geo.collectAsStateWithLifecycle()
            val ownDns by homeViewModel.ownDns.collectAsStateWithLifecycle()
            AboutScreen(onBack = { destination = Destination.HOME }, geo = geo, ownDns = ownDns)
        }

        Destination.SETTINGS -> {
            BackHandler { destination = Destination.HOME }
            SettingsRoute(viewModel = settingsViewModel, onBack = { destination = Destination.HOME })
        }

        Destination.CONNECTIONS -> {
            BackHandler { destination = Destination.HOME }
            ConnectionsRoute(
                viewModel = connectionsViewModel(),
                detailViewModel = flowDetailViewModel(),
                onBack = { destination = Destination.HOME },
            )
        }

        Destination.SNAPSHOT -> {
            BackHandler { destination = Destination.HOME }
            SnapshotRoute(viewModel = snapshotViewModel(), onBack = { destination = Destination.HOME })
        }
    }
}
