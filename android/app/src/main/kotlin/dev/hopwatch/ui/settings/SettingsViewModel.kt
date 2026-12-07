// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.settings

import android.text.format.Formatter
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.hopwatch.AppGraph
import dev.hopwatch.core.data.context.isUsageAccessGranted
import dev.hopwatch.core.data.erase.EraseResult
import dev.hopwatch.core.data.erase.EraseSummary
import dev.hopwatch.core.data.retention.RetentionPolicy
import dev.hopwatch.core.data.settings.DnsResolver
import dev.hopwatch.core.data.settings.Settings
import dev.hopwatch.core.data.settings.SettingsValues
import dev.hopwatch.core.engine.DotServer
import dev.hopwatch.core.engine.DotServerError
import dev.hopwatch.core.engine.DotServerParse
import dev.hopwatch.vpn.VpnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings screen state (docs/plans/M1.md §P8b). */
data class SettingsUiState(
    val loading: Boolean = true,
    val retentionDays: Int = RetentionPolicy.DEFAULT_DAYS,
    val foregroundAppsEnabled: Boolean = false,
    /** "Usage access" granted in the system settings (only the user can change it there). */
    val usageAccessGranted: Boolean = false,
    val interceptDns: Boolean = true,
    /** The DNS upstream chosen (ADR-051); applied to the running VPN at once. */
    val dnsResolver: DnsResolver = DnsResolver.QUAD9,
    /** The saved custom resolver, if any. */
    val customDot: DotServer? = null,
    val dnsFallback: Boolean = false,
    /** The form of the custom resolver is open. */
    val customEditing: Boolean = false,
    /** Why the custom resolver typed was not saved; null when there is nothing to say. */
    val customError: DotServerError? = null,
    /** Formatted size of the database files; null until measured. */
    val databaseSize: String? = null,
    /** The VPN is on (or starting/stopping): "Delete all data" waits for it to be off. */
    val vpnActive: Boolean = false,
    /** The confirmation of "Delete all data", with what would go besides the capture; null when closed. */
    val eraseConfirm: EraseSummary? = null,
    val erasing: Boolean = false,
    val eraseOutcome: EraseOutcome? = null,
) {
    /** The resolver the names go to over DoT, null with "DNS of the network" (the texts say "in clear"). */
    val dotResolverName: String?
        get() =
            when (dnsResolver) {
                DnsResolver.NETWORK -> null
                DnsResolver.CUSTOM -> customDot?.name
                else -> dnsResolver.preset?.name
            }

    /** The saved custom resolver is in use and its form is closed: its summary and "Edit" are shown. */
    val showCustomSummary: Boolean
        get() = dnsResolver == DnsResolver.CUSTOM && customDot != null && !customEditing

    /**
     * "Custom" is chosen but the saved resolver no longer validates (damaged
     * file): the VPN starts without interception until it is typed again.
     */
    val customSavedInvalid: Boolean get() = dnsResolver == DnsResolver.CUSTOM && customDot == null

    /** The form is open: asked for, or needed because the saved resolver is not valid. */
    val showCustomForm: Boolean get() = customEditing || customSavedInvalid

    /** The fallback only exists with DoT. */
    val showFallback: Boolean get() = dotResolverName != null

    /** The choices shown, with the current value even if it is not a preset. */
    val retentionOptions: List<Int>
        get() = (RETENTION_PRESETS + retentionDays).distinct().sorted()

    val usageStatus: UsageStatus
        get() =
            when {
                foregroundAppsEnabled && usageAccessGranted -> UsageStatus.ACTIVE
                foregroundAppsEnabled -> UsageStatus.MISSING
                usageAccessGranted -> UsageStatus.UNUSED
                else -> UsageStatus.OFF
            }

    enum class UsageStatus {
        /** Enabled and granted: `appForeground` is recorded. */
        ACTIVE,

        /** Enabled here but not granted in the system: nothing is recorded yet. */
        MISSING,

        /** Granted in the system but disabled here: HopWatch does not use it, the user may revoke it. */
        UNUSED,
        OFF,
    }

    enum class EraseOutcome {
        /** Every table is empty and the file was rewritten. */
        DONE,

        /** Every table is empty, but the file could not be compacted now (it is at the next erase or VACUUM). */
        DONE_NOT_COMPACTED,

        /** The VPN was on: nothing was deleted. */
        VPN_ACTIVE,

        /** Nothing was deleted. */
        FAILED,
    }

    companion object {
        val RETENTION_PRESETS: List<Int> = listOf(7, 14, 30, 60, 90, 180, 365)
    }
}

sealed interface SettingsEffect {
    /** `Settings.ACTION_USAGE_ACCESS_SETTINGS`: only the user can grant or revoke it. */
    data object OpenUsageAccessSettings : SettingsEffect
}

