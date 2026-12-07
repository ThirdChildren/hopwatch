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
     * Flows started in [fromTs, toTs), newest first, by offset: Room counts the
     * rows at every refresh and pages with `OFFSET`. **Only for tests**
     * (`DaoTest`, the control of `HistoryPagingTest`): the History pages by key
     * ([historyNewest], [historyOlder], [historyNewer], ADR-092).
     */
    @Query("SELECT * FROM flows WHERE startTs >= :fromTs AND startTs < :toTs ORDER BY startTs DESC, id DESC")
    fun pageByStart(
        fromTs: Long,
        toTs: Long,
    ): PagingSource<Int, FlowEntity>

    /**
     * The open flows (`endTs IS NULL`, index `(endTs, startTs)`), newest
     * first, with their app: the Live list (P9a), with the optional filters
     * of P9b (null = no filter, see [LIST_FILTERS]). Emitted again after
     * every flush of the ingestor.
     */
    @Query(LIVE_SQL)
    fun observeOpen(
        uid: Int?,
        cc: String?,
        proto: Int?,
        namePattern: String?,
        limit: Int,
    ): Flow<List<FlowListRow>>

    /**
     * The History (P9a, filters of P9b, keyset paging of P9c, ADR-092): the
     * newest [limit] flows started in [fromTs, toTs), newest first
     * (`startTs DESC, id DESC`), with their app. Failed attempts
     * (`dial_failed`) only with [includeFailed] (docs/plans/M1.md §5). One
     * query for every combination of filters (null = no filter, see
     * [LIST_FILTERS]): the time range is always there, so the `startTs` index
     * bounds the scan and gives the order (`EXPLAIN QUERY PLAN` in
     * `ConnectionsQueryPlanTest`). Never a `COUNT`.
     */
    @Query(HISTORY_NEWEST_SQL)
    suspend fun historyNewest(
        fromTs: Long,
        toTs: Long,
        includeFailed: Boolean,
        uid: Int?,
        cc: String?,
        proto: Int?,
        namePattern: String?,
        limit: Int,
    ): List<FlowListRow>

    /**
     * The next History page: at most [limit] flows after the key
     * ([ts], [id]) in the History order (older: `startTs < ts`, or the same
     * `startTs` and a smaller `id`), started from [fromTs] on, newest first.
     * The caller keeps [ts] below the end of the range ([HISTORY_OLDER_SQL]).
     */
    @Query(HISTORY_OLDER_SQL)
    suspend fun historyOlder(
        fromTs: Long,
        ts: Long,
        id: Long,
        includeFailed: Boolean,
        uid: Int?,
        cc: String?,
        proto: Int?,
        namePattern: String?,
        limit: Int,
    ): List<FlowListRow>

    /**
     * The previous History page: at most [limit] flows before the key
     * ([ts], [id]) in the History order (newer), started before [toTs],
     * **oldest first** (the nearest to the key first). The caller keeps [ts]
     * at or above the start of the range ([HISTORY_NEWER_SQL]).
     */
    @Query(HISTORY_NEWER_SQL)
    suspend fun historyNewer(
        ts: Long,
        id: Long,
        toTs: Long,
        includeFailed: Boolean,
        uid: Int?,
        cc: String?,
        proto: Int?,
        namePattern: String?,
        limit: Int,
    ): List<FlowListRow>

    /** The apps with flows started in [fromTs, toTs), for the app filter (read when its menu opens). */
    @Query(APPS_BETWEEN_SQL)
    suspend fun appsBetween(
        fromTs: Long,
        toTs: Long,
    ): List<AppOptionRow>

    /** The countries of the flows started in [fromTs, toTs), for the country filter. */
    @Query(COUNTRIES_BETWEEN_SQL)
    suspend fun countriesBetween(
        fromTs: Long,
        toTs: Long,
    ): List<CountryOptionRow>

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
 * The optional filters of the lists (P9b); a null parameter disables its
 * filter. `:namePattern` is a `LIKE` pattern with `\` as the escape
 * character (built by `FlowListFilter`), matched against every name of the
 * flow: `domain`, `dnsName`, `sniOuter`, `echFront` (the candidates of the
 * detail, ADR-075). None of them can use an index (`OR` with a parameter):
 * the time range does.
 */
internal const val LIST_FILTERS: String =
    "(:uid IS NULL OR f.uid = :uid) " +
        "AND (:cc IS NULL OR f.cc = :cc) " +
        "AND (:proto IS NULL OR f.proto = :proto) " +
        "AND (:namePattern IS NULL OR f.domain LIKE :namePattern ESCAPE '\\' " +
        "OR f.dnsName LIKE :namePattern ESCAPE '\\' OR f.sniOuter LIKE :namePattern ESCAPE '\\' " +
        "OR f.echFront LIKE :namePattern ESCAPE '\\')"

private const val LIST_ORDER: String = "ORDER BY f.startTs DESC, f.id DESC"

/** The Live list query (also read by the query plan test). */
internal const val LIVE_SQL: String =
    "$LIST_SELECT WHERE f.endTs IS NULL AND $LIST_FILTERS $LIST_ORDER LIMIT :limit"

/** What the History keeps besides the range: failed attempts only when asked, and the filters. */
private const val HISTORY_KEEP: String =
    "(:includeFailed OR f.closeReason IS NOT 'dial_failed') AND $LIST_FILTERS"

/** The first History page, from the newest flow of the range (also read by the query plan test). */
internal const val HISTORY_NEWEST_SQL: String =
    "$LIST_SELECT WHERE f.startTs >= :fromTs AND f.startTs < :toTs AND $HISTORY_KEEP $LIST_ORDER LIMIT :limit"

/**
 * The History page after the key (`:ts`, `:id`), keyset paging (ADR-092):
 * `startTs < :ts OR (startTs = :ts AND id < :id)`, written as an explicit
 * upper bound on `startTs` (`startTs <= :ts`, the caller keeps `:ts` below
 * the end of the range) plus the tie-break on `id` for the rows of the same
 * millisecond, so the `startTs` index is entered at the key whatever SQLite
 * infers. The row value `(startTs, id) < (:ts, :id)` next to
 * `startTs < :toTs` makes SQLite 3.50 without ANALYZE (as on the device)
 * enter at `:toTs` and skip every newer row; the plain `OR` is bounded by
 * 3.50 too, but by an inference the system SQLite of older Android versions
 * is not checked for (`ConnectionsQueryPlanTest` reads the seek from the
 * bytecode). `flows.id` is the rowid, already in the index: same order, no
 * sort.
 */
internal const val HISTORY_OLDER_SQL: String =
    "$LIST_SELECT WHERE f.startTs >= :fromTs AND f.startTs <= :ts AND (f.startTs < :ts OR f.id < :id) " +
        "AND $HISTORY_KEEP $LIST_ORDER LIMIT :limit"

/**
 * The History page before the key (`:ts`, `:id`): `startTs > :ts OR
 * (startTs = :ts AND id > :id)`, as a lower bound on `startTs` plus the
 * tie-break, walking the index forward from the key (oldest first).
 */
internal const val HISTORY_NEWER_SQL: String =
    "$LIST_SELECT WHERE f.startTs >= :ts AND f.startTs < :toTs AND (f.startTs > :ts OR f.id > :id) " +
        "AND $HISTORY_KEEP ORDER BY f.startTs ASC, f.id ASC LIMIT :limit"

/** The apps of the flows in a range, for the app filter (also read by the query plan test). */
internal const val APPS_BETWEEN_SQL: String =
    "SELECT f.uid AS uid, a.label AS label, COUNT(*) AS flows FROM flows f " +
        "LEFT JOIN apps a ON a.uid = f.uid WHERE f.startTs >= :fromTs AND f.startTs < :toTs GROUP BY f.uid"

/** The countries of the flows in a range, for the country filter (also read by the query plan test). */
internal const val COUNTRIES_BETWEEN_SQL: String =
    "SELECT cc, COUNT(*) AS flows FROM flows WHERE startTs >= :fromTs AND startTs < :toTs " +
        "AND cc IS NOT NULL GROUP BY cc"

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

/** An app of the app filter: its UID, its label (null without an `apps` row) and its flows in the range. */
data class AppOptionRow(
    val uid: Int,
    val label: String?,
    val flows: Long,
)

/** A country of the country filter and its flows in the range. */
data class CountryOptionRow(
    val cc: String,
    val flows: Long,
)

data class GeoByDestinationRow(
    val dstIp: String,
    val flows: Long,
    val withGeo: Long,
)
