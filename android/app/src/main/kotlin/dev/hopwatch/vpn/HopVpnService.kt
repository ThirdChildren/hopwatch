// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.util.Log
import dev.hopwatch.AppGraph
import dev.hopwatch.HopWatchApplication
import dev.hopwatch.MainActivity
import dev.hopwatch.R
import dev.hopwatch.core.data.apps.PackageEvents
import dev.hopwatch.core.data.context.ScreenMonitor
import dev.hopwatch.core.data.context.isUsageAccessGranted
import dev.hopwatch.core.data.settings.SettingsValues
import dev.hopwatch.core.engine.DnsUpstreamConfig
import dev.hopwatch.core.engine.EngineClient
import dev.hopwatch.core.engine.EngineConfig
import dev.hopwatch.core.engine.EngineConfigUpdate
import dev.hopwatch.core.engine.EngineState
import dev.hopwatch.core.engine.EngineStats
import dev.hopwatch.core.engine.StartResult
import dev.hopwatch.core.model.SessionEndReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileDescriptor
import java.io.PrintWriter

/**
 * The VPN (docs/plans/M0.md, P6; docs/plans/M1.md, P7a): a TUN with default
 * routes for IPv4 and IPv6 handed to the Go engine, which forwards every
 * TCP/UDP flow through protected sockets and reports the flows as events
 * (api.2, consumed by [dev.hopwatch.core.engine.EngineClient]).
 *
 * Lifecycle (main thread):
 * - start: [ACTION_START] from the app, or `android.net.VpnService` from the
 *   system (always-on VPN). Consent is checked first (`prepare() == null`),
 *   then the service enters the foreground (`systemExempted`, ADR-011), then
 *   the engine starts on [Dispatchers.IO] with the detached TUN fd.
 * - stop: [ACTION_STOP], [onRevoke], a fatal engine error or [onDestroy].
 *   `EngineClient.stop()` → `stopForeground` → `stopSelf`. The engine owns
 *   and closes the fd: the service never does.
 * - context (docs/plans/M1.md, P8b): while a session runs the service keeps
 *   the screen receiver ([ScreenMonitor], ADR-045) and the package receiver
 *   ([PackageEvents], cache of the app names and versions) registered.
 * - DNS (docs/plans/M1.md, P7b; ADR-039): with "Intercept DNS" the TUN
 *   announces the fake DNS ([TunConfig.m1]) and the engine relays the
 *   queries to the DNS servers of the underlying network, read before
 *   `establish()` and kept up to date by [NetworkMonitor] (`UpdateConfig`
 *   before `OnNetworkChanged`, finding 34). The Private DNS state goes to
 *   the Home ([PrivateDnsState]).
 * - GeoIP (finding 22): the start waits a few seconds for both databases.
 * - DNS upstream (docs/plans/M1.md, P7c; ADR-051): the start config always
 *   says how the queries leave (DoT to the chosen resolver by default,
 *   finding 47); a new choice in Settings goes to the running engine with
 *   `UpdateConfig`, without restarting the VPN. The resolver's state
 *   ([DnsUpstreamState]) starts from `Stats().dotState`, then follows
 *   `dns_upstream`; the status notification changes text only when it
 *   changes ([StatusDns]).
 */
class HopVpnService : VpnService() {
    private lateinit var graph: AppGraph
    private lateinit var controller: VpnController
    private lateinit var networkMonitor: NetworkMonitor
    private lateinit var screenMonitor: ScreenMonitor
    private lateinit var packageEvents: PackageEvents
    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    // The TUN of the session being started; read by establishTun on Dispatchers.IO.
    @Volatile
    private var tunConfig: TunConfig? = null

    private val networkAccess =
        NetworkAccess(permissionGranted = {
            checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED
        })

    // Main thread only.
    private var session: Job? = null
    private var stopping = false

    // Main thread only: the engine run of this service, once started.
    private var runId: Long? = null

    // Main thread only: the text of the status notification (it changes with the DNS upstream).
    private var statusDns = StatusDns.NORMAL

    // Main thread only: the StrictNotApplied notice was shown in this session (finding 69).
    private var privateDnsNoticeShown = false