/**
 * Settings (ADR-049: wired by hand). The values live in [settings]
 * (SharedPreferences, read and written on [ioDispatcher]); the usage access
 * grant and the database size are read again on [onResumed]. A new
 * retention runs the retention job at once ([onRetentionChanged]), instead
 * of waiting for the next VPN start or 24 h.
 */
class SettingsViewModel(
    private val settings: Settings,
    private val usageAccessGranted: () -> Boolean,
    private val databaseBytes: () -> Long,
    private val formatBytes: (Long) -> String,
    private val onRetentionChanged: () -> Unit,
    private val onUsageAccessRechecked: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** True while the VPN is not off (finding 42: the erase needs the VPN off). */
    vpnActive: Flow<Boolean> = flowOf(false),
    private val eraseSummary: suspend () -> EraseSummary = { EraseSummary(recordingActive = false, snapshots = 0) },
    private val eraseAll: suspend () -> EraseResult = { EraseResult.Failed },
) : ViewModel() {
    private data class Local(
        val customEditing: Boolean = false,
        val customError: DotServerError? = null,
        val usageAccessGranted: Boolean = false,
        val databaseSize: String? = null,
        val eraseConfirm: EraseSummary? = null,
        val erasing: Boolean = false,
        val eraseOutcome: SettingsUiState.EraseOutcome? = null,
    )

    private val local = MutableStateFlow(Local())
    private val effectChannel = Channel<SettingsEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsEffect> = effectChannel.receiveAsFlow()

    val uiState: StateFlow<SettingsUiState> =
        combine(settings.values, local, vpnActive) { values, l, vpn -> values.toUiState(l, vpn) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(stopTimeoutMillis = STOP_TIMEOUT_MS),
                initialValue = SettingsUiState(),
            )

    /**
     * The Activity is resumed (also the first time): the user may have changed
     * the usage access in the system settings, and the database has grown.
     */
    fun onResumed() {
        // The ingestor's cache of the grant too, so new flows follow the change at once.
        onUsageAccessRechecked()
        refresh()
    }

    fun onRetentionSelected(days: Int) {
        if (days == uiState.value.retentionDays && !uiState.value.loading) return
        viewModelScope.launch {
            settings.setRetentionDays(days)
            onRetentionChanged()
        }
    }

    /** Turning it on without the system grant opens the system page, where only the user can grant it. */
    fun onForegroundAppsToggled(enabled: Boolean) {
        viewModelScope.launch {
            settings.setForegroundAppsEnabled(enabled)
            if (enabled &&
                !local.value.usageAccessGranted
            ) {
                effectChannel.trySend(SettingsEffect.OpenUsageAccessSettings)
            }
        }
    }

    fun onOpenUsageAccessSettings() {
        effectChannel.trySend(SettingsEffect.OpenUsageAccessSettings)
    }

    fun onInterceptDnsToggled(enabled: Boolean) {
        viewModelScope.launch { settings.setInterceptDns(enabled) }
    }

    /**
     * The name typed for a custom resolver. Compose state written at once
     * (a text field fed through an asynchronous flow loses keystrokes).
     */
    var customName: String by mutableStateOf("")
        private set

    /** The IP literals typed for a custom resolver (1–4, separated by commas or spaces). */
    var customAddresses: String by mutableStateOf("")
        private set

    /**
     * A resolver chosen in the list: saved at once, and the running VPN
     * follows without a restart (ADR-051). "Custom" without a saved
     * resolver only opens its form: it is chosen when [onCustomSaved]
     * accepts what was typed.
     */
    fun onDnsResolverSelected(resolver: DnsResolver) {
        if (resolver == DnsResolver.CUSTOM) {
            if (uiState.value.customDot == null) {
                local.update { it.copy(customEditing = true, customError = null) }
            } else {
                local.update { it.copy(customEditing = false, customError = null) }
                viewModelScope.launch { settings.setDnsResolver(DnsResolver.CUSTOM) }
            }
            return
        }
        local.update { it.copy(customEditing = false, customError = null) }
        viewModelScope.launch { settings.setDnsResolver(resolver) }
    }

    /** "Edit" on the saved custom resolver: the form opens with its values. */
    fun onCustomEdit() {
        uiState.value.customDot?.let {
            customName = it.name
            customAddresses = it.addrs.joinToString(", ")
        }
        local.update { it.copy(customEditing = true, customError = null) }
    }

    fun onCustomNameChanged(text: String) {
        customName = text
        local.update { it.copy(customError = null) }
    }

    fun onCustomAddressesChanged(text: String) {
        customAddresses = text
        local.update { it.copy(customError = null) }
    }

    /** Validated before saving ([DotServer.parse]); a valid resolver is saved and chosen. */
    fun onCustomSaved() {
        when (val parsed = DotServer.parse(customName, customAddresses)) {
            is DotServerParse.Invalid -> {
                local.update { it.copy(customError = parsed.error) }
            }

            is DotServerParse.Valid -> {
                local.update { it.copy(customEditing = false, customError = null) }
                viewModelScope.launch { settings.setCustomDot(parsed.server) }
            }
        }
    }

    fun onCustomCancelled() {
        local.update { it.copy(customEditing = false, customError = null) }
    }

    /** "If the encrypted resolver does not answer, use the network DNS in clear": off by default. */
    fun onDnsFallbackToggled(enabled: Boolean) {
        viewModelScope.launch { settings.setDnsFallback(enabled) }
    }

    /** Opens the confirmation, which names the recording in progress and the snapshots that would go. */
    fun onEraseClicked() {
        if (uiState.value.vpnActive || local.value.erasing) return
        viewModelScope.launch {
            val summary =
                withContext(ioDispatcher) {
                    try {
                        eraseSummary()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Unknown: the dialog names everything that may exist.
                        EraseSummary(recordingActive = true, snapshots = 1)
                    }
                }
            local.update { it.copy(eraseConfirm = summary, eraseOutcome = null) }
        }
    }

    fun onEraseDismissed() {
        local.update { it.copy(eraseConfirm = null) }
    }

    /** Off the main thread; the erase itself refuses while the VPN is on (under the ingestor's lock). */
    fun onEraseConfirmed() {
        if (local.value.eraseConfirm == null || local.value.erasing) return
        local.update { it.copy(eraseConfirm = null, erasing = true, eraseOutcome = null) }
        viewModelScope.launch {
            val outcome =
                try {
                    when (val result = withContext(ioDispatcher) { eraseAll() }) {
                        is EraseResult.Done -> {
                            if (result.compacted) {
                                SettingsUiState.EraseOutcome.DONE
                            } else {
                                SettingsUiState.EraseOutcome.DONE_NOT_COMPACTED
                            }
                        }

                        EraseResult.VpnActive -> {
                            SettingsUiState.EraseOutcome.VPN_ACTIVE
                        }

                        EraseResult.Failed -> {
                            SettingsUiState.EraseOutcome.FAILED
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    SettingsUiState.EraseOutcome.FAILED
                } finally {
                    local.update { it.copy(erasing = false) }
                }
            local.update { it.copy(eraseOutcome = outcome) }
            refresh()
        }
    }

    private fun refresh() {
        viewModelScope.launch {
            val granted = withContext(ioDispatcher) { usageAccessGranted() }
            local.update { it.copy(usageAccessGranted = granted) }
            val size =
                withContext(ioDispatcher) {
                    try {
                        formatBytes(databaseBytes())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            local.update { it.copy(databaseSize = size) }
        }
    }

    private fun SettingsValues.toUiState(
        l: Local,
        vpnActive: Boolean,
    ) = SettingsUiState(
        loading = false,
        retentionDays = retentionDays,
        foregroundAppsEnabled = foregroundAppsEnabled,
        usageAccessGranted = l.usageAccessGranted,
        interceptDns = interceptDns,
        dnsResolver = dnsResolver,
        customDot = customDot,
        dnsFallback = dnsFallback,
        customEditing = l.customEditing,
        customError = l.customError,
        databaseSize = l.databaseSize,
        vpnActive = vpnActive,
        // The VPN started while the dialog was open: the button explains why it is disabled.
        eraseConfirm = l.eraseConfirm.takeUnless { vpnActive },
        erasing = l.erasing,
        eraseOutcome = l.eraseOutcome,
    )

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L

        // Manual wiring (ADR-049).
        fun factory(graph: AppGraph): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    // The Application context: the ViewModel outlives the Activity.
                    val app = checkNotNull(this[APPLICATION_KEY])
                    SettingsViewModel(
                        settings = graph.settings,
                        usageAccessGranted = { isUsageAccessGranted(app) },
                        databaseBytes = graph::databaseBytes,
                        formatBytes = { Formatter.formatShortFileSize(app, it) },
                        onRetentionChanged = graph.ingestor::requestRetention,
                        onUsageAccessRechecked = graph::recheckUsageAccess,
                        vpnActive = graph.vpnState.state.map { it.isActive() },
                        eraseSummary = graph.dataEraser::summary,
                        eraseAll = graph.dataEraser::eraseAll,
                    )
                }
            }
    }
}

/** Anything but off or failed: the engine may still write (finding 42). */
fun VpnState.isActive(): Boolean = this !is VpnState.Off && this !is VpnState.Error
