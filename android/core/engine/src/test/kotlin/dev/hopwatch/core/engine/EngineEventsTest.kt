// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineEventsTest {
    private fun decode(json: String) = EngineEvents.decode(json.encodeToByteArray())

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
        val error = decode("""[{"t":"engine_error","ts":1,"code":"panic"}]""").single() as EngineError

        assertEquals(false, error.fatal)
        assertEquals("", error.msg)
    }

    @Test
    fun unknownEventTypesAreKeptAsUnknown() {
        val events = decode("""[{"t":"flow_open","id":1},{"t":"engine_error","ts":1,"code":"stack"}]""")

        assertEquals(EngineEvent.Unknown("flow_open"), events[0])
        assertEquals(EngineErrorCode.STACK, (events[1] as EngineError).code)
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
