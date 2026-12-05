// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

/** Counters of the ingestor since the process started, for `dumpsys` (never addresses, names or UIDs). */
data class IngestStats(
    val flowOpen: Long,
    val flowUpdate: Long,
    val flowClose: Long,
    val dns: Long,
    val engineErrors: Long,
    /** Sum of `events_dropped.n`: should stay 0 (ADR-040). */
    val droppedByEngine: Long,
    val runsEnded: Long,
    /** Events of a run that had already ended, not written. */
    val staleEvents: Long,
    val flushes: Long,
    val flowsInserted: Long,
    /** `flow_update`/`flow_close` of a flow whose `flow_open` never arrived. */
    val orphanChanges: Long,
    val duplicateFlows: Long,
    val dnsCorrelated: Long,
    /** Failed transactions; their events are lost. */
    val writeErrors: Long,
    val eventsLostOnError: Long,
    /** Flows closed with `lost` (sessions ended with flows still open, or recovered). */
    val lostFlows: Long,
    val sessionsRecovered: Long,
    /** Events buffered now, not yet written. */
    val pendingEvents: Long,
    /** Rows of `apps` written (new UIDs, or changed after an update). */
    val appsWritten: Long = 0,
    /** ECH public names written to `ech_public_names` (with repeats across flushes). */
    val echNamesWritten: Long = 0,
    /** Flushes brought forward by SCREEN_ON during a screen-off wait (finding 40). */
    val screenOnFlushes: Long = 0,
    /** Closed sessions whose reason was corrected afterwards (`fatal` → `revoke`, finding 37). */
    val lateEndReasons: Long = 0,
    /**
     * ECH public names of `dns` events dropped: not a plain host name, or
     * beyond [EventIngestor.MAX_ECH_NAMES_PER_EVENT].
     */
    val echNamesDropped: Long = 0,
)
