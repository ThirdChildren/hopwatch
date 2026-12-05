// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import dev.hopwatch.core.data.db.entities.SessionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Insert
    suspend fun insert(session: SessionEntity): Long

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun get(id: Long): SessionEntity?

    @Query("SELECT * FROM sessions ORDER BY id")
    suspend fun all(): List<SessionEntity>

    @Query("SELECT * FROM sessions ORDER BY startTs DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query("SELECT id FROM sessions WHERE endTs IS NULL ORDER BY id")
    suspend fun openSessionIds(): List<Long>

    /** Closes a session once: a session that already has an end keeps it. */
    @Query("UPDATE sessions SET endTs = :endTs, endReason = :endReason WHERE id = :id AND endTs IS NULL")
    suspend fun close(
        id: Long,
        endTs: Long,
        endReason: String,
    ): Int

    /**
     * Corrects the reason of a session already closed with [fromReason]
     * (a revoke noted after the session ended as `fatal`, finding 37).
     */
    @Query("UPDATE sessions SET endReason = :toReason WHERE id = :id AND endReason = :fromReason")
    suspend fun amendEndReason(
        id: Long,
        fromReason: String,
        toReason: String,
    ): Int

    /**
     * The last instant the database knows the session was alive: its start,
     * the latest flow start or end, the latest DNS answer. Used to close a
     * session found open after the process died (`lost`).
     */
    @Query(
        """
        SELECT MAX(
            s.startTs,
            COALESCE((SELECT MAX(COALESCE(f.endTs, f.startTs)) FROM flows f WHERE f.sessionId = s.id), 0),
            COALESCE((SELECT MAX(d.ts) FROM dns_queries d WHERE d.sessionId = s.id), 0)
        )
        FROM sessions s WHERE s.id = :id
        """,
    )
    suspend fun lastKnownTs(id: Long): Long?

    @Query("SELECT COUNT(*) FROM sessions")
    suspend fun count(): Int
}
