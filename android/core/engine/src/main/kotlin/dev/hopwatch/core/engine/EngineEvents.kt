// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * An event delivered through [EngineEventSink.onEvents] (docs/ENGINE_API.md,
 * "Eventi", api.2). These types are the wire format of the API; the domain
 * models live in `:core:model`.
 */
public sealed interface EngineEvent {
    /** Milliseconds since the Unix epoch (UTC). */
    public val ts: Long
}

/** `engine_error` event. With [fatal] the engine has already stopped itself and the VPN must stop. */
@Serializable
public data class EngineError(
    override val ts: Long,
    @SerialName("code") public val rawCode: String,
    public val fatal: Boolean = false,
    public val msg: String = "",
) : EngineEvent {
    public val code: EngineErrorCode get() = EngineErrorCode.fromWire(rawCode)
}

public enum class EngineErrorCode(
    internal val wire: String,
) {
    TUN_READ("tun_read"),
    TUN_WRITE("tun_write"),
    PANIC("panic"),
    PROTECT("protect"),
    STACK("stack"),
    UNKNOWN(""),
    ;

    internal companion object {
        fun fromWire(value: String): EngineErrorCode =
            entries.firstOrNull { it != UNKNOWN && it.wire == value } ?: UNKNOWN
    }
}

/**
 * One side of a flow as written by the engine: `203.0.113.53:443` or
 * `[2001:db8::1]:443` (IPv6 in brackets, optionally with a `%zone`). [ip] is
 * kept as the literal text: it is never resolved.
 */
public data class FlowEndpoint(
    public val ip: String,
    public val port: Int,
) {
    public companion object {
        private const val MAX_PORT = 65_535

        /** Returns null unless [raw] is `ip:port` or `[ip]:port` with a port in 0..65535. */
        public fun parse(raw: String): FlowEndpoint? {
            val colon = raw.lastIndexOf(':')
            if (colon <= 0 || colon == raw.length - 1) return null
            val port = raw.substring(colon + 1).takeIf { p -> p.all { it in '0'..'9' } && p.length <= 5 }
            val portValue = port?.toInt()?.takeIf { it <= MAX_PORT } ?: return null
            val host = raw.substring(0, colon)
            val ip =
                if (host.startsWith('[')) {
                    if (!host.endsWith(']') || host.length < 3) return null
                    host.substring(1, host.length - 1).takeIf { ':' in it }
                } else {
                    host.takeIf { ':' !in it && '[' !in it && ']' !in it }
                } ?: return null
            if (ip.any { it.isWhitespace() }) return null
            return FlowEndpoint(ip, portValue)
        }
    }
}

/**
 * Where the flow name comes from (`domainSrc`). Priority, applied by the
 * engine: SNI > HTTP > SNI_OUTER > DNS (ADR-075, which changes ADR-066).
 */
public enum class DomainSource(
    internal val wire: String,
) {
    SNI("sni"),
    HTTP("http"),
    DNS("dns"),

    /**
     * Outer `server_name` of a ClientHello with ECH that is not a known ECH
     * front: it names the flow like a plain SNI and wins over a name from
     * DNS (with ECH GREASE, the common case, it is the real name; ADR-075).
     */
    SNI_OUTER("sni_outer"),
    NONE("none"),

    /** A source added by a later milestone (`quic` in M2). */
    UNKNOWN(""),
    ;

    internal companion object {
        fun fromWire(value: String): DomainSource = entries.firstOrNull { it != UNKNOWN && it.wire == value } ?: UNKNOWN
    }
}

/** `reason` of `flow_close`. Kotlin adds `lost` itself (P8a); the engine never sends it. */
public enum class FlowCloseReason(
    internal val wire: String,
) {
    FIN("fin"),
    RST("rst"),
    IDLE("idle"),
    NETWORK_CHANGE("network_change"),
    STOP("stop"),
    ERROR("error"),
    DIAL_FAILED("dial_failed"),
    UNKNOWN(""),
    ;

    internal companion object {
        fun fromWire(value: String): FlowCloseReason =
            entries.firstOrNull { it != UNKNOWN && it.wire == value } ?: UNKNOWN
    }
}

