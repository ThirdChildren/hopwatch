// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db

import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.dao.APPS_BETWEEN_SQL
import dev.hopwatch.core.data.db.dao.COUNTRIES_BETWEEN_SQL
import dev.hopwatch.core.data.db.dao.HISTORY_NEWER_SQL
import dev.hopwatch.core.data.db.dao.HISTORY_NEWEST_SQL
import dev.hopwatch.core.data.db.dao.HISTORY_OLDER_SQL
import dev.hopwatch.core.data.db.dao.LIVE_SQL
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `EXPLAIN QUERY PLAN` of the list queries (P9b, keyset History of P9c) for
 * every combination of the optional filters, with the bundled SQLite of the
 * JVM tests: the three History queries walk the `startTs` index over the
 * range, from the key on (no full scan, no sort, no `COUNT`), the Live the
 * `(endTs, startTs)` index. Checked on an empty database (the
 * device: Room never runs ANALYZE) and after ANALYZE on a database with a
 * week of flows, where the planner could prefer another index.
 */
class ConnectionsQueryPlanTest {
    private val db = TestDatabases.inMemory()

    @After
    fun close() = db.close()

    private data class Combo(
        val uid: Int?,
        val cc: String?,
        val proto: Int?,
        val namePattern: String?,
        val includeFailed: Boolean,
    ) {
        override fun toString(): String =
            listOfNotNull(
                uid?.let { "uid" },
                cc?.let { "cc" },
                proto?.let { "proto" },
                namePattern?.let { "name" },
                "failed".takeIf { includeFailed },
            ).joinToString("+").ifEmpty { "none" }
    }

    private val combos: List<Combo> =
        buildList {
            for (uid in listOf(null, APP_UID)) {
                for (cc in listOf(null, "US")) {
                    for (proto in listOf(null, 6)) {
                        for (name in listOf(null, "%example%")) {
                            for (failed in listOf(false, true)) add(Combo(uid, cc, proto, name, failed))
                        }
                    }
                }
            }
        }

    /** The SQL of Room with `:name` parameters turned into numbered `?N` (same name, same number). */
    private class Positional(
        sql: String,
    ) {
        val names = mutableListOf<String>()
        val sql: String =
            PARAM.replace(sql) { match ->
                val name = match.groupValues[1]
                if (name !in names) names += name
                "?${names.indexOf(name) + 1}"
            }

        private companion object {
            val PARAM = Regex(":([A-Za-z]+)")
        }
    }

    private suspend fun plan(
        sql: String,
        values: Map<String, Any?>,
    ): List<String> =
        db.useReaderConnection { connection ->
            connection.usePrepared("EXPLAIN QUERY PLAN ${bind(sql).sql}") { statement ->
                val positional = bind(sql)
                positional.names.forEachIndexed { i, name ->
                    when (val v = values.getValue(name)) {
                        null -> statement.bindNull(i + 1)
                        is Long -> statement.bindLong(i + 1, v)
                        is Int -> statement.bindLong(i + 1, v.toLong())
                        is Boolean -> statement.bindLong(i + 1, if (v) 1 else 0)
                        is String -> statement.bindText(i + 1, v)
                        else -> error("type of $name")
                    }
                }
                buildList { while (statement.step()) add(statement.getText(3)) }
            }
        }

    private fun bind(sql: String) = Positional(sql)

