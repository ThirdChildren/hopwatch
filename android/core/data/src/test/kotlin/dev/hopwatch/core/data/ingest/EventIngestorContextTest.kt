// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.apps.AppResolver
import dev.hopwatch.core.data.apps.PackageDetails
import dev.hopwatch.core.data.apps.PackageSource
import dev.hopwatch.core.data.context.ActivityEvent
import dev.hopwatch.core.data.context.ForegroundApps
import dev.hopwatch.core.data.context.ScreenState
import dev.hopwatch.core.data.context.ScreenTimeline
import dev.hopwatch.core.data.context.UsageEventSource
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.retention.RecordingWindow
import dev.hopwatch.core.data.retention.Retention
import dev.hopwatch.core.data.retention.RetentionPolicy
import dev.hopwatch.core.data.retention.RetentionPolicy.DAY_MS
import dev.hopwatch.core.data.retention.RetentionStore
import dev.hopwatch.core.data.retention.RoomRetentionStore
import dev.hopwatch.core.engine.EngineEvent
import dev.hopwatch.core.engine.EngineEvents
import dev.hopwatch.core.model.FlowId
import dev.hopwatch.core.model.SessionEndReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ingestor with the context of P8b (docs/plans/M1.md §P8b): app names and
 * versions, screen state at the flow start, app in the foreground, ECH names
 * (ADR-075), retention, and the findings 37, 38, 40 of §13.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EventIngestorContextTest {
    private class FakePackages : PackageSource {
        val packages = HashMap<Int, List<String>>()
        val details = HashMap<String, PackageDetails>()
        var failing = false

        override fun packagesForUid(uid: Int): List<String>? {
            if (failing) throw IllegalStateException("binder died")
            return packages[uid]
        }

        override fun nameForUid(uid: Int): String? =
            if (uid == SYSTEM_UID) "android.uid.system:1000" else packages[uid]?.singleOrNull()

        override fun details(packageName: String): PackageDetails? = details[packageName]
    }

    private class FakeUsage : UsageEventSource {
        val events = mutableListOf<ActivityEvent>()
        var queries = 0

        override fun isGranted() = true

        override fun query(
            fromTs: Long,
            toTs: Long,
        ): List<ActivityEvent> {
            queries++
            return events.filter { it.ts in fromTs until toTs }
        }
    }

    /**
     * Off until the writer reads [isOn] for the flush delay: right after that
     * read the screen turns on and [onTurnedOn] runs (the main thread's
     * `SCREEN_ON` racing with `armTimer`).
     */
    private class ScreenTurningOnAfterTheRead : ScreenTimeline {
        var on = false
        var onTurnedOn: () -> Unit = {}

        override val isOn: Boolean
            get() {
                val was = on
                if (!was) {
                    on = true
                    onTurnedOn()
                }
                return was
            }

        override fun isOnAt(ts: Long): Boolean = false
    }

    /** Every deletion of flows waits for one [gate] signal while holding the ingestor's lock. */
    private class GatedRetentionStore(
        private val delegate: RetentionStore,
        private val log: MutableList<String>,
    ) : RetentionStore by delegate {
        val gate = Channel<Unit>(Channel.UNLIMITED)

        override suspend fun deleteFlowsBefore(
            cutoff: Long,
            keep: RecordingWindow?,
            limit: Int,
        ): Int {
            log += "delete"
            gate.receive()
            return delegate.deleteFlowsBefore(cutoff, keep, limit).also { log += "deleted $it" }
        }
    }

    /** Fails the first [failures] reads of open sessions (finding 38) and the next [writeFailures] writes. */
    private class FlakyStore(
        private val delegate: IngestStore,
        var failures: Int = 0,
    ) : IngestStore by delegate {
        val batches = mutableListOf<IngestBatch>()
        var writeFailures = 0
        var openSessionReads = 0

        override suspend fun openSessionIds(): List<Long> {
            openSessionReads++
            if (failures > 0) {
                failures--
                throw IllegalStateException("disk I/O")
            }
            return delegate.openSessionIds()
        }

        override suspend fun write(batch: IngestBatch): IngestWriteResult {
            batches += batch
            if (writeFailures > 0) {
                writeFailures--
                throw IllegalStateException("disk full")
            }
            return delegate.write(batch)
        }
    }

    private class Harness(
        val db: HopDatabase,
        val store: FlakyStore,
        val ingestor: EventIngestor,
        val packages: FakePackages,
        val resolver: AppResolver,
        val usage: FakeUsage,
        val retention: Retention?,
    ) {
        var foregroundEnabled = true

        suspend fun consume(
            runId: Long,
            vararg json: String,
        ) = ingestor.consume(runId, events(*json))

        suspend fun flow(engineId: Long): FlowEntity? {
            val session = db.sessionDao().all().first()
            return db.flowDao().get(FlowId.of(session.id, engineId))
        }
    }

    private fun TestScope.harness(
        screen: ScreenTimeline = ScreenState(),
        retention: Boolean = false,
        failures: Int = 0,
        retentionStore: ((HopDatabase) -> RetentionStore)? = null,
        retentionBlockRows: Int = RetentionPolicy.BLOCK_ROWS,
    ): Harness {
        val db = TestDatabases.inMemory(StandardTestDispatcher(testScheduler))
        val retentionJob =
            when {
                retentionStore != null -> Retention(retentionStore(db), days = { 30 }, blockRows = retentionBlockRows)
                retention -> Retention(RoomRetentionStore(db), days = { 30 }, blockRows = retentionBlockRows)
                else -> null
            }
        val store = FlakyStore(RoomIngestStore(db), failures)
        val packages =
            FakePackages().apply {
                packages[APP_UID] = listOf(APP)
                details[APP] = PackageDetails("Example", isSystem = false, versionCode = 42, versionName = "4.2")
                packages[OTHER_UID] = listOf(OTHER)
                details[OTHER] = PackageDetails("Other", isSystem = false, versionCode = 7, versionName = "7")
                packages[SYSTEM_UID] = listOf("android", "com.android.settings")
            }
        val resolver = AppResolver(packages)
        val usage = FakeUsage()
        lateinit var harness: Harness
        val ingestor =
            EventIngestor(
                store = store,
                scope = backgroundScope,
                engineVersion = { "engine/0.2.0+api.2" },
                appVersionName = { "0.1.0" },
                screen = screen,
                clock = { BASE_TS + testScheduler.currentTime },
                writer = StandardTestDispatcher(testScheduler),
                apps = resolver,
                foreground = ForegroundApps(usage, enabled = { harness.foregroundEnabled }),
                retention = retentionJob,
            )
        harness = Harness(db, store, ingestor, packages, resolver, usage, retentionJob)
        return harness
    }

    private fun TestScope.settle() {
        advanceTimeBy(SETTLE_MS)
        runCurrent()
    }

    @Test
    fun outerSniAndDnsNameAreKeptAlongsideTheDomain() =
        runTest {
            val h = harness()
            h.consume(
                1,
                open(1, ts = BASE_TS, extra = ""","domain":"cdn.example","domainSrc":"dns","dnsName":"cdn.example""""),
                update(
                    1,
                    ts = BASE_TS + 100,
                    extra = ""","domain":"news.example","domainSrc":"sni_outer","sniOuter":"news.example","ech":true""",
                ),
                open(2, ts = BASE_TS),
            )
            settle()
            // Later events on rows already written: a new value replaces, an absence keeps.
            h.consume(
                1,
                update(2, ts = BASE_TS + 200, extra = ""","dnsName":"late.example""""),
                update(
                    2,
                    ts = BASE_TS + 300,
                    extra = ""","echFront":"cloudflare-ech.com","sniOuter":"cloudflare-ech.com","ech":true""",
                ),
                update(1, ts = BASE_TS + 400),
            )
            settle()

            val first = h.flow(1)!!
            assertEquals("news.example", first.domain)
            assertEquals("sni_outer", first.domainSrc)
            assertEquals("news.example", first.sniOuter)
            assertEquals("the name from DNS stays", "cdn.example", first.dnsName)
            val second = h.flow(2)!!
            assertEquals("late.example", second.dnsName)
            assertEquals("cloudflare-ech.com", second.sniOuter)
            assertEquals("cloudflare-ech.com", second.echFront)
            assertNull("a front is not the domain", second.domain)
        }

    @Test
    fun echPublicNamesAreUpsertedInTheFlushTransaction() =
        runTest {
            val h = harness()
            h.consume(
                1,
                dns(ts = BASE_TS, ech = """"cloudflare-ech.com","front.example""""),
                dns(ts = BASE_TS + 50, ech = """"cloudflare-ech.com""""),
            )
            settle()
            h.consume(1, dns(ts = BASE_TS + 5_000, ech = """"cloudflare-ech.com""""), dns(ts = BASE_TS + 5_001))
            settle()

            assertEquals(2, h.store.batches.size)
            assertEquals(
                listOf(
                    EchNameSeen("cloudflare-ech.com", BASE_TS, BASE_TS + 50),
                    EchNameSeen("front.example", BASE_TS, BASE_TS),
                ),
                h.store.batches[0].echNames,
            )
            val names = h.db.echPublicNameDao().all()
            assertEquals(listOf("cloudflare-ech.com", "front.example"), names.map { it.name })
            assertEquals(BASE_TS, names[0].firstSeen)
            assertEquals("lastSeen = ts of the latest answer", BASE_TS + 5_000, names[0].lastSeen)
            assertEquals(BASE_TS, names[1].lastSeen)
            assertEquals(3L, h.ingestor.stats().echNamesWritten)
        }

    @Test
    fun appsAndVersionsArePopulatedOncePerProcess() =
        runTest {
            val h = harness()
            h.consume(
                1,
                open(1, ts = BASE_TS + 10, uid = APP_UID),
                open(2, ts = BASE_TS, uid = APP_UID),
                open(3, ts = BASE_TS, uid = SYSTEM_UID),
                open(4, ts = BASE_TS, uid = -1),
            )
            settle()
            h.consume(1, open(5, ts = BASE_TS + 2_000, uid = APP_UID))
            settle()

            val apps = h.db.appDao().all()
            assertEquals(listOf(SYSTEM_UID, APP_UID), apps.map { it.uid })
            val system = apps[0]
            assertNull(system.packageName)
            assertEquals("android.uid.system:1000", system.name)
            assertTrue(system.isSystem)
            val app = apps[1]
            assertEquals(APP, app.packageName)
            assertEquals("Example", app.label)
            assertEquals("first flow of the UID", BASE_TS, app.firstSeen)
            assertEquals(
                listOf(42L),
                h.db
                    .appDao()
                    .versions(APP)
                    .map { it.versionCode },
            )
            assertEquals(42L, h.flow(1)!!.appVersionCode)
            assertNull("system UID: no single version", h.flow(3)!!.appVersionCode)
            assertNull(h.flow(4)!!.appVersionCode)
            assertTrue(
                "already written in this process",
                h.store.batches[1]
                    .apps
                    .isEmpty(),
            )
            assertEquals(2L, h.ingestor.stats().appsWritten)
        }

    @Test
    fun anUpdateAddsTheNewVersionAndKeepsFirstSeen() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS, uid = APP_UID))
            settle()
            h.packages.details[APP] =
                PackageDetails("Example 2", isSystem = false, versionCode = 43, versionName = "4.3")
            // PACKAGE_REPLACED.
            h.resolver.invalidate()
            h.consume(1, open(2, ts = BASE_TS + 60_000, uid = APP_UID))
            settle()

            val app = h.db.appDao().get(APP_UID)!!
            assertEquals("Example 2", app.label)
            assertEquals(BASE_TS, app.firstSeen)
            val versions = h.db.appDao().versions(APP)
            assertEquals(listOf(42L, 43L), versions.map { it.versionCode })
            assertEquals(BASE_TS + 60_000, versions[1].firstSeen)
            assertEquals(42L, h.flow(1)!!.appVersionCode)
            assertEquals(43L, h.flow(2)!!.appVersionCode)
        }

    @Test
    fun screenOnIsTheStateAtTheFlowStart() =
        runTest {
            // Finding 40: the events arrive up to 10 s after the flow started.
            val screen = ScreenState()
            screen.record(true, BASE_TS)
            screen.record(false, BASE_TS + 5_000)
            val h = harness(screen)

            h.consume(1, open(1, ts = BASE_TS + 1_000), open(2, ts = BASE_TS + 6_000))
            settle()

            assertEquals(true, h.flow(1)!!.screenOn)
            assertEquals(false, h.flow(2)!!.screenOn)
        }

    @Test
    fun screenTurnedOnFlushesAWaitingBuffer() =
        runTest {
            val screen = ScreenState()
            screen.record(false, BASE_TS)
            val h = harness(screen)
            screen.addListener { on -> if (on) h.ingestor.onScreenOn() }
            h.consume(1, open(1, ts = BASE_TS))

            advanceTimeBy(2_000)
            runCurrent()
            assertEquals("waiting for the 10 s of the screen off", 0, h.store.batches.size)
            screen.record(true, BASE_TS + 2_000)
            runCurrent()

            assertEquals(1, h.store.batches.size)
            assertEquals(1L, h.ingestor.stats().screenOnFlushes)
            settle()
            assertEquals("the timer was cancelled", 1, h.store.batches.size)
        }

    @Test
    fun screenOnWithoutAWaitDoesNothing() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS))
            h.ingestor.onScreenOn()
            runCurrent()

            assertEquals("1 s timer with the screen on: not brought forward", 0, h.store.batches.size)
            settle()
            assertEquals(1, h.store.batches.size)
            assertEquals(0L, h.ingestor.stats().screenOnFlushes)
        }

    @Test
    fun foregroundAppFromUsageEvents() =
        runTest {
            val screen = ScreenState()
            screen.record(true, BASE_TS - 60_000)
            screen.record(false, BASE_TS + 8_000)
            val h = harness(screen)
            h.usage.events += ActivityEvent(BASE_TS - 30_000, ActivityEvent.Kind.RESUMED, APP, "$APP.Main")

            h.consume(
                1,
                open(1, ts = BASE_TS, uid = APP_UID),
                open(2, ts = BASE_TS, uid = OTHER_UID),
                open(3, ts = BASE_TS + 9_000, uid = APP_UID),
                open(4, ts = BASE_TS, uid = -1),
                open(5, ts = BASE_TS, uid = SYSTEM_UID),
                open(6, ts = BASE_TS + 1_000, uid = SYSTEM_UID),
            )
            h.usage.events += ActivityEvent(BASE_TS + 500, ActivityEvent.Kind.RESUMED, "com.android.settings", "S")
            settle()

            assertEquals(true, h.flow(1)!!.appForeground)
            assertEquals(false, h.flow(2)!!.appForeground)
            assertEquals("screen off: no app in the foreground", false, h.flow(3)!!.appForeground)
            assertNull("unknown app", h.flow(4)!!.appForeground)
            assertEquals("system UID: its packages count", false, h.flow(5)!!.appForeground)
            assertEquals("Settings runs as UID 1000", true, h.flow(6)!!.appForeground)
        }

    @Test
    fun foregroundIsNullWhenDisabled() =
        runTest {
            val h = harness()
            h.foregroundEnabled = false
            h.usage.events += ActivityEvent(BASE_TS - 30_000, ActivityEvent.Kind.RESUMED, APP, "$APP.Main")
            h.consume(1, open(1, ts = BASE_TS, uid = APP_UID))
            settle()

            // ADR-045: never false without the access.
            assertNull(h.flow(1)!!.appForeground)
        }

    @Test
    fun revokeNotedAfterTheFatalEndCorrectsTheSession() =
        runTest {
            // Finding 37: the service sees the revoke only after the fatal error ended the run.
            val h = harness()
            h.ingestor.runStarted(1)
            h.consume(1, """{"t":"engine_error","ts":$BASE_TS,"code":"tun_read","fatal":true}""")
            h.ingestor.runEnded(1)
            assertEquals(
                "fatal",
                h.db
                    .sessionDao()
                    .all()
                    .single()
                    .endReason,
            )

            h.ingestor.noteEndReason(1, SessionEndReason.REVOKE)
            runCurrent()

            assertEquals(
                "revoke",
                h.db
                    .sessionDao()
                    .all()
                    .single()
                    .endReason,
            )
            assertEquals(1L, h.ingestor.stats().lateEndReasons)
        }

    @Test
    fun lateStopDoesNotOverrideAFatalEnd() =
        runTest {
            val h = harness()
            h.ingestor.runStarted(1)
            h.consume(1, """{"t":"engine_error","ts":$BASE_TS,"code":"tun_read","fatal":true}""")
            h.ingestor.runEnded(1)

            h.ingestor.noteEndReason(1, SessionEndReason.STOP)
            runCurrent()

            assertEquals(
                "fatal",
                h.db
                    .sessionDao()
                    .all()
                    .single()
                    .endReason,
            )
            assertEquals(0L, h.ingestor.stats().lateEndReasons)
        }

    @Test
    fun revokeNotedBeforeTheEndIsNotAppliedTwice() =
        runTest {
            val h = harness()
            h.ingestor.runStarted(1)
            h.ingestor.noteEndReason(1, SessionEndReason.REVOKE)
            runCurrent()
            h.ingestor.runEnded(1)
            runCurrent()

            assertEquals(
                "revoke",
                h.db
                    .sessionDao()
                    .all()
                    .single()
                    .endReason,
            )
            assertEquals(0L, h.ingestor.stats().lateEndReasons)
        }

    @Test
    fun recoveryIsRetriedAfterAFailedRead() =
        runTest {
            // Finding 38: one failed read must not skip the recovery for the life of the process.
            val h = harness(failures = 1)
            val old = h.store.createSession(1_000, "engine/0.2.0+api.2", "0.1.0")

            h.ingestor.recover()
            assertEquals(1L, h.ingestor.stats().writeErrors)
            assertNull(
                h.db
                    .sessionDao()
                    .get(old)!!
                    .endReason,
            )

            h.ingestor.recover()
            assertEquals(
                "lost",
                h.db
                    .sessionDao()
                    .get(old)!!
                    .endReason,
            )
            assertEquals(1L, h.ingestor.stats().sessionsRecovered)
            h.ingestor.recover()
            h.consume(1, open(1, ts = BASE_TS))
            assertEquals("once recovered, never read again in this process", 2, h.store.openSessionReads)
        }

    @Test
    fun retentionRunsAtTheSessionStart() =
        runTest {
            val h = harness(retention = true)
            val old = h.store.createSession(1_000, "e", "a")
            h.store.write(
                IngestBatch(
                    newFlows =
                        listOf(
                            FlowEntity(
                                id = FlowId.of(old, 1),
                                sessionId = old,
                                uid = APP_UID,
                                proto = 6,
                                srcPort = 1,
                                dstIp = "192.0.2.1",
                                dstPort = 443,
                                domainSrc = "none",
                                startTs = BASE_TS - 40 * DAY_MS,
                                endTs = BASE_TS - 40 * DAY_MS + 1,
                                screenOn = true,
                                upstream = "direct",
                            ),
                        ),
                ),
            )

            h.ingestor.runStarted(1)
            runCurrent()

            assertTrue(
                h.db
                    .flowDao()
                    .bySession(old)
                    .isEmpty(),
            )
            assertEquals(2, h.db.sessionDao().count())
        }

    @Test
    fun retentionRunsAtTheProcessStartWithoutASession() =
        runTest {
            // With the VPN off for months the old data still goes (privacy review, M1).
            val h = harness(retention = true)
            val old = h.store.createSession(1_000, "e", "a")
            h.store.write(IngestBatch(newFlows = listOf(oldFlow(old, 1))))

            h.ingestor.processStarted()
            runCurrent()

            assertTrue(
                h.db
                    .flowDao()
                    .bySession(old)
                    .isEmpty(),
            )
            assertEquals(
                "lost",
                h.db
                    .sessionDao()
                    .get(old)!!
                    .endReason,
            )
            assertEquals("no new session", 1, h.db.sessionDao().count())
            assertEquals(1L, h.retention!!.runs)
        }

    @Test
    fun aRequestDuringARunIsNotLost() =
        runTest {
            // A change of the days while a run deletes: one more run at its end.
            val log = mutableListOf<String>()
            lateinit var gated: GatedRetentionStore
            val h =
                harness(
                    retentionStore = { db -> GatedRetentionStore(RoomRetentionStore(db), log).also { gated = it } },
                    retentionBlockRows = 1,
                )
            val old = h.store.createSession(1_000, "e", "a")
            h.store.write(IngestBatch(newFlows = listOf(oldFlow(old, 1))))

            h.ingestor.requestRetention()
            runCurrent()
            h.ingestor.requestRetention()
            // First run: one block of 1, then an empty one; second run: one empty block.
            repeat(3) { gated.gate.send(Unit) }
            settle()

            assertEquals(2L, h.retention!!.runs)
            assertEquals(listOf("delete", "deleted 1", "delete", "deleted 0", "delete", "deleted 0"), log)
        }

    @Test
    fun echNamesOfDnsEventsAreValidatedAndCapped() =
        runTest {
            val h = harness()
            val many = (1..20).joinToString(",") { "\"n$it.example\"" }
            h.consume(
                1,
                dns(ts = BASE_TS, ech = """"ok.example","Upper.example","sp ace.example","${"x".repeat(254)}""""),
                dns(ts = BASE_TS + 1, ech = many),
            )
            settle()

            val names =
                h.db
                    .echPublicNameDao()
                    .all()
                    .map { it.name }
            assertEquals((listOf("ok.example") + (1..16).map { "n$it.example" }).toSet(), names.toSet())
            assertEquals(17, names.size)
            assertEquals(3L + 4L, h.ingestor.stats().echNamesDropped)
        }

    @Test
    fun aFailedLookupNeverReplacesAGoodRow() =
        runTest {
            val h = harness()
            h.consume(1, open(1, ts = BASE_TS, uid = APP_UID))
            settle()

            h.packages.failing = true
            h.resolver.invalidate()
            h.consume(1, open(2, ts = BASE_TS + 2_000, uid = APP_UID))
            settle()
            assertEquals(
                APP,
                h.db
                    .appDao()
                    .get(APP_UID)!!
                    .packageName,
            )
            assertEquals(
                "Example",
                h.db
                    .appDao()
                    .get(APP_UID)!!
                    .label,
            )

            // Binder back: the good value is resolved (not cached degraded) and nothing changes.
            h.packages.failing = false
            h.consume(1, open(3, ts = BASE_TS + 4_000, uid = APP_UID))
            settle()
            assertEquals(42L, h.flow(3)!!.appVersionCode)
            assertEquals(
                APP,
                h.db
                    .appDao()
                    .get(APP_UID)!!
                    .packageName,
            )
        }

    @Test
    fun aNewNameReplacesTheOldOneInMemoryAndOnTheWrittenRow() =
        runTest {
            // ADR-075: a new value replaces, an absence keeps (the absence is covered above).
            val h = harness()
            h.consume(
                1,
                open(1, ts = BASE_TS, extra = ""","dnsName":"a.example","sniOuter":"outer-a.example","ech":true"""),
                update(1, ts = BASE_TS + 10, extra = ""","dnsName":"b.example","sniOuter":"outer-b.example""""),
                open(2, ts = BASE_TS, extra = ""","dnsName":"a.example""""),
                update(2, ts = BASE_TS + 10, extra = ""","sniOuter":"outer-a.example","ech":true"""),
            )
            settle()
            h.consume(
                1,
                update(2, ts = BASE_TS + 2_000, extra = ""","dnsName":"c.example","sniOuter":"outer-c.example""""),
            )
            settle()

            val first = h.flow(1)!!
            assertEquals("same flush: the update wins over the flow_open", "b.example", first.dnsName)
            assertEquals("outer-b.example", first.sniOuter)
            val second = h.flow(2)!!
            assertEquals("later flush: the new value replaces the row's", "c.example", second.dnsName)
            assertEquals("outer-c.example", second.sniOuter)
        }

    @Test
    fun echLastSeenNeverMovesBack() =
        runTest {
            val h = harness()
            h.consume(1, dns(ts = BASE_TS + 5_000, ech = """"a.example""""))
            settle()
            // An older answer in a later flush (the wall clock was set back).
            h.consume(1, dns(ts = BASE_TS, ech = """"a.example""""))
            settle()

            val name =
                h.db
                    .echPublicNameDao()
                    .all()
                    .single()
            assertEquals(BASE_TS, name.firstSeen)
            assertEquals(BASE_TS + 5_000, name.lastSeen)
        }

    @Test
    fun retentionRunsAgainAtAFlushOnlyAfterADay() =
        runTest {
            // ADR-044 point 4: at most once every 24 h, plus every session start.
            val h = harness(retention = true)
            val retention = h.retention!!
            h.ingestor.runStarted(1)
            runCurrent()
            assertEquals(1L, retention.runs)

            h.consume(1, open(1, ts = BASE_TS))
            settle()
            assertEquals("a flush within 24 h", 1L, retention.runs)

            advanceTimeBy(DAY_MS)
            runCurrent()
            h.consume(1, open(2, ts = BASE_TS + DAY_MS))
            settle()
            assertEquals("the first flush after 24 h", 2L, retention.runs)

            h.consume(1, open(3, ts = BASE_TS + DAY_MS + 30_000))
            settle()
            assertEquals(2L, retention.runs)
        }

    @Test
    fun foregroundIsQueriedOnlyForAnAppFlowStartedWithTheScreenOn() =
        runTest {
            // ADR-045: queryEvents only with the screen on, at the flush.
            val screen = ScreenState()
            screen.record(false, BASE_TS - 60_000)
            val h = harness(screen)
            h.usage.events += ActivityEvent(BASE_TS - 30_000, ActivityEvent.Kind.RESUMED, APP, "$APP.Main")

            h.consume(1, open(1, ts = BASE_TS, uid = APP_UID))
            settle()
            assertEquals("screen off", 0, h.usage.queries)
            assertEquals(false, h.flow(1)!!.appForeground)

            screen.record(true, BASE_TS + 30_000)
            h.consume(1, open(2, ts = BASE_TS + 31_000, uid = -1))
            settle()
            assertEquals("screen on, but no app to look for", 0, h.usage.queries)

            h.consume(1, open(3, ts = BASE_TS + 60_000, uid = APP_UID))
            settle()
            assertEquals(1, h.usage.queries)
            assertEquals(true, h.flow(3)!!.appForeground)
        }

    @Test
    fun appsAreWrittenAgainAfterAFailedFlush() =
        runTest {
            val h = harness()
            h.store.writeFailures = 1
            h.consume(1, open(1, ts = BASE_TS, uid = APP_UID))
            settle()
            assertEquals(1L, h.ingestor.stats().writeErrors)

            h.consume(1, open(2, ts = BASE_TS + 2_000, uid = APP_UID))
            settle()

            assertEquals(
                "the failed flush wrote nothing",
                listOf(APP_UID),
                h.db
                    .appDao()
                    .all()
                    .map { it.uid },
            )
            assertEquals(
                listOf(42L),
                h.db
                    .appDao()
                    .versions(APP)
                    .map { it.versionCode },
            )
        }

    @Test
    fun screenTurnedOnWhileTheTimerIsBeingArmedStillFlushes() =
        runTest {
            // Finding 40: SCREEN_ON (main thread) between the writer's read of the
            // screen state and the arming of the 10 s timer.
            val screen = ScreenTurningOnAfterTheRead()
            val h = harness(screen)
            screen.onTurnedOn = { h.ingestor.onScreenOn() }

            h.consume(1, open(1, ts = BASE_TS))
            runCurrent()

            assertEquals("written at once, not 10 s later", 1, h.store.batches.size)
            assertEquals(1L, h.ingestor.stats().screenOnFlushes)
            settle()
            assertEquals(1, h.store.batches.size)
        }

    @Test
    fun retentionReleasesTheLockBetweenBlocks() =
        runTest {
            val log = mutableListOf<String>()
            lateinit var gated: GatedRetentionStore
            val h =
                harness(
                    retentionStore = { db -> GatedRetentionStore(RoomRetentionStore(db), log).also { gated = it } },
                    retentionBlockRows = 1,
                )
            val old = h.store.createSession(1_000, "e", "a")
            h.store.write(IngestBatch(newFlows = listOf(oldFlow(old, 1), oldFlow(old, 2))))
            h.store.batches.clear()

            h.ingestor.requestRetention()
            runCurrent()
            assertEquals(listOf("delete"), log)
            val consumed = launch { h.consume(1, open(1, ts = BASE_TS)) }
            runCurrent()
            assertFalse("no event is taken while a block is being deleted", consumed.isCompleted)

            gated.gate.send(Unit)
            runCurrent()
            assertTrue("events go in between two blocks", consumed.isCompleted)
            assertEquals("the second block waits", listOf("delete", "deleted 1", "delete"), log)

            repeat(2) { gated.gate.send(Unit) }
            settle()
            assertEquals(listOf("delete", "deleted 1", "delete", "deleted 1", "delete", "deleted 0"), log)
            assertTrue(
                h.db
                    .flowDao()
                    .bySession(old)
                    .isEmpty(),
            )
            assertEquals(1, h.store.batches.size)
            assertEquals(1L, h.retention!!.runs)
        }

    @Test
    fun screenOnQueuedBeforeTheTimerWritesOnce() =
        runTest { screenOnAndTimerBehindARetentionBlock(screenOnFirst = true) }

    @Test
    fun timerQueuedBeforeTheScreenOnWritesOnce() =
        runTest { screenOnAndTimerBehindARetentionBlock(screenOnFirst = false) }

    /**
     * Finding 40: the early flush at SCREEN_ON and the 10 s timer both wait for
     * the lock (held by a retention block): one write, and the next events
     * still arm a timer.
     */
    private suspend fun TestScope.screenOnAndTimerBehindARetentionBlock(screenOnFirst: Boolean) {
        val log = mutableListOf<String>()
        lateinit var gated: GatedRetentionStore
        val screen = ScreenState()
        screen.record(false, BASE_TS - 1)
        val h =
            harness(
                screen = screen,
                retentionStore = { db -> GatedRetentionStore(RoomRetentionStore(db), log).also { gated = it } },
                retentionBlockRows = 1,
            )
        screen.addListener { on -> if (on) h.ingestor.onScreenOn() }
        val old = h.store.createSession(1_000, "e", "a")
        h.store.write(IngestBatch(newFlows = listOf(oldFlow(old, 1))))
        h.store.batches.clear()

        h.consume(1, open(1, ts = BASE_TS))
        advanceTimeBy(5_000)
        h.ingestor.requestRetention()
        runCurrent()
        assertEquals(listOf("delete"), log)
        if (screenOnFirst) {
            screen.record(true, BASE_TS + testScheduler.currentTime)
            runCurrent()
            advanceTimeBy(5_001)
        } else {
            advanceTimeBy(5_001)
            screen.record(true, BASE_TS + testScheduler.currentTime)
        }
        runCurrent()
        assertEquals("both wait for the lock", 0, h.store.batches.size)

        repeat(2) { gated.gate.send(Unit) }
        runCurrent()
        assertEquals(1, h.store.batches.size)
        assertEquals(if (screenOnFirst) 1L else 0L, h.ingestor.stats().screenOnFlushes)

        h.consume(1, open(2, ts = BASE_TS + 11_000))
        settle()
        assertEquals("a new timer, 1 s with the screen on", 2, h.store.batches.size)
        settle()
        assertEquals(2, h.store.batches.size)
        assertEquals(2L, h.ingestor.stats().flushes)
        assertEquals(0L, h.ingestor.stats().writeErrors)
    }

    private companion object {
        const val BASE_TS = 1_764_150_000_000L
        const val SETTLE_MS = 20_000L
        const val APP_UID = 10_123
        const val OTHER_UID = 10_200
        const val SYSTEM_UID = 1_000
        const val APP = "org.example.app"
        const val OTHER = "org.example.other"

        fun oldFlow(
            sessionId: Long,
            engineId: Long,
        ) = FlowEntity(
            id = FlowId.of(sessionId, engineId),
            sessionId = sessionId,
            uid = APP_UID,
            proto = 6,
            srcPort = engineId.toInt(),
            dstIp = "192.0.2.1",
            dstPort = 443,
            domainSrc = "none",
            startTs = BASE_TS - 40 * DAY_MS,
            endTs = BASE_TS - 40 * DAY_MS + 1,
            screenOn = true,
            upstream = "direct",
        )

        fun events(vararg json: String): List<EngineEvent> {
            val decoded = EngineEvents.decode(json.joinToString(",", "[", "]").encodeToByteArray())
            check(decoded.size == json.size) { "test event malformed" }
            return decoded
        }

        fun open(
            id: Long,
            ts: Long,
            uid: Int = APP_UID,
            extra: String = "",
        ) = """{"t":"flow_open","id":$id,"ts":$ts,"proto":6,"src":"10.111.222.1:${40_000 + id}",""" +
            """"dst":"192.0.2.1:443","uid":$uid$extra}"""

        fun update(
            id: Long,
            ts: Long,
            extra: String = "",
        ) = """{"t":"flow_update","id":$id,"ts":$ts,"up":1,"down":1$extra}"""

        fun dns(
            ts: Long,
            ech: String? = null,
        ) = """{"t":"dns","ts":$ts,"qname":"example.org","qtype":"HTTPS","rcode":0,"answers":[],""" +
            """"ttl":60,"uid":-1,"via":"fake","upstream":"dot","origin":"resolver"""" +
            (ech?.let { ""","ech":[$it]""" } ?: "") + "}"
    }
}
