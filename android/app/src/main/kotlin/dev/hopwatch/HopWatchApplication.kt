// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.hopwatch.core.data.apps.AndroidPackageSource
import dev.hopwatch.core.data.apps.AppResolver
import dev.hopwatch.core.data.context.AndroidUsageEventSource
import dev.hopwatch.core.data.context.ForegroundApps
import dev.hopwatch.core.data.context.ScreenState
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.ech.EchFronts
import dev.hopwatch.core.data.ingest.EventIngestor
import dev.hopwatch.core.data.ingest.RoomIngestStore
import dev.hopwatch.core.data.repo.AppIcons
import dev.hopwatch.core.data.repo.FlowRepository
import dev.hopwatch.core.data.retention.Retention
import dev.hopwatch.core.data.retention.RoomRetentionStore
import dev.hopwatch.core.data.settings.Settings
import dev.hopwatch.core.engine.EngineClient
import dev.hopwatch.core.engine.GomobileEngineBinding
import dev.hopwatch.vpn.VpnNotifications
import dev.hopwatch.vpn.VpnStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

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

    /** The user's choices; the file is read on first use, off the main thread. */
    val settings: Settings = Settings.of(application)

    /** Screen on/off with a short history; fed by the VPN service (ADR-045, finding 40). */
    val screenState: ScreenState = ScreenState()

    /** UID → app (`PackageManager`, with QUERY_ALL_PACKAGES); called on the ingestor's writer. */
    val appResolver: AppResolver = AppResolver(AndroidPackageSource(application.packageManager))

    /** `appForeground`, only with "Usage access" granted and enabled in Settings (ADR-045). */
    private val foregroundApps: ForegroundApps =
        ForegroundApps(
            source = AndroidUsageEventSource(application),
            enabled = { settings.current().foregroundAppsEnabled },
        )

    val retention: Retention =
        Retention(RoomRetentionStore(database), days = { settings.current().retentionDays })

    /** Writes the engine events to Room (ADR-044); replaces the counters of P7a. */
    val ingestor: EventIngestor =
        EventIngestor(
            store = RoomIngestStore(database),
            scope = appScope,
            engineVersion = ::engineVersion,
            appVersionName = ::appVersionName,
            screen = screenState,
            apps = appResolver,
            foreground = foregroundApps,
            retention = retention,
        )
    val flowRepository: FlowRepository = FlowRepository(database)

    /** App icons of the connection lists, loaded on IO, LRU cache (P9a). */
    val appIcons: AppIcons<ImageBitmap> =
        AppIcons(
            load = { packageName ->
                val sizePx = (APP_ICON_DP * application.resources.displayMetrics.density).roundToInt()
                AppIcons.loadBitmap(application.packageManager, packageName, sizePx)?.asImageBitmap()
            },
        )

    /** `echFronts` of the engine config, read at every VPN start (ADR-075). */
    val echFronts: EchFronts =
        EchFronts(EchFronts.source(database), retentionDays = { settings.current().retentionDays })

    /** `appForeground` queries made so far (`dumpsys`). */
    val foregroundQueries: Long get() = foregroundApps.queries

    /** The usage access grant may have changed in the system settings: read it again at the next flush. */
    fun recheckUsageAccess() = foregroundApps.recheckGrant()

    val engineClient: EngineClient = EngineClient(GomobileEngineBinding, appScope, ingestor)
    val vpnState: VpnStateHolder = VpnStateHolder()
    val notifications: VpnNotifications = VpnNotifications(application)

    init {
        // Sessions left open by a process that died with the VPN on end as `lost`; then
        // the retention runs (on the ingestor's writer), also with the VPN off.
        appScope.launch { ingestor.processStarted() }
        // A list opened right after the screen turns on shows the last seconds (finding 40).
        screenState.addListener { on -> if (on) ingestor.onScreenOn() }
    }

    /** Size of the database files (main, WAL, shared memory), for `dumpsys`. Blocking: call off the main thread. */
    fun databaseBytes(): Long {
        val main = application.getDatabasePath(HopDatabase.FILE_NAME)
        return listOf(main, File(main.path + "-wal"), File(main.path + "-shm")).sumOf { it.length() }
    }

    private companion object {
        /** Size of the app icons in the lists. */
        const val APP_ICON_DP = 40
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
