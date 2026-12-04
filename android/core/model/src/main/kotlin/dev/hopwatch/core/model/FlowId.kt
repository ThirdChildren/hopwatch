// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model

/**
 * `flows.id = sessionId shl 32 or engineId` (ADR-044): the engine's flow id is
 * a `uint32` unique within one run, the session id makes it unique in the
 * database. Session ids stay far below 2^31, so the result is positive.
 */
object FlowId {
    private const val ENGINE_ID_MASK = 0xFFFF_FFFFL

    fun of(
        sessionId: Long,
        engineId: Long,
    ): Long {
        require(sessionId in 1..Int.MAX_VALUE) { "bad session id" }
        require(engineId in 0..ENGINE_ID_MASK) { "bad engine id" }
        return (sessionId shl Int.SIZE_BITS) or engineId
    }

    fun sessionId(flowId: Long): Long = flowId ushr Int.SIZE_BITS

    fun engineId(flowId: Long): Long = flowId and ENGINE_ID_MASK
}
