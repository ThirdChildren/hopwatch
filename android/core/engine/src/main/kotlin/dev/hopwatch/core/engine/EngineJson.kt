// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.json.Json

/**
 * JSON settings shared by every engine payload. Unknown keys are ignored, since
 * later milestones add fields without bumping the API level.
 */
internal val EngineJson: Json =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }
