// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** An event delivered through [EngineEventSink.onEvents]. */
public sealed interface EngineEvent {
    /** An event type this app version does not know yet (added by a later milestone). */
    public data class Unknown(
        public val type: String,
    ) : EngineEvent
}

/** `engine_error` event (docs/ENGINE_API.md). With [fatal] the VPN must stop. */
@Serializable
public data class EngineError(
    public val ts: Long,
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

/** Decoder for the batched payload passed to [EngineEventSink.onEvents]. */
public object EngineEvents {
    /**
     * Decodes a JSON array of events. Elements that are malformed are skipped,
     * so one bad event never drops the rest of the batch. Returns an empty list
     * if the payload itself is not a JSON array.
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
        return try {
            when (type) {
                "engine_error" -> EngineJson.decodeFromJsonElement(EngineError.serializer(), obj)
                else -> EngineEvent.Unknown(type)
            }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
