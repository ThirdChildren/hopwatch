// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.snapshot

import app.cash.turbine.test
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.settings.PreferenceStore
import dev.hopwatch.core.model.snapshot.SnapshotCodec
import dev.hopwatch.core.model.snapshot.SnapshotDecodeResult
import dev.hopwatch.core.model.snapshot.SnapshotError
import dev.hopwatch.core.model.snapshot.SnapshotOs
import dev.hopwatch.core.model.snapshot.SnapshotProducer
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotRepositoryTest {
    private val db = TestDatabases.inMemory()
    private var now = START
    private val notified = mutableListOf<String>()
    private var cancelled = 0
    private val prefs = MemoryPrefs()
    private val watcher = RecordingDueWatcher({ prefs }, notify = { notified += it }, cancel = { cancelled++ })
    private var exclusiveCalls = 0
    private val repo = repository()

    private fun repository(
        maxBytes: Int = SnapshotCodec.MAX_BYTES,
        chunk: Int = SnapshotRepository.JSON_CHUNK_CHARS,
        os: SnapshotOs = SnapshotOs("Android", "17", 37),
    ) = SnapshotRepository(
        db = db,
        aggregator = SnapshotAggregator(db, geo = null, clock = { now }),
        meta = { name, ts -> SnapshotMeta(name, ts, os, SnapshotProducer("0.2.0"), userId = 0) },
        userId = 0,
        minRecordingMs = DAY,
        exclusive = { block ->
            exclusiveCalls++
            block()
        },
        due = watcher,
        clock = { now },
        maxBytes = maxBytes,
        jsonChunkChars = chunk,
    )

    @After
    fun close() = db.close()

    private suspend fun flow(
        id: Long,
        startTs: Long,
    ) = db.flowDao().insertAll(
        listOf(
            FlowEntity(
                id = id,
                sessionId = 1,
                uid = 10_050,
                proto = 6,
                srcPort = 40_000,
                dstIp = "11.1.2.3",
                dstPort = 443,
                domain = "www.example.org",
                domainSrc = "sni",
                startTs = startTs,
                endTs = startTs + 10,
                bytesUp = 1,
                bytesDown = 2,
                screenOn = true,
                upstream = "direct",
            ),
        ),
    )

    @Test
    fun oneRecordingAtATimeAndTheRetentionSeesIt() =
        runTest {
            val id = repo.startRecording(" Pixel pulito\n", 7 * DAY)
            assertNotNull(id)
            assertNull(repo.startRecording("second", 7 * DAY))

            val row = db.snapshotDao().get(id!!)!!
            assertEquals("Pixel pulito", row.name)
            assertEquals("recording", row.status)
            assertEquals(START, row.fromTs)
            assertEquals(START + 7 * DAY, row.toTs)
            assertNull(row.json)
            assertEquals(START, db.retentionDao().activeRecordingStart())
            assertTrue(exclusiveCalls > 0)
        }

    @Test
    fun createNowOnlyAfterTheMinimum() =
        runTest {
            val id = repo.startRecording("ref", 7 * DAY)!!
            now = START + DAY - 1
            assertEquals(CreateResult.TooEarly(START + DAY), repo.create(id))

            flow(1, START + 10)
            flow(2, START + 2 * DAY) // after "now": outside the period
            now = START + DAY
            var flushed = false
            assertEquals(CreateResult.Created(id), repo.create(id) { flushed = true })
            assertTrue(flushed)

            val row = db.snapshotDao().get(id)!!
            assertEquals("complete", row.status)
            assertEquals(START + DAY, row.toTs)
            assertEquals(START + DAY, row.createdTs)
            val snapshot = (SnapshotCodec.decode(row.json!!) as SnapshotDecodeResult.Ok).snapshot
            assertEquals("ref", snapshot.name)
            assertEquals(START, snapshot.period.from)
            assertEquals(START + DAY, snapshot.period.to)
            assertEquals(1L, snapshot.apps.single().flows)
            // No recording any more: the retention is free again.
            assertNull(db.retentionDao().activeRecordingStart())
            assertEquals(CreateResult.NotRecording, repo.create(id))
        }

    @Test
    fun periodEndsAtThePlannedEnd() =
        runTest {
            val id = repo.startRecording("ref", 2 * DAY)!!
            now = START + 5 * DAY
            repo.create(id)
            assertEquals(START + 2 * DAY, db.snapshotDao().get(id)!!.toTs)
        }

    @Test
    fun exportThenImportGivesTheSameSnapshot() =
        runTest {
            val id = repo.startRecording("ref", DAY)!!
            flow(1, START + 10)
            now = START + DAY
            repo.create(id)
            val exported = repo.exportJson(id)!!

            val imported = repo.import(exported.toByteArray()) as ImportResult.Imported

            val row = db.snapshotDao().get(imported.id)!!
            assertEquals("imported", row.status)
            assertEquals(exported, row.json)
            assertEquals(START, row.fromTs)
            assertEquals(START + DAY, row.toTs)
            assertEquals(repo.exportJson(imported.id), exported)
        }

    @Test
    fun theJsonIsReadBackInPieces() =
        runTest {
            val small = repository(chunk = 7)
            // Characters outside the BMP: SQLite counts them as one, Kotlin as two.
            val id = small.startRecording("Pixel \uD83D\uDCF1 pulito è", DAY)!!
            flow(1, START + 10)
            now = START + DAY
            assertEquals(CreateResult.Created(id), small.create(id))

            val exported = small.exportJson(id)!!

            assertEquals(db.snapshotDao().get(id)!!.json, exported)
            assertEquals(repo.exportJson(id), exported)
            assertEquals(
                "Pixel \uD83D\uDCF1 pulito è",
                (SnapshotCodec.decode(exported) as SnapshotDecodeResult.Ok).snapshot.name,
            )
        }

    @Test
    fun aSnapshotTooLargeToImportIsNotSaved() =
        runTest {
            val tiny = repository(maxBytes = 300)
            val id = tiny.startRecording("ref", DAY)!!
            flow(1, START + 10)
            now = START + DAY

            assertEquals(CreateResult.TooLarge, tiny.create(id))

            val row = db.snapshotDao().get(id)!!
            assertEquals("recording", row.status)
            assertNull(row.json)
            // The real limit lets it through.
            assertEquals(CreateResult.Created(id), repo.create(id))
            assertTrue(
                db
                    .snapshotDao()
                    .get(id)!!
                    .json!!
                    .toByteArray()
                    .size > 300,
            )
        }

    @Test
    fun aSnapshotThatCouldNotBeImportedIsNotSaved() =
        runTest {
            // An SDK the import refuses: the check runs the real decoder on the JSON to save.
            val broken = repository(os = SnapshotOs("Android", "17", 0))
            val id = broken.startRecording("ref", DAY)!!
            flow(1, START + 10)
            now = START + DAY

            assertEquals(CreateResult.Failed, broken.create(id))

            assertEquals("recording", db.snapshotDao().get(id)!!.status)
            assertEquals(CreateResult.Created(id), repo.create(id))
        }

    @Test
    fun anImportTooLargeOnceEncodedIsRejectedOutsideTheLock() =
        runTest {
            val id = repo.startRecording("ref", DAY)!!
            flow(1, START + 10)
            now = START + DAY
            repo.create(id)
            val file = repo.exportJson(id)!!.toByteArray()
            val calls = exclusiveCalls

            val tiny = repository(maxBytes = 300)

            assertEquals(ImportResult.Rejected(SnapshotError.TOO_LARGE), tiny.import(file))
            assertEquals("the lock is never taken", calls, exclusiveCalls)
            assertNull("nothing saved", db.snapshotDao().get(id + 1))
            assertTrue(repo.import(file) is ImportResult.Imported)
        }

    @Test
    fun recordingsAreNotExported() =
        runTest {
            val id = repo.startRecording("ref", DAY)!!
            assertNull(repo.exportJson(id))
            assertNull(repo.exportJson(999))
        }

    @Test
    fun badFilesAreRejectedAndNothingIsSaved() =
        runTest {
            assertEquals(ImportResult.Rejected(SnapshotError.NOT_JSON), repo.import("not json".toByteArray()))
            assertEquals(
                ImportResult.Rejected(SnapshotError.NEWER_VERSION),
                repo.import("""{"format":"hopwatch-snapshot-v2"}""".toByteArray()),
            )
            assertEquals(
                ImportResult.Rejected(SnapshotError.TOO_LARGE),
                repo.import(ByteArray(SnapshotCodec.MAX_BYTES + 1)),
            )
            repo.summaries.test { assertEquals(emptyList<SnapshotSummary>(), awaitItem()) }
        }

    @Test
    fun summariesAndDelete() =
        runTest {
            val id = repo.startRecording("ref", DAY)!!
            repo.summaries.test {
                val first = awaitItem().single()
                assertEquals(SnapshotStatus.RECORDING, first.status)
                assertEquals(0L, first.jsonChars)
                repo.delete(id)
                assertEquals(emptyList<SnapshotSummary>(), awaitItem())
            }
        }

    @Test
    fun exportFileNames() {
        assertEquals("hopwatch-snapshot-pixel-pulito-dic-2026.json", repo.exportFileName("Pixel pulito - dic 2026"))
        assertEquals("hopwatch-snapshot.json", repo.exportFileName("  /// "))
        assertEquals("hopwatch-snapshot-a.b.json", repo.exportFileName("../a.b"))
        assertTrue(repo.exportFileName("x".repeat(500)).length < 90)
    }

    @Test
    fun theEndOfThePeriodIsNotifiedOnceAtAFlush() =
        runTest {
            val id = repo.startRecording("ref", DAY)!!
            assertFalse(watcher.onFlush(START + DAY - 1))
            assertTrue(watcher.onFlush(START + DAY))
            assertFalse(watcher.onFlush(START + DAY + 1))
            assertEquals(listOf("ref"), notified)

            // A new process loads the same recording again: no second notification.
            val restarted = RecordingDueWatcher({ prefs }, notify = { notified += it })
            restarted.set(id, "ref", START + DAY)
            assertFalse(restarted.onFlush(START + 2 * DAY))
            assertEquals(1, notified.size)
        }

    @Test
    fun noNotificationAfterTheRecordingIsGone() =
        runTest {
            val id = repo.startRecording("ref", DAY)!!
            repo.delete(id)
            assertFalse(watcher.onFlush(START + 2 * DAY))
            assertTrue(notified.isEmpty())
            assertTrue("the notification is removed", cancelled > 0)
        }

    @Test
    fun theNotificationGoesWhenTheSnapshotIsCreated() =
        runTest {
            val id = repo.startRecording("ref", DAY)!!
            assertTrue(watcher.onFlush(START + DAY))
            val before = cancelled

            now = START + DAY
            repo.create(id)

            assertTrue(cancelled > before)
        }

    @Test
    fun afterEraseTheSameIdNotifiesAgain() =
        runTest {
            val id = repo.startRecording("ref", DAY)!!
            assertTrue(watcher.onFlush(START + DAY))
            assertEquals(id.toInt(), prefs.ints[RecordingDueWatcher.KEY_NOTIFIED])

            watcher.reset()

            assertEquals(RecordingDueWatcher.NONE, prefs.ints[RecordingDueWatcher.KEY_NOTIFIED])
            assertTrue(cancelled > 0)
            // A new database gives the new recording the same id: it is notified.
            watcher.set(id, "again", START + DAY)
            assertTrue(watcher.onFlush(START + DAY))
            assertEquals(listOf("ref", "again"), notified)
        }

    private class MemoryPrefs : PreferenceStore {
        val ints = HashMap<String, Int>()

        override fun getInt(
            key: String,
            default: Int,
        ) = ints[key] ?: default

        override fun getBoolean(
            key: String,
            default: Boolean,
        ) = default

        override fun putInt(
            key: String,
            value: Int,
        ) {
            ints[key] = value
        }

        override fun putBoolean(
            key: String,
            value: Boolean,
        ) = Unit

        override fun getString(key: String): String? = null

        override fun putString(
            key: String,
            value: String,
        ) = Unit

        override fun observe(onChange: () -> Unit): () -> Unit = {}
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
        const val START = 1_796_083_200_000L
    }
}
