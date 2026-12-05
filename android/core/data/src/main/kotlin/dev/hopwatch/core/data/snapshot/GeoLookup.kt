// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.snapshot

import dev.hopwatch.core.engine.GeoDbStatus
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Country and ASN of one address, as answered by the engine's `LookupGeo` (ADR-043). */
data class GeoAnswer(
    val ip: String,
    val cc: String?,
    val asn: Long?,
    val org: String?,
)

/**
 * GeoIP lookups for the flows without geo (finding 22 of docs/plans/M1.md
 * §13): the GeoIP databases are loaded one kind at a time, so a flow opened
 * in between may have only `cc` or only `asn`, and a flow opened before any
 * load has neither. Local lookups only: nothing leaves the phone.
 */
interface GeoLookup {
    /** Which databases are loaded now; null when the engine cannot tell. */
    suspend fun loaded(): GeoDbStatus?

    /** At most [MAX_BATCH] addresses; answers are matched on [GeoAnswer.ip], never by position. */
    suspend fun lookup(ips: List<String>): List<GeoAnswer>

    companion object {
        /** `LookupGeo` takes at most 4096 addresses per call (docs/ENGINE_API.md). */
        const val MAX_BATCH: Int = 4096
    }
}

/**
 * [GeoLookup] on the engine API: [lookupJson] is `LookupGeo` (JSON array of
 * addresses → JSON array of objects), [status] the `geo` of `Stats()`, which
 * the engine fills even when it is stopped.
 */
class EngineGeoLookup(
    private val lookupJson: suspend (String) -> String,
    private val status: suspend () -> GeoDbStatus?,
) : GeoLookup {
    override suspend fun loaded(): GeoDbStatus? = status()

    override suspend fun lookup(ips: List<String>): List<GeoAnswer> {
        if (ips.isEmpty()) return emptyList()
        require(ips.size <= GeoLookup.MAX_BATCH) { "too many addresses" }
        val request = JsonArray(ips.map(::JsonPrimitive)).toString()
        return parse(lookupJson(request))
    }

    companion object {
        private val ISO_COUNTRY = Regex("^[A-Z]{2}$")
        private const val MAX_ASN = 4_294_967_295L

        /** Malformed elements are skipped; a malformed answer is an empty list. */
        fun parse(json: String): List<GeoAnswer> {
            val array =
                try {
                    Json.parseToJsonElement(json) as? JsonArray
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                } ?: return emptyList()
            return array.mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                val ip = (o["ip"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
                val cc = (o["cc"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(ISO_COUNTRY::matches)
                val asn = (o["asn"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it in 0..MAX_ASN }
                val org = (o["org"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                GeoAnswer(ip, cc, asn, org)
            }
        }
    }
}
