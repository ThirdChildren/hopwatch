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
import dev.hopwatch.core.data.settings.DnsResolver
import dev.hopwatch.core.data.settings.SettingsValues
import dev.hopwatch.core.engine.EngineBinding
import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.core.engine.EngineVersion
import dev.hopwatch.core.engine.GomobileEngineBinding
import dev.hopwatch.geo.GeoStatus
import dev.hopwatch.ui.about.OwnDns
import dev.hopwatch.vpn.DnsStatus
import dev.hopwatch.vpn.DnsUpstreamStatus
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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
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
    /** `ApplicationInfo.FLAG_DEBUGGABLE` of the installed APK. */
    debugBuild: Boolean = false,
    /** Interception and Private DNS of the running VPN (P7b); null while it is off. */
    private val dnsStatus: StateFlow<DnsStatus?> = MutableStateFlow(null),
    /** The GeoIP databases (finding 26). */
    private val geoStatus: StateFlow<GeoStatus> = MutableStateFlow(GeoStatus()),
    /** The DNS upstream and the DoT resolver's state of the running VPN (P7c); null while it is off. */
    private val dnsUpstream: StateFlow<DnsUpstreamStatus?> = MutableStateFlow(null),
    /** The settings, for the own connections listed in Informazioni (finding 48). */
    settingsValues: Flow<SettingsValues> = emptyFlow(),
    /** "Use the network DNS" of the DoT error card: the resolver choice [DnsResolver.NETWORK]. */
    private val useNetworkDns: suspend () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val local =
        MutableStateFlow(
            LocalState(
                networkPermissionDenied = !hasNetworkPermission(),
                localNetworkDenied = !hasLocalNetworkPermission(),
                debugBuild = debugBuild,
            ),
        )

    // The answer to the ACCESS_LOCAL_NETWORK explanation, kept while the
    // ViewModel lives: the explanation is shown once, later starts reuse it.
    private var localNetworkChoice: Boolean? = null
    private val effectChannel = Channel<HomeEffect>(Channel.BUFFERED)
    val effects: Flow<HomeEffect> = effectChannel.receiveAsFlow()

    private val statsFlow: Flow<HomeStats?> =
        vpnState
            .map { it is VpnState.On }
            .distinctUntilChanged()
            .flatMapLatest { on -> if (on) pollStats() else flowOf(null) }
            .distinctUntilChanged()
            .flowOn(computeDispatcher)

    private val dnsFlow: Flow<Pair<DnsStatus?, DnsUpstreamStatus?>> =
        combine(dnsStatus, dnsUpstream) { dns, upstream -> dns to upstream }

    val uiState: StateFlow<HomeUiState> =
        combine(local, vpnState, statsFlow, dnsFlow, geoStatus.map(GeoSummary::of)) { l, vpn, s, dns, geo ->
            val on = vpn is VpnState.On
            l.toUiState(vpn, s).copy(
                dns = dns.first.takeIf { on },
                dnsUpstream = dns.second.takeIf { on },
                geo = geo,
            )
        }.stateIn(
            scope = viewModelScope,
            // Stop polling as soon as the screen is not visible.
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 0),
            initialValue =
                local.value.toUiState(vpnState.value, stats = null).copy(
                    dns = dnsStatus.value.takeIf { vpnState.value is VpnState.On },
                    dnsUpstream = dnsUpstream.value.takeIf { vpnState.value is VpnState.On },
                    geo = GeoSummary.of(geoStatus.value),
                ),
        )

    /** For Informazioni: HopWatch's own DNS connections, from the settings (finding 48). */
    val ownDns: StateFlow<OwnDns> =
        settingsValues
            .map(OwnDns::of)
            .catch { emit(OwnDns.NotIntercepted) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 0), OwnDns.Loading)

    /** For Informazioni: only the GeoIP state, without polling the engine. */
    val geo: StateFlow<GeoSummary> =
        geoStatus
            .map(GeoSummary::of)
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(stopTimeoutMillis = 0),
                GeoSummary.of(geoStatus.value),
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

    /**
     * VPN consent answered (or already given: `prepare()` returned null). With
     * consent the runtime permissions come next; ACCESS_LOCAL_NETWORK is
     * explained by the app first, because the system dialog talks about the
     * position of nearby devices while HopWatch locates nothing.
     */
    fun onConsentResult(granted: Boolean) {
        local.update { it.copy(consentDenied = !granted) }
        if (!granted) return
        refreshPermissions()
        val choice = localNetworkChoice
        when {
            !local.value.localNetworkDenied -> effectChannel.trySend(HomeEffect.RequestPermissions(false))
            choice != null -> effectChannel.trySend(HomeEffect.RequestPermissions(choice))
            else -> local.update { it.copy(localNetworkRationale = true) }
        }
    }

    /** "Continue" ([proceed]) or "Not now" (also back or outside the dialog) on the explanation. */
    fun onLocalNetworkRationaleAnswered(proceed: Boolean) {
        if (!local.value.localNetworkRationale) return
        localNetworkChoice = proceed
        local.update { it.copy(localNetworkRationale = false) }
        effectChannel.trySend(HomeEffect.RequestPermissions(includeLocalNetwork = proceed))
    }

    fun onOpenAppSettingsClicked() {
        effectChannel.trySend(HomeEffect.OpenAppSettings)
    }

    fun onOpenVpnSettingsClicked() {
        effectChannel.trySend(HomeEffect.OpenVpnSettings)
    }

    /**
     * "Use the network DNS" on the DoT error card: an explicit choice of
     * the user, written to the settings; the running VPN follows at once
     * (`UpdateConfig`) and the names leave in clear, as the button says.
     */
    fun onUseNetworkDnsClicked() {
        if (currentState().dnsAlert == null) return
        viewModelScope.launch { useNetworkDns() }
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
    private fun currentState(): HomeUiState =
        local.value.toUiState(vpnState.value, stats = null).copy(
            dnsUpstream = dnsUpstream.value.takeIf { vpnState.value is VpnState.On },
        )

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
        val debugBuild: Boolean = false,
        val localNetworkRationale: Boolean = false,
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
            debugBuild = debugBuild,
            localNetworkRationale = localNetworkRationale,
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
                        debugBuild = graph.debuggable,
                        dnsStatus = graph.dnsStatus,
                        geoStatus = graph.geoDatabases.status,
                        dnsUpstream = graph.dnsUpstream.status,
                        settingsValues = graph.settings.values,
                        useNetworkDns = { graph.settings.setDnsResolver(DnsResolver.NETWORK) },
                    )
                }
            }
    }
}
