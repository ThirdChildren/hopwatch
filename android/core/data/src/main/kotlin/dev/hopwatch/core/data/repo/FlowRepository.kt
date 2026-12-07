// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import androidx.paging.PagingSource
import dev.hopwatch.core.data.db.AnswersJson
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.dao.AppOptionRow
import dev.hopwatch.core.data.db.dao.CountryOptionRow
import dev.hopwatch.core.data.db.dao.DnsStatsRow
import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.data.db.dao.FlowStatsRow
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import dev.hopwatch.core.model.App
import dev.hopwatch.core.model.CloseReason
import dev.hopwatch.core.model.DnsQuery
import dev.hopwatch.core.model.DnsUidSource
import dev.hopwatch.core.model.DomainSource
import dev.hopwatch.core.model.Flow
import dev.hopwatch.core.model.Session
import dev.hopwatch.core.model.SessionEndReason
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale
import kotlinx.coroutines.flow.Flow as Stream

/** Read side of the capture database (lists and detail of P9a). Writes belong to the ingestor only. */
class FlowRepository(
    private val db: HopDatabase,
) {
    /**
     * Flows started in [fromTs, toTs), newest first, by offset (counts the rows
     * at every refresh). Not used by the app: the History pages by key
     * ([historyPages], ADR-092).
     */
    internal fun flowsBetween(
        fromTs: Long,
        toTs: Long,
    ): PagingSource<Int, FlowEntity> = db.flowDao().pageByStart(fromTs, toTs)

    suspend fun flow(id: Long): Flow? = db.flowDao().get(id)?.toModel()

    /** The open flows with their app matching [filter], newest first, at most [limit]; emitted again after every flush. */
    fun openFlows(
        filter: FlowListFilter = FlowListFilter.NONE,
        limit: Int = LIVE_LIMIT,
    ): Stream<List<FlowListRow>> =
        db.flowDao().observeOpen(filter.uid, filter.countryCode, filter.proto, filter.namePattern(), limit)

    /**
     * The History: flows started in [fromTs, toTs) with their app matching
     * [filter], newest first; failed attempts only with [includeFailed].
     * Keyset paging without `COUNT` (ADR-092); the source does not follow
     * the database by itself: invalidate it after [historyChanges].
     */
    fun historyPages(
        fromTs: Long,
        toTs: Long,
        includeFailed: Boolean = false,
        filter: FlowListFilter = FlowListFilter.NONE,
    ): HistoryPagingSource = HistoryPagingSource(DaoHistoryRows(db.flowDao(), fromTs, toTs, includeFailed, filter))

    /**
     * The tables of the History (`flows`, `apps`): a first value as soon as
     * Room watches them, then one after each write that changed them.
     */
    fun historyChanges(): Stream<Set<String>> =
        db.invalidationTracker.createFlow(*HISTORY_TABLES, emitInitialState = true)

    /** The apps with flows started in [fromTs, toTs) (choices of the app filter). */
    suspend fun appsBetween(
        fromTs: Long,
        toTs: Long,
    ): List<AppOptionRow> = db.flowDao().appsBetween(fromTs, toTs)

    /** The countries of the flows started in [fromTs, toTs) (choices of the country filter). */
    suspend fun countriesBetween(
        fromTs: Long,
        toTs: Long,
    ): List<CountryOptionRow> = db.flowDao().countriesBetween(fromTs, toTs)

    /** One flow, again after every change (null once deleted by the retention). */
    fun observeFlow(id: Long): Stream<Flow?> =
        db
            .flowDao()
            .observe(id)
            .distinctUntilChanged()
            .map { it?.toModel() }

    suspend fun session(id: Long): Session? = db.sessionDao().get(id)?.toModel()

    /** `versionName` of [packageName] at [versionCode], if that version was recorded. */
    suspend fun versionName(
        packageName: String,
        versionCode: Long,
    ): String? =
        db
            .appDao()
            .versions(packageName)
            .firstOrNull { it.versionCode == versionCode }
            ?.versionName

    /**
     * The DNS answers that may have named [flow]: an answer containing its
     * destination address, from [DNS_WINDOW_MS] (30 s, the correlation window
     * of ADR-039) before its start to [DNS_SLACK_MS] after it (a flow can be
     * stamped just before the answer, ADR-073 point 8). Newest first, at most
     * [limit].
     */
    suspend fun dnsQueriesBefore(
        flow: Flow,
        limit: Int = DNS_LIMIT,
    ): List<DnsQuery> =
        db
            .dnsQueryDao()
            .answersContaining(
                fromTs = flow.startTs - DNS_WINDOW_MS,
                toTs = flow.startTs + DNS_SLACK_MS,
                needle = JsonPrimitive(flow.dstIp).toString(),
                limit = limit,
            ).map { it.toModel() }
            .filter { flow.dstIp in it.answers }

    /** The app of [uid]; null for UID -1 and for a UID never seen in a flow. */
    suspend fun app(uid: Int): App? = db.appDao().get(uid)?.toModel()

    /**
     * Counts and percentages for `dumpsys` (riga `db:`, docs/plans/M1.md §5):
     * whole database and the last 24 h before [nowTs]. Never addresses,
     * names or UIDs. [fileBytes]: size of the database files.
     */
    suspend fun diagnostics(
        nowTs: Long,
        fileBytes: Long,
    ): DbDiagnostics {
        val since = nowTs - DAY_MS
        val flows = db.flowDao()
        val all = flows.stats(Long.MIN_VALUE)
        val day = flows.stats(since)
        var publicFlows = 0L
        var publicWithGeo = 0L
        for (row in flows.geoByDestination(since)) {
            if (!IpClass.isPublic(row.dstIp)) continue
            publicFlows += row.flows
            publicWithGeo += row.withGeo
        }
        val dns = db.dnsQueryDao()
        val apps = db.appDao()
        return DbDiagnostics(
            sessions = db.sessionDao().count().toLong(),
            openSessions =
                db
                    .sessionDao()
                    .openSessionIds()
                    .size
                    .toLong(),
            flowsAll = all,
            flowsDay = day,
            publicFlowsDay = publicFlows,
            publicWithGeoDay = publicWithGeo,
            dnsAll = dns.stats(Long.MIN_VALUE),
            dnsDay = dns.stats(since),
            apps = apps.count(),
            appVersions = apps.countVersions(),
            echPublicNames = db.echPublicNameDao().count(),
            fileBytes = fileBytes,
        )
    }

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000

        private val HISTORY_TABLES = arrayOf("flows", "apps")

        /** Most open flows the Live list shows. */
        const val LIVE_LIMIT: Int = 500

        /** Correlation window of the DNS answers (ADR-039 point 6, `DnsCorrelator`). */
        const val DNS_WINDOW_MS: Long = 30_000

        /** Same tolerance as the ingestor's correlation for a flow stamped before the answer. */
        const val DNS_SLACK_MS: Long = 1_000
        private const val DNS_LIMIT = 20
    }
}

