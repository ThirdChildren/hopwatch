// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.dao

import androidx.room3.Dao
import androidx.room3.Query

/** Deletions of the retention job (ADR-044 point 4, docs/DATA_MODEL.md "Retention"). */
@Dao
interface RetentionDao {
    /**
     * At most [limit] closed flows started before [cutoff] and outside
     * [keepFrom, keepTo) (the `startTs` index bounds the scan). An open flow
     * is left alone: its next update would find no row.
     */
    @Query(
        "DELETE FROM flows WHERE id IN " +
            "(SELECT id FROM flows WHERE startTs < :cutoff AND endTs IS NOT NULL " +
            "AND (startTs < :keepFrom OR startTs >= :keepTo) LIMIT :limit)",
    )
    suspend fun deleteFlowsBefore(
        cutoff: Long,
        keepFrom: Long,
        keepTo: Long,
        limit: Int,
    ): Int

    @Query(
        "DELETE FROM dns_queries WHERE id IN (SELECT id FROM dns_queries WHERE ts < :cutoff " +
            "AND (ts < :keepFrom OR ts >= :keepTo) LIMIT :limit)",
    )
    suspend fun deleteDnsQueriesBefore(
        cutoff: Long,
        keepFrom: Long,
        keepTo: Long,
        limit: Int,
    ): Int

    @Query("DELETE FROM ech_public_names WHERE lastSeen < :cutoff")
    suspend fun deleteEchPublicNamesBefore(cutoff: Long): Int

    /** Start of the reference recording in progress, if any. */
    @Query("SELECT MIN(fromTs) FROM reference_snapshots WHERE status = 'recording'")
    suspend fun activeRecordingStart(): Long?

    /** Period of the reference recording in progress (both null without one): the retention keeps it. */
    @Query("SELECT MIN(fromTs) AS fromTs, MAX(toTs) AS toTs FROM reference_snapshots WHERE status = 'recording'")
    suspend fun activeRecordingWindow(): RecordingWindowRow

    // "Delete all data" (finding 42 of docs/plans/M1.md §13): every table of the
    // capture, in one transaction of DataEraser. The settings are not in the database.

    @Query("DELETE FROM flows")
    suspend fun deleteAllFlows(): Int

    @Query("DELETE FROM dns_queries")
    suspend fun deleteAllDnsQueries(): Int

    @Query("DELETE FROM sessions")
    suspend fun deleteAllSessions(): Int

    @Query("DELETE FROM apps")
    suspend fun deleteAllApps(): Int

    @Query("DELETE FROM app_versions")
    suspend fun deleteAllAppVersions(): Int

    @Query("DELETE FROM ech_public_names")
    suspend fun deleteAllEchPublicNames(): Int

    @Query("DELETE FROM reference_snapshots")
    suspend fun deleteAllReferenceSnapshots(): Int

    /** What "Delete all data" would remove besides the capture: recordings in progress and saved snapshots. */
    @Query(
        "SELECT COALESCE(SUM(status = 'recording'), 0) AS recordings, " +
            "COALESCE(SUM(status != 'recording'), 0) AS snapshots FROM reference_snapshots",
    )
    suspend fun referenceSummary(): ReferenceSummaryRow
}

data class RecordingWindowRow(
    val fromTs: Long?,
    val toTs: Long?,
)

data class ReferenceSummaryRow(
    val recordings: Long,
    val snapshots: Long,
)
