// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.text.format.Formatter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.hopwatch.core.data.apps.AndroidPackageSource
import dev.hopwatch.core.data.apps.AppResolver
import dev.hopwatch.core.data.context.AndroidUsageEventSource
import dev.hopwatch.core.data.context.ForegroundApps
import dev.hopwatch.core.data.context.ScreenState
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.ech.EchFronts
import dev.hopwatch.core.data.erase.DataEraser
import dev.hopwatch.core.data.ingest.EventIngestor
import dev.hopwatch.core.data.ingest.RoomIngestStore
import dev.hopwatch.core.data.repo.AppIcons
import dev.hopwatch.core.data.repo.FlowRepository
import dev.hopwatch.core.data.retention.Retention
import dev.hopwatch.core.data.retention.RoomRetentionStore
import dev.hopwatch.core.data.settings.Settings
import dev.hopwatch.core.data.settings.SharedPreferencesStore
import dev.hopwatch.core.data.snapshot.EngineGeoLookup
import dev.hopwatch.core.data.snapshot.RecordingDueWatcher
import dev.hopwatch.core.data.snapshot.SnapshotAggregator
import dev.hopwatch.core.data.snapshot.SnapshotMeta
import dev.hopwatch.core.data.snapshot.SnapshotRepository
import dev.hopwatch.core.engine.EngineClient
import dev.hopwatch.core.engine.EngineState
import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.core.engine.GeoDbStatus
import dev.hopwatch.core.engine.GomobileEngineBinding
import dev.hopwatch.core.model.Uids
import dev.hopwatch.core.model.snapshot.SnapshotOs
import dev.hopwatch.core.model.snapshot.SnapshotProducer
import dev.hopwatch.feature.snapshot.ContentResolverDocumentIo
import dev.hopwatch.feature.snapshot.DurationOption
import dev.hopwatch.feature.snapshot.RepositorySnapshotStore
import dev.hopwatch.feature.snapshot.SnapshotEnvironment
import dev.hopwatch.feature.snapshot.SnapshotNotifications
import dev.hopwatch.feature.snapshot.SnapshotViewModel
import dev.hopwatch.geo.AndroidGeoAssets
import dev.hopwatch.geo.GeoDatabases
import dev.hopwatch.geo.GeoEngine
import dev.hopwatch.ui.settings.isActive
import dev.hopwatch.vpn.DnsStatus
import dev.hopwatch.vpn.DnsUpstreamState
import dev.hopwatch.vpn.VpnNotifications
import dev.hopwatch.vpn.VpnState
import dev.hopwatch.vpn.VpnStateHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    /** The one notification at the end of a reference recording (card 11), checked at the flush. */
    private val snapshotNotifications: SnapshotNotifications =
        SnapshotNotifications(application, R.drawable.ic_stat_hopwatch) {
            PendingIntent.getActivity(
                application,
                REQUEST_OPEN_SNAPSHOT,
                Intent(application, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    private val recordingDue: RecordingDueWatcher =
        RecordingDueWatcher(
            storeProvider = {
                SharedPreferencesStore(
                    application.getSharedPreferences(RecordingDueWatcher.FILE_NAME, Context.MODE_PRIVATE),
                )
            },
            notify = snapshotNotifications::showRecordingFinished,
            cancel = snapshotNotifications::cancel,
        )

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
            afterFlush = { recordingDue.onFlush(it) },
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

    /** The DoT resolver of the running VPN (ADR-051, finding 47); its `dns_upstream` events bypass the ingestor. */
    val dnsUpstream: DnsUpstreamState = DnsUpstreamState()

    val engineClient: EngineClient =
        EngineClient(GomobileEngineBinding, appScope, DnsUpstreamState.Tap(dnsUpstream, ingestor))
    val vpnState: VpnStateHolder = VpnStateHolder()

    private val _dnsStatus = MutableStateFlow<DnsStatus?>(null)

    /** Interception and Private DNS of the running VPN (P7b); null while it is off. Set by the service. */
    val dnsStatus: StateFlow<DnsStatus?> = _dnsStatus.asStateFlow()

    fun setDnsStatus(status: DnsStatus?) {
        _dnsStatus.value = status
    }

    /**
     * GeoIP databases (ADR-043): copied from the assets to
     * `noBackupFilesDir/geo/` and loaded in the engine's process-wide
     * registry, at the app start and before every VPN start (finding 22).
     */
    val geoDatabases: GeoDatabases =
        GeoDatabases(
            assets = AndroidGeoAssets(application.assets),
            dir = File(application.noBackupFilesDir, "geo"),
            sourceStamp = ::apkStamp,
            engine =
                object : GeoEngine {
                    override suspend fun load(
                        kind: String,
                        path: String,
                    ): String? = engineClient.loadGeoDb(kind, path)

                    override suspend fun loaded(): GeoDbStatus? = withContext(Dispatchers.IO) { geoStatus() }
                },
            scope = appScope,
        )

    /** Flows without geo are completed with LookupGeo when a snapshot is created (finding 22). */
    private val geoLookup: EngineGeoLookup =
        EngineGeoLookup(lookupJson = { engineClient.lookupGeo(it) }, status = { geoStatus() })

    /** Reference recordings and snapshots (card 11); writes under the ingestor's lock. */
    val snapshotRepository: SnapshotRepository =
        SnapshotRepository(
            db = database,
            aggregator = SnapshotAggregator(database, geoLookup, exclusive = { ingestor.exclusive(it) }),
            meta = ::snapshotMeta,
            userId = Process.myUid() / Uids.PER_USER_RANGE,
            // "Create now" after 24 h; a few minutes only in debug builds, to try the flow (P10a).
            minRecordingMs = if (debuggable) DEBUG_MIN_RECORDING_MS else SnapshotRepository.MIN_RECORDING_MS,
            exclusive = { ingestor.exclusive(it) },
            due = recordingDue,
        )

    /** "Delete all data" (finding 42): only with the VPN off, under the ingestor's lock. */
    val dataEraser: DataEraser =
        DataEraser(
            db = database,
            vpnActive = { engineClient.state.value is EngineState.Running || vpnState.state.value.isActive() },
            runWhenIdle = { ingestor.whenIdle(it) },
            afterErase = {
                recordingDue.reset()
                snapshotRepository.refreshDue()
            },
        )
    val notifications: VpnNotifications = VpnNotifications(application)

    init {
        // Before anything asks for the engine: the copy takes a moment only after an install or update.
        geoDatabases.prepareAsync()
        // Sessions left open by a process that died with the VPN on end as `lost`; then
        // the retention runs (on the ingestor's writer), also with the VPN off.
        appScope.launch { ingestor.processStarted() }
        // The recording in progress, if any, for the end-of-period notification.
        appScope.launch(Dispatchers.IO) {
            try {
                snapshotRepository.refreshDue()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No notification this time; the screen still shows the end of the period.
            }
        }
        // A list opened right after the screen turns on shows the last seconds (finding 40).
        screenState.addListener { on -> if (on) ingestor.onScreenOn() }
    }

    /** Size of the database files (main, WAL, shared memory), for `dumpsys`. Blocking: call off the main thread. */
    fun databaseBytes(): Long {
        val main = application.getDatabasePath(HopDatabase.FILE_NAME)
        return listOf(main, File(main.path + "-wal"), File(main.path + "-shm")).sumOf { it.length() }
    }

    /** The Reference screen (`:feature:snapshot`), wired by hand (ADR-049). */
    fun snapshotViewModelFactory(): ViewModelProvider.Factory =
        viewModelFactory {
            initializer {
                SnapshotViewModel(
                    store = RepositorySnapshotStore(snapshotRepository, flush = ingestor::flush),
                    documents = ContentResolverDocumentIo(application.contentResolver),
                    environment =
                        SnapshotEnvironment(
                            debugBuild = debuggable,
                            durationOptions =
                                buildList {
                                    if (debuggable) add(DurationOption(minutes = DEBUG_RECORDING_MINUTES))
                                    for (days in RECORDING_DAYS) add(DurationOption(days = days))
                                },
                            defaultDuration = DurationOption(days = SnapshotRepository.RECOMMENDED_DAYS),
                            freeBytes = { application.filesDir.usableSpace },
                            databaseBytes = ::databaseBytes,
                            usageAccessEnabled = { settings.current().foregroundAppsEnabled },
                            retentionDays = { settings.current().retentionDays },
                            vpnActive = { vpnState.state.value is VpnState.On },
                        ),
                    formatBytes = { Formatter.formatShortFileSize(application, it) },
                )
            }
        }

    /** GeoIP databases loaded in the engine (`Stats().geo`, filled also when stopped). Blocking. */
    private fun geoStatus(): GeoDbStatus? =
        try {
            EngineStats.parseOrNull(GomobileEngineBinding.stats())?.geo
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }

    /**
     * Who made the snapshot: no device identifier, no model, no network
     * (card 11). `producer.geo` (finding 61): the release months of the
     * GeoIP databases loaded now, the ones `LookupGeo` used to complete the
     * flows; absent when none is loaded. The format is frozen: only the
     * existing field is filled.
     */
    private suspend fun snapshotMeta(
        name: String,
        createdTs: Long,
    ): SnapshotMeta =
        SnapshotMeta(
            name = name,
            createdTs = createdTs,
            os = snapshotOs(isGrapheneOs()),
            producer =
                SnapshotProducer(
                    app = appVersionName(),
                    engine = engineVersion().ifEmpty { null },
                    // A GeoIP failure leaves the field absent, never the snapshot.
                    geo = geoDatabases.awaitReady(SNAPSHOT_GEO_WAIT_MS)?.snapshotVersions(),
                ),
            userId = Process.myUid() / Uids.PER_USER_RANGE,
        )

    /** Changes with every install or update of the APK, i.e. whenever the assets may have changed. */
    private fun apkStamp(): String {
        val info = packageInfo()
        val versionCode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        return "${info.lastUpdateTime}:$versionCode"
    }

    /**
     * The build number only on GrapheneOS, where it is the public release
     * (`2026111801`); on other ROMs `INCREMENTAL` can be specific to a device
     * build, so it stays out.
     */
    private fun snapshotOs(grapheneOs: Boolean): SnapshotOs =
        SnapshotOs(
            name = if (grapheneOs) "GrapheneOS" else "Android",
            release = Build.VERSION.RELEASE,
            sdk = Build.VERSION.SDK_INT,
            build = if (grapheneOs) Build.VERSION.INCREMENTAL else null,
            securityPatch = Build.VERSION.SECURITY_PATCH,
        )

    /**
     * No public API names the OS: GrapheneOS is recognised by its system
     * app store (`app.grapheneos.apps`), installed as a system app.
     */
    private fun isGrapheneOs(): Boolean =
        try {
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    application.packageManager.getApplicationInfo(
                        GRAPHENEOS_APPS,
                        PackageManager.ApplicationInfoFlags.of(0),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    application.packageManager.getApplicationInfo(GRAPHENEOS_APPS, 0)
                }
            info.flags and ApplicationInfo.FLAG_SYSTEM != 0
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

    private companion object {
        /** Size of the app icons in the lists. */
        const val APP_ICON_DP = 40
        const val REQUEST_OPEN_SNAPSHOT = 10
        const val DEBUG_MIN_RECORDING_MS = 2L * 60 * 1000
        const val DEBUG_RECORDING_MINUTES = 5

        /** `producer.geo` of a snapshot (finding 61): a copy after an update takes a few seconds. */
        const val SNAPSHOT_GEO_WAIT_MS = 30_000L
        val RECORDING_DAYS = listOf(1, 3, 7, 14)
        const val GRAPHENEOS_APPS = "app.grapheneos.apps"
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

    private fun appVersionName(): String = packageInfo().versionName.orEmpty()

    private fun packageInfo(): PackageInfo {
        val pm = application.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(application.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(application.packageName, 0)
        }
    }
}
