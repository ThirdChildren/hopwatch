// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.home

import android.text.format.Formatter
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.hopwatch.AppGraph
import dev.hopwatch.core.engine.EngineBinding
import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.core.engine.EngineVersion
import dev.hopwatch.core.engine.GomobileEngineBinding
import dev.hopwatch.vpn.VpnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Home screen (docs/plans/M0.md, P6c). The VPN state comes from the service
 * through a process-wide StateFlow; the engine counters are polled once per
 * second only while the UI collects [uiState] (lifecycle STARTED) and the VPN
 * is on, so a hidden screen costs nothing.
 *
 * The polling loop, the byte formatting and the comparison run on
 * [computeDispatcher]: the main thread wakes up, and the screen recomposes,
 * only when a value the Home shows changes ([HomeStats]; docs/plans/M1.md, P1,
 * docs/plans/M0-P7.md #8: polling `uptimeMs` recomposed the Home every second).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModel(
    private val engine: EngineBinding,
    private val vpnState: StateFlow<VpnState>,
    private val stats: suspend () -> EngineStats?,
    private val hasNetworkPermission: () -> Boolean,
    private val hasLocalNetworkPermission: () -> Boolean = { true },
    /** Formats a byte count at the precision the Home shows (`Formatter.formatShortFileSize`). */
    private val formatBytes: (Long) -> String = Long::toString,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val local =
        MutableStateFlow(
            LocalState(
                networkPermissionDenied = !hasNetworkPermission(),
                localNetworkDenied = !hasLocalNetworkPermission(),
            ),
        )
    private val effectChannel = Channel<HomeEffect>(Channel.BUFFERED)
    val effects: Flow<HomeEffect> = effectChannel.receiveAsFlow()

    private val statsFlow: Flow<HomeStats?> =
        vpnState
            .map { it is VpnState.On }
            .distinctUntilChanged()
            .flatMapLatest { on -> if (on) pollStats() else flowOf(null) }
            .distinctUntilChanged()
            .flowOn(computeDispatcher)

    val uiState: StateFlow<HomeUiState> =
        combine(local, vpnState, statsFlow) { l, vpn, s -> l.toUiState(vpn, s) }
            .stateIn(
                scope = viewModelScope,
                // Stop polling as soon as the screen is not visible.
                started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 0),
                initialValue = local.value.toUiState(vpnState.value, stats = null),
            )

    init {
        viewModelScope.launch {
            val status = loadEngineStatus()
            local.update { it.copy(engine = status) }
        }
    }

    fun onStartClicked() {
        refreshPermissions()
        if (!currentState().canStart) return
        local.update { it.copy(consentDenied = false) }
        effectChannel.trySend(HomeEffect.StartVpn)
    }

    fun onStopClicked() {
        if (!currentState().canStop) return
        effectChannel.trySend(HomeEffect.StopVpn)
    }

    fun onConsentResult(granted: Boolean) {
        local.update { it.copy(consentDenied = !granted) }
    }

    fun onOpenAppSettingsClicked() {
        effectChannel.trySend(HomeEffect.OpenAppSettings)
    }

    /**
     * The screen comes back: the user may have changed a permission, or
     * always-on and lockdown, in Settings. Only the running service can read
     * the VPN flags (ADR-038).
     */
    fun onResumed() {
        refreshPermissions()
        if (vpnState.value is VpnState.On) effectChannel.trySend(HomeEffect.RefreshVpn)
    }

    /** Re-reads the permissions (after the runtime permission dialog, or on resume). */
    fun refreshPermissions() {
        val denied = !hasNetworkPermission()
        val localDenied = !hasLocalNetworkPermission()
        local.update { it.copy(networkPermissionDenied = denied, localNetworkDenied = localDenied) }
    }

    // Read from the sources, not from uiState: it is not updated while nobody collects it.
    private fun currentState(): HomeUiState = local.value.toUiState(vpnState.value, stats = null)

    private fun pollStats(): Flow<HomeStats?> =
        flow {
            // At rest the byte counters do not move: format them only when they change.
            val up = LastFormatted(formatBytes)
            val down = LastFormatted(formatBytes)
            while (true) {
                emit(stats()?.let { HomeStats.from(it, formatUp = up::format, formatDown = down::format) })
                delay(STATS_INTERVAL_MS)
            }
        }

    /** Remembers the last formatted value (one per counter, used by a single poll loop). */
    private class LastFormatted(
        private val formatBytes: (Long) -> String,
    ) {
        private var bytes = -1L
        private var text = ""

        fun format(value: Long): String {
            if (value != bytes) {
                text = formatBytes(value)
                bytes = value
            }
            return text
        }
    }

    // The first engine call loads libgojni.so: keep it off the main thread.
    private suspend fun loadEngineStatus(): EngineStatus =
        withContext(ioDispatcher) {
            val raw =
                try {
                    engine.version()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withContext EngineStatus.Unavailable
                } catch (_: LinkageError) {
                    // UnsatisfiedLinkError / ExceptionInInitializerError from System.loadLibrary.
                    return@withContext EngineStatus.Unavailable
                }
            val version = EngineVersion.parse(raw)
            if (version?.isCompatible == true) {
                EngineStatus.Ready(engineVersion = version.toString())
            } else {
                EngineStatus.Incompatible(engineVersion = raw, requiredApiLevel = EngineVersion.SUPPORTED_API_LEVEL)
            }
        }

    private data class LocalState(
        val engine: EngineStatus = EngineStatus.Loading,
        val networkPermissionDenied: Boolean = false,
        val localNetworkDenied: Boolean = false,
        val consentDenied: Boolean = false,
    ) {
        fun toUiState(
            vpn: VpnState,
            stats: HomeStats?,
        ) = HomeUiState(
            engine = engine,
            vpn = vpn,
            stats = stats,
            networkPermissionDenied = networkPermissionDenied,
            localNetworkDenied = localNetworkDenied,
            consentDenied = consentDenied,
        )
    }

    companion object {
        const val STATS_INTERVAL_MS = 1_000L

        // Manual wiring (ADR-049).
        fun factory(
            graph: AppGraph,
            hasNetworkPermission: () -> Boolean,
            hasLocalNetworkPermission: () -> Boolean,
        ): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    // The Application context: the ViewModel outlives the Activity.
                    val app = checkNotNull(this[APPLICATION_KEY])
                    HomeViewModel(
                        engine = GomobileEngineBinding,
                        vpnState = graph.vpnState.state,
                        stats = graph.engineClient::stats,
                        hasNetworkPermission = hasNetworkPermission,
                        hasLocalNetworkPermission = hasLocalNetworkPermission,
                        formatBytes = { Formatter.formatShortFileSize(app, it) },
                    )
                }
            }
    }
}
