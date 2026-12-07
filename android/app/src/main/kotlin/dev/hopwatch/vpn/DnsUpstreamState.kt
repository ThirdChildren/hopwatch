// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.core.engine.DnsEvent
import dev.hopwatch.core.engine.DnsUpstreamConfig
import dev.hopwatch.core.engine.DnsUpstreamEvent
import dev.hopwatch.core.engine.DotState
import dev.hopwatch.core.engine.EngineEvent
import dev.hopwatch.core.engine.EngineEventConsumer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/** The DoT resolver as the UI shows it (finding 47). */
enum class DotHealth {
    /** Not DoT (`network`, or the fake DNS is off). */
    OFF,

    /** `idle` or `ok`: they alternate at every pause of more than 30 s, both mean "working". */
    WORKING,

    /** The last query or handshake failed on every address: the only error state. */
    FAILING,

    /** No state from the engine yet (no `Stats().dotState`): nothing is shown. */
    UNKNOWN,
    ;

    companion object {
        fun of(state: DotState): DotHealth =
            when (state) {
                DotState.OFF -> OFF
                DotState.IDLE, DotState.OK -> WORKING
                DotState.FAILING -> FAILING
                DotState.UNKNOWN -> UNKNOWN
            }
    }
}

/** What the Home says about the DNS upstream beyond the normal text. */
enum class DnsUpstreamAlert {
    /** DoT fails and there is no fallback: the apps do not resolve names (error card, ADR-051 point 4). */
    FAILING,

    /** DoT fails and the fallback is on: the names are leaving in clear. */
    FALLBACK_IN_USE,

    /**
     * DoT works but the resolver refuses the queries (SERVFAIL, NOTIMP or
     * REFUSED, [RefusalTracker]): the apps do not resolve names, and the
     * fallback does not help (the engine uses it only for a resolver that
     * does not answer, never for an rcode).
     */
    REFUSING,
}

/**
 * Consecutive SERVFAIL (2), NOTIMP (4) or REFUSED (5) answers of the DoT
 * resolver to the fake DNS (`via: fake`, `origin: resolver`, `upstream:
 * dot`; never `origin: engine` nor `upstream: fallback`). The engine counts
 * them as answers (`dotState` stays `ok`), so a resolver that refuses this
 * network looks healthy while no app resolves a name (seen with Quad9 on
 * the development network, 2026-12-06).
 *
 * [refusing] once the refusals in a row cover at least [MIN_NAMES]
 * distinct names **and** at least [MIN_SPAN_MS] between the first and the
 * last one (engine timestamps): one name broken by DNSSEC (SERVFAIL), or a
 * burst of a few seconds, is not enough. A NOERROR or NXDOMAIN of the
 * resolver resets (NXDOMAIN is also what Quad9's filter answers for a
 * blocked domain: never a refusal); FORMERR and other rcodes count neither
 * way. No name is kept: at most [MIN_NAMES] hashes, cleared at every reset.
 */
class RefusalTracker {
    var streak: Int = 0
        private set
    private var firstTs = 0L
    private var lastTs = 0L
    private val names = LinkedHashSet<Int>(MIN_NAMES)

    val distinctNames: Int get() = names.size

    /** Milliseconds between the first and the last refusal of the streak. */
    val spanMs: Long get() = if (streak == 0) 0L else lastTs - firstTs

    val refusing: Boolean get() = names.size >= MIN_NAMES && spanMs >= MIN_SPAN_MS

    /** True if [event] changed [refusing]. */
    fun onAnswer(event: DnsEvent): Boolean {
        if (event.via != VIA_FAKE || event.origin != ORIGIN_RESOLVER || event.upstream != UPSTREAM_DOT) return false
        val before = refusing
        when (event.rcode) {
            RCODE_SERVFAIL, RCODE_NOTIMP, RCODE_REFUSED -> {
                if (streak == 0) {
                    firstTs = event.ts
                    lastTs = event.ts
                }
                streak++
                lastTs = maxOf(lastTs, event.ts)
                if (names.size < MIN_NAMES) {
                    names +=
                        event.qname
                            .lowercase()
                            .trimEnd('.')
                            .hashCode()
                }
            }

            RCODE_NOERROR, RCODE_NXDOMAIN -> {
                reset()
            }

            else -> {
                Unit
            }
        }
        return refusing != before
    }

    fun reset() {
        streak = 0
        firstTs = 0L
        lastTs = 0L
        names.clear()
    }

    companion object {
        const val MIN_NAMES = 3
        const val MIN_SPAN_MS = 10_000L
        private const val RCODE_NOERROR = 0
        private const val RCODE_SERVFAIL = 2
        private const val RCODE_NXDOMAIN = 3
        private const val RCODE_NOTIMP = 4
        private const val RCODE_REFUSED = 5
        private const val VIA_FAKE = "fake"
        private const val ORIGIN_RESOLVER = "resolver"
        private const val UPSTREAM_DOT = "dot"
    }
}

