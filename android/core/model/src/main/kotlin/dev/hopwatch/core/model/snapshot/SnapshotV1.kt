// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model.snapshot

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Reference snapshot, format `hopwatch-snapshot-v1` (card 11, ADR-046):
 * aggregates only. No IP address (of the device or of a destination), no
 * port, no single flow or its time, no DNS query, no ECH public name table,
 * no device identifier, no network data. Byte and flow counters, never
 * fractions. Frozen at the merge of P10a (docs/plans/M1.md): later changes
 * are added fields (v1 stays readable, unknown fields are ignored) or a v2
 * that still reads v1.
 *
 * Timestamps in ms since the Unix epoch (UTC). Map keys: eTLD+1 for
 * [SnapshotApp.domains] and [SnapshotDomain.outerDns], full names for
 * [SnapshotDomain.hosts] and [SnapshotApp.echFronts] (lowercase ASCII,
 * punycode), the AS number in decimal for [SnapshotApp.asns], ISO 3166-1
 * alpha-2 for [SnapshotApp.countries].
 *
 * Names are shared only when they are public: a name of a flow towards a
 * private or special address, a name whose TLD is not in the ICANN section
 * of the Public Suffix List (`.local`, `.lan`, `.internal`, the default rule)
 * or under `.arpa`, and a domain key with an IPv4 address written in it
 * (`1-2-3-4.nip.io`) count as flows without a name; a host with an IPv4
 * written in it (`ec2-1-2-3-4.compute.amazonaws.com`) stays out of
 * [SnapshotDomain.hosts] (counted in [SnapshotDomain.hostsOmitted]).
 *
 * Every app appears once per section: [SnapshotApp.key] is unique in
 * [apps] and in [system], and is the same on every device and profile.
 */
@Serializable
data class SnapshotV1(
    val format: String = FORMAT,
    /** Chosen by the user. */
    val name: String,
    val createdTs: Long,
    val period: SnapshotPeriod,
    val coverage: SnapshotCoverage,
    val os: SnapshotOs,
    val producer: SnapshotProducer,
    /** Android profile of the recording (`uid / 100000`). */
    val userId: Int,
    /** App UIDs (>= 10000 in the profile), with or without a package; one entry per [SnapshotApp.key]. */
    val apps: List<SnapshotApp> = emptyList(),
    /** System UIDs (< 10000 in the profile) and flows whose UID is unknown (`name: "unknown"`). */
    val system: List<SnapshotApp> = emptyList(),
) {
    companion object {
        const val FORMAT: String = "hopwatch-snapshot-v1"
        const val MAJOR_VERSION: Int = 1

        /** [SnapshotApp.name] of the flows the engine could not attribute (UID -1). */
        const val UNKNOWN_NAME: String = "unknown"
    }
}

/**
 * The period aggregated: flows started in [from, to), with all their bytes
 * up to the creation of the snapshot (a flow still open counts what it moved
 * so far).
 */
@Serializable
data class SnapshotPeriod(
    val from: Long,
    val to: Long,
)

/**
 * How much of the period the capture saw.
 * - [vpnActiveMs]: time with the VPN on inside the period (sum of the sessions);
 *   [periodMs] = `to - from`; [sessions]: VPN runs overlapping the period.
 * - [flows]: flows aggregated; [flowsPublic]: those towards a public address
 *   (the only ones that can have a country and an ASN); [flowsNoGeo]: public
 *   ones still without country or ASN after the completion with `LookupGeo`
 *   (GeoIP database not loaded, or address not in it).
 */
@Serializable
data class SnapshotCoverage(
    val vpnActiveMs: Long,
    val periodMs: Long,
    val sessions: Int,
    val flows: Long = 0,
    val flowsPublic: Long = 0,
    val flowsNoGeo: Long = 0,
)

/**
 * `name`: `GrapheneOS` or `Android`; `build`: `Build.VERSION.INCREMENTAL`,
 * only on GrapheneOS (its public release number; on other ROMs it can
 * identify a device build); `securityPatch`: `YYYY-MM-DD`.
 */
@Serializable
data class SnapshotOs(
    val name: String,
    val release: String,
    val sdk: Int,
    val build: String? = null,
    val securityPatch: String? = null,
)

/** Versions of HopWatch, of the engine and of the GeoIP databases used. */
@Serializable
data class SnapshotProducer(
    val app: String,
    val engine: String? = null,
    /** Absent when no GeoIP database was loaded at the creation. */
    val geo: SnapshotGeoVersions? = null,
)

/** Release month (`YYYY-MM`) of each GeoIP database; a field is absent when that database was not loaded. */
@Serializable
data class SnapshotGeoVersions(
    val country: String? = null,
    val asn: String? = null,
)

