// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineEventsTest {
    private fun decode(json: String) = EngineEvents.decode(json.encodeToByteArray())

    private inline fun <reified T : EngineEvent> decodeOne(json: String): T = decode("[$json]").single() as T

    private fun assertDropped(vararg elements: String) {
        elements.forEach { element ->
            assertEquals(element, emptyList<EngineEvent>(), decode("[$element]"))
        }
    }

    @Test
    fun decodesFatalEngineError() {
        val events =
            decode("""[{"t":"engine_error","ts":1764150200000,"code":"tun_read","fatal":true,"msg":"read failed"}]""")

        val error = events.single() as EngineError
        assertEquals(1_764_150_200_000L, error.ts)
        assertEquals(EngineErrorCode.TUN_READ, error.code)
        assertTrue(error.fatal)
        assertEquals("read failed", error.msg)
    }

    @Test
    fun mapsEveryKnownErrorCode() {
        val codes = listOf("tun_read", "tun_write", "panic", "protect", "stack", "something_new")
        val payload =
            codes.joinToString(prefix = "[", postfix = "]") { """{"t":"engine_error","ts":1,"code":"$it"}""" }

        val decoded = decode(payload).map { (it as EngineError).code }

        assertEquals(
            listOf(
                EngineErrorCode.TUN_READ,
                EngineErrorCode.TUN_WRITE,
                EngineErrorCode.PANIC,
                EngineErrorCode.PROTECT,
                EngineErrorCode.STACK,
                EngineErrorCode.UNKNOWN,
            ),
            decoded,
        )
    }

    @Test
    fun missingFatalMeansNonFatal() {
        val error = decodeOne<EngineError>("""{"t":"engine_error","ts":1,"code":"panic"}""")

        assertEquals(false, error.fatal)
        assertEquals("", error.msg)
    }

    @Test
    fun decodesFlowOpenAsTheEngineWritesIt() {
        // Field order and presence of engine/internal/flow/event.go.
        val open =
            decodeOne<FlowOpen>(
                """{"t":"flow_open","id":1842,"ts":1764150000123,"proto":6,"src":"10.111.222.1:48211",""" +
                    """"dst":"203.0.113.53:443","uid":10234,"domain":"example.org","domainSrc":"dns",""" +
                    """"geo":{"cc":"US","asn":64500,"org":"Example Org","acc":"country"}}""",
            )

        assertEquals(1842L, open.id)
        assertEquals(1_764_150_000_123L, open.ts)
        assertEquals(6, open.proto)
        assertEquals(FlowEndpoint("10.111.222.1", 48211), open.src)
        assertEquals(FlowEndpoint("203.0.113.53", 443), open.dst)
        assertEquals(10234, open.uid)
        assertEquals("example.org", open.domain)
        assertEquals(DomainSource.DNS, open.domainSrc)
        assertEquals(FlowGeo(cc = "US", asn = 64500, org = "Example Org", acc = "country"), open.geo)
        assertNull(open.alpn)
        assertNull(open.ech)
    }

    @Test
    fun flowOpenWithIpv6AndNoName() {
        val open =
            decodeOne<FlowOpen>(
                """{"t":"flow_open","id":4294967295,"ts":1,"proto":17,"src":"[fd00:6877::1]:40122",""" +
                    """"dst":"[fe80::1%wlan0]:53","uid":-1,"domainSrc":"none"}""",
            )

        assertEquals(4_294_967_295L, open.id)
        assertEquals(FlowEndpoint("fd00:6877::1", 40122), open.src)
        assertEquals(FlowEndpoint("fe80::1%wlan0", 53), open.dst)
        assertEquals(-1, open.uid)
        assertNull(open.domain)
        assertEquals(DomainSource.NONE, open.domainSrc)
        assertNull(open.geo)
    }

    @Test
    fun unknownDomainSourceIsKept() {
        val open =
            decodeOne<FlowOpen>(
                """{"t":"flow_open","id":1,"ts":1,"proto":17,"src":"10.111.222.1:1","dst":"192.0.2.1:443",""" +
                    """"uid":10001,"domain":"example.org","domainSrc":"quic"}""",
            )

        assertEquals(DomainSource.UNKNOWN, open.domainSrc)
        assertEquals("quic", open.rawDomainSrc)
    }

    @Test
    fun malformedFlowOpenIsDropped() {
        val ok = """"id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443","uid":1"""
        assertEquals(1, decode("""[{"t":"flow_open",$ok}]""").size)
        assertDropped(
            """{"t":"flow_open","ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443"}""",
            """{"t":"flow_open","id":-1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443"}""",
            """{"t":"flow_open","id":4294967296,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":256,"src":"10.111.222.1:1","dst":"192.0.2.1:443"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1","dst":"192.0.2.1:443"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:65536"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"2001:db8::1:443"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"[2001:db8::1:443"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"[]:443"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":":443"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:-1"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:+1"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"a b:1"}""",
            """{"t":"flow_open","id":1.5,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443"}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443","uid":"x"}""",
        )
    }

    @Test
    fun decodesFlowUpdates() {
        val events =
            decode(
                """[{"t":"flow_update","id":1842,"ts":1764150001200,"up":517,"down":0,""" +
                    """"domain":"www.example.org","domainSrc":"sni","alpn":"h2","ech":false},""" +
                    """{"t":"flow_update","id":1842,"ts":1764150006200,"up":5120,"down":20480}]""",
            )

        val named = events[0] as FlowUpdate
        assertEquals(517L, named.up)
        assertEquals(0L, named.down)
        assertEquals("www.example.org", named.domain)
        assertEquals(DomainSource.SNI, named.domainSrc)
        assertEquals("h2", named.alpn)
        assertEquals(false, named.ech)

        val counters = events[1] as FlowUpdate
        assertEquals(FlowUpdate(id = 1842, ts = 1_764_150_006_200, up = 5120, down = 20480), counters)
        assertNull("no new metadata", counters.domainSrc)
    }

    @Test
    fun decodesEchFrontAndOuterSni() {
        // ADR-066, update of 2026-12-03: produced by the engine from P5a.
        val events =
            decode(
                """[{"t":"flow_update","id":7,"ts":10,"up":517,"down":0,"alpn":"h2","ech":true,""" +
                    """"echFront":"cloudflare-ech.com"},""" +
                    """{"t":"flow_update","id":8,"ts":11,"up":517,"down":0,"domain":"example.org",""" +
                    """"domainSrc":"sni_outer","alpn":"h2","ech":true}]""",
            )

        val front = events[0] as FlowUpdate
        assertEquals("cloudflare-ech.com", front.echFront)
        assertNull("a front is not the flow name", front.domain)
        assertNull(front.domainSrc)
        assertEquals(true, front.ech)

        val outer = events[1] as FlowUpdate
        assertEquals("example.org", outer.domain)
        assertEquals(DomainSource.SNI_OUTER, outer.domainSrc)
        assertEquals("sni_outer", outer.rawDomainSrc)
        assertNull(outer.echFront)
    }

    @Test
    fun flowOpenWithOuterSniSource() {
        val open =
            decodeOne<FlowOpen>(
                """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443",""" +
                    """"uid":10001,"domain":"example.org","domainSrc":"sni_outer"}""",
            )

        assertEquals(DomainSource.SNI_OUTER, open.domainSrc)
    }

    @Test
    fun decodesOuterSniAndDnsName() {
        // ADR-075: produced by the engine from P5b.
        val events =
            decode(
                """[{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443",""" +
                    """"uid":10001,"domain":"example.org","domainSrc":"dns","dnsName":"example.org"},""" +
                    """{"t":"flow_update","id":1,"ts":2,"up":517,"down":0,"domain":"news.example.net",""" +
                    """"domainSrc":"sni_outer","sniOuter":"news.example.net","alpn":"h2","ech":true},""" +
                    """{"t":"flow_update","id":2,"ts":3,"up":517,"down":0,"echFront":"cloudflare-ech.com",""" +
                    """"sniOuter":"cloudflare-ech.com","ech":true},""" +
                    """{"t":"flow_update","id":3,"ts":4,"up":0,"down":0,"dnsName":"late.example.org"}]""",
            )

        val open = events[0] as FlowOpen
        assertEquals("example.org", open.dnsName)
        assertNull(open.sniOuter)
        val outer = events[1] as FlowUpdate
        assertEquals("news.example.net", outer.sniOuter)
        assertEquals(DomainSource.SNI_OUTER, outer.domainSrc)
        assertNull(outer.dnsName)
        val front = events[2] as FlowUpdate
        assertEquals("cloudflare-ech.com", front.sniOuter)
        assertEquals("cloudflare-ech.com", front.echFront)
        assertNull(front.domain)
        val late = events[3] as FlowUpdate
        assertEquals("late.example.org", late.dnsName)
        assertNull(late.domain)
    }

    @Test
    fun flowOpenMayCarryAnOuterSni() {
        val open =
            decodeOne<FlowOpen>(
                """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443",""" +
                    """"uid":10001,"sniOuter":"a.example","ech":true}""",
            )

        assertEquals("a.example", open.sniOuter)
        assertNull(open.dnsName)
    }

    @Test
    fun malformedOuterSniOrDnsNameDropsTheEvent() {
        assertDropped(
            """{"t":"flow_update","id":1,"ts":1,"up":1,"down":0,"sniOuter":5}""",
            """{"t":"flow_update","id":1,"ts":1,"up":1,"down":0,"dnsName":["a"]}""",
            """{"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443","dnsName":{}}""",
        )
    }

    @Test
    fun malformedEchFrontDropsTheUpdate() {
        assertDropped(
            """{"t":"flow_update","id":1,"ts":1,"up":1,"down":0,"echFront":5}""",
            """{"t":"flow_update","id":1,"ts":1,"up":1,"down":0,"echFront":["a"]}""",
        )
    }

    @Test
    fun countersBeyondIntRangeAreKept() {
        val update = decodeOne<FlowUpdate>("""{"t":"flow_update","id":1,"ts":1,"up":9007199254740993,"down":0}""")

        assertEquals(9_007_199_254_740_993L, update.up)
    }

    @Test
    fun malformedFlowUpdateIsDropped() {
        assertDropped(
            """{"t":"flow_update","id":1,"ts":1,"up":1}""",
            """{"t":"flow_update","id":1,"ts":1,"up":-1,"down":0}""",
            """{"t":"flow_update","id":1,"ts":1,"up":"many","down":0}""",
            """{"t":"flow_update","id":1,"ts":1,"up":null,"down":0}""",
            """{"t":"flow_update","id":1,"up":1,"down":0}""",
        )
    }

    @Test
    fun decodesFlowCloseReasons() {
        val reasons = listOf("fin", "rst", "idle", "network_change", "stop", "error", "dial_failed", "lost")
        val payload =
            reasons.joinToString(prefix = "[", postfix = "]") {
                """{"t":"flow_close","id":1,"ts":1,"up":0,"down":0,"reason":"$it"}"""
            }

        assertEquals(
            listOf(
                FlowCloseReason.FIN,
                FlowCloseReason.RST,
                FlowCloseReason.IDLE,
                FlowCloseReason.NETWORK_CHANGE,
                FlowCloseReason.STOP,
                FlowCloseReason.ERROR,
                FlowCloseReason.DIAL_FAILED,
                // Only Kotlin uses "lost"; from the engine it is unknown.
                FlowCloseReason.UNKNOWN,
            ),
            decode(payload).map { (it as FlowClose).reason },
        )
    }

    @Test
    fun dialFailureCarriesItsClass() {
        val close =
            decodeOne<FlowClose>(
                """{"t":"flow_close","id":1843,"ts":1764150031001,"up":0,"down":0,"reason":"dial_failed","err":"unreachable"}""",
            )

        assertEquals(FlowCloseReason.DIAL_FAILED, close.reason)
        assertEquals("unreachable", close.err)
        assertEquals(0L, close.up)
    }

    @Test
    fun malformedFlowCloseIsDropped() {
        assertDropped(
            """{"t":"flow_close","id":1,"ts":1,"up":0,"down":0}""",
            """{"t":"flow_close","id":1,"ts":1,"up":0,"reason":"fin"}""",
            """{"t":"flow_close","id":1,"ts":1,"up":0,"down":-5,"reason":"fin"}""",
        )
    }

    @Test
    fun decodesDnsEvents() {
        val events =
            decode(
                """[{"t":"dns","ts":1764150000001,"qname":"example.org","qtype":"A","rcode":0,""" +
                    """"answers":["203.0.113.53"],"ttl":60,"uid":-1,"via":"fake",""" +
                    """"upstream":"dot","origin":"resolver","ms":12},""" +
                    """{"t":"dns","ts":2,"qname":"example.net","qtype":"AAAA","rcode":3,"uid":10234,""" +
                    """"via":"passive","origin":"resolver","flowId":7}]""",
            )

        assertEquals(
            DnsEvent(
                ts = 1_764_150_000_001,
                qname = "example.org",
                qtype = "A",
                rcode = 0,
                answers = listOf("203.0.113.53"),
                ttl = 60,
                uid = -1,
                via = "fake",
                upstream = "dot",
                origin = "resolver",
                latencyMs = 12,
            ),
            events[0],
        )
        val passive = events[1] as DnsEvent
        assertEquals(emptyList<String>(), passive.answers)
        assertEquals(7L, passive.flowId)
        assertNull(passive.upstream)
        assertNull(passive.ttl)
        assertNull(passive.err)
    }

    @Test
    fun decodesTheErrorOfAnEngineAnswer() {
        // ADR-086: with origin engine the event says the error class and the path it comes from.
        val failed =
            decodeOne<DnsEvent>(
                """{"t":"dns","ts":3,"qname":"example.org","qtype":"AAAA","rcode":2,"answers":[],"uid":1051,""" +
                    """"via":"fake","upstream":"dot","origin":"engine","ms":4001,"err":"timeout"}""",
            )
        val overload =
            decodeOne<DnsEvent>(
                """{"t":"dns","ts":3,"qname":"a","qtype":"A","rcode":2,"answers":[],"uid":-1,""" +
                    """"via":"fake","origin":"engine","err":"overload"}""",
            )

        assertEquals("timeout", failed.err)
        assertEquals("dot", failed.upstream)
        assertEquals("overload", overload.err)
        assertNull(overload.upstream)
    }

    @Test
    fun decodesEchPublicNamesOfDnsAnswers() {
        // ADR-075: `ech` of the dns event, from P5b.
        val withNames =
            decodeOne<DnsEvent>(
                """{"t":"dns","ts":1,"qname":"example.org","qtype":"HTTPS","rcode":0,"answers":[],""" +
                    """"ech":["cloudflare-ech.com","front.example.net"],"ttl":300,"uid":-1,"via":"fake",""" +
                    """"upstream":"dot","origin":"resolver","ms":14}""",
            )
        val without =
            decodeOne<DnsEvent>(
                """{"t":"dns","ts":1,"qname":"a","qtype":"A","rcode":0,"via":"fake","origin":"resolver"}""",
            )

        assertEquals(listOf("cloudflare-ech.com", "front.example.net"), withNames.ech)
        assertEquals(emptyList<String>(), without.ech)
    }

    @Test
    fun malformedDnsEventIsDropped() {
        assertDropped(
            """{"t":"dns","ts":1,"qname":"a","qtype":"A","rcode":0,"via":"fake","origin":"resolver","ech":"x"}""",
            """{"t":"dns","ts":1,"qname":"a","qtype":"A","rcode":0,"via":"fake","origin":"resolver","ech":[1]}""",
            """{"t":"dns","ts":1,"qtype":"A","rcode":0,"via":"fake","origin":"resolver"}""",
            """{"t":"dns","ts":1,"qname":"a","qtype":"A","rcode":0,"origin":"resolver"}""",
            """{"t":"dns","ts":1,"qname":"a","qtype":"A","rcode":0,"via":"fake"}""",
            """{"t":"dns","ts":1,"qname":"a","qtype":"A","rcode":-1,"via":"fake","origin":"resolver"}""",
            """{"t":"dns","ts":1,"qname":"a","qtype":"A","rcode":0,"via":"fake","origin":"resolver","answers":"x"}""",
            """{"t":"dns","ts":1,"qname":"a","qtype":"A","rcode":0,"via":"fake","origin":"resolver","flowId":-2}""",
        )
    }

    @Test
    fun decodesEventsDropped() {
        assertEquals(
            EventsDropped(ts = 1_764_150_040_000, n = 42),
            decodeOne<EventsDropped>("""{"t":"events_dropped","ts":1764150040000,"n":42}"""),
        )
        assertDropped("""{"t":"events_dropped","ts":1}""", """{"t":"events_dropped","ts":1,"n":-1}""")
    }

    @Test
    fun unknownEventTypesAreIgnored() {
        val events =
            decode(
                """[{"t":"stun","ts":1,"flowId":3},{"t":"engine_error","ts":1,"code":"stack"}]""",
            )

        assertEquals(EngineErrorCode.STACK, (events.single() as EngineError).code)
    }

    @Test
    fun decodesDnsUpstream() {
        // docs/ENGINE_API.md: only at a change of (state, err); no name or address.
        val failing =
            decodeOne<DnsUpstreamEvent>(
                """{"t":"dns_upstream","ts":1764150000500,"state":"failing","err":"tls_verify"}""",
            )
        assertEquals(DnsUpstreamEvent(ts = 1_764_150_000_500, rawState = "failing", err = "tls_verify"), failing)
        assertEquals(DotState.FAILING, failing.state)
        assertEquals(DotState.IDLE, decodeOne<DnsUpstreamEvent>("""{"t":"dns_upstream","ts":1,"state":"idle"}""").state)
        // A state added by a later engine is kept, as unknown.
        assertEquals(DotState.UNKNOWN, decodeOne<DnsUpstreamEvent>("""{"t":"dns_upstream","ts":1,"state":"x"}""").state)
        assertDropped("""{"t":"dns_upstream","ts":1}""", """{"t":"dns_upstream","state":"ok"}""")
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val update = decodeOne<FlowUpdate>("""{"t":"flow_update","id":1,"ts":1,"up":1,"down":2,"rttMs":40}""")

        assertEquals(FlowUpdate(id = 1, ts = 1, up = 1, down = 2), update)
    }

    @Test
    fun malformedElementsAreSkipped() {
        val events =
            decode(
                """[1, "x", {"no_type":true}, {"t":7}, {"t":"engine_error","code":"panic"},""" +
                    """ {"t":"engine_error","ts":"soon","code":"panic"}, {"t":"engine_error","ts":2,"code":"protect"}]""",
            )

        assertEquals(1, events.size)
        assertEquals(EngineErrorCode.PROTECT, (events.single() as EngineError).code)
    }

    @Test
    fun malformedPayloadYieldsNoEvents() {
        listOf("", "{", "{}", "null", "\"engine_error\"").forEach { json ->
            assertEquals("\"$json\"", emptyList<EngineEvent>(), decode(json))
        }
    }

    @Test
    fun invalidUtf8DoesNotThrow() {
        val events = EngineEvents.decode(byteArrayOf(0x5b, 0xff.toByte(), 0xfe.toByte(), 0x5d))

        assertEquals(emptyList<EngineEvent>(), events)
    }
}
