// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.snapshot

import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.AppVersionEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import dev.hopwatch.core.engine.GeoDbStatus
import dev.hopwatch.core.model.snapshot.SnapshotApp
import dev.hopwatch.core.model.snapshot.SnapshotCodec
import dev.hopwatch.core.model.snapshot.SnapshotDecodeResult
import dev.hopwatch.core.model.snapshot.SnapshotOs
import dev.hopwatch.core.model.snapshot.SnapshotProducer
import dev.hopwatch.core.model.snapshot.SnapshotV1
import dev.hopwatch.core.model.snapshot.SnapshotVersion
import dev.hopwatch.core.model.snapshot.SnapshotVolume
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class SnapshotAggregatorTest {
    private val db = TestDatabases.inMemory()
    private val geo = FakeGeo()
    private var zone: ZoneId = ZoneId.of("Europe/Rome")
    private var now = TO
    private val aggregator =
        SnapshotAggregator(db, geo, zone = { zone }, clock = { now })

    @After
    fun close() = db.close()

    private var nextId = 1L

    private fun flow(
        uid: Int = APP_UID,
        startTs: Long = FROM + HOUR,
        dstIp: String = PUBLIC_IP,
        domain: String? = null,
        domainSrc: String = if (domain == null) "none" else "sni",
        up: Long = 10,
        down: Long = 100,
        screenOn: Boolean = true,
        appForeground: Boolean? = null,
        closeReason: String? = "fin",
        cc: String? = null,
        asn: Long? = null,
        asOrg: String? = null,
        ech: Boolean = false,
        echFront: String? = null,
        sniOuter: String? = null,
        dnsName: String? = null,
        versionCode: Long? = null,
    ) = FlowEntity(
        id = nextId++,
        sessionId = 1,
        uid = uid,
        appVersionCode = versionCode,
        proto = 6,
        srcPort = 40_000,
        dstIp = dstIp,
        dstPort = 443,
        domain = domain,
        domainSrc = domainSrc,
        dnsName = dnsName,
        ech = ech,
        sniOuter = sniOuter,
        echFront = echFront,
        cc = cc,
        asn = asn,
        asOrg = asOrg,
        startTs = startTs,
        endTs = if (closeReason == null) null else startTs + 1_000,
        bytesUp = up,
        bytesDown = down,
        screenOn = screenOn,
        appForeground = appForeground,
        upstream = "direct",
        closeReason = closeReason,
    )

    private suspend fun insert(vararg flows: FlowEntity) {
        db.flowDao().insertAll(flows.toList())
    }

    private suspend fun apps() {
        db.appDao().insertIgnore(
            listOf(
                AppEntity(APP_UID, "org.example.app", "org.example.app", "Example", 0, false, FROM),
                AppEntity(1000, null, "android.uid.system:1000", "android.uid.system:1000", 0, true, FROM),
                AppEntity(SHARED_UID, null, "org.shared.uid:10060", "Shared A", 0, true, FROM),
            ),
        )
        db.appDao().insertVersionsIgnore(
            listOf(
                AppVersionEntity("org.example.app", 41, "4.1", FROM),
                AppVersionEntity("org.example.app", 42, "4.2", FROM),
            ),
        )
    }

    private val meta =
        SnapshotMeta(
            name = "test",
            createdTs = TO,
            os = SnapshotOs("Android", "17", 37, "1", "2026-11-05"),
            producer = SnapshotProducer("0.2.0", "engine/0.2.0+api.2"),
            userId = 0,
        )

    private suspend fun aggregate(): SnapshotV1 = aggregator.aggregate(FROM, TO, meta).also(::assertInvariants)

    /** What every snapshot must add up to, whatever the flows. */
    private fun assertInvariants(s: SnapshotV1) {
        var total = 0L
        for (app in s.apps + s.system) {
            total += app.flows
            assertEquals(
                app.key,
                app.flows,
                app.hourly.screenOn.flows
                    .sum() +
                    app.hourly.screenOff.flows
                        .sum(),
            )
            assertEquals(app.key, app.flows, app.domains.values.sumOf { it.flows } + app.flowsNoDomain)
            assertTrue(app.key, app.flowsFrontOnly <= app.flowsNoDomain)
            for ((key, d) in app.domains) {
                assertTrue(key, d.hosts.values.sum() <= d.flows)
                assertTrue(key, d.uncertainConfirmedFlows + d.outerDns.values.sum() <= d.uncertainFlows)
                assertTrue(key, d.flowsFailed <= d.flows)
                assertTrue(key, (d.screenOff?.flows ?: 0) <= d.flows)
            }
        }
        assertEquals(s.coverage.flows, total)
        val json = SnapshotCodec.encode(s)
        assertEquals(json, SnapshotCodec.encode((SnapshotCodec.decode(json) as SnapshotDecodeResult.Ok).snapshot))
    }

    private fun SnapshotV1.app(key: String): SnapshotApp = (apps + system).single { it.key == key }

    @Test
    fun systemAndUnknownUidsGoToTheSystemSection() =
        runTest {
            apps()
            insert(
                flow(uid = APP_UID),
                flow(uid = 1000),
                flow(uid = 1000),
                flow(uid = -1),
                flow(uid = 1021),
                flow(uid = SHARED_UID),
                flow(uid = 10_070),
            )

            val s = aggregate()

            assertEquals(listOf("org.example.app", "org.shared.uid", "uid:10070"), s.apps.map { it.key }.sorted())
            assertEquals(listOf("android.uid.system:1000", "uid:1021", "unknown"), s.system.map { it.key }.sorted())
            val example = s.app("org.example.app")
            assertEquals("Example", example.label)
            assertNull(example.name)
            assertFalse(example.system)
            val shared = s.app("org.shared.uid")
            assertNull(shared.packageName)
            assertTrue(shared.system)
            assertEquals(2L, s.app("android.uid.system:1000").flows)
            assertTrue(s.system.all { it.system })
            assertEquals(7L, s.coverage.flows)
        }

    @Test
    fun namesAreGroupedByRegistrableDomain() =
        runTest {
            apps()
            insert(
                flow(domain = "www.example.co.uk", up = 1, down = 2),
                flow(domain = "cdn.example.co.uk", domainSrc = "dns", up = 3, down = 4),
                flow(domain = "cdn.example.co.uk", domainSrc = "dns", up = 3, down = 4),
                flow(
                    domain = "outer.example.co.uk",
                    domainSrc = "sni_outer",
                    ech = true,
                    sniOuter = "outer.example.co.uk",
                ),
                flow(domain = "user.github.io"),
                // Not names: counted as flows without a name.
                flow(domain = "192.0.2.7", domainSrc = "http"),
                flow(domain = null, ech = true, echFront = "cloudflare-ech.com", sniOuter = "cloudflare-ech.com"),
                flow(domain = null, closeReason = "dial_failed"),
                // A public suffix seen as a host is its own group.
                flow(domain = "github.io"),
            )

            val app = aggregate().app("org.example.app")

            assertEquals(9L, app.flows)
            assertEquals(3L, app.flowsNoDomain)
            assertEquals(1L, app.flowsFrontOnly)
            assertEquals(1L, app.flowsFailed)
            assertEquals(2L, app.flowsEch)
            assertEquals(setOf("example.co.uk", "user.github.io", "github.io"), app.domains.keys)
            val d = app.domains.getValue("example.co.uk")
            assertEquals(4L, d.flows)
            assertEquals(1L + 3 + 3 + 10, d.up)
            assertEquals(1L, d.uncertainFlows)
            assertEquals(2L, d.dnsFlows)
            assertEquals(
                mapOf("cdn.example.co.uk" to 2L, "outer.example.co.uk" to 1L, "www.example.co.uk" to 1L),
                d.hosts,
            )
            assertEquals(0, d.hostsOmitted)
            assertEquals(mapOf("github.io" to 1L), app.domains.getValue("github.io").hosts)
            assertEquals(mapOf("cloudflare-ech.com" to SnapshotVolume(1, 10, 100)), app.echFronts)
        }

    @Test
    fun tooManyHostsKeepTheMostUsed() =
        runTest {
            apps()
            val flows =
                (1..105).map { i -> flow(domain = "h$i.example.com") } + List(3) { flow(domain = "zz.example.com") }
            insert(*flows.toTypedArray())

            val d = aggregate().app("org.example.app").domains.getValue("example.com")

            assertEquals(100, d.hosts.size)
            assertEquals(6, d.hostsOmitted)
            assertEquals(3L, d.hosts["zz.example.com"])
            assertEquals(d.hosts.keys.sorted(), d.hosts.keys.toList())
        }

    @Test
    fun hoursAreLocalAndSplitByScreen() =
        runTest {
            apps()
            insert(
                // 08:30 UTC = 09:30 in Rome (winter).
                flow(startTs = at("2026-12-02T08:30:00Z"), up = 5, down = 50, screenOn = true),
                flow(startTs = at("2026-12-02T08:59:59Z"), up = 1, down = 1, screenOn = true),
                // 23:50 UTC = 00:50 the next day.
                flow(startTs = at("2026-12-02T23:50:00Z"), up = 7, down = 70, screenOn = false),
            )

            val hourly = aggregate().app("org.example.app").hourly

            assertEquals(2L, hourly.screenOn.flows[9])
            assertEquals(6L, hourly.screenOn.up[9])
            assertEquals(51L, hourly.screenOn.down[9])
            assertEquals(1L, hourly.screenOff.flows[0])
            assertEquals(70L, hourly.screenOff.down[0])
            assertEquals(3L, hourly.screenOn.flows.sum() + hourly.screenOff.flows.sum())
        }

    @Test
    fun quarterHourZonesGetTheRightHour() =
        runTest {
            apps()
            zone = ZoneId.of("Asia/Kathmandu") // UTC+5:45
            insert(
                flow(startTs = at("2026-12-02T00:10:00Z")), // 05:55 local
                flow(startTs = at("2026-12-02T00:20:00Z")), // 06:05 local
            )

            val on = aggregate().app("org.example.app").hourly.screenOn

            assertEquals(1L, on.flows[5])
            assertEquals(1L, on.flows[6])
        }

    @Test
    fun versionsForegroundAndCountries() =
        runTest {
            apps()
            insert(
                flow(versionCode = 41, appForeground = true, up = 1, down = 2, cc = "IT", asn = 64_500, asOrg = "Org"),
                flow(versionCode = 42, appForeground = false, up = 3, down = 4, cc = "IT", asn = 64_500),
                flow(versionCode = 42, appForeground = null, cc = "de", asn = 13_335, asOrg = "Cloud"),
                flow(versionCode = 43),
            )

            val app = aggregate().app("org.example.app")

            assertEquals(
                listOf(SnapshotVersion(41, "4.1"), SnapshotVersion(42, "4.2"), SnapshotVersion(43, null)),
                app.versions.sortedBy { it.code },
            )
            assertEquals(SnapshotVolume(1, 1, 2), app.foreground)
            assertEquals(SnapshotVolume(1, 3, 4), app.background)
            assertEquals(setOf("IT", "DE"), app.countries.keys)
            assertEquals(2L, app.countries.getValue("IT").flows)
            assertEquals("Org", app.asns.getValue("64500").org)
            assertEquals(2L, app.asns.getValue("64500").flows)
        }

    @Test
    fun onlyThePeriodCountsAndCoverageComesFromSessions() =
        runTest {
            apps()
            insert(
                flow(startTs = FROM - 1),
                flow(startTs = FROM),
                flow(startTs = TO - 1),
                flow(startTs = TO),
            )
            val sessions = db.sessionDao()
            // Before the period, across its start, inside, still open.
            sessions.insert(
                SessionEntity(
                    startTs = FROM - 10 * HOUR,
                    endTs = FROM - 5 * HOUR,
                    engineVersion = "",
                    appVersionName = "",
                ),
            )
            sessions.insert(
                SessionEntity(startTs = FROM - HOUR, endTs = FROM + HOUR, engineVersion = "", appVersionName = ""),
            )
            sessions.insert(
                SessionEntity(
                    startTs = FROM + 2 * HOUR,
                    endTs = FROM + 3 * HOUR,
                    engineVersion = "",
                    appVersionName = "",
                ),
            )
            sessions.insert(SessionEntity(startTs = TO - HOUR, engineVersion = "", appVersionName = ""))
            now = TO + 5 * HOUR

            val s = aggregate()

            assertEquals(2L, s.app("org.example.app").flows)
            assertEquals(3, s.coverage.sessions)
            assertEquals(3 * HOUR, s.coverage.vpnActiveMs)
            assertEquals(TO - FROM, s.coverage.periodMs)
        }

    @Test
    fun flowsWithoutGeoAreCompletedAndPrivateOnesAreNeverAsked() =
        runTest {
            apps()
            geo.answers["9.9.9.9"] = GeoAnswer("9.9.9.9", "CH", 19_281, "Quad9")
            geo.answers["2620:fe::fe"] = GeoAnswer("2620:fe::fe", "CH", 19_281, "Quad9")
            geo.answers["1.1.1.1"] = GeoAnswer("1.1.1.1", "AU", 13_335, "Cloudflare")
            insert(
                flow(dstIp = "9.9.9.9"),
                flow(dstIp = "9.9.9.9", cc = "XX"), // only the ASN is missing
                flow(dstIp = "2620:fe::fe"),
                flow(dstIp = "1.1.1.1", cc = "US", asn = 1, asOrg = "Engine"), // complete: untouched
                flow(dstIp = "192.168.1.10"),
                flow(dstIp = "5.5.5.5"), // public, unknown to the database
            )

            val s = aggregate()

            assertEquals(setOf("9.9.9.9", "2620:fe::fe", "5.5.5.5"), geo.asked.flatten().toSet())
            val rows = db.flowDao().bySession(1).associateBy { it.id }
            assertEquals("CH", rows.getValue(1).cc)
            assertEquals(19_281L, rows.getValue(1).asn)
            assertEquals("Quad9", rows.getValue(1).asOrg)
            assertEquals("XX", rows.getValue(2).cc)
            assertEquals(19_281L, rows.getValue(2).asn)
            assertEquals("CH", rows.getValue(3).cc)
            assertEquals("US", rows.getValue(4).cc)
            assertEquals(1L, rows.getValue(4).asn)
            assertNull(rows.getValue(5).cc)
            // 5 public flows, 1 still without geo (5.5.5.5).
            assertEquals(5L, s.coverage.flowsPublic)
            assertEquals(1L, s.coverage.flowsNoGeo)
            assertEquals(
                2L,
                s
                    .app("org.example.app")
                    .countries
                    .getValue("CH")
                    .flows,
            )

            // Idempotent: a second run changes nothing and asks only what is still missing.
            geo.asked.clear()
            val again = aggregator.completeGeo(FROM, TO)
            assertEquals(listOf(listOf("5.5.5.5")), geo.asked)
            assertEquals(0L, again.flowsUpdated)
        }

    @Test
    fun lookupsGoInBlocksOfAtMost4096() =
        runTest {
            apps()
            val flows = (0 until 5_000).map { i -> flow(dstIp = "11.0.${i / 250}.${i % 250 + 1}") }
            insert(*flows.toTypedArray())

            val result = aggregator.completeGeo(FROM, TO)

            assertEquals(listOf(4096, 904), geo.asked.map { it.size })
            assertEquals(5_000, result.lookedUp)
        }

    @Test
    fun withoutGeoDatabasesNothingIsLookedUpAndTheGapIsDeclared() =
        runTest {
            apps()
            geo.status = GeoDbStatus(country = false, asn = false)
            insert(flow(dstIp = "9.9.9.9"), flow(dstIp = "9.9.9.9", cc = "CH", asn = 1), flow(dstIp = "10.0.0.1"))

            val s = aggregate()

            assertTrue(geo.asked.isEmpty())
            assertEquals(2L, s.coverage.flowsPublic)
            assertEquals(1L, s.coverage.flowsNoGeo)

            // No engine at all: the same.
            val noEngine = SnapshotAggregator(db, null, zone = { zone }, clock = { now })
            assertTrue(noEngine.completeGeo(FROM, TO).skipped)
        }

    @Test
    fun oneEntryPerKeyAcrossUidsAndProfiles() =
        runTest {
            apps()
            db.appDao().insertIgnore(
                listOf(
                    // The same package in profile 10, seen later: its label wins.
                    AppEntity(
                        1_010_050,
                        "org.example.app",
                        "org.example.app",
                        "Example (work)",
                        10,
                        false,
                        FROM + HOUR,
                    ),
                    AppEntity(1_001_000, null, "android.uid.system:1001000", "Android System", 10, true, FROM),
                    AppEntity(1_010_060, null, "org.shared.uid:1010060", "Shared B", 10, false, FROM),
                ),
            )
            insert(
                flow(uid = APP_UID, domain = "www.example.com", versionCode = 41),
                flow(uid = 1_010_050, domain = "www.example.com", versionCode = 41, screenOn = false),
                flow(uid = 1_010_050, domain = "api.example.com", versionCode = 42),
                flow(uid = 1000),
                flow(uid = 1_001_000),
                flow(uid = SHARED_UID, versionCode = 7),
                flow(uid = 1_010_060, versionCode = 7),
                flow(uid = -1, versionCode = 3),
            )

            val s = aggregate()

            assertEquals(listOf("org.example.app", "org.shared.uid"), s.apps.map { it.key }.sorted())
            assertEquals(listOf("android.uid.system:1000", "unknown"), s.system.map { it.key }.sorted())
            val app = s.app("org.example.app")
            assertEquals(3L, app.flows)
            assertEquals("Example (work)", app.label)
            assertEquals(
                listOf(SnapshotVersion(41, "4.1"), SnapshotVersion(42, "4.2")),
                app.versions.sortedBy { it.code },
            )
            assertEquals(
                mapOf("www.example.com" to 2L, "api.example.com" to 1L),
                app.domains.getValue("example.com").hosts,
            )
            assertEquals(2L, s.app("android.uid.system:1000").flows)
            val shared = s.app("org.shared.uid")
            assertEquals(2L, shared.flows)
            // Shared UIDs have no package, so no version name.
            assertEquals(listOf(SnapshotVersion(7, null)), shared.versions)
            assertEquals(listOf(SnapshotVersion(3, null)), s.app("unknown").versions)
        }

    @Test
    fun keysWithoutTheFullUid() =
        runTest {
            db.appDao().insertIgnore(listOf(AppEntity(1_001_051, null, "uid:1001051", "uid:1001051", 10, true, FROM)))
            insert(flow(uid = 1_010_050), flow(uid = 1_001_051), flow(uid = 1_001_052))
            db.appDao().insertIgnore(
                listOf(AppEntity(1_001_052, null, "android.uid.bluetooth:1001052", "Bluetooth", 10, true, FROM)),
            )

            val s = aggregate()

            assertEquals(listOf("uid:10050"), s.apps.map { it.key })
            assertEquals(listOf("android.uid.bluetooth:1052", "uid:1051"), s.system.map { it.key }.sorted())
            assertEquals("Bluetooth", s.app("android.uid.bluetooth:1052").label)
            assertEquals(1L, s.app("uid:1051").flows)
        }

    @Test
    fun stableNames() {
        val f = SnapshotAggregator::stableName
        assertEquals("org.shared.uid", f(1_010_060, "org.shared.uid:1010060"))
        assertEquals("org.shared.uid", f(10_060, "org.shared.uid:10060"))
        assertEquals("android.uid.system:1000", f(1_001_000, "android.uid.system:1001000"))
        assertEquals("android.uid.system:1000", f(1000, "android.uid.system:1000"))
        // Another number is part of the name.
        assertEquals("org.v2:7", f(10_060, "org.v2:7"))
        assertNull(f(10_060, "uid:10060"))
        assertNull(f(10_060, ":10060"))
        assertNull(f(10_060, null))
    }

    @Test
    fun outerNamesFailuresAndScreenPerDomain() =
        runTest {
            apps()
            insert(
                flow(
                    domain = "www.example.com",
                    domainSrc = "sni_outer",
                    dnsName = "img.example.com",
                    up = 1,
                    down = 2,
                ),
                flow(
                    domain = "www.example.com",
                    domainSrc = "sni_outer",
                    dnsName = "a.cdn.example.net",
                    up = 1,
                    down = 2,
                ),
                flow(domain = "www.example.com", domainSrc = "sni_outer", dnsName = "nas.local"),
                flow(domain = "www.example.com", domainSrc = "sni_outer", dnsName = null),
                flow(domain = "www.example.com", closeReason = "dial_failed", screenOn = false, up = 5, down = 0),
                // Still open: not a failure.
                flow(domain = "www.example.com", closeReason = null),
            )

            val d = aggregate().app("org.example.app").domains.getValue("example.com")

            assertEquals(6L, d.flows)
            assertEquals(4L, d.uncertainFlows)
            assertEquals(1L, d.uncertainConfirmedFlows)
            assertEquals(mapOf("example.net" to 1L), d.outerDns)
            assertEquals(1L, d.flowsFailed)
            assertEquals(SnapshotVolume(1, 5, 0), d.screenOff)
            assertEquals(1L, aggregate().app("org.example.app").flowsFailed)
        }

    @Test
    fun localAndAddressNamesStayOnThePhone() =
        runTest {
            apps()
            insert(
                flow(dstIp = "192.168.1.5", domain = "nas.example.com"),
                flow(dstIp = "fd00::5", domain = "printer.example.com", domainSrc = "dns"),
                flow(domain = "printer.local"),
                flow(domain = "router.lan"),
                flow(domain = "nas.home.arpa"),
                flow(domain = "db.internal"),
                flow(domain = "5.1.168.192.in-addr.arpa"),
                flow(domain = "1-2-3-4.github.io"),
                flow(domain = "ec2-11-1-2-3.example.net"),
                flow(domain = "11.1.2.3.example.net"),
                flow(domain = "www.example.net"),
                flow(domain = null, echFront = "front.local", ech = true),
            )

            val app = aggregate().app("org.example.app")

            assertEquals(9L, app.flowsNoDomain)
            assertEquals(1L, app.flowsFrontOnly)
            assertEquals(setOf("example.net"), app.domains.keys)
            val d = app.domains.getValue("example.net")
            assertEquals(3L, d.flows)
            assertEquals(mapOf("www.example.net" to 1L), d.hosts)
            assertEquals(2, d.hostsOmitted)
            assertTrue(app.echFronts.isEmpty())
        }

    @Test
    fun hoursFollowDaylightSavingInRome() =
        runTest {
            apps()
            val from = at("2026-03-28T00:00:00Z")
            val to = at("2026-10-26T00:00:00Z")
            insert(
                // 29 March: 00:30Z = 01:30 CET, 01:30Z = 03:30 CEST (02:xx does not exist).
                flow(startTs = at("2026-03-29T00:30:00Z")),
                flow(startTs = at("2026-03-29T01:30:00Z")),
                // 25 October: 00:30Z = 02:30 CEST, 01:30Z = 02:30 CET (02:xx twice).
                flow(startTs = at("2026-10-25T00:30:00Z")),
                flow(startTs = at("2026-10-25T01:30:00Z")),
            )

            val on =
                aggregator
                    .aggregate(
                        from,
                        to,
                        meta,
                    ).also(::assertInvariants)
                    .app("org.example.app")
                    .hourly.screenOn

            assertEquals(1L, on.flows[1])
            assertEquals(2L, on.flows[2])
            assertEquals(1L, on.flows[3])
            assertEquals(4L, on.flows.sum())
        }

    @Test
    fun theOrganisationGoesOnlyWithItsAsn() =
        runTest {
            apps()
            geo.answers["9.9.9.9"] = GeoAnswer("9.9.9.9", "CH", 19_281, "Quad9")
            insert(
                flow(dstIp = "9.9.9.9", asn = 64_500),
                flow(dstIp = "9.9.9.9", cc = "CH"),
                flow(dstIp = "9.9.9.9", asn = 19_281),
            )

            aggregator.completeGeo(FROM, TO)

            val rows = db.flowDao().bySession(1).associateBy { it.id }
            assertEquals(64_500L, rows.getValue(1).asn)
            assertNull("another ASN keeps no organisation", rows.getValue(1).asOrg)
            assertEquals("Quad9", rows.getValue(2).asOrg)
            assertEquals("Quad9", rows.getValue(3).asOrg)
        }

    @Test
    fun noAddressInTheJson() =
        runTest {
            apps()
            insert(
                flow(dstIp = "203.0.113.77", domain = "198.51.100.23", domainSrc = "http"),
                flow(dstIp = "2001:db8:0:1::77", domain = "2001:db8::99", domainSrc = "sni"),
                flow(dstIp = "9.9.9.9", domain = null, echFront = "192.0.2.55", sniOuter = "192.0.2.55", ech = true),
                flow(
                    dstIp = "::ffff:198.51.100.200",
                    domain = "[2001:db8::5]",
                    domainSrc = "sni_outer",
                    dnsName = "100.64.1.2",
                ),
                flow(uid = -1, dstIp = "fe80::1%wlan0", domain = "www.example.org", dnsName = "203.0.113.99"),
                flow(uid = 1000, dstIp = "192.168.1.1", domain = "router.lan"),
                flow(domain = "ec2-11-22-33-44.compute.example.com"),
                flow(domain = "11-22-33-45.github.io"),
                flow(domain = "a.11.22.33.46.example.org"),
                flow(dstIp = "10.1.2.3", domain = "nas.example.org"),
                flow(domain = "printer.local"),
                flow(
                    domain = "www.example.org",
                    domainSrc = "sni_outer",
                    dnsName = "host-11-22-33-47.example.net",
                ),
                flow(domain = "www.example.org", domainSrc = "sni_outer", dnsName = "11-22-33-48.github.io"),
            )
            geo.answers["9.9.9.9"] = GeoAnswer("9.9.9.9", "CH", 19_281, "Quad9")

            val json = SnapshotCodec.encode(aggregate())

            val ipv4 = Regex("""(?<![0-9.])(?:\d{1,3}\.){3}\d{1,3}(?![0-9.])""")
            val ipv6 = Regex("""(?i)(?<![0-9a-z:])(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}(?![0-9a-z:])""")
            assertNull(ipv4.find(json)?.value, ipv4.find(json))
            assertNull(ipv6.find(json)?.value, ipv6.find(json))
            for (ip in listOf(
                "203.0.113",
                "198.51.100",
                "2001:db8",
                "192.0.2.55",
                "fe80",
                "100.64.1.2",
                "192.168",
                "11-22-33",
            )) {
                assertFalse(ip, json.contains(ip))
            }
            assertNull(Regex("""[0-9]{1,3}[-.][0-9]{1,3}[-.][0-9]{1,3}[-.][0-9]{1,3}""").find(json)?.value)
            for (local in listOf("router", ".local", "nas.", "compute")) assertFalse(local, json.contains(local))
            // Ports, addresses and DNS-cache names have no field in the format.
            for (key in listOf(
                "port",
                "Port",
                "dstIp",
                "dnsName",
                "sniOuter",
                "ip\"",
            )) {
                assertFalse(key, json.contains(key))
            }
            assertTrue(json.contains("www.example.org"))
            assertTrue(json.contains("example.net"))
            assertNotNull(SnapshotCodec.decode(json) as? SnapshotDecodeResult.Ok)
        }

    private class FakeGeo : GeoLookup {
        var status: GeoDbStatus? = GeoDbStatus(country = true, asn = true)
        val answers = HashMap<String, GeoAnswer>()
        val asked = mutableListOf<List<String>>()

        override suspend fun loaded(): GeoDbStatus? = status

        override suspend fun lookup(ips: List<String>): List<GeoAnswer> {
            require(ips.size <= GeoLookup.MAX_BATCH)
            asked += ips
            // Answers out of order and with an extra address: matched by ip, never by position.
            return ips.reversed().mapNotNull { answers[it] } + GeoAnswer("8.8.4.4", "US", 15_169, "Not asked")
        }
    }

    private companion object {
        const val HOUR = 60L * 60 * 1000
        val FROM = at("2026-12-01T00:00:00Z")
        val TO = at("2026-12-08T00:00:00Z")
        const val APP_UID = 10_050
        const val SHARED_UID = 10_060

        /** Public (not a documentation range): names towards it may leave the phone. */
        const val PUBLIC_IP = "11.1.2.3"

        fun at(iso: String): Long = Instant.parse(iso).toEpochMilli()
    }
}