/** `geo` of a flow event; fields are absent when unknown. [acc]: `country` or `none` in M1. */
@Serializable
public data class FlowGeo(
    public val cc: String? = null,
    public val asn: Long? = null,
    public val org: String? = null,
    public val acc: String? = null,
)

/** `flow_open`: emitted after the upstream dial and before any byte of the flow. */
@Serializable
public data class FlowOpen(
    /** `uint32`, unique within one engine run (`runId`). */
    public val id: Long,
    override val ts: Long,
    /** 6 = TCP, 17 = UDP. */
    public val proto: Int,
    @SerialName("src") public val rawSrc: String,
    @SerialName("dst") public val rawDst: String,
    /** `getConnectionOwnerUid` result, -1 when unknown. */
    public val uid: Int = UNKNOWN_UID,
    public val domain: String? = null,
    @SerialName("domainSrc") public val rawDomainSrc: String = "none",
    /** Name of the engine's IP→name cache for the destination, kept even when [domain] comes from elsewhere (ADR-075). */
    public val dnsName: String? = null,
    public val alpn: String? = null,
    public val ech: Boolean? = null,
    /** Outer `server_name` of an ECH ClientHello, always kept (ADR-075). */
    public val sniOuter: String? = null,
    public val geo: FlowGeo? = null,
) : EngineEvent {
    /** The app side of the flow in the TUN. */
    @Transient
    public val src: FlowEndpoint = requireNotNull(FlowEndpoint.parse(rawSrc)) { "bad src" }

    /** The original destination. */
    @Transient
    public val dst: FlowEndpoint = requireNotNull(FlowEndpoint.parse(rawDst)) { "bad dst" }

    public val domainSrc: DomainSource get() = DomainSource.fromWire(rawDomainSrc)

    init {
        requireFlowId(id)
        require(proto in 0..MAX_PROTO) { "bad proto" }
    }
}

/**
 * `flow_update`: absolute counters (never deltas) and the metadata that
 * changed since the previous event of the flow (null when unchanged).
 * [echFront]: outer name of an ECH ClientHello that is a known ECH front
 * (usually not the destination; ADR-066, ADR-075); it never becomes
 * [domain]. [sniOuter]: the outer name of an ECH ClientHello, front or not;
 * [dnsName]: the name of the IP→name cache when it arrives after
 * `flow_open`. Both are always kept (ADR-075).
 */
@Serializable
public data class FlowUpdate(
    public val id: Long,
    override val ts: Long,
    public val up: Long,
    public val down: Long,
    public val domain: String? = null,
    @SerialName("domainSrc") public val rawDomainSrc: String? = null,
    public val alpn: String? = null,
    public val ech: Boolean? = null,
    public val echFront: String? = null,
    public val sniOuter: String? = null,
    public val dnsName: String? = null,
    public val geo: FlowGeo? = null,
) : EngineEvent {
    public val domainSrc: DomainSource? get() = rawDomainSrc?.let(DomainSource::fromWire)

    init {
        requireFlowId(id)
        requireCounters(up, down)
    }
}

/** `flow_close`: final absolute counters. [err] is a `dialErrorsBy` class or `protect` with `dial_failed`. */
@Serializable
public data class FlowClose(
    public val id: Long,
    override val ts: Long,
    public val up: Long,
    public val down: Long,
    @SerialName("reason") public val rawReason: String,
    public val err: String? = null,
) : EngineEvent {
    public val reason: FlowCloseReason get() = FlowCloseReason.fromWire(rawReason)

    init {
        requireFlowId(id)
        requireCounters(up, down)
    }
}

/**
 * `dns`: one per answer, from the fake DNS (`via: fake`) or observed on an
 * app's UDP/53 flow (`via: passive`, with [flowId]). With `via: fake` [uid]
 * is only reliable for app UIDs (>= 10000, ADR-039 point 6); with `via:
 * passive` it is the UID of the flow, reliable also for system UIDs
 * (ADR-086). [ech]: the ECH `public_name`s found in the `HTTPS`/`SVCB`
 * records of the answer (at most 16, from P5b); Kotlin saves them in
 * `ech_public_names` and passes them back with `echFronts` at every start
 * (ADR-075).
 */