/**
 * The DNS upstream of the running VPN: what the engine was told
 * ([config]: the start config, then every `UpdateConfig` it accepted),
 * whether the fake DNS is on in this session ([intercept]), and the state of
 * the DoT resolver from `Stats().dotState` at start and `dns_upstream` after
 * (finding 47). [error] is the class of the failure, without name or address.
 */
data class DnsUpstreamStatus(
    val config: DnsUpstreamConfig,
    val intercept: Boolean,
    val health: DotHealth,
    val error: String? = null,
    /** The resolver answers but refuses everything ([RefusalTracker]). */
    val refusing: Boolean = false,
) {
    /** The DoT resolver in use, or null in clear or without interception. */
    val dot: DnsUpstreamConfig.Dot? get() = (config as? DnsUpstreamConfig.Dot)?.takeIf { intercept }

    val alert: DnsUpstreamAlert?
        get() {
            val dot = dot ?: return null
            // No answer at all is the stronger error: it hides a refusing resolver until it answers again.
            return when {
                health == DotHealth.FAILING && dot.fallbackToNetwork -> DnsUpstreamAlert.FALLBACK_IN_USE
                health == DotHealth.FAILING -> DnsUpstreamAlert.FAILING
                refusing -> DnsUpstreamAlert.REFUSING
                else -> null
            }
        }

    /** A state from the engine (`dotState` or `dns_upstream`). */
    fun withEngineState(
        state: DotState,
        err: String?,
    ): DnsUpstreamStatus {
        val health = DotHealth.of(state)
        return copy(health = health, error = err?.takeIf { health == DotHealth.FAILING })
    }

    /**
     * The engine accepted a new upstream. A new resolver or mode starts
     * from the state the engine gives it (`idle` for a new DoT resolver,
     * `off` for `network`); its `dns_upstream` follows and confirms it. A
     * change of the fallback alone keeps the state.
     */
    fun withConfig(next: DnsUpstreamConfig): DnsUpstreamStatus {
        val sameResolver =
            next is DnsUpstreamConfig.Dot && config is DnsUpstreamConfig.Dot && next.server == config.server
        return when {
            sameResolver -> {
                copy(config = next)
            }

            next is DnsUpstreamConfig.Dot -> {
                copy(config = next, health = DotHealth.WORKING, error = null, refusing = false)
            }

            else -> {
                copy(config = next, health = DotHealth.OFF, error = null, refusing = false)
            }
        }
    }
}

/**
 * Process-wide holder of [DnsUpstreamStatus] (in [dev.hopwatch.AppGraph]),
 * null while the VPN is off. Written by [HopVpnService] (start, settings
 * changes) and by the event consumer ([Tap]) on its IO coroutine, under a
 * lock; every write belongs to one engine run, so a late event of an old
 * run never changes the new one.
 */
class DnsUpstreamState {
    private val _status = MutableStateFlow<DnsUpstreamStatus?>(null)
    val status: StateFlow<DnsUpstreamStatus?> = _status.asStateFlow()
    private val lock = Any()

    // Guarded by lock.
    private var runId = 0L
    private var eventSeen = false

    // A change of upstream is under way (from configChanging to configApplied or configRejected),
    // and whether a dns_upstream arrived since its start: that one is the new resolver's state.
    private var changing = false
    private var eventSinceChange = false
    private val refusals = RefusalTracker()
    private val events = AtomicLong()

    /** `dns_upstream` events received, for `dumpsys`. */
    val eventCount: Long get() = events.get()

    /** For `dumpsys`: refusals in a row, distinct names among them (at most 3) and their span. */
    fun refusalCounts(): RefusalCounts =
        synchronized(lock) { RefusalCounts(refusals.streak, refusals.distinctNames, refusals.spanMs) }

    data class RefusalCounts(
        val streak: Int,
        val names: Int,
        val spanMs: Long,
    )

    /**
     * Right after `Start` returned, before `Stats()` is read: events of
     * [runId] count from now on. The health stays [DotHealth.UNKNOWN] until
     * [initialState] or the first event.
     */
    fun runStarted(
        runId: Long,
        config: DnsUpstreamConfig,
        intercept: Boolean,
    ) = synchronized(lock) {
        this.runId = runId
        eventSeen = false
        changing = false
        eventSinceChange = false
        refusals.reset()
        _status.value = DnsUpstreamStatus(config = config, intercept = intercept, health = DotHealth.UNKNOWN)
    }

