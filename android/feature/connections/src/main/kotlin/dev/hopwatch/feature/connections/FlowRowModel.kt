// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.compose.ui.graphics.ImageBitmap
import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.model.CloseReason
import dev.hopwatch.core.model.DomainSource
import dev.hopwatch.core.model.Flow
import dev.hopwatch.core.model.Uids

/**
 * One row of the connection lists, already formatted (ADR-062): the
 * composable shows these values and nothing else. Two rows with the same
 * visible content are equal, so an unchanged list does not recompose.
 */
data class FlowRowModel(
    val id: Long,
    /** Start of the flow: with [id], its place in the History (keyset paging, ADR-092); never shown. */
    val startTs: Long,
    /** App label, "Unknown app" for UID -1 (finding 45), "UID n" for a UID without an `apps` row. */
    val app: String,
    /** Shown in place of the icon when the app has none. */
    val appInitial: String,
    val icon: ImageBitmap?,
    /** Domain, IP address or "Encrypted name (ECH)" ([nameKind]). */
    val name: String,
    val nameKind: NameKind,
    /** `dnsName` differs from the domain shown (ADR-075): the detail lists both. */
    val otherDnsName: Boolean,
    /** "TCP 443". */
    val destination: String,
    val country: String?,
    val asOrg: String?,
    /** [destination], [country] and [asOrg] on one line ("TCP 443 · US · Example Org"). */
    val details: String,
    /** "↑ 1.2 kB  ↓ 30 kB" and its spoken form. */
    val traffic: String,
    val trafficDescription: String,
    /** Start time and duration ("14:03:12 · 2 min"); an open flow's duration grows. */
    val time: String,
    val screenOff: Boolean,
    /** `dial_failed`: hidden by default (shown only once the filter arrives, P9b). */
    val failed: Boolean,
)

enum class NameKind {
    /** A name read from the connection (SNI, HTTP Host) or from DNS. */
    DOMAIN,

    /** `sni_outer`: the outer name of an ECH connection, shown as uncertain (ADR-066, ADR-075). */
    UNCERTAIN,

    /** Only an ECH front is known: "Encrypted name (ECH)", never the front in place of the domain. */
    ENCRYPTED,

    /** No name at all: the IP address. */
    ADDRESS,
}

/** Where a name of a flow comes from, as the detail shows it. */
enum class NameSource {
    TLS,
    HTTP,
    ECH_OUTER,
    DNS,
    ECH_FRONT,
    OTHER,
}

data class NameCandidate(
    val name: String,
    val source: NameSource,
)

/**
 * The naming rules of the lists and the detail (ADR-066, ADR-072, ADR-075,
 * finding 30). The engine already chose `domain`; the app never reclassifies
 * a flow, it only decides how to show the names it has:
 * - the row shows `domain` (uncertain with `sni_outer`); with no domain, a
 *   DNS name if there is one; with only an ECH front, "Encrypted name (ECH)"
 *   (the front is never shown in place of the domain); else the IP;
 * - the detail lists every distinct name with its source, the ECH front
 *   always included (never as proof that it is not the destination).
 */
object FlowNaming {
    data class RowName(
        /** Null for [NameKind.ENCRYPTED] and [NameKind.ADDRESS]: the caller supplies the text. */
        val name: String?,
        val kind: NameKind,
        val otherDnsName: Boolean,
    )

    fun rowName(
        domain: String?,
        domainSource: DomainSource,
        dnsName: String?,
        echFront: String?,
    ): RowName =
        when {
            domain != null -> {
                RowName(
                    name = domain,
                    kind = if (domainSource == DomainSource.SNI_OUTER) NameKind.UNCERTAIN else NameKind.DOMAIN,
                    otherDnsName = dnsName != null && dnsName != domain,
                )
            }

            dnsName != null -> {
                RowName(dnsName, NameKind.DOMAIN, otherDnsName = false)
            }

            echFront != null -> {
                RowName(null, NameKind.ENCRYPTED, otherDnsName = false)
            }

            else -> {
                RowName(null, NameKind.ADDRESS, otherDnsName = false)
            }
        }

    fun candidates(flow: Flow): List<NameCandidate> =
        buildList {
            flow.domain?.let { add(NameCandidate(it, sourceOf(flow.domainSource))) }
            flow.dnsName?.takeIf { it != flow.domain }?.let { add(NameCandidate(it, NameSource.DNS)) }
            // The outer name is either the domain (not a front) or the front: shown on its own only if it is neither.
            flow.sniOuter
                ?.takeIf { it != flow.domain && it != flow.echFront }
                ?.let { add(NameCandidate(it, NameSource.ECH_OUTER)) }
            flow.echFront?.let { add(NameCandidate(it, NameSource.ECH_FRONT)) }
        }

    fun sourceOf(source: DomainSource): NameSource =
        when (source) {
            DomainSource.SNI -> NameSource.TLS
            DomainSource.HTTP -> NameSource.HTTP
            DomainSource.SNI_OUTER -> NameSource.ECH_OUTER
            DomainSource.DNS -> NameSource.DNS
            DomainSource.NONE, DomainSource.OTHER -> NameSource.OTHER
        }
}

/** Durations at the precision of a row (minutes from 1 min on, so an open flow's row changes rarely) or of the detail. */
internal object Durations {
    private const val MINUTE = 60L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR

