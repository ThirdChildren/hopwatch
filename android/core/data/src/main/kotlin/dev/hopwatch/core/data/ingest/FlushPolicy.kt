// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

/**
 * When the ingestor writes its buffer (ADR-044 point 3): [screenOnDelayMs]
 * after the first buffered event with the screen on, [screenOffDelayMs] with
 * the screen off, at once when [maxPendingEvents] events are waiting, and at
 * the end of a session. With an empty buffer no timer is armed (no wakeups
 * at rest).
 */
data class FlushPolicy(
    val screenOnDelayMs: Long = 1_000,
    val screenOffDelayMs: Long = 10_000,
    val maxPendingEvents: Int = 500,
) {
    init {
        require(screenOnDelayMs >= 0 && screenOffDelayMs >= 0) { "negative delay" }
        require(maxPendingEvents > 0) { "maxPendingEvents must be positive" }
    }

    fun delayMs(screenOn: Boolean): Long = if (screenOn) screenOnDelayMs else screenOffDelayMs
}
