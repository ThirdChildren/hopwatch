// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.hopwatch.ui.home.HomeRoute
import dev.hopwatch.ui.home.HomeViewModel
import dev.hopwatch.ui.theme.HopWatchTheme

class MainActivity : ComponentActivity() {
    private val homeViewModel: HomeViewModel by viewModels { HomeViewModel.Factory }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HopWatchTheme {
                HomeRoute(viewModel = homeViewModel)
            }
        }
    }
}
