// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

sealed interface HomeUiState {
    data object Loading : HomeUiState

    /** The engine is loaded and speaks the API level of this app. */
    data class Ready(
        val engineVersion: String,
    ) : HomeUiState

    /** The engine answered with another API level, or with a version string that does not parse. */
    data class Incompatible(
        val engineVersion: String,
        val requiredApiLevel: Int,
    ) : HomeUiState

    /** The native library could not be loaded or the engine call failed. */
    data object Unavailable : HomeUiState
}
