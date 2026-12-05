// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ech

import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.entities.EchPublicNameEntity
import dev.hopwatch.core.data.retention.RetentionPolicy.DAY_MS
import dev.hopwatch.core.engine.EngineConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EchFrontsTest {
    @Test
    fun mostRecentFirstWithinTheWindow() =
        runTest {
            val db = TestDatabases.inMemory(StandardTestDispatcher(testScheduler))
            val now = 100 * DAY_MS
            db.echPublicNameDao().insertIgnore(
                listOf(
                    EchPublicNameEntity("a.example", firstSeen = 1, lastSeen = 95 * DAY_MS),
                    EchPublicNameEntity("b.example", firstSeen = 1, lastSeen = 99 * DAY_MS),
                    // Older than min(retention, 30) days: never passed to the engine.
                    EchPublicNameEntity("old.example", firstSeen = 1, lastSeen = 60 * DAY_MS),
                ),
            )
            val fronts =
                EchFronts(
                    EchFronts.source(db),
                    retentionDays = { 365 },
                    clock = { now },
                    io = StandardTestDispatcher(testScheduler),
                )

            assertEquals(listOf("b.example", "a.example"), fronts.load())
            db.close()
        }

    @Test
    fun atMostTheEngineLimitOfNames() {
        val names = (1..2000).map { "n$it.example" }

        val capped = EchFronts.capped(names)

        assertEquals(EngineConfig.MAX_ECH_FRONTS, capped.size)
        assertEquals(names.take(EngineConfig.MAX_ECH_FRONTS), capped)
    }

    @Test
    fun atMostThirtyTwoKibOfJson() {
        // 200-character names: the byte cap comes before the count cap.
        val names = (1..400).map { i -> "x".repeat(190) + "-$i.example".padStart(10, '0') }

        val capped = EchFronts.capped(names)
        val json = EngineConfig(echFronts = capped).toJson()

        val bytes = capped.joinToString(",", "[", "]") { "\"$it\"" }.length
        assertTrue("$bytes bytes", bytes <= EngineConfig.MAX_ECH_FRONTS_JSON_BYTES)
        assertTrue(
            "one more would not fit",
            bytes + names[capped.size].length + 3 > EngineConfig.MAX_ECH_FRONTS_JSON_BYTES,
        )
        assertEquals(names.take(capped.size), capped)
        assertTrue(json.contains(capped.last()))
    }

    @Test
    fun namesTheEngineWouldRefuseAreSkipped() {
        assertEquals(
            listOf("ok.example"),
            EchFronts.capped(
                listOf("", "UPPER.example", "spa ce.example", "\"q\".example", "ok.example", "x".repeat(254)),
            ),
        )
    }

    @Test
    fun errorGivesAnEmptyList() =
        runTest {
            val fronts =
                EchFronts(
                    { _, _ -> throw IllegalStateException("database closed") },
                    retentionDays = { 30 },
                    io = StandardTestDispatcher(testScheduler),
                )

            assertEquals(emptyList<String>(), fronts.load())
        }

    @Test
    fun slowDatabaseGivesAnEmptyListAfterTheTimeout() =
        runTest {
            val fronts =
                EchFronts(
                    { _, _ -> awaitCancellation() },
                    retentionDays = { 30 },
                    io = StandardTestDispatcher(testScheduler),
                )

            val start = testScheduler.currentTime
            assertEquals(emptyList<String>(), fronts.load(timeoutMs = 500))
            assertEquals(500L, testScheduler.currentTime - start)
        }

    @Test
    fun blockingDatabaseDoesNotDelayTheStartPastTheTimeout() =
        runBlocking {
            // A Room read stuck in SQLite (busy disk at boot) does not check for
            // cancellation: the VPN start must not wait for it (docs/plans/M1.md §P8b).
            val release = CountDownLatch(1)
            val fronts =
                EchFronts(
                    { _, _ ->
                        release.await(BLOCK_S, TimeUnit.SECONDS)
                        listOf("late.example")
                    },
                    retentionDays = { 30 },
                    io = Dispatchers.IO,
                )

            val started = System.nanoTime()
            val names = fronts.load(timeoutMs = 100)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            release.countDown()

            assertEquals(emptyList<String>(), names)
            assertTrue("load took $elapsedMs ms", elapsedMs < BLOCK_S * 1_000 / 2)
        }

    private companion object {
        const val BLOCK_S = 10L
    }
}
