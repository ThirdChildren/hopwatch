// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.snapshot

import android.util.Log
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.platform.app.InstrumentationRegistry
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.model.snapshot.SnapshotApp
import dev.hopwatch.core.model.snapshot.SnapshotCodec
import dev.hopwatch.core.model.snapshot.SnapshotCoverage
import dev.hopwatch.core.model.snapshot.SnapshotDomain
import dev.hopwatch.core.model.snapshot.SnapshotHourly
import dev.hopwatch.core.model.snapshot.SnapshotOs
import dev.hopwatch.core.model.snapshot.SnapshotPeriod
import dev.hopwatch.core.model.snapshot.SnapshotProducer
import dev.hopwatch.core.model.snapshot.SnapshotV1
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A snapshot larger than a `CursorWindow` (about 2 MB) with the Android
 * driver used by the app: the import saves it and the export reads it back
 * in pieces. Outside `make ci` (emulator, docs/TESTING.md).
 */
class LargeSnapshotTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db =
        Room
            .databaseBuilder<HopDatabase>(context, TEST_DB)
            .setDriver(AndroidSQLiteDriver())
            .build()
    private val repo =
        SnapshotRepository(
            db = db,
            aggregator = SnapshotAggregator(db, geo = null),
            meta = { _, _ -> error("not used") },
            userId = 0,
            minRecordingMs = 0,
        )

    @After
    fun close() {
        db.close()
        context.deleteDatabase(TEST_DB)
    }

    @Test
    fun aSnapshotLargerThanACursorWindowIsImportedAndExported() {
        runBlocking {
            val bytes = SnapshotCodec.encode(synthetic(domains = 25_000)).toByteArray()
            assertTrue("synthetic file of ${bytes.size} bytes", bytes.size in 5_000_000..SnapshotCodec.MAX_BYTES)

            val imported = repo.import(bytes) as ImportResult.Imported
            val exported = repo.exportJson(imported.id)

            assertEquals(String(bytes), exported)
            // The single-row read of the whole JSON, for the record (the app never does it).
            val whole = runCatching { db.snapshotDao().get(imported.id) }
            Log.i(TAG, "whole-row read of ${bytes.size} bytes: ${whole.exceptionOrNull() ?: "ok"}")
        }
    }

    private fun synthetic(domains: Int): SnapshotV1 {
        val map =
            (0 until domains).associate { i ->
                "d$i.example.com" to
                    SnapshotDomain(
                        flows = 3,
                        up = 1_000L + i,
                        down = 50_000L + i,
                        hosts = mapOf("www.d$i.example.com" to 2L, "api.d$i.example.com" to 1L),
                    )
            }
        val app =
            SnapshotApp(
                packageName = "org.example.app",
                label = "Example",
                flows = 3L * domains,
                domains = map,
                hourly = SnapshotHourly(),
            )
        return SnapshotV1(
            name = "synthetic",
            createdTs = 1_796_688_000_000L,
            period = SnapshotPeriod(1_796_083_200_000L, 1_796_688_000_000L),
            coverage = SnapshotCoverage(vpnActiveMs = 0, periodMs = 604_800_000L, sessions = 0),
            os = SnapshotOs("Android", "17", 37),
            producer = SnapshotProducer("0.2.0"),
            userId = 0,
            apps = listOf(app),
        )
    }

    private companion object {
        const val TEST_DB = "large-snapshot-test.db"
        const val TAG = "LargeSnapshotTest"
    }
}