/**
 * The optional filters of the connection lists (P9b); null = no filter.
 * [nameContains] is a substring of any name of the flow (`domain`,
 * `dnsName`, `sniOuter`, `echFront`), case-insensitive for ASCII like
 * SQLite's `LIKE`; blank = no filter.
 */
data class FlowListFilter(
    val uid: Int? = null,
    val countryCode: String? = null,
    val proto: Int? = null,
    val nameContains: String? = null,
) {
    /** The `LIKE` pattern of [nameContains] with `%`, `_` and the escape escaped; null without a name filter. */
    fun namePattern(): String? {
        val text = nameContains?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return buildString(text.length + 2) {
            append('%')
            for (c in text) {
                if (c == '%' || c == '_' || c == LIKE_ESCAPE) append(LIKE_ESCAPE)
                append(c)
            }
            append('%')
        }
    }

    companion object {
        val NONE: FlowListFilter = FlowListFilter()

        /** The escape character of the name pattern (`ESCAPE` clause of `FlowDao`). */
        const val LIKE_ESCAPE: Char = '\\'
    }
}

/** `db:` line of `dumpsys` (B2, B3, B6, B8 of docs/plans/M1.md): whole database and last 24 h. */
data class DbDiagnostics(
    val sessions: Long,
    val openSessions: Long,
    val flowsAll: FlowStatsRow,
    val flowsDay: FlowStatsRow,
    val publicFlowsDay: Long,
    val publicWithGeoDay: Long,
    val dnsAll: DnsStatsRow,
    val dnsDay: DnsStatsRow,
    val apps: Long,
    val appVersions: Long,
    val echPublicNames: Long,
    val fileBytes: Long,
) {
    override fun toString(): String =
        with(flowsDay) {
            "sessions=$sessions (open $openSessions) flows=${flowsAll.flows} (open ${flowsAll.open}, " +
                "lost ${flowsAll.lost}) dns=${dnsAll.queries} apps=$apps versions=$appVersions " +
                "echNames=$echPublicNames size=${fileBytes / KIB}KiB | 24h: flows=$flows " +
                "uid=${pct(uidKnown, flows)} domain=${pct(withDomain, flows)} " +
                "tcp443Domain=${pct(tcp443WithDomain, tcp443)} ech=$ech sniOuter=$sniOuter dnsName=$dnsName " +
                "dialFailed=$dialFailed lost=$lost version=${pct(withVersion, flows)} " +
                "screenOn=$screenOn fg=$foreground/$foregroundKnown " +
                "publicGeo=${pct(publicWithGeoDay, publicFlowsDay)}/$publicFlowsDay " +
                "dns=${dnsDay.queries} (owner ${dnsDay.owner}, correlated ${dnsDay.correlated}, " +
                "passive ${dnsDay.passive}, engine ${dnsDay.engineAnswers})"
        }

    private fun pct(
        part: Long,
        total: Long,
    ): String = if (total == 0L) "-" else String.format(Locale.ROOT, "%.1f%%", part * 100.0 / total)

    private companion object {
        const val KIB = 1024L
    }
}

