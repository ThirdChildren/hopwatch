// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.geo

import dev.hopwatch.core.engine.GeoDbStatus
import dev.hopwatch.core.model.snapshot.SnapshotGeoVersions
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/** Copies, loads and repairs of the GeoIP databases (docs/plans/M1.md §P7b, findings 22 and 26). */
@OptIn(ExperimentalCoroutinesApi::class)
class GeoDatabasesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeAssets(
        val files: MutableMap<String, ByteArray>,
    ) : GeoAssets {
        var opens = 0

        override fun names(): Set<String> = files.keys

        override fun open(name: String): InputStream {
            opens++
            return ByteArrayInputStream(files.getValue(name))
        }
    }

    /** Accepts a file whose content starts with [GOOD], like `LoadGeoDB` checks `database_type`. */
    private class FakeEngine : GeoEngine {
        val loads = mutableListOf<Pair<String, String>>()
        var usable = GeoDbStatus(country = true, asn = true)
        var refuseAll = false

        override suspend fun load(
            kind: String,
            path: String,
        ): String? {
            loads += kind to path
            val ok = !refuseAll && File(path).readBytes().decodeToString().startsWith(GOOD)
            return if (ok) """{"kind":"$kind","type":"DBIP-$kind-Lite","buildEpoch":$EPOCH,"ipVersion":6}""" else null
        }

        override suspend fun loaded(): GeoDbStatus = usable
    }

    private val dir: File get() = File(tmp.root, "geo")

    private fun TestScope.geo(
        assets: GeoAssets,
        engine: GeoEngine,
        stamp: () -> String = { "apk-1" },
    ): GeoDatabases {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return GeoDatabases(assets, dir, stamp, engine, backgroundScope, io = dispatcher)
    }

    private fun bothAssets() =
        FakeAssets(
            mutableMapOf(
                GeoKind.COUNTRY.assetName to "$GOOD country".toByteArray(),
                GeoKind.ASN.assetName to "$GOOD asn".toByteArray(),
            ),
        )

    private fun mmdbFiles(): List<String> =
        dir
            .listFiles()
            .orEmpty()
            .map {
                it.name
            }.filter { it.endsWith(".mmdb") }
            .sorted()

    @Test
    fun copiesOnceAndLoadsBothDatabases() =
        runTest {
            val assets = bothAssets()
            val engine = FakeEngine()
            val geo = geo(assets, engine)

            val status = geo.prepare()

            val loaded = GeoDbState.Loaded(type = "DBIP-country-Lite", month = "2026-12")
            assertEquals(loaded, status.country)
            assertEquals(GeoDbState.Loaded(type = "DBIP-asn-Lite", month = "2026-12"), status.asn)
            assertEquals(listOf("country", "asn"), engine.loads.map { it.first })
            val names = mmdbFiles()
            assertEquals(2, names.size)
            assertTrue(names.any { Regex("^dbip-country-lite-[0-9a-f]{8}\\.mmdb$").matches(it) })
            assertTrue(names.any { Regex("^dbip-asn-lite-[0-9a-f]{8}\\.mmdb$").matches(it) })
            assertEquals(2, assets.opens)
            assertEquals(SnapshotGeoVersions(country = "2026-12", asn = "2026-12"), status.snapshotVersions())
        }

    @Test
    fun aDatabaseStillLoadedIsLeftAlone() =
        runTest {
            val assets = bothAssets()
            val engine = FakeEngine()
            val geo = geo(assets, engine)
            geo.prepare()

            geo.prepare()

            assertEquals("no new load at a second VPN start", 2, engine.loads.size)
            assertEquals(2, assets.opens)
        }

    @Test
    fun aNewProcessReusesTheCopyWithoutReadingTheAsset() =
        runTest {
            val assets = bothAssets()
            geo(assets, FakeEngine()).prepare()
            val files = mmdbFiles()

            // Same APK, new process: the copy is found from its marker.
            val engine = FakeEngine()
            geo(assets, engine).prepare()

            assertEquals(2, assets.opens)
            assertEquals(files, mmdbFiles())
            assertEquals(files.map { File(dir, it).path }.toSet(), engine.loads.map { it.second }.toSet())
        }

    @Test
    fun anUpdatedApkCopiesAgain() =
        runTest {
            val assets = bothAssets()
            geo(assets, FakeEngine()).prepare()
            assets.files[GeoKind.COUNTRY.assetName] = "$GOOD country, next month".toByteArray()

            val status = geo(assets, FakeEngine(), stamp = { "apk-2" }).prepare()

            assertEquals(4, assets.opens)
            assertTrue(status.country is GeoDbState.Loaded)
            // The copy of the old content is deleted once the new one is loaded.
            assertEquals(2, mmdbFiles().size)
        }

    @Test
    fun aCorruptedCopyIsCopiedAgainAndLoaded() =
        runTest {
            val assets = bothAssets()
            geo(assets, FakeEngine()).prepare()
            val country = File(dir, mmdbFiles().first { it.startsWith("dbip-country") })
            // Same size, broken content (a flash error, a write by someone else).
            country.writeBytes(ByteArray(country.length().toInt()))

            val engine = FakeEngine()
            val status = geo(assets, engine).prepare()

            assertTrue(status.country is GeoDbState.Loaded)
            assertEquals(2, engine.loads.count { it.first == "country" })
            // The broken copy was never mapped: deleted, and its name reused for the good copy.
            assertTrue(File(engine.loads.last { it.first == "country" }.second).readText().startsWith(GOOD))
            assertEquals(2, mmdbFiles().size)
        }

    @Test
    fun aTruncatedCopyIsReplaced() =
        runTest {
            val assets = bothAssets()
            geo(assets, FakeEngine()).prepare()
            val asn = File(dir, mmdbFiles().first { it.startsWith("dbip-asn") })
            asn.writeText("x")

            val engine = FakeEngine()
            val status = geo(assets, engine).prepare()

            assertTrue(status.asn is GeoDbState.Loaded)
            assertEquals("found by its size, copied before loading", 1, engine.loads.count { it.first == "asn" })
            assertTrue(File(engine.loads.single { it.first == "asn" }.second).readText().startsWith(GOOD))
        }

    @Test
    fun aDatabaseDisabledByTheEngineIsReloadedFromANewFile() =
        runTest {
            // Finding 26: a mapped file changed under the engine, which disabled it (Stats.geo false).
            val assets = bothAssets()
            val engine = FakeEngine()
            val geo = geo(assets, engine)
            geo.prepare()
            val mapped = engine.loads.first { it.first == "country" }.second
            engine.usable = GeoDbStatus(country = false, asn = true)

            val status = geo.prepare()

            assertTrue(status.country is GeoDbState.Loaded)
            val reloaded = engine.loads.last { it.first == "country" }.second
            assertTrue("never the name of a mapped file", reloaded != mapped)
            // docs/ENGINE_API.md: a new file, LoadGeoDB, then the old one is deleted.
            assertFalse("the replaced file is deleted after the new load", File(mapped).exists())
            assertEquals(1, engine.loads.count { it.first == "asn" })
        }

    @Test
    fun aMappedFileIsKeptWhileTheRepairFails() =
        runTest {
            val assets = bothAssets()
            val engine = FakeEngine()
            val geo = geo(assets, engine)
            geo.prepare()
            val mapped = engine.loads.first { it.first == "country" }.second
            engine.usable = GeoDbStatus(country = false, asn = true)
            engine.refuseAll = true

            val status = geo.prepare()

            assertEquals(GeoDbState.Failed, status.country)
            assertTrue("still registered in the engine: never deleted", File(mapped).exists())
            assertTrue(status.asn is GeoDbState.Loaded)
        }

    @Test
    fun aDatabaseTheEngineAlwaysRefusesFails() =
        runTest {
            val engine = FakeEngine().apply { refuseAll = true }

            val status = geo(bothAssets(), engine).prepare()

            assertEquals(GeoDbState.Failed, status.country)
            assertEquals(GeoDbState.Failed, status.asn)
            assertEquals("one copy and one fresh copy per kind", 4, engine.loads.size)
            assertEquals(emptyList<String>(), mmdbFiles())
            assertNull(status.snapshotVersions())
        }

    @Test
    fun withoutAssetsNothingIsCopiedAndNoErrorIsRaised() =
        runTest {
            // A local build without `make geodata`; an old copy of a previous build goes away.
            dir.mkdirs()
            File(dir, "dbip-country-lite-0123abcd.mmdb").writeText("$GOOD old")
            val engine = FakeEngine()

            val status = geo(FakeAssets(mutableMapOf()), engine).prepare()

            assertEquals(GeoStatus(country = GeoDbState.Absent, asn = GeoDbState.Absent), status)
            assertTrue(engine.loads.isEmpty())
            assertEquals(emptyList<String>(), dir.list().orEmpty().toList())
            assertNull(status.snapshotVersions())
        }

    @Test
    fun onlyTheShippedDatabaseIsLoaded() =
        runTest {
            val assets = FakeAssets(mutableMapOf(GeoKind.ASN.assetName to "$GOOD asn".toByteArray()))

            val status = geo(assets, FakeEngine()).prepare()

            assertEquals(GeoDbState.Absent, status.country)
            assertTrue(status.asn is GeoDbState.Loaded)
            assertEquals(SnapshotGeoVersions(country = null, asn = "2026-12"), status.snapshotVersions())
        }

    @Test
    fun leftoversOfOlderBuildsAndTemporaryFilesAreDeleted() =
        runTest {
            dir.mkdirs()
            File(dir, "dbip-country-lite-deadbeef.mmdb").writeText("$GOOD old")
            File(dir, ".dbip-asn-lite.tmp").writeText("partial")

            geo(bothAssets(), FakeEngine()).prepare()

            assertEquals(2, mmdbFiles().size)
            assertFalse(File(dir, "dbip-country-lite-deadbeef.mmdb").exists())
            assertFalse(File(dir, ".dbip-asn-lite.tmp").exists())
        }

    @Test
    fun awaitReadyGivesUpAfterTheTimeoutButTheRunGoesOn() =
        runTest {
            val engine =
                object : GeoEngine {
                    var loads = 0

                    override suspend fun load(
                        kind: String,
                        path: String,
                    ): String {
                        kotlinx.coroutines.delay(10_000)
                        loads++
                        return """{"kind":"$kind","buildEpoch":$EPOCH}"""
                    }

                    override suspend fun loaded(): GeoDbStatus? = null
                }
            val geo = geo(bothAssets(), engine)

            assertNull(geo.awaitReady(timeoutMs = 5_000))
            val status = geo.prepare()

            assertEquals(2, engine.loads)
            assertTrue(status.country is GeoDbState.Loaded)
        }

    @Test
    fun aFailingPreparationNeverStopsTheStart() =
        runTest {
            // Privacy review of P7b, L10: an unexpected error gives null, like the timeout.
            // (A refused load is handled inside: Failed, not an exception.)
            val shipped = bothAssets()
            val assets =
                object : GeoAssets {
                    var fail = true

                    override fun names(): Set<String> =
                        if (fail) throw IllegalStateException("assets broken") else shipped.names()

                    override fun open(name: String): InputStream = shipped.open(name)
                }
            val geo = geo(assets, FakeEngine())

            assertEquals(GeoStatus(GeoDbState.Failed, GeoDbState.Failed), geo.awaitReady(timeoutMs = 5_000))
            assertEquals(GeoStatus(GeoDbState.Failed, GeoDbState.Failed), geo.status.value)

            // The failed run is over: the next one starts afresh.
            assets.fail = false
            assertTrue(geo.awaitReady(timeoutMs = 5_000)?.country is GeoDbState.Loaded)
        }

    @Test
    fun monthOfTheBuildEpochIsUtc() {
        // 2026-12-01 02:37:53 UTC, the build of DB-IP Lite 2026-12.
        assertEquals("2026-12", GeoDatabases.monthOf(1_796_092_673))
        assertEquals("2025-12", GeoDatabases.monthOf(1_764_547_200))
        // 2026-11-30 23:59:59 UTC.
        assertEquals("2026-11", GeoDatabases.monthOf(1_796_083_199))
        assertNull(GeoDatabases.monthOf(0))
        assertNull(GeoDatabases.monthOf(-1))
    }

    @Test
    fun malformedMetadataStillCountsAsLoaded() {
        assertEquals(GeoDbState.Loaded(type = "", month = null), GeoDatabases.parseMeta("not json"))
    }

    private companion object {
        const val GOOD = "MMDB-OK"

        /** 2026-12-01 02:37:53 UTC. */
        const val EPOCH = 1_796_092_673L
    }
}
