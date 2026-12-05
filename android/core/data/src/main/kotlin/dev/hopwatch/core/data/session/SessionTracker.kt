// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.session

import dev.hopwatch.core.data.ingest.IngestStore
import dev.hopwatch.core.model.SessionEndReason
import java.util.concurrent.ConcurrentHashMap

/**
 * Engine runs → rows of `sessions` (ADR-044, ADR-068).
 * - A session starts when the VPN reports the run ([sessionFor] from
 *   `runStarted`) or with its first event, whichever comes first.
 * - It ends at `runEnded`, with the reason noted by the VPN ([noteEndReason]:
 *   revoke) or seen in the events (fatal), `stop` otherwise; its flows still
 *   open are closed with `lost`.
 * - At the first use in a process, sessions left open by a previous process
 *   are closed with `lost` at the last instant the database knows of
 *   ([recoverIfNeeded]); until the reads succeed, every use tries again.
 * - A reason noted after the run ended (the revoke seen by the service after
 *   the fatal `engine_error` it caused) corrects the closed session when it
 *   ranks higher ([applyLateReason], finding 37 of docs/plans/M1.md §13).
 *
 * Not thread safe except [noteEndReason]: the ingestor calls the rest from
 * its single writer, under its lock.
 */
class SessionTracker(
    private val store: IngestStore,
    private val engineVersion: () -> String,
    private val appVersionName: () -> String,
) {
    private val live = HashMap<Long, Long>()

    // Ended runs, oldest first: run id → its session and the reason written.
    private val endedRuns = LinkedHashMap<Long, Ended>()
    private val reasons = ConcurrentHashMap<Long, SessionEndReason>()
    private var recovered = false

    /** Closed sessions of a previous process: [sessions] rows, [flows] flows closed with `lost`. */
    data class Recovery(
        val sessions: Int,
        val flows: Int,
    )

    /** Ending of one run. */
    data class Ended(
        val sessionId: Long,
        val reason: SessionEndReason,
        val lostFlows: Int,
    )

    /** Closes, once per process, every session found open (`lost`). Returns null after the first call. */
    suspend fun recoverIfNeeded(): Recovery? {
        if (recovered) return null
        var sessions = 0
        var flows = 0
        for (id in store.openSessionIds()) {
            if (id in live.values) continue
            val endTs = store.lastKnownTs(id) ?: continue
            flows += store.endSession(id, endTs, SessionEndReason.LOST.wire)
            sessions++
        }
        // Only now: a failed read leaves the recovery to the next use (finding 38).
        recovered = true
        return Recovery(sessions, flows)
    }

    /**
     * The session of [runId], created at [startTs] if new. Null for a run that
     * has already ended (a late `runStarted`): nothing must reopen it.
     */
    suspend fun sessionFor(
        runId: Long,
        startTs: Long,
    ): Long? {
        live[runId]?.let { return it }
        if (runId in endedRuns) return null
        val id = store.createSession(startTs, engineVersion(), appVersionName())
        live[runId] = id
        return id
    }

    /** A run started and not ended: the VPN is on (or its events are still coming). */
    fun hasLiveRuns(): Boolean = live.isNotEmpty()

    /** Callable from any thread. REVOKE wins over FATAL (the TUN dies when the VPN is taken away), FATAL over STOP. */
    fun noteEndReason(
        runId: Long,
        reason: SessionEndReason,
    ) {
        reasons.merge(runId, reason) { old, new -> if (rank(new) > rank(old)) new else old }
    }

    /** Ends [runId] at [endTs] (creating its row if the run never had one). */
    suspend fun end(
        runId: Long,
        endTs: Long,
    ): Ended? {
        val sessionId = sessionFor(runId, endTs) ?: return null
        live.remove(runId)
        val reason = reasons.remove(runId) ?: SessionEndReason.STOP
        val lost = store.endSession(sessionId, endTs, reason.wire)
        return Ended(sessionId, reason, lost).also { remember(runId, it) }
    }

    /**
     * After [noteEndReason] for a run that may have ended already: if the run
     * ended with a reason of lower rank, the session row gets the new one
     * (`fatal` → `revoke`). Returns true when a row changed. For a live run
     * nothing happens here: [end] uses the noted reason.
     */
    suspend fun applyLateReason(runId: Long): Boolean {
        val ended = endedRuns[runId] ?: return false
        val noted = reasons.remove(runId) ?: return false
        if (rank(noted) <= rank(ended.reason)) return false
        val changed = store.amendEndReason(ended.sessionId, ended.reason.wire, noted.wire) > 0
        if (changed) endedRuns[runId] = ended.copy(reason = noted)
        return changed
    }

    private fun remember(
        runId: Long,
        ended: Ended,
    ) {
        endedRuns[runId] = ended
        val iterator = endedRuns.keys.iterator()
        while (endedRuns.size > MAX_ENDED_RUNS && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    private fun rank(reason: SessionEndReason): Int =
        when (reason) {
            SessionEndReason.REVOKE -> 3
            SessionEndReason.FATAL -> 2
            else -> 1
        }

    private companion object {
        const val MAX_ENDED_RUNS = 64
    }
}
