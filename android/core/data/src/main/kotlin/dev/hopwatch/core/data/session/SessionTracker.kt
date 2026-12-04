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
 *   ([recoverIfNeeded]).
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
    private val endedRuns = ArrayDeque<Long>()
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
        recovered = true
        var sessions = 0
        var flows = 0
        for (id in store.openSessionIds()) {
            if (id in live.values) continue
            val endTs = store.lastKnownTs(id) ?: continue
            flows += store.endSession(id, endTs, SessionEndReason.LOST.wire)
            sessions++
        }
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
        endedRuns.addLast(runId)
        while (endedRuns.size > MAX_ENDED_RUNS) endedRuns.removeFirst()
        val reason = reasons.remove(runId) ?: SessionEndReason.STOP
        val lost = store.endSession(sessionId, endTs, reason.wire)
        return Ended(sessionId, reason, lost)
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