@Serializable
public data class DnsEvent(
    override val ts: Long,
    public val qname: String,
    public val qtype: String,
    public val rcode: Int,
    public val answers: List<String> = emptyList(),
    public val ttl: Long? = null,
    public val uid: Int = UNKNOWN_UID,
    public val via: String,
    /**
     * Only with `via: fake`. With `origin: resolver`: `dot`, `network` or
     * `fallback`. With `origin: engine`: the path the error comes from, `dot`
     * or `network`; absent for `overload` (ADR-086).
     */
    public val upstream: String? = null,
    /** `resolver`, `engine` or `block` (ADR-051). */
    public val origin: String,
    @SerialName("ms") public val latencyMs: Long? = null,
    /** `flow_open.id` of the app's UDP/53 flow; only with `via: passive`. */
    public val flowId: Long? = null,
    public val ech: List<String> = emptyList(),
    /**
     * Only with `origin: engine`: `overload`, `no_servers` or the class of the
     * last error (`timeout`, `tls_verify`, `tls_handshake`, `refused`,
     * `unreachable`, `permission`, `protect`, `other`; ADR-082, ADR-086).
     */
    public val err: String? = null,
) : EngineEvent {
    init {
        require(rcode >= 0) { "bad rcode" }
        flowId?.let(::requireFlowId)
    }
}

/**
 * `dns_upstream`: the DoT resolver changed state (ADR-051, ADR-079). Only
 * at a change of ([state], [err]), never at start: the initial state is
 * `Stats().dotState`. `idle` and `ok` alternate at every pause and both mean
 * "working"; only `failing` is an error (finding 47). [err], with
 * `failing`: `tls_verify`, `tls_handshake`, `timeout`, `refused`,
 * `unreachable`, `permission`, `protect` or `other`. No name or address.
 */
@Serializable
public data class DnsUpstreamEvent(
    override val ts: Long,
    @SerialName("state") public val rawState: String,
    public val err: String? = null,
) : EngineEvent {
    public val state: DotState get() = DotState.fromWire(rawState)
}

/** `events_dropped`: the engine queue was full and [n] events were discarded. */
@Serializable
public data class EventsDropped(
    override val ts: Long,
    public val n: Long,
) : EngineEvent {
    init {
        require(n >= 0) { "bad n" }
    }
}

private const val UNKNOWN_UID = -1
private const val MAX_PROTO = 255
private const val MAX_FLOW_ID = 0xFFFF_FFFFL

private fun requireFlowId(id: Long) = require(id in 0..MAX_FLOW_ID) { "bad id" }

private fun requireCounters(
    up: Long,
    down: Long,
) = require(up >= 0 && down >= 0) { "bad counters" }

/** Decoder for the batched payload passed to [EngineEventSink.onEvents]. */
public object EngineEvents {
    /**
     * Decodes a JSON array of events. Malformed elements are skipped, so one
     * bad event never drops the rest of the batch; event types this app
     * version does not know (added by later milestones) are ignored. Returns an empty list if the payload itself is
     * not a JSON array.
     */
    public fun decode(payload: ByteArray): List<EngineEvent> {
        val array =
            try {
                EngineJson.parseToJsonElement(payload.decodeToString()) as? JsonArray
            } catch (_: SerializationException) {
                null
            } ?: return emptyList()
        return array.mapNotNull(::decodeEvent)
    }

    private fun decodeEvent(element: JsonElement): EngineEvent? {
        val obj = element as? JsonObject ?: return null
        val type = (obj["t"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val serializer =
            when (type) {
                "flow_open" -> FlowOpen.serializer()
                "flow_update" -> FlowUpdate.serializer()
                "flow_close" -> FlowClose.serializer()
                "dns" -> DnsEvent.serializer()
                "dns_upstream" -> DnsUpstreamEvent.serializer()
                "events_dropped" -> EventsDropped.serializer()
                "engine_error" -> EngineError.serializer()
                else -> return null
            }
        return try {
            EngineJson.decodeFromJsonElement(serializer, obj)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
