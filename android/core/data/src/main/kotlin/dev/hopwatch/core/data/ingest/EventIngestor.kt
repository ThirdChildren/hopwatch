// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import dev.hopwatch.core.data.apps.AppResolver
import dev.hopwatch.core.data.apps.ResolvedApp
import dev.hopwatch.core.data.context.ForegroundApps
import dev.hopwatch.core.data.context.ScreenTimeline
import dev.hopwatch.core.data.db.AnswersJson
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.AppVersionEntity
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.ech.EchFronts
import dev.hopwatch.core.data.retention.Retention
import dev.hopwatch.core.data.session.SessionTracker
import dev.hopwatch.core.engine.DnsEvent
import dev.hopwatch.core.engine.DnsUpstreamEvent
import dev.hopwatch.core.engine.EngineError
import dev.hopwatch.core.engine.EngineEvent
import dev.hopwatch.core.engine.EngineEventConsumer
import dev.hopwatch.core.engine.EventsDropped
import dev.hopwatch.core.engine.FlowClose
import dev.hopwatch.core.engine.FlowGeo
import dev.hopwatch.core.engine.FlowOpen
import dev.hopwatch.core.engine.FlowUpdate
import dev.hopwatch.core.model.DnsUidSource
import dev.hopwatch.core.model.Flow
import dev.hopwatch.core.model.FlowId
import dev.hopwatch.core.model.SessionEndReason
import dev.hopwatch.core.model.Uids
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Writes the engine events to Room (docs/plans/M1.md §P8a, ADR-044): the
 * [EngineEventConsumer] of `EngineClient`.
 *
 * - One writer: every operation runs on [writer] (one thread at a time) under
 *   one lock, so the buffer, the sessions and the DNS correlation never race.
 * - The events of a flow are merged in memory (one row per new flow, one
 *   update per known flow and flush) and written in one transaction per
 *   flush ([FlushPolicy]: 1 s after the first buffered event with the screen
 *   on, 10 s with the screen off, at once at 500 events, and at the end of a
 *   session). Nothing is armed while the buffer is empty.
 * - When the buffer is full, [consume] writes before returning: a slow
 *   database slows the engine down through `EngineClient`'s channel
 *   (ADR-040) instead of growing the memory.
 * - Sessions: [SessionTracker]. At `runEnded` the flows still open are
 *   closed with `lost` (ADR-068).
 * - DNS queries without an app UID are attributed to the first flow towards
 *   one of their answers within 30 s ([DnsCorrelator], ADR-039 point 6);
 *   passive answers with a known UID keep it ([ownsQuery], ADR-086). `err`
 *   and the `flowId` of passive answers follow ADR-086 ([DnsOutcome]).
 * - A failed transaction is counted and its events are dropped: retrying a
 *   failing write forever would stall the VPN.
 * - Context (P8b, ADR-045): `screenOn` is the state at the flow's `startTs`
 *   from [screen]'s history (no binder call per flow, finding 40); with the
 *   screen turned on while a 10 s wait is armed, the buffer is written at
 *   once ([onScreenOn]). At the flush, [apps] gives `appVersionCode` and the
 *   rows of `apps`/`app_versions` (only when new or changed in this process),
 *   [foreground] gives `appForeground` (null without usage access).
 * - ECH public names of the `dns` events go to `ech_public_names` in the
 *   same transaction (ADR-075).
 * - [retention] runs at the process start ([processStarted]), at every
 *   session start, at a change of the days and at a flush once 24 h have
 *   passed, block by block under the lock (no timer, no WorkManager).
 */