fun FlowEntity.toModel(): Flow =
    Flow(
        id = id,
        sessionId = sessionId,
        uid = uid,
        appVersionCode = appVersionCode,
        proto = proto,
        srcPort = srcPort,
        dstIp = dstIp,
        dstPort = dstPort,
        domain = domain,
        domainSource = DomainSource.fromWire(domainSrc),
        dnsName = dnsName,
        alpn = alpn,
        ech = ech,
        sniOuter = sniOuter,
        echFront = echFront,
        countryCode = cc,
        asn = asn,
        asOrg = asOrg,
        startTs = startTs,
        endTs = endTs,
        bytesUp = bytesUp,
        bytesDown = bytesDown,
        screenOn = screenOn,
        appForeground = appForeground,
        upstream = upstream,
        closeReason = CloseReason.fromWire(closeReason),
        dialError = dialError,
    )

fun DnsQueryEntity.toModel(): DnsQuery =
    DnsQuery(
        id = id,
        sessionId = sessionId,
        ts = ts,
        qname = qname,
        qtype = qtype,
        rcode = rcode,
        answers = AnswersJson.decode(answers),
        ttl = ttl,
        uid = uid,
        uidSource = DnsUidSource.fromWire(uidSrc),
        via = via,
        upstream = upstream,
        origin = origin,
        latencyMs = latencyMs,
    )

fun SessionEntity.toModel(): Session =
    Session(
        id = id,
        startTs = startTs,
        endTs = endTs,
        engineVersion = engineVersion,
        appVersionName = appVersionName,
        endReason = SessionEndReason.fromWire(endReason),
    )

fun AppEntity.toModel(): App =
    App(
        uid = uid,
        packageName = packageName,
        name = name,
        label = label,
        userId = userId,
        isSystem = isSystem,
        firstSeen = firstSeen,
    )
