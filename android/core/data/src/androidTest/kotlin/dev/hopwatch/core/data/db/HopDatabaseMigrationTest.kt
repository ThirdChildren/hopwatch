// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db

import androidx.room3.Room
import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.platform.app.InstrumentationRegistry
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * Migrations of the capture database with `MigrationTestHelper` (ADR-044),
 * on an emulator: the helper reads the exported schemas from the test APK's
 * assets through `Instrumentation`, so it cannot run on the host JVM (P8a
 * spike); outside `make ci` (docs/TESTING.md). With version 1 only, the test
 * checks that a database created from the exported schema opens with the code
 * and the system SQLite. Every new version adds a `runMigrationsAndValidate`.
 */
class HopDatabaseMigrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val file = context.getDatabasePath(TEST_DB)

    @get:Rule
    val helper =
        MigrationTestHelper(
            instrumentation = instrumentation,
            file = file,
            driver = AndroidSQLiteDriver(),
            databaseClass = HopDatabase::class,
        )

    @Test
    fun versionOneFromTheExportedSchemaOpensWithTheCode() {
        runBlocking {
            helper.createDatabase(1).close()

            val db =
                Room
                    .databaseBuilder<HopDatabase>(context, TEST_DB)
                    .setDriver(AndroidSQLiteDriver())
                    .build()
            try {
                assertEquals(0, db.sessionDao().count())
                assertEquals(0, db.flowDao().countOpen())
                // ADR-086: flowId and err of dns_queries round-trip on the system SQLite.
                val id =
                    db
                        .dnsQueryDao()
                        .insertAll(
                            listOf(
                                DnsQueryEntity(
                                    sessionId = 1,
                                    ts = 1_000,
                                    qname = "example.org",
                                    qtype = "A",
                                    rcode = 3,
                                    answers = "[]",
                                    ttl = 0,
                                    uidSrc = "owner",
                                    uid = 1_000,
                                    via = "passive",
                                    origin = "resolver",
                                    flowId = (1L shl 32) or 7L,
                                    err = "nxdomain",
                                ),
                            ),
                        ).single()
                val row = db.dnsQueryDao().get(id)!!
                assertEquals((1L shl 32) or 7L, row.flowId)
                assertEquals("nxdomain", row.err)
            } finally {
                db.close()
                context.deleteDatabase(TEST_DB)
            }
        }
    }

    private companion object {
        const val TEST_DB = "migration-test.db"
    }
}
