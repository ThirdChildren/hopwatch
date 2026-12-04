// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.ingest.EventIngestor
import dev.hopwatch.core.data.ingest.RoomIngestStore
import dev.hopwatch.core.data.repo.FlowRepository
import dev.hopwatch.core.engine.EngineClient
import dev.hopwatch.core.engine.GomobileEngineBinding
import dev.hopwatch.vpn.VpnNotifications
import dev.hopwatch.vpn.VpnStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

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
 * is a process singleton (one Go runtime), so the client, the VPN state and
 * the event ingestor live as long as the process.
 */
class AppGraph(
    private val application: Application,
) {
    /**
     * `android:debuggable` of the installed APK (`FLAG_DEBUGGABLE`, not
     * `BuildConfig`): engine log level (ADR-047) and the Home banner (ADR-052).
     */
    val debuggable: Boolean = (application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Outlives the service: the engine stop requested in onDestroy must complete. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Opened lazily by Room on the first query, never on the main thread. */
    val database: HopDatabase = HopDatabase.open(application)

    private val power: PowerManager = application.getSystemService(PowerManager::class.java)

    /** Writes the engine events to Room (ADR-044); replaces the counters of P7a. */
    val ingestor: EventIngestor =
        EventIngestor(
            store = RoomIngestStore(database),
            scope = appScope,
            engineVersion = ::engineVersion,
            appVersionName = ::appVersionName,
            // P8b replaces this with the screen state at the flow start (ADR-045).
            screenOn = { power.isInteractive },
        )
    val flowRepository: FlowRepository = FlowRepository(database)
    val engineClient: EngineClient = EngineClient(GomobileEngineBinding, appScope, ingestor)
    val vpnState: VpnStateHolder = VpnStateHolder()
    val notifications: VpnNotifications = VpnNotifications(application)

    init {
        // Sessions left open by a process that died with the VPN on end as `lost`.
        appScope.launch { ingestor.recover() }
    }

    /** Size of the database files (main, WAL, shared memory), for `dumpsys`. Blocking: call off the main thread. */
    fun databaseBytes(): Long {
        val main = application.getDatabasePath(HopDatabase.FILE_NAME)
        return listOf(main, File(main.path + "-wal"), File(main.path + "-shm")).sumOf { it.length() }
    }

    // Called on the ingestor's writer, when the engine is already loaded.
    private fun engineVersion(): String =
        try {
            GomobileEngineBinding.version()
        } catch (_: Exception) {
            ""
        } catch (_: LinkageError) {
            ""
        }

    private fun appVersionName(): String {
        val pm = application.packageManager
        val info =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(application.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(application.packageName, 0)
            }
        return info.versionName.orEmpty()
    }
}
