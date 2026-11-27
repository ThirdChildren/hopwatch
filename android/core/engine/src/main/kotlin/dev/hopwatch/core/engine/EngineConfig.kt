// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `configJSON` passed to the engine at start (docs/ENGINE_API.md, keys used by
 * api.1). The engine validates the ranges and fails `start` on bad values.
 */
@Serializable
public data class EngineConfig(
    public val mtu: Int = DEFAULT_MTU,
    public val logLevel: String = "warn",
    public val batchIntervalMs: Int = 500,
) {
    /** Every key is written, defaults included, so the engine never guesses. */
    public fun toJson(): String = ConfigJson.encodeToString(serializer(), this)

    public companion object {
        public const val DEFAULT_MTU: Int = 1500

        private val ConfigJson = Json { encodeDefaults = true }
    }
}
