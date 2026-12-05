// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.erase

import androidx.room3.useReaderConnection
import dev.hopwatch.core.data.FakeScreen
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.AppVersionEntity
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.EchPublicNameEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.db.entities.ReferenceSnapshotEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import dev.hopwatch.core.data.ingest.EventIngestor
import dev.hopwatch.core.data.ingest.RoomIngestStore
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DataEraserTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var file: File
    private lateinit var db: HopDatabase

    private fun open(): HopDatabase {
        file = File(tmp.root, "hopwatch.db")
        db = TestDatabases.onFile(file)
        return db
    }

    @After
    fun close() {
        if (::db.isInitialized) db.close()
    }

    private val tables =
        listOf("flows", "dns_queries", "sessions", "apps", "app_versions", "ech_public_names", "reference_snapshots")

    private suspend fun count(table: String): Long =
        db.useReaderConnection { connection ->
            connection.usePrepared("SELECT COUNT(*) FROM $table") {
                it.step()
                it.getLong(0)
            }
        }

    private suspend fun fill(rows: Int = 400) {
        val sessionId =
            db.sessionDao().insert(
                SessionEntity(startTs = 1, endTs = 2, engineVersion = "e", appVersionName = "a"),
            )
        db.flowDao().insertAll(
            (1..rows).map { i ->
                FlowEntity(
                    id = i.toLong(),
                    sessionId = sessionId,
                    uid = 10_050,
                    proto = 6,
                    srcPort = 40_000 + i,
                    dstIp = "203.0.113.${i % 250}",
                    dstPort = 443,
                    domain = "$SENTINEL-$i.example",
                    domainSrc = "sni",
                    startTs = 10L + i,
                    endTs = 20L + i,
                    bytesUp = 1,
                    bytesDown = 1,
                    screenOn = true,
                    upstream = "direct",
                )
            },
        )
        db.dnsQueryDao().insertAll(
            (1..rows).map { i ->
                DnsQueryEntity(
                    sessionId = sessionId,
                    ts = 10L + i,
                    qname = "$SENTINEL-dns-$i.example",
                    qtype = "A",
                    rcode = 0,
                    answers = "[]",
                    ttl = 60,
                    uidSrc = "none",
                    via = "fake_dns",
                    origin = "tun",
                )
            },
        )
        db.appDao().insertIgnore(
            listOf(AppEntity(10_050, "org.$SENTINEL.app", "org.$SENTINEL.app", "App", 0, false, 1)),
        )
        db.appDao().insertVersionsIgnore(listOf(AppVersionEntity("org.$SENTINEL.app", 1, "1", 1)))
        db.echPublicNameDao().insertIgnore(listOf(EchPublicNameEntity("$SENTINEL-front.example", 1, 1)))
        db.snapshotDao().insert(
            ReferenceSnapshotEntity(name = "$SENTINEL-ref", status = "recording", fromTs = 1, toTs = 2, userId = 0),
        )
        db.snapshotDao().insert(
            ReferenceSnapshotEntity(
                name = "done",
                status = "complete",
                fromTs = 1,
                toTs = 2,
                userId = 0,
                json = "{\"$SENTINEL\":1}",
            ),
        )
    }

    private fun fileBytes(): String =
        listOf(file, File(file.path + "-wal"))
            .filter { it.exists() }
            .joinToString("|") { String(it.readBytes(), Charsets.ISO_8859_1) }

    @Test
    fun everyTableIsEmptiedAndTheFileNoLongerHoldsTheData() =
        runTest {
            open()
            fill()
            assertTrue("the sentinel is on disk before", fileBytes().contains(SENTINEL))
            val eraser =
                DataEraser(db, vpnActive = { false }, runWhenIdle = {
                    it()
                    true
                })

            assertEquals(EraseSummary(recordingActive = true, snapshots = 1), eraser.summary())
            val result = eraser.eraseAll()

            assertEquals(EraseResult.Done(compacted = true), result)
            for (t in tables) assertEquals(t, 0L, count(t))
            assertFalse("sentinel left in the file or the WAL", fileBytes().contains(SENTINEL))
            assertEquals(0L, File(file.path + "-wal").takeIf { it.exists() }?.length() ?: 0L)
            assertEquals(EraseSummary(recordingActive = false, snapshots = 0), eraser.summary())
            // The counters go too: the ids start again and tell nothing of the past.
            assertEquals(0L, count("sqlite_sequence"))
            assertEquals(
                1L,
                db.sessionDao().insert(SessionEntity(startTs = 3, engineVersion = "e", appVersionName = "a")),
            )
        }

    @Test
    fun refusedWithTheVpnOnAndNothingIsDeleted() =
        runTest {
            open()
            fill(rows = 3)
            var ran = false
            val eraser =
                DataEraser(db, vpnActive = { true }, runWhenIdle = {
                    ran = true
                    it()
                    true
                })

            assertEquals(EraseResult.VpnActive, eraser.eraseAll())
            assertFalse(ran)
            assertEquals(3L, count("flows"))
        }

    @Test
    fun refusedWhileARunIsLiveEvenIfTheUiSaysOff() =
        runTest {
            open()
            fill(rows = 3)
            val ingestor =
                EventIngestor(
                    store = RoomIngestStore(db),
                    scope = backgroundScope,
                    engineVersion = { "e" },
                    appVersionName = { "a" },
                    screen = FakeScreen(true),
                )
            var after = 0
            val eraser =
                DataEraser(db, vpnActive = { false }, runWhenIdle = { ingestor.whenIdle(it) }, afterErase = { after++ })

            ingestor.runStarted(1)
            assertEquals(EraseResult.VpnActive, eraser.eraseAll())
            assertEquals(3L, count("flows"))
            assertEquals(0, after)

            ingestor.runEnded(1)
            assertEquals(EraseResult.Done(compacted = true), eraser.eraseAll())
            for (t in tables) assertEquals(t, 0L, count(t))
            assertEquals(1, after)
        }

    @Test
    fun aFailedDeletionLeavesEverything() =
        runTest {
            open()
            fill(rows = 3)
            val eraser =
                DataEraser(db, vpnActive = { false }, runWhenIdle = { block ->
                    db.close()
                    block()
                    true
                })

            assertEquals(EraseResult.Failed, eraser.eraseAll())
            db = TestDatabases.onFile(file)
            assertEquals(3L, count("flows"))
        }

    private companion object {
        const val SENTINEL = "zq7xsentinelp10a"
    }
}
