// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.dao

import androidx.paging.PagingSource
import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import dev.hopwatch.core.data.db.entities.FlowEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface FlowDao {
    /** A flow already in the table (an `id` seen twice) is left as it is. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(flows: List<FlowEntity>): List<Long>

    @Query("SELECT * FROM flows WHERE id = :id")
    suspend fun get(id: Long): FlowEntity?

    /** One flow, emitted again at every write to `flows` (the detail of an open flow, P9a). */
    @Query("SELECT * FROM flows WHERE id = :id")
    fun observe(id: Long): Flow<FlowEntity?>

    @Query("SELECT * FROM flows WHERE sessionId = :sessionId ORDER BY id")
    suspend fun bySession(sessionId: Long): List<FlowEntity>

    /**
     * Applies the merged `flow_update`/`flow_close` events of one flush to a
     * flow written by an earlier flush. Null arguments leave the column as it
     * is; counters are absolute and never go backwards. Returns 0 when the
     * flow is unknown (its `flow_open` was dropped by the engine).
     */
    @Query(
        """
        UPDATE flows SET
            bytesUp = MAX(bytesUp, :bytesUp),
            bytesDown = MAX(bytesDown, :bytesDown),
            domain = COALESCE(:domain, domain),
            domainSrc = COALESCE(:domainSrc, domainSrc),
            dnsName = COALESCE(:dnsName, dnsName),
            alpn = COALESCE(:alpn, alpn),
            ech = COALESCE(:ech, ech),
            sniOuter = COALESCE(:sniOuter, sniOuter),
            echFront = COALESCE(:echFront, echFront),
            cc = COALESCE(:cc, cc),
            asn = COALESCE(:asn, asn),
            asOrg = COALESCE(:asOrg, asOrg),
            endTs = COALESCE(endTs, :endTs),
            closeReason = COALESCE(closeReason, :closeReason),
            dialError = COALESCE(dialError, :dialError)
        WHERE id = :id
        """,
    )
    suspend fun applyChanges(
        id: Long,
        bytesUp: Long,
        bytesDown: Long,
        domain: String?,
        domainSrc: String?,
        dnsName: String?,
        alpn: String?,
        ech: Boolean?,
        sniOuter: String?,
        echFront: String?,
        cc: String?,
        asn: Long?,
        asOrg: String?,
        endTs: Long?,
        closeReason: String?,
        dialError: String?,
    ): Int

    /** Closes with [closeReason] every flow of the session still open (`lost`, ADR-068). */
    @Query(
        "UPDATE flows SET endTs = MAX(startTs, :endTs), closeReason = :closeReason " +
            "WHERE sessionId = :sessionId AND endTs IS NULL",
    )
    suspend fun closeOpenFlows(
        sessionId: Long,
        endTs: Long,
        closeReason: String,
    ): Int

    @Query("SELECT COUNT(*) FROM flows WHERE endTs IS NULL")
    suspend fun countOpen(): Int

    @Query("SELECT COUNT(*) FROM flows WHERE sessionId = :sessionId AND endTs IS NULL")
    suspend fun countOpen(sessionId: Long): Int

    /**
     * Flows started in [fromTs, toTs), newest first. List queries always have
     * a time range, so the `startTs` index bounds the scan (docs/DATA_MODEL.md).
     */
    @Query("SELECT * FROM flows WHERE startTs >= :fromTs AND startTs < :toTs ORDER BY startTs DESC, id DESC")
    fun pageByStart(
        fromTs: Long,
        toTs: Long,
    ): PagingSource<Int, FlowEntity>

    /**
     * The open flows (`endTs IS NULL`, index `(endTs, startTs)`), newest
     * first, with their app: the Live list (P9a). Emitted again after every
     * flush of the ingestor.
     */
    @Query("$LIST_SELECT WHERE f.endTs IS NULL ORDER BY f.startTs DESC, f.id DESC LIMIT :limit")
    fun observeOpen(limit: Int): Flow<List<FlowListRow>>

    /**
     * The History list (P9a): flows started in [fromTs, toTs), newest first,
     * with their app. Failed attempts (`dial_failed`) only with
     * [includeFailed] (docs/plans/M1.md §5). Always a time range, so the
     * `startTs` index bounds the scan.
     */
    @Query(
        "$LIST_SELECT WHERE f.startTs >= :fromTs AND f.startTs < :toTs " +
            "AND (:includeFailed OR f.closeReason IS NOT 'dial_failed') " +
            "ORDER BY f.startTs DESC, f.id DESC",
    )
    fun pageList(
        fromTs: Long,
        toTs: Long,
        includeFailed: Boolean,
    ): PagingSource<Int, FlowListRow>

    /** Diagnostic counters of the flows started since [sinceTs] (`dumpsys`, never addresses). */
    @Query(
        """
        SELECT
            COUNT(*) AS flows,
            COALESCE(SUM(endTs IS NULL), 0) AS open,
            COALESCE(SUM(uid != -1), 0) AS uidKnown,
            COALESCE(SUM(domain IS NOT NULL), 0) AS withDomain,
            COALESCE(SUM(proto = 6 AND dstPort = 443 AND closeReason IS NOT 'dial_failed'), 0) AS tcp443,
            COALESCE(SUM(proto = 6 AND dstPort = 443 AND closeReason IS NOT 'dial_failed'
                AND domain IS NOT NULL), 0) AS tcp443WithDomain,
            COALESCE(SUM(ech), 0) AS ech,
            COALESCE(SUM(closeReason = 'dial_failed'), 0) AS dialFailed,
            COALESCE(SUM(closeReason = 'lost'), 0) AS lost,
            COALESCE(SUM(screenOn), 0) AS screenOn,
            COALESCE(SUM(appForeground = 1), 0) AS foreground,
            COALESCE(SUM(appForeground IS NOT NULL), 0) AS foregroundKnown,
            COALESCE(SUM(appVersionCode IS NOT NULL), 0) AS withVersion,
            COALESCE(SUM(sniOuter IS NOT NULL), 0) AS sniOuter,
            COALESCE(SUM(dnsName IS NOT NULL), 0) AS dnsName
        FROM flows WHERE startTs >= :sinceTs
        """,
    )
    suspend fun stats(sinceTs: Long): FlowStatsRow

    /** Per destination: flows and flows with country and ASN (B8 is computed on public IPs only). */
    @Query(
        "SELECT dstIp, COUNT(*) AS flows, COALESCE(SUM(cc IS NOT NULL AND asn IS NOT NULL), 0) AS withGeo " +
            "FROM flows WHERE startTs >= :sinceTs GROUP BY dstIp",
    )
    suspend fun geoByDestination(sinceTs: Long): List<GeoByDestinationRow>
}

