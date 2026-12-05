// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model.snapshot

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotCodecTest {
    /** Encodes without the canonical step, defaults included (the `format` field). */
    private val lenient = Json { encodeDefaults = true }

    private fun hours(vararg pairs: Pair<Int, Long>): List<Long> {
        val list = MutableList(24) { 0L }
        for ((h, v) in pairs) list[h] = v
        return list
    }

    private val sample =
        SnapshotV1(
            name = "Pixel pulito - dic 2026",
            createdTs = 1_765_000_000_000,
            period = SnapshotPeriod(1_764_400_000_000, 1_765_000_000_000),
            coverage = SnapshotCoverage(595_000_000, 600_000_000, 3, flows = 900, flowsPublic = 880, flowsNoGeo = 2),
            os = SnapshotOs("GrapheneOS", "17", 37, "2026111801", "2026-11-05"),
            producer = SnapshotProducer("0.2.0", "engine/0.2.0+api.2", SnapshotGeoVersions("2026-11", "2026-11")),
            userId = 0,
            apps =
                listOf(
                    SnapshotApp(
                        packageName = "app.vanadium.browser",
                        label = "Vanadium",
                        system = true,
                        versions = listOf(SnapshotVersion(2, "b"), SnapshotVersion(1, "a")),
                        flows = 812,
                        up = 1_200_000,
                        down = 54_000_000,
                        flowsNoDomain = 3,
                        flowsFailed = 40,
                        flowsEch = 500,
                        flowsFrontOnly = 2,
                        foreground = SnapshotVolume(700, 1_000_000, 50_000_000),
                        background = SnapshotVolume(100, 200_000, 4_000_000),
                        domains =
                            mapOf(
                                "grapheneos.org" to
                                    SnapshotDomain(
                                        flows = 20,
                                        up = 1200,
                                        down = 54_000,
                                        flowsFailed = 1,
                                        screenOff = SnapshotVolume(3, 30, 300),
                                        uncertainFlows = 2,
                                        uncertainConfirmedFlows = 1,
                                        outerDns = mapOf("cloudflare.com" to 1L),
                                        dnsFlows = 1,
                                        hosts = mapOf("releases.grapheneos.org" to 15L, "grapheneos.org" to 5L),
                                        hostsOmitted = 2,
                                    ),
                                "example.com" to
                                    SnapshotDomain(flows = 1, up = 1, down = 1, hosts = mapOf("example.com" to 1L)),
                            ),
                        echFronts = mapOf("cloudflare-ech.com" to SnapshotVolume(5, 10, 20)),
                        asns =
                            mapOf(
                                "64500" to SnapshotAsn("Example Org", 20, 1200, 54_000),
                                "13335" to SnapshotAsn(null, 1, 1, 1),
                            ),
                        countries = mapOf("CA" to SnapshotVolume(20, 1200, 54_000)),
                        hourly =
                            SnapshotHourly(
                                screenOn = SnapshotHours(hours(9 to 10), hours(9 to 1000), hours(9 to 50_000)),
                                screenOff = SnapshotHours(hours(3 to 2), hours(3 to 200), hours(3 to 4000)),
                            ),
                    ),
                ),
            system =
                listOf(
                    SnapshotApp(name = SnapshotV1.UNKNOWN_NAME, system = true, flows = 1),
                    SnapshotApp(
                        name = "android.uid.system:1000",
                        label = "Android System",
                        system = true,
                        flows = 4,
                    ),
                ),
        )

    private fun ok(result: SnapshotDecodeResult): SnapshotV1 {
        assertTrue("$result", result is SnapshotDecodeResult.Ok)
        return (result as SnapshotDecodeResult.Ok).snapshot
    }

    private fun failed(result: SnapshotDecodeResult): SnapshotError = (result as SnapshotDecodeResult.Failed).error

    @Test
    fun roundTripIsIdentical() {
        val text = SnapshotCodec.encode(sample)
        val decoded = ok(SnapshotCodec.decode(text.toByteArray()))

        assertEquals(SnapshotCodec.canonical(sample), decoded)
        assertEquals(text, SnapshotCodec.encode(decoded))
        assertTrue(text.contains("\"format\": \"hopwatch-snapshot-v1\""))
        assertTrue(text.contains("\"package\": \"app.vanadium.browser\""))
    }

    @Test
    fun encodingIsCanonical() {
        val shuffled =
            sample.copy(
                apps =
                    sample.apps.map {
                        it.copy(
                            domains =
                                it.domains.entries.reversed().associate { e ->
                                    e.toPair()
                                },
                        )
                    },
                system = sample.system.reversed(),
            )
        assertEquals(SnapshotCodec.encode(sample), SnapshotCodec.encode(shuffled))
        val app = ok(SnapshotCodec.decode(SnapshotCodec.encode(sample))).apps.single()
        assertEquals(listOf(1L, 2L), app.versions.map { it.code })
        assertEquals(
            listOf("grapheneos.org", "releases.grapheneos.org"),
            app.domains
                .getValue("grapheneos.org")
                .hosts.keys
                .toList(),
        )
        // ASN keys in numeric order.
        assertEquals(listOf("13335", "64500"), app.asns.keys.toList())
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val tree = Json.parseToJsonElement(SnapshotCodec.encode(sample)).jsonObject
        val extended =
            JsonObject(
                tree +
                    mapOf(
                        "companies" to buildJsonObject { put("x", JsonPrimitive(1)) },
                        "futureFlag" to JsonPrimitive(true),
                    ),
            )
        val decoded = ok(SnapshotCodec.decode(extended.toString()))
        assertEquals(SnapshotCodec.canonical(sample), decoded)
        // Dropped on the next encoding.
        assertTrue(!SnapshotCodec.encode(decoded).contains("futureFlag"))
    }

    @Test
    fun minorVersionsOfV1AreRead() {
        val text = SnapshotCodec.encode(sample).replace("hopwatch-snapshot-v1", "hopwatch-snapshot-v1.3")
        assertEquals(sample.name, ok(SnapshotCodec.decode(text)).name)
    }

    @Test
    fun minimalV1IsRead() {
        val text =
            """{"format":"hopwatch-snapshot-v1","name":"x","createdTs":1,"period":{"from":0,"to":1},
               "coverage":{"vpnActiveMs":0,"periodMs":1,"sessions":0},"os":{"name":"Android","release":"10","sdk":29},
               "producer":{"app":"0.2.0"},"userId":0}"""
        val s = ok(SnapshotCodec.decode(text))
        assertEquals(emptyList<SnapshotApp>(), s.apps)
        assertEquals(0L, s.coverage.flowsNoGeo)
    }

    @Test
    fun wrongFormatsAreRefused() {
        assertEquals(SnapshotError.NOT_JSON, failed(SnapshotCodec.decode("not json")))
        assertEquals(SnapshotError.NOT_JSON, failed(SnapshotCodec.decode(byteArrayOf(0xC3.toByte(), 0x28))))
        assertEquals(SnapshotError.NOT_A_SNAPSHOT, failed(SnapshotCodec.decode("[1,2,3]")))
        assertEquals(SnapshotError.NOT_A_SNAPSHOT, failed(SnapshotCodec.decode("""{"name":"x"}""")))
        assertEquals(SnapshotError.NOT_A_SNAPSHOT, failed(SnapshotCodec.decode("""{"format":"other-v1"}""")))
        assertEquals(
            SnapshotError.NOT_A_SNAPSHOT,
            failed(SnapshotCodec.decode("""{"format":"hopwatch-snapshot-v0"}""")),
        )
        assertEquals(
            SnapshotError.NOT_A_SNAPSHOT,
            failed(SnapshotCodec.decode("""{"format":"hopwatch-snapshot-v1x"}""")),
        )
        assertEquals(SnapshotError.NOT_A_SNAPSHOT, failed(SnapshotCodec.decode("""{"format":1}""")))
        // v10 starts with "hopwatch-snapshot-v1" but is a newer major version.
        assertEquals(
            SnapshotError.NEWER_VERSION,
            failed(SnapshotCodec.decode("""{"format":"hopwatch-snapshot-v10"}""")),
        )
        val v2 = SnapshotCodec.encode(sample).replace("hopwatch-snapshot-v1", "hopwatch-snapshot-v2")
        assertEquals(SnapshotError.NEWER_VERSION, failed(SnapshotCodec.decode(v2)))
        assertEquals(SnapshotError.INVALID, failed(SnapshotCodec.decode("""{"format":"hopwatch-snapshot-v1"}""")))
    }

    @Test
    fun tooLargeIsRefusedBeforeParsing() {
        val big = ByteArray(SnapshotCodec.MAX_BYTES + 1) { ' '.code.toByte() }
        assertEquals(SnapshotError.TOO_LARGE, failed(SnapshotCodec.decode(big)))
        // Exactly the limit is still parsed (and is not a snapshot).
        val limit = ByteArray(SnapshotCodec.MAX_BYTES) { ' '.code.toByte() }
        assertEquals(SnapshotError.NOT_JSON, failed(SnapshotCodec.decode(limit)))
    }

    @Test
    fun deepNestingIsRefusedBeforeParsing() {
        assertEquals(
            SnapshotError.NOT_A_SNAPSHOT,
            failed(SnapshotCodec.decode("[".repeat(200_000) + "]".repeat(200_000))),
        )
        val deep = """{"format":"hopwatch-snapshot-v1","x":""" + "{\"a\":".repeat(40) + "1" + "}".repeat(41)
        assertEquals(SnapshotError.NOT_A_SNAPSHOT, failed(SnapshotCodec.decode(deep)))
        // 32 levels are still read (and the unknown field ignored).
        val ok = SnapshotCodec.encode(sample).replaceFirst("{", "{\"x\":" + "[".repeat(31) + "]".repeat(31) + ",")
        assertEquals(sample.name, ok(SnapshotCodec.decode(ok)).name)
    }

    @Test
    fun aHugeNumericArrayIsRefusedBeforeParsing() {
        // About 20 MB of "1,": ten million tokens in an unknown field.
        val head = """{"format":"hopwatch-snapshot-v1","x":["""
        val body = StringBuilder(SnapshotCodec.MAX_BYTES).append(head)
        while (body.length < SnapshotCodec.MAX_BYTES - 16) body.append("1,")
        body.append("1]}")
        assertEquals(SnapshotError.TOO_LARGE, failed(SnapshotCodec.decode(body.toString().toByteArray())))
    }

    @Test
    fun theFormatIsOnlyTheTopLevelKey() {
        assertEquals(
            SnapshotError.NOT_A_SNAPSHOT,
            failed(SnapshotCodec.decode("""{"x":{"format":"hopwatch-snapshot-v1"}}""")),
        )
        assertEquals(
            SnapshotError.NOT_A_SNAPSHOT,
            failed(SnapshotCodec.decode("""{"x":"format","y":"hopwatch-snapshot-v1"}""")),
        )
        assertEquals(SnapshotError.NOT_JSON, failed(SnapshotCodec.decode(SnapshotCodec.encode(sample) + " {}")))
        assertEquals(SnapshotError.NOT_JSON, failed(SnapshotCodec.decode("""{"format":"hopwatch-snapshot-v1""")))
    }

    @Test
    fun duplicateAppsAreRefused() {
        val app = sample.apps.single()
        val twice = sample.copy(apps = listOf(app, app.copy(label = "again")))
        assertEquals(
            SnapshotError.INVALID,
            failed(SnapshotCodec.decode(lenient.encodeToString(SnapshotV1.serializer(), twice))),
        )
        val system = sample.copy(system = sample.system + sample.system.first())
        assertEquals(
            SnapshotError.INVALID,
            failed(SnapshotCodec.decode(lenient.encodeToString(SnapshotV1.serializer(), system))),
        )
        // The same key in apps and in system is two sections, not a duplicate.
        val both = sample.copy(system = sample.system + app.copy(system = true))
        assertTrue(
            SnapshotCodec.decode(lenient.encodeToString(SnapshotV1.serializer(), both)) is SnapshotDecodeResult.Ok,
        )
    }

    @Test
    fun namesMustBeDnsNames() {
        val app = sample.apps.single()
        val domain = app.domains.getValue("example.com")
        val bad =
            listOf(
                app.copy(domains = mapOf("Example.COM" to domain)),
                app.copy(domains = mapOf("192.0.2.1" to domain)),
                app.copy(domains = mapOf("bad name.com" to domain)),
                app.copy(domains = mapOf("example.com" to domain.copy(hosts = mapOf("a\u202Eb.com" to 1L)))),
                app.copy(domains = mapOf("example.com" to domain.copy(outerDns = mapOf("[2001:db8::1]" to 1L)))),
                app.copy(domains = mapOf("example.com" to domain.copy(hosts = mapOf("example.com" to -1L)))),
                app.copy(echFronts = mapOf("front.example." to SnapshotVolume(1, 1, 1))),
            )
        for (a in bad) {
            val text = lenient.encodeToString(SnapshotV1.serializer(), sample.copy(apps = listOf(a)))
            assertEquals(a.domains.keys.toString(), SnapshotError.INVALID, failed(SnapshotCodec.decode(text)))
        }
    }

    @Test
    fun controlAndFormatCharactersAreRemoved() {
        val app = sample.apps.single()
        val tricky =
            sample.copy(
                name = "Pixel\u202E txt.exe\u0085",
                apps =
                    listOf(
                        app.copy(label = "Van\u200Badium\u2066", versions = listOf(SnapshotVersion(1, "1.0\u202D"))),
                    ),
            )
        val s = ok(SnapshotCodec.decode(lenient.encodeToString(SnapshotV1.serializer(), tricky)))
        assertEquals("Pixel txt.exe", s.name)
        assertEquals("Vanadium", s.apps.single().label)
        assertEquals(
            "1.0",
            s.apps
                .single()
                .versions
                .single()
                .name,
        )
        assertEquals("Pixel txt.exe", SnapshotCodec.cleanText("Pixel\u202E txt.exe\u0085"))
    }

    @Test
    fun valuesOutOfRangeAreRefused() {
        val app = sample.apps.single()
        val bad =
            listOf(
                sample.copy(createdTs = -1),
                sample.copy(period = SnapshotPeriod(10, 5)),
                sample.copy(coverage = sample.coverage.copy(vpnActiveMs = -1)),
                sample.copy(os = sample.os.copy(sdk = 0)),
                sample.copy(userId = -1),
                sample.copy(name = "x".repeat(SnapshotCodec.MAX_NAME_LENGTH + 1)),
                sample.copy(apps = listOf(app.copy(up = -5))),
                sample.copy(apps = listOf(app.copy(packageName = null, name = null))),
                sample.copy(apps = listOf(app.copy(countries = mapOf("Italy" to SnapshotVolume(1, 1, 1))))),
                sample.copy(apps = listOf(app.copy(asns = mapOf("AS64500" to SnapshotAsn(null, 1, 1, 1))))),
                sample.copy(apps = listOf(app.copy(asns = mapOf("4294967296" to SnapshotAsn(null, 1, 1, 1))))),
                sample.copy(apps = listOf(app.copy(domains = mapOf("x.org" to SnapshotDomain(flows = -1))))),
                sample.copy(
                    apps = listOf(app.copy(hourly = SnapshotHourly(screenOn = SnapshotHours(flows = listOf(1L))))),
                ),
                sample.copy(apps = listOf(app.copy(versions = listOf(SnapshotVersion(-1))))),
                sample.copy(apps = listOf(app.copy(flowsFrontOnly = -1))),
                sample.copy(apps = listOf(app.copy(domains = mapOf("x.org" to SnapshotDomain(flowsFailed = -1))))),
                sample.copy(
                    apps =
                        listOf(
                            app.copy(
                                domains =
                                    mapOf("x.org" to SnapshotDomain(screenOff = SnapshotVolume(-1))),
                            ),
                        ),
                ),
                sample.copy(
                    apps =
                        listOf(
                            app.copy(
                                domains =
                                    mapOf("x.org" to SnapshotDomain(uncertainConfirmedFlows = -1)),
                            ),
                        ),
                ),
            )
        for (s in bad) {
            // Encoded without the canonical step's validation, then read back.
            val text = lenient.encodeToString(SnapshotV1.serializer(), s)
            assertEquals(s.toString().take(120), SnapshotError.INVALID, failed(SnapshotCodec.decode(text)))
        }
        val overflow = SnapshotCodec.encode(sample).replace("\"flows\": 812", "\"flows\": 1e30")
        assertEquals(SnapshotError.INVALID, failed(SnapshotCodec.decode(overflow)))
        val wrongType = SnapshotCodec.encode(sample).replace("\"flows\": 812", "\"flows\": \"many\"")
        assertEquals(SnapshotError.INVALID, failed(SnapshotCodec.decode(wrongType)))
    }

    @Test
    fun byteOrderMarkIsAccepted() {
        val withBom = "\uFEFF" + SnapshotCodec.encode(sample)
        assertEquals(0xFEFF, withBom[0].code)
        assertEquals(sample.name, ok(SnapshotCodec.decode(withBom)).name)
        val bytes =
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + SnapshotCodec.encode(sample).toByteArray()
        assertEquals(sample.name, ok(SnapshotCodec.decode(bytes)).name)
    }

    @Test
    fun aNewerMinorVersionIsSavedAsV1() {
        val newer = SnapshotCodec.encode(sample).replace(SnapshotV1.FORMAT, "hopwatch-snapshot-v1.3")
        assertTrue(newer.contains("hopwatch-snapshot-v1.3"))
        assertEquals(SnapshotV1.FORMAT, ok(SnapshotCodec.decode(newer)).format)
    }
}
