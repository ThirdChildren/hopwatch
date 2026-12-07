// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.core.engine.DnsEvent
import dev.hopwatch.core.engine.DnsUpstreamConfig
import dev.hopwatch.core.engine.DnsUpstreamEvent
import dev.hopwatch.core.engine.DotPresets
import dev.hopwatch.core.engine.EngineEvent
import dev.hopwatch.core.engine.EngineEventConsumer
import dev.hopwatch.core.engine.EventsDropped
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsUpstreamStateTest {
    private val quad9 = DnsUpstreamConfig.Dot(DotPresets.QUAD9)
    private val cloudflare = DnsUpstreamConfig.Dot(DotPresets.CLOUDFLARE)

    private fun event(
        state: String,
        err: String? = null,
    ) = DnsUpstreamEvent(ts = 1, rawState = state, err = err)

    private fun started(
        config: DnsUpstreamConfig = quad9,
        intercept: Boolean = true,
        dotState: String? = "idle",
    ): DnsUpstreamState =
        DnsUpstreamState().apply {
            runStarted(RUN, config, intercept)
            initialState(RUN, dotState)
        }

    @Test
    fun initialStateComesFromStats() {
        // Finding 47: no event at start; idle and ok both mean working, only failing is an error.
        assertEquals(DotHealth.WORKING, started(dotState = "idle").status.value?.health)
        assertEquals(DotHealth.WORKING, started(dotState = "ok").status.value?.health)
        assertEquals(DotHealth.OFF, started(DnsUpstreamConfig.Network, dotState = "off").status.value?.health)
        val failing = started(dotState = "failing").status.value!!
        assertEquals(DotHealth.FAILING, failing.health)
        assertEquals(DnsUpstreamAlert.FAILING, failing.alert)
        // An engine without dotState: nothing is claimed.
        val unknown = started(dotState = null).status.value!!
        assertEquals(DotHealth.UNKNOWN, unknown.health)
        assertNull(unknown.alert)
    }

    @Test
    fun idleAndOkAlternateWithoutAnyAlert() {
        val state = started()
        for (s in listOf("ok", "idle", "ok", "idle")) {
            state.onEvent(RUN, event(s))
            assertEquals(DotHealth.WORKING, state.status.value?.health)
            assertNull(state.status.value?.alert)
        }
    }

    @Test
    fun failingThenRecovery() {
        val state = started()

        state.onEvent(RUN, event("failing", "tls_verify"))
        assertEquals(DnsUpstreamStatus(quad9, true, DotHealth.FAILING, "tls_verify"), state.status.value)
        assertEquals(DnsUpstreamAlert.FAILING, state.status.value?.alert)
        state.onEvent(RUN, event("failing", "timeout"))
        assertEquals("timeout", state.status.value?.error)

        state.onEvent(RUN, event("ok"))
        assertEquals(DnsUpstreamStatus(quad9, true, DotHealth.WORKING, null), state.status.value)
        assertEquals(3L, state.eventCount)
    }

    @Test
    fun fallbackInUseIsANoteNotAnError() {
        val state = started(config = quad9.copy(fallbackToNetwork = true))

        state.onEvent(RUN, event("failing", "refused"))

        assertEquals(DnsUpstreamAlert.FALLBACK_IN_USE, state.status.value?.alert)
    }

    @Test
    fun noAlertWithoutInterceptionOrInClear() {
        val off = started(intercept = false, dotState = "failing").status.value!!
        assertNull(off.alert)
        assertNull(off.dot)
        val network = started(DnsUpstreamConfig.Network, dotState = "failing").status.value!!
        assertNull(network.alert)
    }

    @Test
    fun aNewResolverStartsWorkingUntilTheEngineSaysOtherwise() {
        val state = started()
        state.onEvent(RUN, event("failing", "timeout"))

        // The engine resets the resolver to idle and confirms with its own event.
        state.configApplied(RUN, cloudflare)
        assertEquals(DnsUpstreamStatus(cloudflare, true, DotHealth.WORKING, null), state.status.value)
        state.onEvent(RUN, event("idle"))
        assertEquals(DotHealth.WORKING, state.status.value?.health)

        // The fallback alone does not touch the state.
        state.onEvent(RUN, event("failing", "unreachable"))
        state.configApplied(RUN, cloudflare.copy(fallbackToNetwork = true))
        assertEquals(DnsUpstreamAlert.FALLBACK_IN_USE, state.status.value?.alert)

        // In clear: no DoT, no alert.
        state.configApplied(RUN, DnsUpstreamConfig.Network)
        assertEquals(DnsUpstreamStatus(DnsUpstreamConfig.Network, true, DotHealth.OFF, null), state.status.value)
        assertNull(state.status.value?.alert)
    }

    @Test
    fun eventsWinOverAStatsReadThatMayBeOlder() {
        val state = DnsUpstreamState()
        state.runStarted(RUN, quad9, intercept = true)
        state.onEvent(RUN, event("failing", "timeout"))
        // Stats read before the event, applied after: ignored.
        state.initialState(RUN, "idle")

        assertEquals(DotHealth.FAILING, state.status.value?.health)
    }

    @Test
    fun anotherRunIsIgnored() {
        val state = started()

        state.onEvent(RUN + 1, event("failing", "timeout"))
        state.configApplied(RUN - 1, DnsUpstreamConfig.Network)
        state.runEnded(RUN - 1)
        assertEquals(DnsUpstreamStatus(quad9, true, DotHealth.WORKING), state.status.value)

        state.runEnded(RUN)
        assertNull(state.status.value)
        // A late event of the ended run shows nothing.
        state.onEvent(RUN, event("failing", "timeout"))
        assertNull(state.status.value)
    }

    @Test
    fun clearForgetsTheRun() {
        val state = started()

        state.clear()
        state.onEvent(RUN, event("failing"))

        assertNull(state.status.value)
    }

    @Test
    fun theTapTakesOnlyDnsUpstream() =
        runTest {
            val state = started()
            val received = mutableListOf<List<EngineEvent>>()
            val ended = mutableListOf<Long>()
            val tap =
                DnsUpstreamState.Tap(
                    state,
                    object : EngineEventConsumer {
                        override suspend fun consume(
                            runId: Long,
                            events: List<EngineEvent>,
                        ) {
                            received += events
                        }

                        override suspend fun runEnded(runId: Long) {
                            ended += runId
                        }
                    },
                )
            val dns = DnsEvent(ts = 1, qname = "example.org", qtype = "A", rcode = 0, via = "fake", origin = "resolver")
            val dropped = EventsDropped(ts = 1, n = 2)

            tap.consume(RUN, listOf(dns, dropped))
            tap.consume(RUN, listOf(event("failing", "tls_verify")))
            tap.consume(RUN, listOf(dns, event("ok"), dropped))

            // Unchanged batches pass as they are; dns_upstream never reaches the ingestor.
            assertEquals(listOf(listOf(dns, dropped), listOf(dns, dropped)), received)
            assertEquals(DotHealth.WORKING, state.status.value?.health)
            assertEquals(2L, state.eventCount)

            tap.runEnded(RUN)
            assertEquals(listOf(RUN), ended)
            assertNull(state.status.value)
        }

    private fun answer(
        name: String,
        rcode: Int,
        ts: Long = 1,
        via: String = "fake",
        origin: String = "resolver",
        upstream: String? = "dot",
    ) = DnsEvent(ts = ts, qname = name, qtype = "A", rcode = rcode, via = via, origin = origin, upstream = upstream)

    /** One refusal per name, [stepMs] apart from [start]. */
    private fun refused(
        vararg names: String,
        start: Long = T0,
        stepMs: Long = 5_000,
        rcode: Int = REFUSED,
    ) = names.mapIndexed { i, name -> answer(name, rcode, ts = start + i * stepMs) }

    /** Three names over 10 s: the smallest pattern that is an error. */
    private val threeNamesOverTenSeconds = refused("a.example", "b.example", "c.example")

    @Test
    fun threeNamesOverTenSecondsAreAnError() {
        val state = started()

        state.onDnsAnswers(RUN, threeNamesOverTenSeconds.take(2))
        assertFalse(state.status.value!!.refusing)
        assertNull(state.status.value?.alert)

        state.onDnsAnswers(RUN, threeNamesOverTenSeconds.drop(2))
        assertTrue(state.status.value!!.refusing)
        assertEquals(DnsUpstreamAlert.REFUSING, state.status.value?.alert)
        assertEquals(DnsUpstreamState.RefusalCounts(3, 3, 10_000), state.refusalCounts())
        // The engine still says the resolver works: it answers.
        assertEquals(DotHealth.WORKING, state.status.value?.health)
    }

    @Test
    fun servfailAndNotimpCountLikeRefused() {
        for (rcode in listOf(SERVFAIL, NOTIMP)) {
            val state = started()
            state.onDnsAnswers(RUN, refused("x", "y", "z", rcode = rcode))
            assertEquals("rcode $rcode", DnsUpstreamAlert.REFUSING, state.status.value?.alert)
        }
    }

    @Test
    fun aBurstIsNotEnough() {
        // Many names, but within a few seconds: maybe a hiccup of the resolver.
        val state = started()
        state.onDnsAnswers(RUN, refused("a", "b", "c", "d", "e", "f", stepMs = 1_000))
        assertFalse(state.status.value!!.refusing)
        assertEquals(DnsUpstreamState.RefusalCounts(6, 3, 5_000), state.refusalCounts())

        state.onDnsAnswers(RUN, listOf(answer("g", REFUSED, ts = T0 + 10_000)))
        assertTrue(state.status.value!!.refusing)
    }

    @Test
    fun oneBrokenNameIsNotEnough() {
        // A domain broken by DNSSEC answers SERVFAIL every time, for as long as one asks.
        val state = started()
        state.onDnsAnswers(
            RUN,
            List(20) { answer("dnssec-failed.example", SERVFAIL, ts = T0 + it * 10_000L) },
        )
        state.onDnsAnswers(RUN, refused("Other.example.", "other.example", start = T0 + 300_000))

        assertFalse(state.status.value!!.refusing)
        assertEquals(2, state.refusalCounts().names)
    }

    @Test
    fun noerrorAndNxdomainReset() {
        // NXDOMAIN is also Quad9's answer for a domain it blocks: never a refusal.
        for (rcode in listOf(NOERROR, NXDOMAIN)) {
            val state = started()
            state.onDnsAnswers(RUN, threeNamesOverTenSeconds)
            assertTrue(state.status.value!!.refusing)

            state.onDnsAnswers(RUN, listOf(answer("d.example", rcode, ts = T0 + 11_000)))

            assertFalse(state.status.value!!.refusing)
            assertNull(state.status.value?.alert)
            assertEquals(DnsUpstreamState.RefusalCounts(0, 0, 0), state.refusalCounts())
        }
    }

    @Test
    fun blockedDomainsAreNeverRefusals() {
        val state = started()
        state.onDnsAnswers(RUN, refused("a", "b", "c", "d", "e", rcode = NXDOMAIN))

        assertFalse(state.status.value!!.refusing)
        assertEquals(0, state.refusalCounts().streak)
    }

    @Test
    fun otherAnswersCountNeitherWay() {
        val state = started()
        state.onDnsAnswers(RUN, refused("a.example", "b.example"))
        state.onDnsAnswers(
            RUN,
            listOf(
                // FORMERR of the resolver.
                answer("c.example", 1, ts = T0 + 6_000),
                // The engine's own errors, the fallback, the network, passive answers.
                answer("c.example", SERVFAIL, ts = T0 + 6_000, origin = "engine", upstream = "dot"),
                answer("c.example", NOERROR, ts = T0 + 6_000, upstream = "fallback"),
                answer("c.example", REFUSED, ts = T0 + 6_000, upstream = "fallback"),
                answer("c.example", NOERROR, ts = T0 + 6_000, upstream = "network"),
                answer("c.example", NOERROR, ts = T0 + 6_000, via = "passive", upstream = null),
            ),
        )
        assertEquals(DnsUpstreamState.RefusalCounts(2, 2, 5_000), state.refusalCounts())

        state.onDnsAnswers(RUN, listOf(answer("c.example", REFUSED, ts = T0 + 10_000)))
        assertTrue(state.status.value!!.refusing)
    }

    @Test
    fun refusalsAreOnlyCountedForDot() {
        val network = started(DnsUpstreamConfig.Network, dotState = "off")
        network.onDnsAnswers(RUN, threeNamesOverTenSeconds)
        assertNull(network.status.value?.alert)
        assertEquals(0, network.refusalCounts().streak)

        val off = started(intercept = false)
        off.onDnsAnswers(RUN, threeNamesOverTenSeconds)
        assertNull(off.status.value?.alert)

        val old = started()
        old.onDnsAnswers(RUN + 1, threeNamesOverTenSeconds)
        assertEquals(0, old.refusalCounts().streak)
    }

    @Test
    fun everyChangeOfUpstreamOrNetworkStartsOver() {
        val state = started()
        state.onDnsAnswers(RUN, threeNamesOverTenSeconds)

        // Even the fallback alone (configChanging, then configApplied).
        state.configChanging(RUN)
        assertEquals(0, state.refusalCounts().streak)
        state.configApplied(RUN, quad9.copy(fallbackToNetwork = true))
        assertNull(state.status.value?.alert)

        state.onDnsAnswers(RUN, threeNamesOverTenSeconds)
        state.configApplied(RUN, cloudflare)
        assertNull(state.status.value?.alert)
        assertEquals(0, state.refusalCounts().streak)

        state.onDnsAnswers(RUN, threeNamesOverTenSeconds)
        assertEquals(DnsUpstreamAlert.REFUSING, state.status.value?.alert)
        state.networkChanged()
        assertNull(state.status.value?.alert)
        assertEquals(0, state.refusalCounts().streak)

        state.onDnsAnswers(RUN, threeNamesOverTenSeconds)
        state.configApplied(RUN, DnsUpstreamConfig.Network)
        assertNull(state.status.value?.alert)
        assertEquals(0, state.refusalCounts().streak)
    }

    @Test
    fun aNewRunOrAStopStartsOver() {
        val state = started()
        state.onDnsAnswers(RUN, threeNamesOverTenSeconds.take(2))

        state.runStarted(RUN + 1, quad9, intercept = true)
        state.onDnsAnswers(RUN + 1, threeNamesOverTenSeconds.take(1))
        assertEquals(DnsUpstreamState.RefusalCounts(1, 1, 0), state.refusalCounts())

        state.clear()
        assertEquals(0, state.refusalCounts().streak)
    }

    @Test
    fun failingHidesRefusingUntilTheResolverAnswersAgain() {
        val state = started()
        state.onDnsAnswers(RUN, threeNamesOverTenSeconds)

        state.onEvent(RUN, event("failing", "timeout"))
        assertEquals(DnsUpstreamAlert.FAILING, state.status.value?.alert)
        state.onEvent(RUN, event("ok"))
        assertEquals(DnsUpstreamAlert.REFUSING, state.status.value?.alert)
    }

    @Test
    fun refusingWithTheFallbackOnIsNotFallbackInUse() {
        // The engine uses the fallback only when the resolver does not answer, never for an rcode:
        // nothing leaves in clear, the apps get the refusals.
        val state = started(config = quad9.copy(fallbackToNetwork = true))
        state.onDnsAnswers(RUN, threeNamesOverTenSeconds)
        assertEquals(DnsUpstreamAlert.REFUSING, state.status.value?.alert)
        assertEquals(StatusDns.DOT_REFUSING, StatusDns.of(state.status.value))

        state.onEvent(RUN, event("failing", "refused"))
        assertEquals(DnsUpstreamAlert.FALLBACK_IN_USE, state.status.value?.alert)
    }

    @Test
    fun aFailingOfTheNewResolverBeforeConfigAppliedStays() {
        // Privacy review of P7c: UpdateConfig returns after the engine already sent failing for the new
        // resolver; the engine does not send it again, so configApplied must not overwrite it.
        val state = started()
        state.configChanging(RUN)
        state.onEvent(RUN, event("idle"))
        state.onEvent(RUN, event("failing", "tls_verify"))
        state.configApplied(RUN, cloudflare)

        assertEquals(DnsUpstreamStatus(cloudflare, true, DotHealth.FAILING, "tls_verify"), state.status.value)
        assertEquals(DnsUpstreamAlert.FAILING, state.status.value?.alert)
    }

    @Test
    fun withoutAnEventSinceTheChangeANewResolverStartsWorking() {
        val state = started()
        state.onEvent(RUN, event("failing", "timeout"))

        // An event before configChanging is the old resolver's.
        state.configChanging(RUN)
        state.configApplied(RUN, cloudflare)
        assertEquals(DotHealth.WORKING, state.status.value?.health)

        // A refused update closes the change: a later configApplied (another one) starts clean.
        state.configChanging(RUN)
        state.onEvent(RUN, event("failing", "timeout"))
        state.configRejected(RUN)
        state.configApplied(RUN, quad9)
        assertEquals(DotHealth.WORKING, state.status.value?.health)

        // Network is off whatever the engine said for the old resolver.
        state.configChanging(RUN)
        state.onEvent(RUN, event("failing", "timeout"))
        state.configApplied(RUN, DnsUpstreamConfig.Network)
        assertEquals(DotHealth.OFF, state.status.value?.health)
        assertNull(state.status.value?.alert)
    }

    @Test
    fun theTapReadsTheAnswersAndPassesThemOn() =
        runTest {
            val state = started()
            val received = mutableListOf<EngineEvent>()
            val tap =
                DnsUpstreamState.Tap(
                    state,
                    object : EngineEventConsumer {
                        override suspend fun consume(
                            runId: Long,
                            events: List<EngineEvent>,
                        ) {
                            received += events
                        }

                        override suspend fun runEnded(runId: Long) = Unit
                    },
                )

            tap.consume(RUN, threeNamesOverTenSeconds)

            assertEquals(threeNamesOverTenSeconds, received)
            assertEquals(DnsUpstreamAlert.REFUSING, state.status.value?.alert)
        }

    @Test
    fun notificationVariantChangesOnlyWithTheAlert() {
        val working = DnsUpstreamStatus(quad9, true, DotHealth.WORKING)
        assertEquals(StatusDns.NORMAL, StatusDns.of(null))
        assertEquals(StatusDns.NORMAL, StatusDns.of(working))
        assertEquals(StatusDns.NORMAL, StatusDns.of(working.copy(health = DotHealth.UNKNOWN)))
        assertEquals(StatusDns.DOT_FAILING, StatusDns.of(working.copy(health = DotHealth.FAILING)))
        assertEquals(
            StatusDns.FALLBACK_IN_USE,
            StatusDns.of(working.copy(config = quad9.copy(fallbackToNetwork = true), health = DotHealth.FAILING)),
        )
        assertEquals(StatusDns.DOT_REFUSING, StatusDns.of(working.copy(refusing = true)))
        assertEquals(StatusDns.NORMAL, StatusDns.of(working.copy(intercept = false, refusing = true)))
    }

    private companion object {
        const val RUN = 7L
        const val NOERROR = 0
        const val SERVFAIL = 2
        const val NXDOMAIN = 3
        const val NOTIMP = 4
        const val REFUSED = 5
        const val T0 = 1_765_000_000_000L
    }
}
