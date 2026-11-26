// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hopwatch.R
import dev.hopwatch.ui.theme.HopWatchTheme

/** Stateful entry point: collects the ViewModel state and hands it to [HomeScreen]. */
@Composable
fun HomeRoute(
    viewModel: HomeViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HomeScreen(state = state, modifier = modifier)
}

@Composable
fun HomeScreen(
    state: HomeUiState,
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
            EngineCard(state = state)
        }
    }
}

@Composable
private fun EngineCard(state: HomeUiState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.home_engine_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            val (text, color) =
                when (state) {
                    HomeUiState.Loading ->
                        stringResource(R.string.home_engine_loading) to MaterialTheme.colorScheme.onSurfaceVariant
                    is HomeUiState.Ready ->
                        stringResource(R.string.home_engine_version, state.engineVersion) to
                            MaterialTheme.colorScheme.onSurface
                    is HomeUiState.Incompatible ->
                        stringResource(
                            R.string.home_engine_incompatible,
                            state.engineVersion,
                            state.requiredApiLevel,
                        ) to
                            MaterialTheme.colorScheme.error
                    HomeUiState.Unavailable ->
                        stringResource(R.string.home_engine_unavailable) to MaterialTheme.colorScheme.error
                }
            Text(text = text, style = MaterialTheme.typography.bodyMedium, color = color)
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenReadyPreview() {
    HopWatchTheme(dynamicColor = false) {
        HomeScreen(state = HomeUiState.Ready(engineVersion = "engine/0.1.0+api.1"))
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenIncompatiblePreview() {
    HopWatchTheme(dynamicColor = false) {
        HomeScreen(state = HomeUiState.Incompatible(engineVersion = "engine/0.2.0+api.2", requiredApiLevel = 1))
    }
}
