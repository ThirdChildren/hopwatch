// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import dev.hopwatch.core.data.db.entities.DnsQueryEntity

@Dao
interface DnsQueryDao {
    @Insert
    suspend fun insertAll(queries: List<DnsQueryEntity>): List<Long>

    @Query("SELECT * FROM dns_queries WHERE id = :id")
    suspend fun get(id: Long): DnsQueryEntity?

    @Query("SELECT * FROM dns_queries ORDER BY id")
    suspend fun all(): List<DnsQueryEntity>

    /** Correlation (ADR-039 point 6): only a query without an attributed UID changes. */
    @Query("UPDATE dns_queries SET uid = :uid, uidSrc = 'correlated' WHERE id = :id AND uidSrc = 'none'")
    suspend fun setCorrelatedUid(
        id: Long,
        uid: Int,
    ): Int

    /**
     * Answers in [fromTs, toTs] whose `answers` JSON contains [needle] (a
     * JSON string literal, quotes included), newest first. `instr`, not
     * `LIKE`: no wildcard in an address can widen the match. The `ts` index
     * bounds the scan; callers check the decoded answers for an exact match.
     */
    @Query(
        "SELECT * FROM dns_queries WHERE ts >= :fromTs AND ts <= :toTs AND instr(answers, :needle) > 0 " +
            "ORDER BY ts DESC, id DESC LIMIT :limit",
    )
    suspend fun answersContaining(
        fromTs: Long,
        toTs: Long,
        needle: String,
        limit: Int,
    ): List<DnsQueryEntity>

    @Query(
        """
        SELECT
            COUNT(*) AS queries,
            COALESCE(SUM(uidSrc = 'owner'), 0) AS owner,
            COALESCE(SUM(uidSrc = 'correlated'), 0) AS correlated,
            COALESCE(SUM(via = 'passive'), 0) AS passive,
            COALESCE(SUM(origin = 'engine'), 0) AS engineAnswers
        FROM dns_queries WHERE ts >= :sinceTs
        """,
    )
    suspend fun stats(sinceTs: Long): DnsStatsRow
}

data class DnsStatsRow(
    val queries: Long,
    val owner: Long,
    val correlated: Long,
    val passive: Long,
    val engineAnswers: Long,
)
