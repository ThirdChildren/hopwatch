// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.hopwatch.core.engine.EngineBinding
import dev.hopwatch.core.engine.EngineVersion
import dev.hopwatch.core.engine.GomobileEngineBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeViewModel(
    private val engine: EngineBinding,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _uiState = MutableStateFlow<HomeUiState>(HomeUiState.Loading)
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch { _uiState.value = loadEngineState() }
    }

    // The first engine call loads libgojni.so: keep it off the main thread.
    private suspend fun loadEngineState(): HomeUiState =
        withContext(ioDispatcher) {
            val raw =
                try {
                    engine.version()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withContext HomeUiState.Unavailable
                } catch (_: LinkageError) {
                    // UnsatisfiedLinkError / ExceptionInInitializerError from System.loadLibrary.
                    return@withContext HomeUiState.Unavailable
                }
            val version = EngineVersion.parse(raw)
            if (version?.isCompatible == true) {
                HomeUiState.Ready(engineVersion = version.toString())
            } else {
                HomeUiState.Incompatible(engineVersion = raw, requiredApiLevel = EngineVersion.SUPPORTED_API_LEVEL)
            }
        }

    companion object {
        // Manual wiring until Hilt arrives in M1 (docs/plans/M0.md, §2).
        val Factory: ViewModelProvider.Factory =
            viewModelFactory {
                initializer { HomeViewModel(engine = GomobileEngineBinding) }
            }
    }
}