/**
 * The traffic of one UID in the period.
 * - Identity ([key]): [packageName] for an app with a single package;
 *   otherwise [name]: the shared user id without the UID suffix
 *   (`org.example.shared`), for system UIDs with the app id
 *   (`android.uid.system:1000`), `uid:<app id>` when nothing else is known,
 *   `unknown` for UID -1. UIDs with the same key are merged.
 * - [flowsNoDomain]: flows without a shareable name (none, an IP literal, a
 *   local name, a private destination); [flowsFrontOnly]: those of them whose
 *   only name is an ECH front (in [echFronts]); [flowsFailed]: failed dials
 *   (`dial_failed`; an open flow is not failed); [flowsEch]: ClientHello
 *   with the ECH extension (real ECH or GREASE).
 * - [foreground]/[background]: flows started with the app in the foreground
 *   or not (`appForeground`, only with "Usage access"); the rest is unknown.
 * - [echFronts]: outer names recognised as ECH fronts, usually not the
 *   destination (ADR-066, ADR-075).
 * - [hourly]: by local hour of the flow start (time zone of the device at
 *   the creation, not written in the file), split by screen state at the start.
 */
@Serializable
data class SnapshotApp(
    @SerialName("package") val packageName: String? = null,
    val name: String? = null,
    val label: String? = null,
    val system: Boolean = false,
    val versions: List<SnapshotVersion> = emptyList(),
    val flows: Long = 0,
    val up: Long = 0,
    val down: Long = 0,
    val flowsNoDomain: Long = 0,
    val flowsFailed: Long = 0,
    val flowsEch: Long = 0,
    val flowsFrontOnly: Long = 0,
    val foreground: SnapshotVolume? = null,
    val background: SnapshotVolume? = null,
    val domains: Map<String, SnapshotDomain> = emptyMap(),
    val echFronts: Map<String, SnapshotVolume> = emptyMap(),
    val asns: Map<String, SnapshotAsn> = emptyMap(),
    val countries: Map<String, SnapshotVolume> = emptyMap(),
    val hourly: SnapshotHourly = SnapshotHourly(),
) {
    /** The key that identifies the app across snapshots. */
    val key: String get() = packageName ?: name.orEmpty()
}

/** A version seen in a flow of the period (`versionCode`, `versionName`). */
@Serializable
data class SnapshotVersion(
    val code: Long,
    val name: String? = null,
)

@Serializable
data class SnapshotVolume(
    val flows: Long = 0,
    val up: Long = 0,
    val down: Long = 0,
)

/**
 * One registrable domain (eTLD+1, or the name itself when it is a public suffix).
 * - [flowsFailed]: failed dials; [screenOff]: the flows started with the screen off.
 * - [uncertainFlows]: flows named by the outer name of an ECH ClientHello
 *   (`domainSrc = sni_outer`): usually the real name, sometimes a front;
 *   [uncertainConfirmedFlows]: those of them whose address the DNS cache
 *   also maps to this domain; [outerDns]: for the others, the domain the DNS
 *   cache gives for the address (eTLD+1 → flows).
 * - [dnsFlows]: flows named only by the DNS cache (`domainSrc = dns`): the
 *   name is inferred from the address, which several sites may share.
 * - [hosts]: full names seen → flows, the [MAX_HOSTS] most used;
 *   [hostsOmitted]: the other names (beyond the cap, or with an address in them).
 */
@Serializable
data class SnapshotDomain(
    val flows: Long = 0,
    val up: Long = 0,
    val down: Long = 0,
    val flowsFailed: Long = 0,
    val screenOff: SnapshotVolume? = null,
    val uncertainFlows: Long = 0,
    val uncertainConfirmedFlows: Long = 0,
    val outerDns: Map<String, Long> = emptyMap(),
    val dnsFlows: Long = 0,
    val hosts: Map<String, Long> = emptyMap(),
    val hostsOmitted: Int = 0,
) {
    companion object {
        const val MAX_HOSTS: Int = 100
    }
}

@Serializable
data class SnapshotAsn(
    val org: String? = null,
    val flows: Long = 0,
    val up: Long = 0,
    val down: Long = 0,
)

@Serializable
data class SnapshotHourly(
    val screenOn: SnapshotHours = SnapshotHours(),
    val screenOff: SnapshotHours = SnapshotHours(),
)

/** 24 values each, index = local hour of the flow start (0..23). */
@Serializable
data class SnapshotHours(
    val flows: List<Long> = ZERO_HOURS,
    val up: List<Long> = ZERO_HOURS,
    val down: List<Long> = ZERO_HOURS,
) {
    companion object {
        const val HOURS: Int = 24
        val ZERO_HOURS: List<Long> = List(HOURS) { 0L }
    }
}
