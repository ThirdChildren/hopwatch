// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.data.repo.HistoryKey
import dev.hopwatch.core.data.repo.HistoryPagingSource
import dev.hopwatch.core.data.repo.HistoryRows
import java.time.Instant
import java.time.ZoneId

/** Resources as "#id(args)": tests compare with the same function, never with Android resources. */
class FakeTexts : ConnectionsTexts {
    override fun string(
        id: Int,
        vararg args: Any,
    ): String = if (args.isEmpty()) "#$id" else "#$id" + args.joinToString(",", "(", ")")

    override fun bytes(value: Long): String = "${value}B"

    override fun number(value: Long): String = "n$value"

    override fun time(ts: Long): String = "t$ts"

    override fun dateTime(ts: Long): String = "d$ts"

    override fun quantity(
        id: Int,
        count: Int,
        vararg args: Any,
    ): String = "#$id[$count]" + args.joinToString(",", "(", ")")

    /** Days of [date] are local dates of this zone, as on the device. */
    var zone: ZoneId = ZoneId.of("Europe/Rome")

    override fun date(ts: Long): String =
        "day" +
            Instant
                .ofEpochMilli(ts)
                .atZone(zone)
                .toLocalDate()

    override fun countryName(code: String): String = "country:$code"

    /** Changed by a test to simulate a new language or 12/24 h setting. */
    var formats: Any = 0

    override fun formatKey(): Any = formats
}

fun listRow(
    id: Long,
    uid: Int = 10_123,
    startTs: Long = 0,
    endTs: Long? = null,
    domain: String? = null,
    domainSrc: String = "none",
    dnsName: String? = null,
    echFront: String? = null,
    sniOuter: String? = null,
    appLabel: String? = "Example",
    appPackage: String? = "org.example.app",
    closeReason: String? = null,
    screenOn: Boolean = true,
    bytesDown: Long = 2_000,
) = FlowListRow(
    id = id,
    uid = uid,
    proto = 6,
    dstIp = "192.0.2.$id",
    dstPort = 443,
    domain = domain,
    domainSrc = domainSrc,
    dnsName = dnsName,
    ech = sniOuter != null,
    sniOuter = sniOuter,
    echFront = echFront,
    cc = "US",
    asOrg = "Example Org",
    startTs = startTs,
    endTs = endTs,
    bytesUp = 100,
    bytesDown = bytesDown,
    screenOn = screenOn,
    closeReason = closeReason,
    appLabel = appLabel,
    appPackage = appPackage,
)

/** The History over [rows] with the keyset logic of the app ([HistoryPagingSource]), in the History order. */
class ListHistoryRows(
    rows: List<FlowListRow>,
) : HistoryRows {
    private val ordered = rows.sortedWith(compareByDescending<FlowListRow> { it.startTs }.thenByDescending { it.id })

    override suspend fun newest(limit: Int): List<FlowListRow> = ordered.take(limit)

    override suspend fun after(
        key: HistoryKey,
        inclusive: Boolean,
        limit: Int,
    ): List<FlowListRow> = ordered.filter { (inclusive && it.isKey(key)) || it.isOlderThan(key) }.take(limit)

    override suspend fun before(
        key: HistoryKey,
        limit: Int,
    ): List<FlowListRow> = ordered.filter { !it.isKey(key) && !it.isOlderThan(key) }.asReversed().take(limit)

    private fun FlowListRow.isKey(key: HistoryKey) = startTs == key.startTs && id == key.id

    private fun FlowListRow.isOlderThan(key: HistoryKey) =
        startTs < key.startTs || (startTs == key.startTs && id < key.id)
}

fun historySourceOf(rows: List<FlowListRow>): HistoryPagingSource = HistoryPagingSource(ListHistoryRows(rows))
