// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/**
 * Counters returned by [EngineBinding.stats] (docs/ENGINE_API.md, `Stats()`
 * in api.2). Fields the running engine does not send yet keep their default
 * (the `dns*` ones arrive with P5a/P5b, `dot*` with P5c, `geo` with P6).
 * Counters only: never addresses, domains or app names.
 */
@Serializable
public data class EngineStats(
    public val uptimeMs: Long = 0,
    public val tcpActive: Long = 0,
    public val udpActive: Long = 0,
    public val tcpOpened: Long = 0,
    public val udpOpened: Long = 0,
    public val bytesUp: Long = 0,
    public val bytesDown: Long = 0,
    public val dialErrors: Long = 0,
    public val protectErrors: Long = 0,
    public val udpDropped: Long = 0,
    public val nonUnicastDropped: Long = 0,
    public val dialErrorsV4: Long = 0,
    public val dialErrorsV6: Long = 0,
    public val dialErrorsBy: DialErrorsBy = DialErrorsBy(),
    public val networkChanges: Long = 0,
    public val goroutines: Long = 0,
    public val goHeapBytes: Long = 0,
    public val flowsOpened: Long = 0,
    public val uidUnknown: Long = 0,
    /** Events discarded because the engine queue was full: must stay 0 (ADR-040). */
    public val eventsDropped: Long = 0,
    public val dnsQueries: Long = 0,
    public val dnsFailures: Long = 0,
    public val dnsCacheEntries: Long = 0,
    /**
     * `off`, `idle`, `ok` or `failing` ([DotState]); the initial state of
     * the DoT resolver, since `dns_upstream` is never sent at start
     * (finding 47). Null with an engine that does not send it.
     */
    public val dotState: String? = null,
    /** Queries forwarded over DoT (not those refused at once in the 20 s after a failure). */
    public val dotQueries: Long = 0,
    /** DoT queries that failed on every address. */
    public val dotFailures: Long = 0,
    /** Completed TLS handshakes (all full: no session resumption, ADR-079). */
    public val dotHandshakes: Long = 0,
    /** Queries sent in clear because DoT failed and the fallback is on. */
    public val dnsFallbacks: Long = 0,
    /** Which GeoIP databases are loaded; null until the engine sends it (P6). */
    public val geo: GeoDbStatus? = null,
) {
    public companion object {
        /** Returns null for malformed JSON or values of the wrong type. */
        public fun parseOrNull(json: String): EngineStats? =
            try {
                EngineJson.decodeFromString(serializer(), json)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}

/** Failed dials by errno class; the classes add up to `dialErrors`. */
@Serializable
public data class DialErrorsBy(
    public val refused: Long = 0,
    public val timeout: Long = 0,
    public val unreachable: Long = 0,
    /** `EPERM`/`EACCES`: GrapheneOS Network permission or `ACCESS_LOCAL_NETWORK`. */
    public val permission: Long = 0,
    public val other: Long = 0,
)

@Serializable
public data class GeoDbStatus(
    public val country: Boolean = false,
    public val asn: Boolean = false,
)

/**
 * Metadata returned by `LoadGeoDB` (docs/ENGINE_API.md):
 * `{"kind":"country","type":"DBIP-Country-Lite","buildEpoch":1764547200,"ipVersion":6}`.
 * [buildEpoch] is in seconds; DB-IP builds its monthly release on the first day.
 */
@Serializable
public data class GeoDbMetadata(
    public val kind: String = "",
    public val type: String = "",
    public val buildEpoch: Long = 0,
    public val ipVersion: Int = 0,
) {
    public companion object {
        /** Returns null for malformed JSON or values of the wrong type. */
        public fun parseOrNull(json: String): GeoDbMetadata? =
            try {
                EngineJson.decodeFromString(serializer(), json)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}
