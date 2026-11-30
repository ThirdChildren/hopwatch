// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.core.engine.DnsEvent
import dev.hopwatch.core.engine.EngineError
import dev.hopwatch.core.engine.EngineEvent
import dev.hopwatch.core.engine.EngineEventConsumer
import dev.hopwatch.core.engine.EventsDropped
import dev.hopwatch.core.engine.FlowClose
import dev.hopwatch.core.engine.FlowOpen
import dev.hopwatch.core.engine.FlowUpdate
import java.util.concurrent.atomic.AtomicLong

/**
 * Event consumer until Room arrives (docs/plans/M1.md, P8a replaces it with
 * the ingestor): it only counts the events by type, for `dumpsys`. Counts,
 * never addresses, domains or UIDs. Written by the single consumer coroutine,
 * read from the binder thread of `dump()`.
 */
class EventCounters : EngineEventConsumer {
    private val flowOpen = AtomicLong()
    private val flowUpdate = AtomicLong()
    private val flowClose = AtomicLong()
    private val dns = AtomicLong()
    private val engineErrors = AtomicLong()
    private val droppedByEngine = AtomicLong()
    private val runsEnded = AtomicLong()

    override suspend fun consume(
        runId: Long,
        events: List<EngineEvent>,
    ) {
        events.forEach { count(it) }
    }

    override suspend fun runEnded(runId: Long) {
        runsEnded.incrementAndGet()
    }

    private fun count(event: EngineEvent) {
        when (event) {
            is FlowOpen -> flowOpen.incrementAndGet()
            is FlowUpdate -> flowUpdate.incrementAndGet()
            is FlowClose -> flowClose.incrementAndGet()
            is DnsEvent -> dns.incrementAndGet()
            is EngineError -> engineErrors.incrementAndGet()
            is EventsDropped -> droppedByEngine.addAndGet(event.n)
        }
    }

    fun snapshot(): Snapshot =
        Snapshot(
            flowOpen = flowOpen.get(),
            flowUpdate = flowUpdate.get(),
            flowClose = flowClose.get(),
            dns = dns.get(),
            engineErrors = engineErrors.get(),
            droppedByEngine = droppedByEngine.get(),
            runsEnded = runsEnded.get(),
        )

    data class Snapshot(
        val flowOpen: Long,
        val flowUpdate: Long,
        val flowClose: Long,
        val dns: Long,
        val engineErrors: Long,
        /** Sum of `events_dropped.n`: should stay 0 (ADR-040). */
        val droppedByEngine: Long,
        val runsEnded: Long,
    )
}