    private fun historyValues(
        c: Combo,
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> =
        mapOf(
            "fromTs" to NOW - WEEK_MS,
            "toTs" to Long.MAX_VALUE,
            "includeFailed" to c.includeFailed,
            "uid" to c.uid,
            "cc" to c.cc,
            "proto" to c.proto,
            "namePattern" to c.namePattern,
            "limit" to 150,
        ) + extra

    /** A key three days into the week (the middle of the History). */
    private val key: Map<String, Any?> = mapOf("ts" to NOW - 3 * DAY_MS, "id" to 12_345L)

    private fun liveValues(c: Combo): Map<String, Any?> =
        mapOf(
            "uid" to c.uid,
            "cc" to c.cc,
            "proto" to c.proto,
            "namePattern" to c.namePattern,
            "limit" to 500,
        )

    private suspend fun assertHistoryPlans(label: String) {
        for (c in combos) {
            for ((name, sql) in listOf("newest" to HISTORY_NEWEST_SQL, "older" to HISTORY_OLDER_SQL)) {
                val steps = plan(sql, historyValues(c, key))
                println("history $name[$label] $c: $steps")
                assertTrue(
                    "$name $c $steps",
                    steps.any {
                        it.startsWith("SEARCH f USING INDEX index_flows_startTs (startTs>? AND startTs<?)")
                    },
                )
                assertHistoryStep(name, c, steps)
            }
            val newer = plan(HISTORY_NEWER_SQL, historyValues(c, key))
            println("history newer[$label] $c: $newer")
            assertTrue(
                "newer $c $newer",
                newer.any { it.startsWith("SEARCH f USING INDEX index_flows_startTs (startTs>? AND startTs<?)") },
            )
            assertHistoryStep("newer", c, newer)
        }
    }

    private fun assertHistoryStep(
        name: String,
        c: Combo,
        steps: List<String>,
    ) {
        assertTrue("$name $c $steps", steps.any { it.startsWith("SEARCH a USING INTEGER PRIMARY KEY (rowid=?)") })
        assertFalse("$name $c: no sort, the index gives the order: $steps", steps.any { "TEMP B-TREE" in it })
        assertFalse("$name $c: no full scan: $steps", steps.any { it.startsWith("SCAN") })
    }

    private suspend fun assertLivePlans(label: String) {
        for (c in combos.filter { !it.includeFailed }) {
            val steps = plan(LIVE_SQL, liveValues(c))
            println("live[$label] $c: $steps")
            assertTrue(
                "$c $steps",
                steps.any { it.startsWith("SEARCH f USING INDEX index_flows_endTs_startTs (endTs=?)") },
            )
            assertFalse("$c: no sort: $steps", steps.any { "TEMP B-TREE" in it })
        }
    }

    @Test
    fun listQueriesUseTheTimeIndexesOnAFreshDatabase() =
        runTest {
            assertHistoryPlans("empty")
            assertLivePlans("empty")
        }

    @Test
    fun listQueriesUseTheTimeIndexesAfterAnalyze() =
        runTest {
            fillAWeek()
            db.useWriterConnection { it.usePrepared("ANALYZE") { s -> s.step() } }
            assertHistoryPlans("analyzed")
            assertLivePlans("analyzed")
        }

    @Test
    fun filterChoicesReadOnlyTheRange() =
        runTest {
            assertChoicePlans("empty", NOW - WEEK_MS)
            fillAWeek()
            db.useWriterConnection { it.usePrepared("ANALYZE") { s -> s.step() } }
            // A range as wide as the whole table may be read through a covering index instead: no saving to make.
            assertChoicePlans("analyzed 24 h", NOW - DAY_MS)
            assertChoicePlans("analyzed 1 h", NOW - HOUR_MS)
        }

    /**
     * The menus of app and country read only the range: the `startTs` index,
     * or after ANALYZE a skip-scan of `(uid, startTs)` bounded by the range
     * (`ANY(uid) AND startTs>? AND startTs<?`, covering, grouped in order).
     * A small GROUP BY in memory is fine.
     */
    private suspend fun assertChoicePlans(
        label: String,
        fromTs: Long,
    ) {
        val values = mapOf("fromTs" to fromTs, "toTs" to Long.MAX_VALUE)
        for ((name, sql) in listOf("$label apps" to APPS_BETWEEN_SQL, "$label countries" to COUNTRIES_BETWEEN_SQL)) {
            val steps = plan(sql, values)
            println("choices[$name]: $steps")
            assertTrue(
                "$name $steps",
                steps.any { it.startsWith("SEARCH") && "INDEX index_flows_" in it && "startTs>? AND startTs<?)" in it },
            )
            assertFalse("$name: no full scan: $steps", steps.any { it.startsWith("SCAN") })
        }
    }

    /**
     * The parameter the first seek of the `startTs` index starts from, read
     * from the bytecode (`EXPLAIN`): `EXPLAIN QUERY PLAN` says
     * `(startTs>? AND startTs<?)` whichever upper bound SQLite picked. A page
     * after a key must seek to the key, not walk from the end of the range
     * and skip every newer row.
     */
    private suspend fun seekParameter(
        sql: String,
        values: Map<String, Any?>,
    ): String {
        val positional = bind(sql)
        val code =
            db.useReaderConnection { connection ->
                connection.usePrepared("EXPLAIN ${positional.sql}") { statement ->
                    positional.names.forEachIndexed { i, name ->
                        when (val v = values.getValue(name)) {
                            null -> statement.bindNull(i + 1)
                            is Long -> statement.bindLong(i + 1, v)
                            is Int -> statement.bindLong(i + 1, v.toLong())
                            is Boolean -> statement.bindLong(i + 1, if (v) 1 else 0)
                            is String -> statement.bindText(i + 1, v)
                            else -> error("type of $name")
                        }
                    }
                    buildList {
                        while (statement.step()) {
                            add(
                                Op(
                                    statement.getText(1),
                                    statement.getLong(2),
                                    statement.getLong(3),
                                    statement.getLong(4),
                                ),
                            )
                        }
                    }
                }
            }
        val seek = code.indexOfFirst { it.code in SEEKS }
        check(seek > 0) { "no seek in $code" }
        // The key of a seek is in register p3, loaded just before by Variable p1 (parameter) -> p2 (register).
        val load = code.subList(0, seek).last { it.code == "Variable" && it.p2 == code[seek].p3 }
        return positional.names[load.p1.toInt() - 1]
    }

    private data class Op(
        val code: String,
        val p1: Long,
        val p2: Long,
        val p3: Long,
    )

    @Test
    fun pagesAfterAndBeforeAKeySeekTheIndexAtTheKey() =
        runTest {
            // Why the explicit bound (P9c): without ANALYZE (as on the device), the row value next to
            // `startTs < :toTs` makes SQLite 3.50 seek to :toTs and filter every newer row (about 2 ms
            // instead of 0.1 ms one day from the end of a week of flows; ConnectionsQueryPlanTest, P9c).
            val rowValue =
                "SELECT f.id FROM flows f WHERE f.startTs >= :fromTs AND f.startTs < :toTs " +
                    "AND (f.startTs, f.id) < (:ts, :id) ORDER BY f.startTs DESC, f.id DESC LIMIT :limit"
            println(
                "row value without ANALYZE seeks from: ${seekParameter(rowValue, historyValues(combos.first(), key))}",
            )
            for (label in listOf("empty", "analyzed")) {
                if (label == "analyzed") {
                    fillAWeek()
                    db.useWriterConnection { it.usePrepared("ANALYZE") { s -> s.step() } }
                }
                for (c in combos) {
                    val values = historyValues(c, key)
                    assertEquals("older $label $c", "ts", seekParameter(HISTORY_OLDER_SQL, values))
                    assertEquals("newer $label $c", "ts", seekParameter(HISTORY_NEWER_SQL, values))
                    assertEquals("newest $label $c", "toTs", seekParameter(HISTORY_NEWEST_SQL, values))
                }
            }
        }

    /** A week of flows at the "intense use" rate of docs/plans/M1.md §4.6 (8000 a day), 60 apps, 20 countries. */
    private suspend fun fillAWeek() {
        db.appDao().insertIgnore(
            (0 until APPS).map { i ->
                AppEntity(
                    uid = APP_UID + i,
                    packageName = "org.example.app$i",
                    name = "org.example.app$i",
                    label = "App $i",
                    userId = 0,
                    isSystem = false,
                    firstSeen = 0,
                )
            },
        )
        val total = 7 * PER_DAY
        val step = WEEK_MS / total
        db.flowDao().insertAll(
            (0 until total).map { i ->
                FlowEntity(
                    id = i.toLong() + 1,
                    sessionId = 1,
                    uid = APP_UID + (i * 7919) % APPS,
                    proto = if (i % 5 == 0) 17 else 6,
                    srcPort = 40_000 + i % 20_000,
                    dstIp = "192.0.2.${i % 250}",
                    dstPort = 443,
                    domain = if (i % 3 == 0) null else "host${i % 900}.example.org",
                    domainSrc = if (i % 3 == 0) "none" else "sni",
                    cc = if (i % 10 == 0) null else COUNTRIES[i % COUNTRIES.size],
                    startTs = NOW - WEEK_MS + i * step,
                    endTs = if (i > total - 10) null else NOW - WEEK_MS + i * step + 1_000,
                    screenOn = true,
                    upstream = "direct",
                    closeReason = if (i % 40 == 0) "dial_failed" else "fin",
                )
            },
        )
    }

    private companion object {
        /** Opcodes that position an index cursor on its first row. */
        val SEEKS = setOf("SeekLE", "SeekLT", "SeekGE", "SeekGT")
        const val APP_UID = 10_123
        const val APPS = 60
        const val PER_DAY = 8_000
        const val NOW = 1_800_000_000_000L
        const val HOUR_MS = 60L * 60 * 1000
        const val DAY_MS = 24 * HOUR_MS
        const val WEEK_MS = 7 * DAY_MS
        val COUNTRIES =
            listOf("US", "IT", "DE", "FR", "NL", "IE", "GB", "SE", "FI", "JP") +
                listOf("SG", "CA", "BR", "AU", "IN", "ES", "PL", "CH", "AT", "BE")
    }
}
