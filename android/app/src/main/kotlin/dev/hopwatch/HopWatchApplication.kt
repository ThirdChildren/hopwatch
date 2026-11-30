// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch

import android.app.Application
import android.content.pm.ApplicationInfo
import dev.hopwatch.core.engine.EngineClient
import dev.hopwatch.core.engine.GomobileEngineBinding
import dev.hopwatch.vpn.EventCounters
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
 * Process-wide objects, wired by hand (ADR-049: no DI framework). The engine
 * is a process singleton (one Go runtime), so the client and the VPN state
 * live as long as the process.
 */
class AppGraph(
    application: Application,
) {
    /**
     * `android:debuggable` of the installed APK (`FLAG_DEBUGGABLE`, not
     * `BuildConfig`): engine log level (ADR-047) and the Home banner (ADR-052).
     */
    val debuggable: Boolean = (application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Outlives the service: the engine stop requested in onDestroy must complete. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Counts the engine events until the Room ingestor of P8a takes its place. */
    val eventCounters: EventCounters = EventCounters()
    val engineClient: EngineClient = EngineClient(GomobileEngineBinding, appScope, eventCounters)
    val vpnState: VpnStateHolder = VpnStateHolder()
    val notifications: VpnNotifications = VpnNotifications(application)
}
