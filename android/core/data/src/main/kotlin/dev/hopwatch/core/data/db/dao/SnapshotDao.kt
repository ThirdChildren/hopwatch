// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import dev.hopwatch.core.data.db.entities.ReferenceSnapshotEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import kotlinx.coroutines.flow.Flow

/**
 * `reference_snapshots` and the group queries of the snapshot aggregation
 * (card 11, docs/plans/M1.md §4.7). Every aggregate covers the flows started
 * in [from, to): the `startTs` index bounds the scan.
 */
@Dao
interface SnapshotDao {
    @Insert
    suspend fun insert(snapshot: ReferenceSnapshotEntity): Long

    /**
     * The whole row, `json` included: only for small rows (tests). The
     * Android driver reads a row through a `CursorWindow` of about 2 MB, so
     * a large snapshot is read with [info] and [jsonChunk].
     */
    @Query("SELECT * FROM reference_snapshots WHERE id = :id")
    suspend fun get(id: Long): ReferenceSnapshotEntity?

    /** The row without `json`. */
    @Query(
        "SELECT id, name, status, fromTs, toTs, createdTs, userId, COALESCE(LENGTH(json), 0) AS jsonChars " +
            "FROM reference_snapshots WHERE id = :id",
    )
    suspend fun info(id: Long): SnapshotSummaryRow?

    /** Characters [start] (1-based) to [start] + [length] - 1 of `json` (SQLite counts characters in TEXT). */
    @Query("SELECT substr(json, :start, :length) FROM reference_snapshots WHERE id = :id")
    suspend fun jsonChunk(
        id: Long,
        start: Long,
        length: Int,
    ): String?

    /** Without `json`, which can be megabytes. */
    @Query(
        "SELECT id, name, status, fromTs, toTs, createdTs, userId, COALESCE(LENGTH(json), 0) AS jsonChars " +
            "FROM reference_snapshots ORDER BY COALESCE(createdTs, fromTs) DESC, id DESC",
    )
    fun observeSummaries(): Flow<List<SnapshotSummaryRow>>

    /** The recording in progress (at most one is started by the app). */
    @Query("SELECT * FROM reference_snapshots WHERE status = 'recording' ORDER BY fromTs, id LIMIT 1")
    suspend fun activeRecording(): ReferenceSnapshotEntity?

    @Query(
        "UPDATE reference_snapshots SET status = 'complete', toTs = :toTs, createdTs = :createdTs, json = :json " +
            "WHERE id = :id AND status = 'recording'",
    )
    suspend fun complete(
        id: Long,
        toTs: Long,
        createdTs: Long,
        json: String,
    ): Int

    @Query("DELETE FROM reference_snapshots WHERE id = :id")
    suspend fun delete(id: Long): Int

    /** VPN runs overlapping [from, to) (coverage). */
    @Query("SELECT * FROM sessions WHERE startTs < :to AND (endTs IS NULL OR endTs > :from) ORDER BY startTs")
    suspend fun sessionsOverlapping(
        from: Long,
        to: Long,
    ): List<SessionEntity>

    @Query(
        """
        SELECT uid, COUNT(*) AS flows,
            COALESCE(SUM(bytesUp), 0) AS up,
            COALESCE(SUM(bytesDown), 0) AS down,
            COALESCE(SUM(closeReason = 'dial_failed'), 0) AS failed,
            COALESCE(SUM(ech), 0) AS ech,
            COALESCE(SUM(appForeground = 1), 0) AS fgFlows,
            COALESCE(SUM(CASE WHEN appForeground = 1 THEN bytesUp END), 0) AS fgUp,
            COALESCE(SUM(CASE WHEN appForeground = 1 THEN bytesDown END), 0) AS fgDown,
            COALESCE(SUM(appForeground = 0), 0) AS bgFlows,
            COALESCE(SUM(CASE WHEN appForeground = 0 THEN bytesUp END), 0) AS bgUp,
            COALESCE(SUM(CASE WHEN appForeground = 0 THEN bytesDown END), 0) AS bgDown
        FROM flows WHERE startTs >= :from AND startTs < :to GROUP BY uid
        """,
    )
    suspend fun totalsByUid(
        from: Long,
        to: Long,
    ): List<UidTotalsRow>

    /**
     * Every flow of the period, grouped by what decides its name in the
     * snapshot: the name and its source, the DNS name of the address for an
     * ECH outer name, the destination (only for named flows: a private
     * destination makes the name local), the screen, a failed dial, an ECH
     * front. The sum of `flows` is the number of flows of each UID.
     */
    @Query(
        """
        SELECT uid, domain AS name, domainSrc AS src,
            CASE WHEN domainSrc = 'sni_outer' THEN dnsName END AS dnsName,
            CASE WHEN domain IS NULL THEN '' ELSE dstIp END AS dstIp,
            screenOn,
            COALESCE(closeReason = 'dial_failed', 0) AS failed,
            echFront IS NOT NULL AS front,
            COUNT(*) AS flows,
            COALESCE(SUM(bytesUp), 0) AS up, COALESCE(SUM(bytesDown), 0) AS down
        FROM flows WHERE startTs >= :from AND startTs < :to
        GROUP BY 1, 2, 3, 4, 5, 6, 7, 8
        """,
    )
    suspend fun namesByUid(
        from: Long,
        to: Long,
    ): List<UidNameDetailRow>

    @Query(
        """
        SELECT uid, echFront AS name, '' AS src, COUNT(*) AS flows,
            COALESCE(SUM(bytesUp), 0) AS up, COALESCE(SUM(bytesDown), 0) AS down
        FROM flows WHERE startTs >= :from AND startTs < :to AND echFront IS NOT NULL
        GROUP BY uid, echFront
        """,
    )
    suspend fun echFrontsByUid(
        from: Long,
        to: Long,
    ): List<UidNameRow>

