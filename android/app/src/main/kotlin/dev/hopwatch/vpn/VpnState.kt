// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.core.engine.EngineErrorCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** State of the VPN shared between [HopVpnService] and the UI. */
sealed interface VpnState {
    data object Off : VpnState

    data object Starting : VpnState

    /**
     * Forwarding. [alwaysOn] and [lockdown] come from `VpnService.isAlwaysOn()`
     * and `isLockdownEnabled()` (API 29), only readable by the running service.
     * [stopIgnored]: a Stop (from a stale Home or notification) was ignored
     * because always-on is set (ADR-038); the Home explains why.
     */
    data class On(
        val alwaysOn: Boolean,
        val lockdown: Boolean,
        val stopIgnored: Boolean = false,
    ) : VpnState

    /** Engine stop in progress (at most a few seconds). */
    data object Stopping : VpnState

    data class Error(
        val reason: VpnError,
        val engineCode: EngineErrorCode? = null,
    ) : VpnState
}

/**
 * The running state with new always-on and lockdown flags, or null when the
 * VPN is not on or nothing changed (ADR-038). The system does not restart the
 * service when the user turns these on in Settings, so the running service
 * re-reads them.
 */
fun VpnState.refreshedFlags(
    alwaysOn: Boolean,
    lockdown: Boolean,
): VpnState.On? =
    (this as? VpnState.On)
        ?.takeIf { it.alwaysOn != alwaysOn || it.lockdown != lockdown }
        // Without always-on a Stop is no longer ignored: the explanation goes.
        ?.let { it.copy(alwaysOn = alwaysOn, lockdown = lockdown, stopIgnored = it.stopIgnored && alwaysOn) }

/**
 * The running state after a Stop was ignored because always-on is set, or
 * null when there is nothing to change (not on, not always-on, already shown).
 */
fun VpnState.withStopIgnored(): VpnState.On? =
    (this as? VpnState.On)
        ?.takeIf { it.alwaysOn && !it.stopIgnored }
        ?.copy(stopIgnored = true)

enum class VpnError {
    /** `VpnService.prepare()` asks for consent again (revoked, or another VPN app took over). */
    CONSENT_MISSING,

    /** GrapheneOS "Network" permission revoked for HopWatch: its own sockets would fail ([NetworkAccess]). */
    NETWORK_PERMISSION_DENIED,

    /** `Builder.establish()` returned null or failed. */
    TUN_FAILED,

    /** The engine speaks another API level. */
    ENGINE_INCOMPATIBLE,

    /** The native library could not be loaded. */
    ENGINE_UNAVAILABLE,

    /** `start` returned an error. */
    ENGINE_START_FAILED,

    /** Fatal `engine_error` while running: the VPN was closed. */
    ENGINE_FAILED,
}

/** Process-wide holder, in [dev.hopwatch.AppGraph] (ADR-049). */
class VpnStateHolder {
    private val _state = MutableStateFlow<VpnState>(VpnState.Off)
    val state: StateFlow<VpnState> = _state.asStateFlow()

    fun set(value: VpnState) {
        _state.value = value
    }
}