    /**
     * `Stats().dotState` read after [runStarted] (finding 47: the engine sends
     * no event at start). Ignored once an event of the run has arrived: from
     * the first one on, the events are every change, so the last one is the
     * current state; a state read before it could be older.
     */
    fun initialState(
        runId: Long,
        dotState: String?,
    ) = synchronized(lock) {
        if (runId != this.runId || eventSeen) return@synchronized
        _status.value = _status.value?.withEngineState(DotState.fromWire(dotState), err = null)
    }

    /**
     * Called **before** `UpdateConfig` with a new upstream: a `dns_upstream`
     * that arrives from now on describes the new resolver, even if it comes
     * before [configApplied] (the engine sends it as soon as it switches, and
     * does not send it again for the same state). The refusals start over.
     */
    fun configChanging(runId: Long) =
        synchronized(lock) {
            if (runId != this.runId) return@synchronized
            changing = true
            eventSinceChange = false
            refusals.reset()
        }

    /** The engine refused the update: it keeps the previous upstream. */
    fun configRejected(runId: Long) =
        synchronized(lock) {
            if (runId != this.runId) return@synchronized
            changing = false
            eventSinceChange = false
        }

    /**
     * The engine accepted [config]. Without an event since [configChanging],
     * a new resolver starts as working (`idle`) and network as off; with
     * one, that event's state stays (finding of the privacy review of P7c:
     * a `failing` of the new resolver must not be overwritten). The refusals
     * always start over, also for a change of the fallback alone.
     */
    fun configApplied(
        runId: Long,
        config: DnsUpstreamConfig,
    ) = synchronized(lock) {
        if (runId != this.runId) return@synchronized
        val current = _status.value ?: return@synchronized
        val next = current.withConfig(config)
        val keepEvent = changing && eventSinceChange && config is DnsUpstreamConfig.Dot
        changing = false
        eventSinceChange = false
        refusals.reset()
        _status.value =
            if (keepEvent) {
                next.copy(health = current.health, error = current.error, refusing = false)
            } else {
                next.copy(refusing = false)
            }
    }

    /**
     * The fake DNS answers of a batch (they also go on to the ingestor):
     * only the DoT resolver's SERVFAIL/REFUSED and NOERROR/NXDOMAIN count.
     */
    fun onDnsAnswers(
        runId: Long,
        answers: List<DnsEvent>,
    ) = synchronized(lock) {
        if (runId != this.runId) return@synchronized
        val current = _status.value ?: return@synchronized
        if (current.dot == null) return@synchronized
        var changed = false
        for (answer in answers) changed = refusals.onAnswer(answer) || changed
        if (changed || current.refusing != refusals.refusing) {
            _status.value = current.copy(refusing = refusals.refusing)
        }
    }

    /** The underlying network changed: another path, maybe another verdict of the resolver. */
    fun networkChanged() =
        synchronized(lock) {
            refusals.reset()
            _status.value?.let { if (it.refusing) _status.value = it.copy(refusing = false) }
        }

    fun onEvent(
        runId: Long,
        event: DnsUpstreamEvent,
    ) = synchronized(lock) {
        events.incrementAndGet()
        if (runId != this.runId) return@synchronized
        eventSeen = true
        if (changing) eventSinceChange = true
        _status.value = _status.value?.withEngineState(event.state, event.err)
    }

    /** The engine of [runId] stopped: nothing to show. */
    fun runEnded(runId: Long) =
        synchronized(lock) {
            if (runId != this.runId) return@synchronized
            _status.value = null
        }

    /** The VPN is stopping (or never got an engine): nothing to show. */
    fun clear() =
        synchronized(lock) {
            runId = 0L
            changing = false
            eventSinceChange = false
            refusals.reset()
            _status.value = null
        }

    /**
     * Sits in front of the ingestor: takes the `dns_upstream` events and
     * passes everything else on unchanged (the ingestor does not store
     * them); the `dns` events are also read for [RefusalTracker].
     */
    class Tap(
        private val state: DnsUpstreamState,
        private val next: EngineEventConsumer,
    ) : EngineEventConsumer {
        override suspend fun consume(
            runId: Long,
            events: List<EngineEvent>,
        ) {
            val answers = events.filterIsInstance<DnsEvent>()
            if (answers.isNotEmpty()) state.onDnsAnswers(runId, answers)
            if (events.none { it is DnsUpstreamEvent }) return next.consume(runId, events)
            val rest = ArrayList<EngineEvent>(events.size)
            for (event in events) {
                if (event is DnsUpstreamEvent) state.onEvent(runId, event) else rest += event
            }
            if (rest.isNotEmpty()) next.consume(runId, rest)
        }

        override suspend fun runEnded(runId: Long) {
            state.runEnded(runId)
            next.runEnded(runId)
        }
    }
}
