// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch

import android.app.Application
import dev.hopwatch.core.engine.EngineClient
import dev.hopwatch.core.engine.GomobileEngineBinding
import dev.hopwatch.vpn.VpnNotifications
import dev.hopwatch.vpn.VpnStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class HopWatchApplication : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        graph.notifications.createChannels()
    }
}

/**
 * Process-wide objects, wired by hand until Hilt arrives in M1
 * (docs/plans/M0.md §2). The engine is a process singleton (one Go runtime),
 * so the client and the VPN state live as long as the process.
 */
class AppGraph(
    application: Application,
) {
    /** Outlives the service: the engine stop requested in onDestroy must complete. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engineClient: EngineClient = EngineClient(GomobileEngineBinding, appScope)
    val vpnState: VpnStateHolder = VpnStateHolder()
    val notifications: VpnNotifications = VpnNotifications(application)
}
