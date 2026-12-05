// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.dao

import androidx.room3.Dao
import androidx.room3.Query

/** Deletions of the retention job (ADR-044 point 4, docs/DATA_MODEL.md "Retention"). */
@Dao
interface RetentionDao {
    /**
     * At most [limit] closed flows started before [cutoff] (the `startTs`
     * index bounds the scan). An open flow is left alone: its next update
     * would find no row.
     */
    @Query(
        "DELETE FROM flows WHERE id IN " +
            "(SELECT id FROM flows WHERE startTs < :cutoff AND endTs IS NOT NULL LIMIT :limit)",
    )
    suspend fun deleteFlowsBefore(
        cutoff: Long,
        limit: Int,
    ): Int

    @Query("DELETE FROM dns_queries WHERE id IN (SELECT id FROM dns_queries WHERE ts < :cutoff LIMIT :limit)")
    suspend fun deleteDnsQueriesBefore(
        cutoff: Long,
        limit: Int,
    ): Int

    @Query("DELETE FROM ech_public_names WHERE lastSeen < :cutoff")
    suspend fun deleteEchPublicNamesBefore(cutoff: Long): Int

    /** Start of the reference recording in progress, if any: nothing after it is ever deleted. */
    @Query("SELECT MIN(fromTs) FROM reference_snapshots WHERE status = 'recording'")
    suspend fun activeRecordingStart(): Long?
}
