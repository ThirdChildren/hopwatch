// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.hopwatch.ui.about.AboutScreen
import dev.hopwatch.ui.home.HomeRoute
import dev.hopwatch.ui.home.HomeViewModel

private enum class Destination { HOME, ABOUT }

/**
 * Two destinations in M0, so no navigation library: the current one is saved
 * UI state (survives rotation and process death), the back key returns home.
 */
@Composable
fun HopWatchApp(homeViewModel: HomeViewModel) {
    var destination by rememberSaveable { mutableStateOf(Destination.HOME) }
    when (destination) {
        Destination.HOME -> {
            HomeRoute(viewModel = homeViewModel, onOpenAbout = { destination = Destination.ABOUT })
        }

        Destination.ABOUT -> {
            BackHandler { destination = Destination.HOME }
            AboutScreen(onBack = { destination = Destination.HOME })
        }
    }
}
