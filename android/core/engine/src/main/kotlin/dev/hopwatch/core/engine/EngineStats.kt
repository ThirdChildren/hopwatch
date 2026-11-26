// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** Counters returned by [EngineBinding.stats] (docs/ENGINE_API.md, `Stats()` in api.1). */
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
