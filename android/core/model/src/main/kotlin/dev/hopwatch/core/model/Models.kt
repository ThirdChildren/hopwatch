// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model

/**
 * One TCP or UDP flow as stored (docs/DATA_MODEL.md, `flows`). Timestamps in
 * ms since the Unix epoch (UTC); byte counters are the last absolute values
 * reported by the engine.
 */
data class Flow(
    val id: Long,
    val sessionId: Long,
    /** [Uids.UNKNOWN] when the engine found no owner. */
    val uid: Int,
    val appVersionCode: Long?,
    /** 6 = TCP, 17 = UDP. */
    val proto: Int,
    val srcPort: Int,
    val dstIp: String,
    val dstPort: Int,
    val domain: String?,
    val domainSource: DomainSource,
    /** Name of the engine's IP→name cache, kept even when [domain] comes from elsewhere (ADR-075). */
    val dnsName: String?,
    val alpn: String?,
    val ech: Boolean,
    /** Outer `server_name` of an ECH ClientHello, front or not (ADR-075). */
    val sniOuter: String?,
    /** Outer name of an ECH ClientHello known as an ECH front: usually not the destination (ADR-066, ADR-075). */
    val echFront: String?,
    val countryCode: String?,
    val asn: Long?,
    val asOrg: String?,
    val startTs: Long,
    /** Null while the flow is open. */
    val endTs: Long?,
    val bytesUp: Long,
    val bytesDown: Long,
    val screenOn: Boolean,
    /** Null without "usage access" (ADR-045). */
    val appForeground: Boolean?,
    val upstream: String,
    val closeReason: CloseReason?,
    val dialError: String?,
) {
    val isOpen: Boolean get() = endTs == null

    companion object {
        const val PROTO_TCP: Int = 6
        const val PROTO_UDP: Int = 17
        const val UPSTREAM_DIRECT: String = "direct"
    }
}

/** One DNS answer (docs/DATA_MODEL.md, `dns_queries`). */
data class DnsQuery(
    val id: Long,
    val sessionId: Long,
    val ts: Long,
    val qname: String,
    val qtype: String,
    val rcode: Int,
    val answers: List<String>,
    val ttl: Long,
    /** The attributed UID, null when [uidSource] is [DnsUidSource.NONE]. */
    val uid: Int?,
    val uidSource: DnsUidSource,
    /** `fake` or `passive`. */
    val via: String,
    /** `dot`, `network`, `fallback` or null (ADR-051). */
    val upstream: String?,
    /** `resolver`, `engine` or `block` (ADR-051). */
    val origin: String,
    val latencyMs: Long?,
)

/**
 * The app behind a UID (docs/DATA_MODEL.md, `apps`). [packageName] is null
 * for system UIDs and for UIDs shared by several packages (`sharedUserId`):
 * then [name] is `PackageManager.getNameForUid` (`android.uid.system:1000`).
 * UID -1 has no row: the UI shows it as an unknown app.
 */
data class App(
    val uid: Int,
    val packageName: String?,
    val name: String,
    val label: String,
    val userId: Int,
    val isSystem: Boolean,
    val firstSeen: Long,
)

/** One run of the engine (docs/DATA_MODEL.md, `sessions`). */
data class Session(
    val id: Long,
    val startTs: Long,
    val endTs: Long?,
    val engineVersion: String,
    val appVersionName: String,
    val endReason: SessionEndReason?,
)