private const val LIST_SELECT: String =
    "SELECT f.id, f.uid, f.proto, f.dstIp, f.dstPort, f.domain, f.domainSrc, f.dnsName, f.ech, " +
        "f.sniOuter, f.echFront, f.cc, f.asOrg, f.startTs, f.endTs, f.bytesUp, f.bytesDown, f.screenOn, " +
        "f.closeReason, a.label AS appLabel, a.packageName AS appPackage " +
        "FROM flows f LEFT JOIN apps a ON a.uid = f.uid"

/**
 * One row of the connection lists: the columns a row shows, plus the label
 * and package of the app (null for UID -1 and for a UID without an `apps`
 * row).
 */
data class FlowListRow(
    val id: Long,
    val uid: Int,
    val proto: Int,
    val dstIp: String,
    val dstPort: Int,
    val domain: String?,
    val domainSrc: String,
    val dnsName: String?,
    val ech: Boolean,
    val sniOuter: String?,
    val echFront: String?,
    val cc: String?,
    val asOrg: String?,
    val startTs: Long,
    val endTs: Long?,
    val bytesUp: Long,
    val bytesDown: Long,
    val screenOn: Boolean,
    val closeReason: String?,
    val appLabel: String?,
    val appPackage: String?,
)

data class FlowStatsRow(
    val flows: Long,
    val open: Long,
    val uidKnown: Long,
    val withDomain: Long,
    val tcp443: Long,
    val tcp443WithDomain: Long,
    val ech: Long,
    val dialFailed: Long,
    val lost: Long,
    /** Flows started with the screen on (ScreenState at startTs, P8b). */
    val screenOn: Long = 0,
    /** appForeground = true; [foregroundKnown]: not null (usage access granted and enabled). */
    val foreground: Long = 0,
    val foregroundKnown: Long = 0,
    /** Flows with the app version (single-package app UIDs). */
    val withVersion: Long = 0,
    val sniOuter: Long = 0,
    val dnsName: Long = 0,
)

data class GeoByDestinationRow(
    val dstIp: String,
    val flows: Long,
    val withGeo: Long,
)
