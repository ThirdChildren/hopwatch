// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.ui.settings

import android.text.format.Formatter
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.hopwatch.AppGraph
import dev.hopwatch.core.data.context.isUsageAccessGranted
import dev.hopwatch.core.data.retention.RetentionPolicy
import dev.hopwatch.core.data.settings.Settings
import dev.hopwatch.core.data.settings.SettingsValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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
    /** Formatted size of the database files; null until measured. */
    val databaseSize: String? = null,
) {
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
) : ViewModel() {
    private data class Local(
        val usageAccessGranted: Boolean = false,
        val databaseSize: String? = null,
    )

    private val local = MutableStateFlow(Local())
    private val effectChannel = Channel<SettingsEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsEffect> = effectChannel.receiveAsFlow()

    val uiState: StateFlow<SettingsUiState> =
        combine(settings.values, local) { values, l -> values.toUiState(l) }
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

    private fun SettingsValues.toUiState(l: Local) =
        SettingsUiState(
            loading = false,
            retentionDays = retentionDays,
            foregroundAppsEnabled = foregroundAppsEnabled,
            usageAccessGranted = l.usageAccessGranted,
            interceptDns = interceptDns,
            databaseSize = l.databaseSize,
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
                    )
                }
            }
    }
}
