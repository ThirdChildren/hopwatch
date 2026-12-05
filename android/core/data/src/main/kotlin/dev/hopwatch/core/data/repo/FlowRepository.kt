// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import androidx.paging.PagingSource
import dev.hopwatch.core.data.db.AnswersJson
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.dao.DnsStatsRow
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
import java.util.Locale

/** Read side of the capture database (the lists arrive in P9a). Writes belong to the ingestor only. */
class FlowRepository(
    private val db: HopDatabase,
) {
    /** Flows started in [fromTs, toTs), newest first (rows; map with [toModel] in the pager). */
    fun flowsBetween(
        fromTs: Long,
        toTs: Long,
    ): PagingSource<Int, FlowEntity> = db.flowDao().pageByStart(fromTs, toTs)

    suspend fun flow(id: Long): Flow? = db.flowDao().get(id)?.toModel()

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

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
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