    @Query(
        """
        SELECT uid, asn, MAX(asOrg) AS org, COUNT(*) AS flows,
            COALESCE(SUM(bytesUp), 0) AS up, COALESCE(SUM(bytesDown), 0) AS down
        FROM flows WHERE startTs >= :from AND startTs < :to AND asn IS NOT NULL
        GROUP BY uid, asn
        """,
    )
    suspend fun asnsByUid(
        from: Long,
        to: Long,
    ): List<UidAsnRow>

    @Query(
        """
        SELECT uid, cc AS name, '' AS src, COUNT(*) AS flows,
            COALESCE(SUM(bytesUp), 0) AS up, COALESCE(SUM(bytesDown), 0) AS down
        FROM flows WHERE startTs >= :from AND startTs < :to AND cc IS NOT NULL
        GROUP BY uid, cc
        """,
    )
    suspend fun countriesByUid(
        from: Long,
        to: Long,
    ): List<UidNameRow>

    /** By quarter hour of the start (every time zone offset is a multiple of 15 minutes). */
    @Query(
        """
        SELECT uid, screenOn, startTs / :bucketMs AS bucket, COUNT(*) AS flows,
            COALESCE(SUM(bytesUp), 0) AS up, COALESCE(SUM(bytesDown), 0) AS down
        FROM flows WHERE startTs >= :from AND startTs < :to
        GROUP BY uid, screenOn, bucket
        """,
    )
    suspend fun bucketsByUid(
        from: Long,
        to: Long,
        bucketMs: Long,
    ): List<UidBucketRow>

    /** Versions of each UID seen in the flows, with the name recorded in `app_versions`. */
    @Query(
        """
        SELECT DISTINCT f.uid AS uid, f.appVersionCode AS code, v.versionName AS name
        FROM flows f
        LEFT JOIN apps a ON a.uid = f.uid
        LEFT JOIN app_versions v ON v.packageName = a.packageName AND v.versionCode = f.appVersionCode
        WHERE f.startTs >= :from AND f.startTs < :to AND f.appVersionCode IS NOT NULL
        """,
    )
    suspend fun versionsByUid(
        from: Long,
        to: Long,
    ): List<UidVersionRow>

    /** Per destination: flows and flows without country or ASN (the public ones are picked in Kotlin). */
    @Query(
        "SELECT dstIp, COUNT(*) AS flows, COALESCE(SUM(cc IS NULL OR asn IS NULL), 0) AS noGeo " +
            "FROM flows WHERE startTs >= :from AND startTs < :to GROUP BY dstIp",
    )
    suspend fun geoByDestination(
        from: Long,
        to: Long,
    ): List<DestinationGeoRow>

    /**
     * Destinations with a flow missing country or ASN, after [after] in
     * order (keyset paging: addresses without an answer stay incomplete and
     * must not come back).
     */
    @Query(
        """
        SELECT DISTINCT dstIp FROM flows
        WHERE startTs >= :from AND startTs < :to AND (cc IS NULL OR asn IS NULL) AND dstIp > :after
        ORDER BY dstIp LIMIT :limit
        """,
    )
    suspend fun destinationsWithoutGeo(
        from: Long,
        to: Long,
        after: String,
        limit: Int,
    ): List<String>

    /**
     * Fills only the missing columns (idempotent; a value written by the
     * engine stays). The organisation only goes with its ASN: never next to
     * an ASN the engine wrote with another number (SET reads the old values).
     */
    @Query(
        """
        UPDATE flows SET cc = COALESCE(cc, :cc), asn = COALESCE(asn, :asn),
            asOrg = CASE WHEN asOrg IS NULL AND (asn IS NULL OR asn = :asn) THEN :org ELSE asOrg END
        WHERE dstIp = :ip AND startTs >= :from AND startTs < :to AND (cc IS NULL OR asn IS NULL)
        """,
    )
    suspend fun completeGeo(
        ip: String,
        from: Long,
        to: Long,
        cc: String?,
        asn: Long?,
        org: String?,
    ): Int
}

data class SnapshotSummaryRow(
    val id: Long,
    val name: String,
    val status: String,
    val fromTs: Long,
    val toTs: Long,
    val createdTs: Long?,
    val userId: Int,
    val jsonChars: Long,
)

data class UidTotalsRow(
    val uid: Int,
    val flows: Long,
    val up: Long,
    val down: Long,
    val failed: Long,
    val ech: Long,
    val fgFlows: Long,
    val fgUp: Long,
    val fgDown: Long,
    val bgFlows: Long,
    val bgUp: Long,
    val bgDown: Long,
)

data class UidNameRow(
    val uid: Int,
    val name: String,
    val src: String,
    val flows: Long,
    val up: Long,
    val down: Long,
)

data class UidNameDetailRow(
    val uid: Int,
    val name: String?,
    val src: String,
    val dnsName: String?,
    val dstIp: String,
    val screenOn: Boolean,
    val failed: Boolean,
    val front: Boolean,
    val flows: Long,
    val up: Long,
    val down: Long,
)

data class UidAsnRow(
    val uid: Int,
    val asn: Long,
    val org: String?,
    val flows: Long,
    val up: Long,
    val down: Long,
)

data class UidBucketRow(
    val uid: Int,
    val screenOn: Boolean,
    val bucket: Long,
    val flows: Long,
    val up: Long,
    val down: Long,
)

data class UidVersionRow(
    val uid: Int,
    val code: Long,
    val name: String?,
)

data class DestinationGeoRow(
    val dstIp: String,
    val flows: Long,
    val noGeo: Long,
)