    override fun onCreate() {
        super.onCreate()
        graph = (application as HopWatchApplication).graph
        val connectivity = getSystemService(ConnectivityManager::class.java)
        controller = VpnController(this, connectivity)
        networkMonitor =
            NetworkMonitor(
                connectivity,
                EngineUnderlyingTarget(graph.engineClient, graph.dnsUpstream),
                ::onPrivateDns,
            )
        screenMonitor = ScreenMonitor(this, graph.screenState)
        val resolver = graph.appResolver
        packageEvents = PackageEvents(this) { resolver.invalidate() }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // The Stop shown by a stale Home or notification (ADR-038): with
                // always-on the system does not restart a stopped VPN, it only
                // says "Disconnected from always-on VPN". It is turned off in
                // Settings: the Home explains it and links there.
                refreshFlags()
                if (isAlwaysOn()) markStopIgnored() else stopVpn(VpnState.Off)
            }

            ACTION_REFRESH -> {
                if (session == null) stopSelf(startId) else refreshFlags()
            }

            // ACTION_START from the app, SERVICE_INTERFACE from always-on VPN.
            else -> {
                startVpn(fromApp = intent?.getBooleanExtra(EXTRA_FROM_APP, false) == true)
            }
        }
        // After a crash only the always-on VPN restarts the service (docs/plans/M0.md §5).
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        // Another VPN app took over, or the user disconnected from Settings.
        // Not calling super: it would stopSelf() before the engine is stopped.
        noteEndReason(SessionEndReason.REVOKE)
        stopVpn(VpnState.Off)
    }

    override fun onDestroy() {
        stopContextMonitors()
        if (!stopping) {
            stopping = true
            networkMonitor.stop()
            graph.setDnsStatus(null)
            graph.dnsUpstream.clear()
            graph.notifications.cancelDnsNotices()
            graph.vpnState.set(VpnState.Stopping)
            val client = graph.engineClient
            val state = graph.vpnState
            val controller = controller
            graph.appScope.launch {
                client.stop()
                controller.detach()
                state.set(VpnState.Off)
            }
        }
        serviceJob.cancel()
        super.onDestroy()
    }

    /**
     * `adb shell dumpsys activity service dev.hopwatch/.vpn.HopVpnService`:
     * VPN state, engine counters (A11 in docs/plans/M0.md; the api.2 fields
     * of docs/ENGINE_API.md, `Stats()`), the event pipeline, the ingestor and
     * the database (`db:`, docs/plans/M1.md §5: counts and percentages for
     * B2, B3, B6, B8). Counters only, never addresses, domains or app
     * names: it also works on release builds, where `run-as` does not.
     * dumpsys needs the DUMP permission (adb shell), and runs on a binder thread.
     */
    override fun dump(
        fd: FileDescriptor?,
        writer: PrintWriter,
        args: Array<out String>?,
    ) {
        writer.println("state: ${graph.vpnState.state.value}")
        writer.println("engine: ${graph.engineClient.state.value}")
        writer.println("debuggable: ${graph.debuggable}")
        val stats = runBlocking { withTimeoutOrNull(DUMP_TIMEOUT_MS) { graph.engineClient.stats() } }
        writer.println("stats: $stats")
        writer.println("pipeline: ${graph.engineClient.pipelineStats()}")
        writer.println("ingest: ${graph.ingestor.stats()}")
        writer.println(
            "context: screenOn=${graph.screenState.isOn} screenChanges=${graph.screenState.changeCount} " +
                "foregroundApps=${foregroundAppsStatus()} foregroundQueries=${graph.foregroundQueries} " +
                "appLookups=${graph.appResolver.lookups}",
        )
        writer.println("geo: ${graph.geoDatabases.status.value}")
        writer.println("dns: ${graph.dnsStatus.value?.let(::dumpDns) ?: "off"}")
        writer.println("dot: ${dumpDot(graph.dnsUpstream.status.value, stats)}")
        with(graph.retention) {
            writer.println("retention: runs=$runs errors=$errors lastRunTs=$lastRunTs last=$lastResult")
        }
        val db =
            runBlocking {
                withTimeoutOrNull(DUMP_TIMEOUT_MS) {
                    try {
                        graph.flowRepository.diagnostics(System.currentTimeMillis(), graph.databaseBytes())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "db diagnostics failed: ${e.javaClass.simpleName}")
                        null
                    }
                }
            }
        writer.println("db: ${db ?: "unavailable"}")
    }

    private fun startVpn(fromApp: Boolean) {
        if (session != null || stopping) return
        if (prepare(this) != null) {
            finishWithoutEngine(VpnState.Error(VpnError.CONSENT_MISSING), fromApp)
            return
        }
        // GrapheneOS "Network" permission: without it the engine's own sockets
        // fail and the whole profile would be left without network (ADR-037).
        if (networkAccess.isDenied()) {
            finishWithoutEngine(VpnState.Error(VpnError.NETWORK_PERMISSION_DENIED), fromApp)
            return
        }
        graph.notifications.cancelError()
        graph.notifications.cancelDnsNotices()
        privateDnsNoticeShown = false
        statusDns = StatusDns.NORMAL
        graph.vpnState.set(VpnState.Starting)
        enterForeground(showStopAction = !isAlwaysOn())
        // Before the engine: the first flow_open already reads the screen state from memory.
        screenMonitor.start()
        packageEvents.start()
        session = scope.launch { runSession() }
    }

    private suspend fun runSession() {
        val start = prepareStart()
        val tun = TunConfig.m1(session = getString(R.string.app_name), interceptDns = start.interceptDns)
        tunConfig = tun
        val config =
            EngineConfig.forBuild(
                debuggable = graph.debuggable,
                mtu = tun.mtu,
                echFronts = start.echFronts,
                // Finding 47: always explicit, DoT to the chosen resolver unless the user chose the network.
                dns = start.dns,
                // ADR-039: fakeDns if and only if the TUN announces it; the servers of the network in use.
                fakeDns = tun.fakeDns,
                dnsServers = start.underlying?.dnsServers.orEmpty(),
            )
        val result = graph.engineClient.start(config, controller, ::establishTun)
        val runId =
            when (result) {
                is StartResult.Started -> {
                    result.runId
                }

                is StartResult.Incompatible -> {
                    return stopVpn(VpnState.Error(VpnError.ENGINE_INCOMPATIBLE))
                }

                StartResult.Unavailable -> {
                    return stopVpn(VpnState.Error(VpnError.ENGINE_UNAVAILABLE))
                }

                StartResult.Failed -> {
                    return stopVpn(VpnState.Error(VpnError.ENGINE_START_FAILED))
                }

                StartResult.TunUnavailable -> {
                    val reason = if (prepare(this) != null) VpnError.CONSENT_MISSING else VpnError.TUN_FAILED
                    return stopVpn(VpnState.Error(reason))
                }
            }
        this.runId = runId
        // The session row exists even if no flow ever comes (VPN coverage of the snapshot).
        val ingestor = graph.ingestor
        graph.appScope.launch { ingestor.runStarted(runId) }
        // Before Stats is read: no dns_upstream of this run is lost (DnsUpstreamState.initialState).
        graph.dnsUpstream.runStarted(runId, start.dns, start.interceptDns)
        graph.dnsUpstream.initialState(runId, graph.engineClient.stats()?.dotState)
        val alwaysOn = isAlwaysOn()
        graph.vpnState.set(VpnState.On(alwaysOn = alwaysOn, lockdown = isLockdownEnabled()))
        graph.notifications.showStatus(showStopAction = !alwaysOn, dns = statusDns)
        graph.setDnsStatus(
            DnsStatus(
                intercept = start.interceptDns,
                privateDns = PrivateDnsState.Unknown,
                settingsUnreadable = start.settingsUnreadable,
                customDotInvalid = start.customDotInvalid,
            ),
        )
        // Once per session (the value does not change while it runs): the user chose DoT and gets clear text.
        if (start.customDotInvalid) graph.notifications.showCustomDotInvalid()
        networkMonitor.start(scope, initial = start.underlying)
        // Children of the session: cancelled with it by stopVpn.
        with(CoroutineScope(currentCoroutineContext())) {
            launch { followDnsSettings(runId, applied = start.dns) }
            launch { followDnsStatus() }
        }

        val failure =
            graph.engineClient.state
                .filterIsInstance<EngineState.Failed>()
                .first { it.runId == runId }
        Log.w(TAG, "engine stopped by a fatal error: ${failure.code}")
        if (prepare(this) != null) {
            // The TUN died because the VPN was taken away, not because of a bug. The
            // session may already be closed as `fatal`: the ingestor corrects it (finding 37).
            noteEndReason(SessionEndReason.REVOKE)
            stopVpn(VpnState.Off)
        } else {
            graph.notifications.showEngineFailure(failure.code)
            stopVpn(VpnState.Error(VpnError.ENGINE_FAILED, failure.code))
        }
    }

    /**
     * A new DNS upstream chosen in Settings goes to the running engine at
     * once (ADR-051: no VPN restart). A value the engine refuses (it should
     * not: [dev.hopwatch.core.engine.DotServer.parse] is stricter) leaves the
     * engine, and what the Home shows, on the previous one.
     */
    private suspend fun followDnsSettings(
        runId: Long,
        applied: DnsUpstreamConfig,
    ) {
        var current = applied
        try {
            graph.settings.values
                .map { it.dnsUpstream() }
                .distinctUntilChanged()
                .collect { next ->
                    if (next == null || next == current) return@collect
                    // Before UpdateConfig: a dns_upstream of the new resolver may come before it returns.
                    graph.dnsUpstream.configChanging(runId)
                    if (graph.engineClient.updateConfig(EngineConfigUpdate.of(next))) {
                        current = next
                        graph.dnsUpstream.configApplied(runId, next)
                    } else {
                        graph.dnsUpstream.configRejected(runId)
                        Log.w(TAG, "engine refused the DNS upstream")
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "settings unreadable: ${e.javaClass.simpleName}")
        }
    }

    /** The status notification follows the DoT resolver, only when its variant changes (no periodic update). */
    private suspend fun followDnsStatus() {
        graph.dnsUpstream.status
            .map(StatusDns::of)
            .distinctUntilChanged()
            .collect { dns ->
                if (dns == statusDns) return@collect
                statusDns = dns
                val on = graph.vpnState.state.value as? VpnState.On ?: return@collect
                graph.notifications.showStatus(showStopAction = !on.alwaysOn, dns = dns)
            }
    }

    /**
     * Private DNS of the VPN and of the underlying network, on the main
     * thread. `StrictNotApplied` replaces the user's explicit choice in
     * Android with HopWatch's upstream: a notice once per session (finding
     * 69), not only in the Home.
     */
    private fun onPrivateDns(privateDns: PrivateDnsState) {
        val status = graph.dnsStatus.value ?: return
        graph.setDnsStatus(status.copy(privateDns = privateDns))
        if (privateDns is PrivateDnsState.StrictNotApplied && status.intercept && !privateDnsNoticeShown) {
            privateDnsNoticeShown = true
            graph.notifications.showPrivateDnsNotApplied(
                dot =
                    graph.dnsUpstream.status.value
                        ?.dot != null,
            )
        }
    }

    /**
     * What the start needs, read concurrently off the main thread:
     * - "Intercept DNS" (ADR-039 point 9) and the DNS upstream (ADR-051);
     *   both off, and the upstream `network` (unused without the fake DNS),
     *   if the settings cannot be read;
     * - the ECH public names of the previous runs (ADR-075; empty after a
     *   short timeout or an error);
     * - the underlying network and its DNS servers, before `establish()`,
     *   while the default network is still the underlying one;
     * - both GeoIP databases (finding 22): waited for at most
     *   [GEO_WAIT_MS], also when always-on starts the VPN at boot, so that
     *   the first flows get country and ASN together.
     */
    private suspend fun prepareStart(): StartInputs =
        coroutineScope {
            val geo = async { graph.geoDatabases.awaitReady(GEO_WAIT_MS) }
            val echFronts = async { graph.echFronts.load() }
            val underlying = async(Dispatchers.IO) { networkMonitor.current() }
            val settings = async { readSettings() }
            val values = settings.await()
            // A saved custom resolver that no longer validates (damaged file): no upstream, no interception.
            val dns = values?.dnsUpstream()
            val intercept = values?.interceptDns == true
            val inputs =
                StartInputs(
                    interceptDns = intercept && dns != null,
                    settingsUnreadable = values == null,
                    customDotInvalid = intercept && dns == null,
                    dns = dns ?: DnsUpstreamConfig.Network,
                    echFronts = echFronts.await(),
                    underlying = underlying.await(),
                )
            if (geo.await() == null) Log.i(TAG, "GeoIP databases not ready before the start")
            inputs
        }

    /**
     * The settings, or null if they cannot be read: the session then runs
     * without interception, as in M0, and the Home says so (privacy review
     * of P7b, L7).
     */
    private suspend fun readSettings(): SettingsValues? =
        try {
            graph.settings.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "settings unreadable: ${e.javaClass.simpleName}")
            null
        }

    private class StartInputs(
        val interceptDns: Boolean,
        val settingsUnreadable: Boolean,
        val customDotInvalid: Boolean,
        val dns: DnsUpstreamConfig,
        val echFronts: List<String>,
        val underlying: Underlying?,
    )

    /** `UpdateConfig` and `OnNetworkChanged` of the running engine (finding 34: in this order, [applyTo]). */
    private class EngineUnderlyingTarget(
        private val client: EngineClient,
        private val dnsUpstream: DnsUpstreamState,
    ) : UnderlyingTarget {
        override suspend fun setDnsServers(servers: List<String>): Boolean =
            client.updateConfig(EngineConfigUpdate(dnsServers = servers)).also { accepted ->
                if (!accepted) Log.w(TAG, "engine refused the DNS servers of the network")
            }

        override suspend fun onNetworkChanged() {
            // Another path to the resolver: its refusals start over (RefusalTracker).
            dnsUpstream.networkChanged()
            client.onNetworkChanged()
        }
    }

    /** Before `EngineClient.stop()`: the ingestor ends the session with this reason (default `stop`). */
    private fun noteEndReason(reason: SessionEndReason) {
        runId?.let { graph.ingestor.noteEndReason(it, reason) }
    }

    /** Runs on Dispatchers.IO, inside EngineClient.start. Returns a detached fd, owned by the engine. */
    private fun establishTun(): Int? =
        try {
            val tun = tunConfig ?: return null
            val builder = Builder()
            tun.applyTo(BuilderAdapter(builder))
            builder.setConfigureIntent(configureIntent())
            builder.establish()?.detachFd()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "establish failed", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "establish failed", e)
            null
        } catch (e: SecurityException) {
            Log.w(TAG, "establish failed", e)
            null
        }

    private fun stopVpn(final: VpnState) {
        if (stopping) return
        stopping = true
        networkMonitor.stop()
        graph.setDnsStatus(null)
        graph.dnsUpstream.clear()
        graph.notifications.cancelDnsNotices()
        stopContextMonitors()
        session?.cancel()
        graph.vpnState.set(VpnState.Stopping)
        val client = graph.engineClient
        graph.appScope.launch {
            client.stop()
            withContext(Dispatchers.Main) {
                controller.detach()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                graph.vpnState.set(final)
            }
        }
    }

    private fun stopContextMonitors() {
        screenMonitor.stop()
        packageEvents.stop()
    }

    /** Interception and Private DNS state, without the resolver's name. */
    private fun dumpDns(status: DnsStatus): String {
        val privateDns =
            when (status.privateDns) {
                PrivateDnsState.OffOrOpportunistic -> "off_or_opportunistic"
                is PrivateDnsState.Strict -> "strict"
                is PrivateDnsState.StrictNotApplied -> "strict_not_applied"
                PrivateDnsState.Unknown -> "unknown"
            }
        return "intercept=${status.intercept} settingsUnreadable=${status.settingsUnreadable} " +
            "customDotInvalid=${status.customDotInvalid} privateDns=$privateDns"
    }

    /**
     * The DoT resolver for `dumpsys`: mode, fallback, health and error
     * class, and the engine's `dot*` counters. Never its name or addresses.
     */
    private fun dumpDot(
        status: DnsUpstreamStatus?,
        stats: EngineStats?,
    ): String {
        val counters =
            stats?.let {
                "dotState=${it.dotState} dotQueries=${it.dotQueries} dotFailures=${it.dotFailures} " +
                    "dotHandshakes=${it.dotHandshakes} dnsFallbacks=${it.dnsFallbacks}"
            } ?: "stats=unavailable"
        val app =
            status?.let {
                val mode =
                    if (it.dot != null) {
                        "dot"
                    } else if (it.intercept) {
                        "network"
                    } else {
                        "off"
                    }
                val fallback = it.dot?.fallbackToNetwork == true
                val refusals = graph.dnsUpstream.refusalCounts()
                "mode=$mode fallback=$fallback health=${it.health} err=${it.error} alert=${it.alert} " +
                    "refusing=${it.refusing} refusalStreak=${refusals.streak} refusalNames=${refusals.names} " +
                    "refusalSpanMs=${refusals.spanMs}"
            } ?: "off"
        return "$app events=${graph.dnsUpstream.eventCount} $counters"
    }

    /** `enabled`/`granted` of `appForeground` (ADR-045), for `dumpsys`; a binder call, on the dump thread. */
    private fun foregroundAppsStatus(): String {
        val enabled =
            try {
                graph.settings.current().foregroundAppsEnabled
            } catch (e: RuntimeException) {
                Log.w(TAG, "settings unreadable: ${e.javaClass.simpleName}")
                false
            }
        return "enabled=$enabled,granted=${isUsageAccessGranted(this)}"
    }

    /**
     * Re-reads always-on and lockdown (ADR-038): turning them on in Settings
     * does not restart a VPN that is already running. Updates the Home and
     * the notification's Stop action when they changed.
     */
    private fun refreshFlags() {
        val updated =
            graph.vpnState.state.value
                .refreshedFlags(isAlwaysOn(), isLockdownEnabled()) ?: return
        graph.vpnState.set(updated)
        graph.notifications.showStatus(showStopAction = !updated.alwaysOn, dns = statusDns)
    }

    /** Always-on is set, so the Stop was not followed (ADR-038): the Home says why. */
    private fun markStopIgnored() {
        graph.vpnState.state.value
            .withStopIgnored()
            ?.let(graph.vpnState::set)
    }

    private fun finishWithoutEngine(
        state: VpnState.Error,
        fromApp: Boolean,
    ) {
        // No engine to stop: onDestroy must not overwrite the error with Off (P8, finding 3).
        stopping = true
        graph.vpnState.set(state)
        graph.notifications.showStartFailure(state.reason, fromApp)
        stopSelf()
    }

    /**
     * ADR-011: `startService` + `startForeground` after consent, inside a
     * try/catch. If the system refuses, the VPN keeps running as a service
     * bound by the system, without our notification.
     */
    private fun enterForeground(showStopAction: Boolean) {
        val notification = graph.notifications.status(showStopAction, statusDns)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    VpnNotifications.ID_STATUS,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
                )
            } else {
                startForeground(VpnNotifications.ID_STATUS, notification)
            }
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) and
            // ForegroundServiceTypeNotAllowedException (API 34+).
            Log.w(TAG, "startForeground refused", e)
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground refused", e)
        }
    }

    private fun configureIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private class BuilderAdapter(
        private val builder: Builder,
    ) : TunBuilder {
        override fun setSession(session: String) {
            builder.setSession(session)
        }

        override fun setMtu(mtu: Int) {
            builder.setMtu(mtu)
        }

        override fun addAddress(prefix: IpPrefix) {
            builder.addAddress(prefix.address, prefix.prefixLength)
        }

        override fun addRoute(prefix: IpPrefix) {
            builder.addRoute(prefix.address, prefix.prefixLength)
        }

        override fun addDnsServer(address: String) {
            builder.addDnsServer(address)
        }

        override fun setMetered(metered: Boolean) {
            builder.setMetered(metered)
        }
    }

    companion object {
        const val ACTION_START = "dev.hopwatch.action.START_VPN"
        const val ACTION_STOP = "dev.hopwatch.action.STOP_VPN"

        /** Sent by the app when the Home comes back while the VPN is on: re-read always-on and lockdown. */
        const val ACTION_REFRESH = "dev.hopwatch.action.REFRESH_VPN"

        /** Set by the app's start button; absent when the system starts the service (always-on VPN). */
        const val EXTRA_FROM_APP = "fromApp"
        private const val TAG = "HopVpnService"
        private const val DUMP_TIMEOUT_MS = 2_000L

        /** Finding 22: how long a start waits for the GeoIP databases (copied once after an install). */
        private const val GEO_WAIT_MS = 5_000L
    }
}