class EventIngestor(
    private val store: IngestStore,
    private val scope: CoroutineScope,
    engineVersion: () -> String,
    appVersionName: () -> String,
    private val screen: ScreenTimeline,
    private val clock: () -> Long = System::currentTimeMillis,
    private val writer: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val policy: FlushPolicy = FlushPolicy(),
    private val apps: AppResolver? = null,
    private val foreground: ForegroundApps? = null,
    private val retention: Retention? = null,
    /**
     * Called on the writer after every flush that wrote, with its time
     * (the end of a reference recording is noticed here, without a timer).
     * Must be quick and must not touch the database.
     */
    private val afterFlush: (Long) -> Unit = {},
) : EngineEventConsumer {
    private val lock = Mutex()
    private val sessions = SessionTracker(store, engineVersion, appVersionName)
    private val correlator = DnsCorrelator()

    // Buffer, guarded by lock.
    private val flows = LinkedHashMap<Long, PendingFlow>()
    private val dnsQueries = ArrayList<PendingDns>()
    private val lateCorrelations = ArrayList<DnsCorrelator.Query>()

    // ECH public name -> [first, last] ts seen in this flush.
    private val echNames = LinkedHashMap<String, LongArray>()
    private var pendingEvents = 0
    private var flushJob: Job? = null

    // Guarded by lock: the apps as last written in this process (new or changed ones are written again).
    private val writtenApps = HashMap<Int, ResolvedApp>()

    // Guarded by lock: the armed timer waits the screen-off delay, a SCREEN_ON writes at once (finding 40).
    private var armedForScreenOff = false
    private val retentionRunning = AtomicBoolean(false)

    // A request that arrived during a run (e.g. fewer days): one more run at its end.
    private val retentionRerun = AtomicBoolean(false)

    private val flowOpen = AtomicLong()
    private val flowUpdate = AtomicLong()
    private val flowClose = AtomicLong()
    private val dns = AtomicLong()
    private val engineErrors = AtomicLong()
    private val droppedByEngine = AtomicLong()
    private val runsEnded = AtomicLong()
    private val staleEvents = AtomicLong()
    private val flushes = AtomicLong()
    private val flowsInserted = AtomicLong()
    private val orphanChanges = AtomicLong()
    private val duplicateFlows = AtomicLong()
    private val dnsCorrelated = AtomicLong()
    private val writeErrors = AtomicLong()
    private val eventsLostOnError = AtomicLong()
    private val lostFlows = AtomicLong()
    private val sessionsRecovered = AtomicLong()
    private val pending = AtomicLong()
    private val appsWritten = AtomicLong()
    private val echNamesWritten = AtomicLong()
    private val screenOnFlushes = AtomicLong()
    private val lateEndReasons = AtomicLong()
    private val echNamesDropped = AtomicLong()

    /** Closes the sessions a previous process left open (`lost`). Also done before the first write. */
    suspend fun recover() {
        locked { }
    }

    /**
     * The process started: recovery, then a retention run, so data older
     * than the retention goes even if the VPN stays off for months.
     */
    suspend fun processStarted() {
        recover()
        startRetention(rerunIfBusy = false)
    }

    /**
     * The VPN started [runId]: its session begins now, even if no event ever
     * comes. Package changes made while the VPN was off are picked up, and
     * the retention runs (ADR-044 point 4).
     */
    suspend fun runStarted(runId: Long) {
        apps?.invalidate()
        locked { guarded { sessions.sessionFor(runId, clock()) } }
        startRetention(rerunIfBusy = false)
    }

    /**
     * Why [runId] ends (`revoke`); callable from any thread. Before
     * `EngineClient.stop()` the session ends with it; after the end (the
     * service learns of a revoke only after the fatal `engine_error` it
     * caused) the closed session is corrected if the reason ranks higher
     * (finding 37). Without a note the session ends with `stop`, or `fatal`
     * after a fatal `engine_error`.
     */
    fun noteEndReason(
        runId: Long,
        reason: SessionEndReason,
    ) {
        sessions.noteEndReason(runId, reason)
        scope.launch(writer) {
            locked {
                if (guarded { sessions.applyLateReason(runId) } == true) lateEndReasons.incrementAndGet()
            }
        }
    }

    /**
     * The screen turned on (any thread). If the buffer waits for the screen-off
     * delay, it is written now: a list opened right away shows the flows of
     * the last seconds (finding 40). Checked only under the lock: a check
     * here could run between the writer's read of the screen and the arming
     * of the 10 s timer, and miss it.
     */
    fun onScreenOn() {
        scope.launch(writer) {
            lock.withLock {
                if (flushJob != null && armedForScreenOff) {
                    screenOnFlushes.incrementAndGet()
                    flushLocked()
                }
            }
        }
    }

    /**
     * The retention days changed (any thread): a run starts now, or, if one
     * is going on with the old days, once more at its end.
     */
    fun requestRetention() = startRetention(rerunIfBusy = true)

    /**
     * Starts a retention run (process start, session start, flush after
     * 24 h) unless one is going on. [rerunIfBusy]: a request that needs the
     * days read again repeats the run at the end of the current one.
     */
    private fun startRetention(rerunIfBusy: Boolean) {
        val retention = retention ?: return
        if (!retentionRunning.compareAndSet(false, true)) {
            if (rerunIfBusy) retentionRerun.set(true)
            return
        }
        scope.launch(writer) {
            try {
                retention.run(clock()) { step -> lock.withLock { step() } }
            } finally {
                retentionRunning.set(false)
                if (retentionRerun.getAndSet(false)) startRetention(rerunIfBusy = false)
            }
        }
    }

    override suspend fun consume(
        runId: Long,
        events: List<EngineEvent>,
    ) {
        locked {
            val startTs = minOf(clock(), events.minOf { it.ts })
            val sessionId = guarded { sessions.sessionFor(runId, startTs) }
            if (sessionId == null) {
                staleEvents.addAndGet(events.size.toLong())
                return@locked
            }
            for (event in events) add(runId, sessionId, event)
            pending.set(pendingEvents.toLong())
            if (pendingEvents >= policy.maxPendingEvents) flushLocked() else armTimer()
        }
    }

    override suspend fun runEnded(runId: Long) {
        locked {
            flushLocked()
            val ended = guarded { sessions.end(runId, clock()) }
            correlator.clear()
            runsEnded.incrementAndGet()
            ended?.let { lostFlows.addAndGet(it.lostFlows.toLong()) }
        }
    }

    /** Writes the buffer now (tests, and before reading the database for diagnostics). */
    suspend fun flush() {
        locked { flushLocked() }
    }

    /**
     * Runs [block] on the writer under the lock, after writing the buffer:
     * other writes of the database (snapshot rows, GeoIP completion) stay
     * serialized with the ingestion, as the single writer of ADR-044.
     */
    suspend fun <T> exclusive(block: suspend () -> T): T {
        var result: Result<T>? = null
        locked {
            flushLocked()
            result =
                try {
                    Result.success(block())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
        }
        return checkNotNull(result).getOrThrow()
    }

    /**
     * Runs [block] under the lock only if no run is live, i.e. the VPN is
     * off and every session is closed ("Delete all data", finding 42):
     * nothing can write between the check and [block]. Afterwards the
     * process forgets what it wrote (apps), so a new run writes them again,
     * the DNS correlation and the foreground history kept in memory.
     * Returns false, without running [block], while a run is live.
     */
    suspend fun whenIdle(block: suspend () -> Unit): Boolean =
        exclusive {
            if (sessions.hasLiveRuns()) {
                false
            } else {
                try {
                    block()
                } finally {
                    writtenApps.clear()
                    correlator.clear()
                    foreground?.forget()
                }
                true
            }
        }

    /** Callable from any thread. */
    fun stats(): IngestStats =
        IngestStats(
            flowOpen = flowOpen.get(),
            flowUpdate = flowUpdate.get(),
            flowClose = flowClose.get(),
            dns = dns.get(),
            engineErrors = engineErrors.get(),
            droppedByEngine = droppedByEngine.get(),
            runsEnded = runsEnded.get(),
            staleEvents = staleEvents.get(),
            flushes = flushes.get(),
            flowsInserted = flowsInserted.get(),
            orphanChanges = orphanChanges.get(),
            duplicateFlows = duplicateFlows.get(),
            dnsCorrelated = dnsCorrelated.get(),
            writeErrors = writeErrors.get(),
            eventsLostOnError = eventsLostOnError.get(),
            lostFlows = lostFlows.get(),
            sessionsRecovered = sessionsRecovered.get(),
            pendingEvents = pending.get(),
            appsWritten = appsWritten.get(),
            echNamesWritten = echNamesWritten.get(),
            screenOnFlushes = screenOnFlushes.get(),
            echNamesDropped = echNamesDropped.get(),
            lateEndReasons = lateEndReasons.get(),
        )

    private suspend fun locked(block: suspend () -> Unit) {
        withContext(writer) {
            lock.withLock {
                guarded { sessions.recoverIfNeeded() }?.let {
                    sessionsRecovered.addAndGet(it.sessions.toLong())
                    lostFlows.addAndGet(it.flows.toLong())
                }
                block()
            }
        }
    }

    /** A database error is counted, never thrown at the engine pipeline. */
    private suspend fun <T> guarded(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            writeErrors.incrementAndGet()
            null
        }

    private fun add(
        runId: Long,
        sessionId: Long,
        event: EngineEvent,
    ) {
        when (event) {
            is FlowOpen -> {
                flowOpen.incrementAndGet()
                addOpen(sessionId, event)
            }

            is FlowUpdate -> {
                flowUpdate.incrementAndGet()
                pendingFlow(sessionId, event.id).apply(event)
                pendingEvents++
            }

            is FlowClose -> {
                flowClose.incrementAndGet()
                pendingFlow(sessionId, event.id).apply(event)
                pendingEvents++
            }

            is DnsEvent -> {
                dns.incrementAndGet()
                addDns(sessionId, event)
            }

            is EventsDropped -> {
                droppedByEngine.addAndGet(event.n)
            }

            is DnsUpstreamEvent -> {
                // State of the DoT resolver: shown by the app (DnsUpstreamState), not stored.
                Unit
            }

            is EngineError -> {
                engineErrors.incrementAndGet()
                if (event.fatal) sessions.noteEndReason(runId, SessionEndReason.FATAL)
            }
        }
    }

    private fun addOpen(
        sessionId: Long,
        open: FlowOpen,
    ) {
        val flow = pendingFlow(sessionId, open.id)
        if (flow.entity != null) {
            duplicateFlows.incrementAndGet()
            return
        }
        flow.entity =
            FlowEntity(
                id = flow.id,
                sessionId = sessionId,
                uid = open.uid,
                proto = open.proto,
                srcPort = open.src.port,
                dstIp = open.dst.ip,
                dstPort = open.dst.port,
                domain = open.domain,
                domainSrc = open.rawDomainSrc,
                dnsName = open.dnsName,
                alpn = open.alpn,
                ech = open.ech ?: false,
                sniOuter = open.sniOuter,
                cc = open.geo?.cc,
                asn = open.geo?.asn,
                asOrg = open.geo?.org,
                startTs = open.ts,
                // From memory, at the flow start (finding 40); app version and foreground at the flush.
                screenOn = screen.isOnAt(open.ts),
                upstream = Flow.UPSTREAM_DIRECT,
            )
        pendingEvents++
        correlator.onFlow(open.dst.ip, open.ts, open.uid)?.let { query ->
            dnsCorrelated.incrementAndGet()
            // Not written yet: the pending row takes the UID at the flush.
            if (query.rowId != 0L) lateCorrelations += query
        }
    }

    private fun addDns(
        sessionId: Long,
        event: DnsEvent,
    ) {
        val owner = ownsQuery(event)
        val entity =
            DnsQueryEntity(
                sessionId = sessionId,
                ts = event.ts,
                qname = event.qname,
                qtype = event.qtype,
                rcode = event.rcode,
                answers = AnswersJson.encode(event.answers),
                ttl = event.ttl ?: 0,
                uid = if (owner) event.uid else null,
                uidSrc = if (owner) DnsUidSource.OWNER.wire else DnsUidSource.NONE.wire,
                via = event.via,
                upstream = event.upstream,
                origin = event.origin,
                latencyMs = event.latencyMs,
                // ADR-086: the app's UDP/53 flow of a passive answer, as `flows.id`.
                flowId = if (event.via == VIA_PASSIVE) event.flowId?.let { FlowId.of(sessionId, it) } else null,
                err = DnsOutcome.of(event),
            )
        val query =
            if (owner) {
                null
            } else {
                DnsCorrelator.Query(event.ts).also { correlator.register(it, event.answers) }
            }
        dnsQueries += PendingDns(entity, query)
        // The same rule as the names given back to the engine (EchFronts), and a cap per answer.
        var kept = 0
        for (name in event.ech) {
            if (kept == MAX_ECH_NAMES_PER_EVENT || !EchFronts.isPlainName(name)) {
                echNamesDropped.incrementAndGet()
                continue
            }
            kept++
            val seen = echNames.getOrPut(name) { longArrayOf(event.ts, event.ts) }
            seen[0] = minOf(seen[0], event.ts)
            seen[1] = maxOf(seen[1], event.ts)
        }
        pendingEvents++
    }

    private fun pendingFlow(
        sessionId: Long,
        engineId: Long,
    ): PendingFlow {
        val id = FlowId.of(sessionId, engineId)
        return flows.getOrPut(id) { PendingFlow(id) }
    }

    private fun armTimer() {
        if (flushJob != null || pendingEvents == 0) return
        val on = screen.isOn
        val delayMs = policy.delayMs(on)
        armedForScreenOff = !on
        flushJob =
            scope.launch(writer) {
                delay(delayMs)
                lock.withLock {
                    // Cleared first, so flushLocked does not cancel the running job.
                    flushJob = null
                    flushLocked()
                }
            }
    }

    private suspend fun flushLocked() {
        flushJob?.cancel()
        flushJob = null
        armedForScreenOff = false
        if (flows.isEmpty() && dnsQueries.isEmpty() && lateCorrelations.isEmpty()) return
        val now = clock()
        val opened = ArrayList<FlowEntity>()
        val changes = ArrayList<FlowChanges>()
        for (flow in flows.values) {
            val entity = flow.entity
            if (entity != null) opened += flow.merged(entity) else changes += flow.changes()
        }
        val context = FlushContext(opened, now)
        val newFlows = opened.map(context::complete)
        val echSeen = echNames.map { (name, ts) -> EchNameSeen(name, ts[0], ts[1]) }
        val queries = dnsQueries.toList()
        val dnsRows =
            queries.map { p ->
                val uid = p.query?.uid
                if (uid == null) p.entity else p.entity.copy(uid = uid, uidSrc = DnsUidSource.CORRELATED.wire)
            }
        val correlations = lateCorrelations.mapNotNull { q -> q.uid?.let { DnsCorrelation(q.rowId, it) } }
        val events = pendingEvents
        flows.clear()
        dnsQueries.clear()
        lateCorrelations.clear()
        echNames.clear()
        pendingEvents = 0
        pending.set(0)

        val result =
            guarded {
                store.write(
                    IngestBatch(
                        newFlows = newFlows,
                        flowChanges = changes,
                        dnsQueries = dnsRows,
                        dnsCorrelations = correlations,
                        apps = context.apps,
                        appVersions = context.versions,
                        echNames = echSeen,
                    ),
                )
            }
        if (retention?.isDue(now) == true) startRetention(rerunIfBusy = false)
        if (result == null) {
            eventsLostOnError.addAndGet(events.toLong())
            return
        }
        writtenApps.putAll(context.resolved)
        appsWritten.addAndGet(context.apps.size.toLong())
        echNamesWritten.addAndGet(echSeen.size.toLong())
        flushes.incrementAndGet()
        try {
            afterFlush(now)
        } catch (_: Exception) {
            // A notification problem never stops the ingestion.
        }
        flowsInserted.addAndGet((newFlows.size - result.duplicateFlows).toLong())
        duplicateFlows.addAndGet(result.duplicateFlows.toLong())
        orphanChanges.addAndGet(result.orphanChanges.toLong())
        result.dnsIds.forEachIndexed { i, id -> queries[i].query?.rowId = id }
    }

    /**
     * App, version and foreground of the flows opened in one flush (on the
     * writer: `PackageManager` and `UsageStatsManager` may block). Apps are
     * written only when new or changed in this process.
     */
    private inner class FlushContext(
        opened: List<FlowEntity>,
        now: Long,
    ) {
        val apps = ArrayList<AppEntity>()
        val versions = ArrayList<AppVersionEntity>()
        val resolved = HashMap<Int, ResolvedApp>()

        // Every UID of this flush resolved once (a degraded lookup is not cached by the resolver).
        private val byUid = HashMap<Int, ResolvedApp>()
        private val foregroundOn = foreground?.isAvailable(now) == true

        // Queried only for a flow started with the screen on (ADR-045).
        private val timeline =
            if (foregroundOn && opened.any { it.screenOn && it.uid >= 0 }) foreground?.timeline(now) else null

        init {
            val resolver = this@EventIngestor.apps
            if (resolver != null) {
                // First flow of each UID in this flush: its firstSeen.
                val firstStart = HashMap<Int, Long>()
                for (flow in opened) {
                    if (flow.uid < 0) continue
                    firstStart[flow.uid] = minOf(firstStart[flow.uid] ?: Long.MAX_VALUE, flow.startTs)
                }
                for ((uid, startTs) in firstStart) {
                    val app = resolver.resolve(uid)
                    byUid[uid] = app
                    if (writtenApps[uid] == app) continue
                    // A degraded lookup (binder error) is written only as a new row and tried again next flush.
                    if (!app.degraded) resolved[uid] = app
                    apps += app.toEntity(firstSeen = startTs)
                    versions += app.versionEntities(firstSeen = startTs)
                }
            }
        }

        fun complete(flow: FlowEntity): FlowEntity {
            val resolver = this@EventIngestor.apps
            val app =
                if (flow.uid < 0 ||
                    resolver == null
                ) {
                    null
                } else {
                    byUid.getOrPut(flow.uid) { resolver.resolve(flow.uid) }
                }
            return flow.copy(appVersionCode = app?.versionCode, appForeground = foregroundOf(flow, app))
        }

        /** Null without usage access; false with the screen off; null when the timeline does not know. */
        private fun foregroundOf(
            flow: FlowEntity,
            app: ResolvedApp?,
        ): Boolean? {
            if (!foregroundOn) return null
            if (!flow.screenOn) return false
            if (app == null || app.packages.isEmpty()) return null
            val packages = timeline?.at(flow.startTs) ?: return null
            return app.packages.any { it in packages }
        }
    }

    companion object {
        /** ECH public names kept per `dns` event (an HTTPS answer has one or two). */
        const val MAX_ECH_NAMES_PER_EVENT: Int = 16

        private const val VIA_PASSIVE = "passive"

        /**
         * The event names the app of the query (`uidSrc = owner`), so no
         * correlation is needed: with `via: passive` any known UID, which is
         * the UID of the app's own UDP/53 flow, also a system one (ADR-086,
         * finding 56); with `via: fake` only an app UID, since the queries
         * of `netd` carry its UID or the resolver's (ADR-039 point 6).
         */
        internal fun ownsQuery(event: DnsEvent): Boolean =
            if (event.via == VIA_PASSIVE) event.uid >= 0 else Uids.isApp(event.uid)
    }

    private class PendingDns(
        val entity: DnsQueryEntity,
        /** Null when the query already has its owner UID. */
        val query: DnsCorrelator.Query?,
    )

    /** The events of one flow since the last flush; [entity] is set when its `flow_open` is among them. */
    private class PendingFlow(
        val id: Long,
    ) {
        var entity: FlowEntity? = null
        private var up = 0L
        private var down = 0L
        private var domain: String? = null
        private var domainSrc: String? = null
        private var dnsName: String? = null
        private var alpn: String? = null
        private var ech: Boolean? = null
        private var sniOuter: String? = null
        private var echFront: String? = null
        private var cc: String? = null
        private var asn: Long? = null
        private var asOrg: String? = null
        private var endTs: Long? = null
        private var closeReason: String? = null
        private var dialError: String? = null

        fun apply(update: FlowUpdate) {
            counters(update.up, update.down)
            update.domain?.let { domain = it }
            update.rawDomainSrc?.let { domainSrc = it }
            update.dnsName?.let { dnsName = it }
            update.alpn?.let { alpn = it }
            update.ech?.let { ech = it }
            update.sniOuter?.let { sniOuter = it }
            update.echFront?.let { echFront = it }
            geo(update.geo)
        }

        fun apply(close: FlowClose) {
            counters(close.up, close.down)
            if (endTs == null) {
                endTs = close.ts
                closeReason = close.rawReason
                dialError = close.err
            }
        }

        private fun counters(
            up: Long,
            down: Long,
        ) {
            // Absolute counters: the largest value is the latest.
            this.up = maxOf(this.up, up)
            this.down = maxOf(this.down, down)
        }

        private fun geo(geo: FlowGeo?) {
            geo ?: return
            geo.cc?.let { cc = it }
            geo.asn?.let { asn = it }
            geo.org?.let { asOrg = it }
        }

        fun merged(open: FlowEntity): FlowEntity =
            open.copy(
                bytesUp = maxOf(open.bytesUp, up),
                bytesDown = maxOf(open.bytesDown, down),
                domain = domain ?: open.domain,
                domainSrc = domainSrc ?: open.domainSrc,
                dnsName = dnsName ?: open.dnsName,
                alpn = alpn ?: open.alpn,
                ech = ech ?: open.ech,
                sniOuter = sniOuter ?: open.sniOuter,
                echFront = echFront ?: open.echFront,
                cc = cc ?: open.cc,
                asn = asn ?: open.asn,
                asOrg = asOrg ?: open.asOrg,
                endTs = endTs,
                closeReason = closeReason,
                dialError = dialError,
            )

        fun changes(): FlowChanges =
            FlowChanges(
                id = id,
                bytesUp = up,
                bytesDown = down,
                domain = domain,
                domainSrc = domainSrc,
                dnsName = dnsName,
                alpn = alpn,
                ech = ech,
                sniOuter = sniOuter,
                echFront = echFront,
                cc = cc,
                asn = asn,
                asOrg = asOrg,
                endTs = endTs,
                closeReason = closeReason,
                dialError = dialError,
            )
    }
}