    fun row(
        ms: Long,
        texts: ConnectionsTexts,
    ): String = format(ms, texts, withSeconds = false)

    fun detail(
        ms: Long,
        texts: ConnectionsTexts,
    ): String = format(ms, texts, withSeconds = true)

    /**
     * A value that changes exactly when the text of [row] changes for the
     * duration [ms]: an open flow's row is formatted again only then.
     */
    fun rowKey(ms: Long): Long {
        val s = ms.coerceAtLeast(0) / 1000
        return when {
            s < MINUTE -> s
            s < DAY -> MINUTE + s / MINUTE
            else -> MINUTE + DAY / MINUTE + s / HOUR
        }
    }

    /** Milliseconds until the row text of an open flow [ms] old changes (next second, minute or hour). */
    fun rowNextChangeMs(ms: Long): Long {
        val d = ms.coerceAtLeast(0)
        val unit =
            when {
                d < MINUTE * 1000 -> 1000L
                d < DAY * 1000 -> MINUTE * 1000
                else -> HOUR * 1000
            }
        return unit - d % unit
    }

    /** The detail of an open flow shows seconds below one hour: when its text changes. */
    fun detailNextChangeMs(ms: Long): Long {
        val d = ms.coerceAtLeast(0)
        val unit =
            when {
                d < HOUR * 1000 -> 1000L
                d < DAY * 1000 -> MINUTE * 1000
                else -> HOUR * 1000
            }
        return unit - d % unit
    }

    private fun format(
        ms: Long,
        texts: ConnectionsTexts,
        withSeconds: Boolean,
    ): String {
        val s = ms.coerceAtLeast(0) / 1000
        return when {
            s < MINUTE -> {
                texts.string(R.string.connections_duration_seconds, s)
            }

            s < HOUR && withSeconds -> {
                texts.string(
                    R.string.connections_duration_minutes_seconds,
                    s / MINUTE,
                    s % MINUTE,
                )
            }

            s < HOUR -> {
                texts.string(R.string.connections_duration_minutes, s / MINUTE)
            }

            s < DAY -> {
                texts.string(R.string.connections_duration_hours, s / HOUR, s % HOUR / MINUTE)
            }

            else -> {
                texts.string(R.string.connections_duration_days, s / DAY, s % DAY / HOUR)
            }
        }
    }
}

internal fun protocolName(
    proto: Int,
    texts: ConnectionsTexts,
): String =
    when (proto) {
        Flow.PROTO_TCP -> texts.string(R.string.connections_proto_tcp)
        Flow.PROTO_UDP -> texts.string(R.string.connections_proto_udp)
        else -> texts.string(R.string.connections_proto_other, proto)
    }

/** App label for a row or the detail: the `apps` label, else "Unknown app" (UID -1) or "UID n". */
internal fun appLabel(
    uid: Int,
    label: String?,
    texts: ConnectionsTexts,
): String =
    when {
        label != null -> label
        uid == Uids.UNKNOWN -> texts.string(R.string.connections_unknown_app)
        else -> texts.string(R.string.connections_uid_app, uid)
    }

internal fun initialOf(label: String): String =
    label
        .firstOrNull { it.isLetterOrDigit() }
        ?.uppercaseChar()
        ?.toString() ?: "?"

/** Builds [FlowRowModel]s; runs off the main thread (the icons are loaded on IO by the cache). */
class FlowRowMapper(
    private val texts: ConnectionsTexts,
    private val icons: suspend (packageName: String) -> ImageBitmap?,
) {
    suspend fun map(
        row: FlowListRow,
        now: Long,
    ): FlowRowModel {
        val naming =
            FlowNaming.rowName(row.domain, DomainSource.fromWire(row.domainSrc), row.dnsName, row.echFront)
        val name =
            naming.name ?: when (naming.kind) {
                NameKind.ENCRYPTED -> texts.string(R.string.connections_name_encrypted)
                else -> row.dstIp
            }
        val app = appLabel(row.uid, row.appLabel, texts)
        val up = texts.bytes(row.bytesUp)
        val down = texts.bytes(row.bytesDown)
        val destination =
            texts.string(R.string.connections_destination, protocolName(row.proto, texts), row.dstPort)
        return FlowRowModel(
            id = row.id,
            startTs = row.startTs,
            app = app,
            appInitial = if (row.uid == Uids.UNKNOWN) "?" else initialOf(app),
            icon = row.appPackage?.let { icons(it) },
            name = name,
            nameKind = naming.kind,
            otherDnsName = naming.otherDnsName,
            destination = destination,
            country = row.cc,
            asOrg = row.asOrg,
            details =
                listOfNotNull(
                    destination,
                    row.cc,
                    row.asOrg,
                ).joinToString(texts.string(R.string.connections_separator)),
            traffic = texts.string(R.string.connections_traffic, up, down),
            trafficDescription = texts.string(R.string.connections_traffic_description, up, down),
            time = timeText(row, now),
            screenOff = !row.screenOn,
            failed = row.closeReason == CloseReason.DIAL_FAILED.wire,
        )
    }

    /** Start time and duration of [row] at [now] ("14:03:12 · 2 min"). */
    fun timeText(
        row: FlowListRow,
        now: Long,
    ): String =
        texts.string(
            R.string.connections_row_time,
            texts.time(row.startTs),
            Durations.row(durationOf(row, now), texts),
        )
}
