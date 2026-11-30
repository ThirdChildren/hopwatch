// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import dev.hopwatch.core.engine.EngineEvents
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class EventCountersTest {
    @Test
    fun countsEveryEventTypeAndTheEndedRuns() =
        runTest {
            val counters = EventCounters()
            val events =
                EngineEvents.decode(
                    """[{"t":"events_dropped","ts":1,"n":42},
                    {"t":"flow_open","id":1,"ts":1,"proto":6,"src":"10.111.222.1:1","dst":"192.0.2.1:443","uid":10001},
                    {"t":"flow_update","id":1,"ts":2,"up":1,"down":2},
                    {"t":"flow_update","id":1,"ts":3,"up":1,"down":3},
                    {"t":"flow_close","id":1,"ts":4,"up":1,"down":3,"reason":"fin"},
                    {"t":"dns","ts":1,"qname":"example.org","qtype":"A","rcode":0,"via":"fake","origin":"resolver"},
                    {"t":"engine_error","ts":5,"code":"panic"}]
                    """.encodeToByteArray(),
                )

            counters.consume(runId = 1, events = events)
            counters.runEnded(runId = 1)

            assertEquals(
                EventCounters.Snapshot(
                    flowOpen = 1,
                    flowUpdate = 2,
                    flowClose = 1,
                    dns = 1,
                    engineErrors = 1,
                    droppedByEngine = 42,
                    runsEnded = 1,
                ),
                counters.snapshot(),
            )
        }
}
