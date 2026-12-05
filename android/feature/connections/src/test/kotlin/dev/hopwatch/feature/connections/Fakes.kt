// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import dev.hopwatch.core.data.db.dao.FlowListRow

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
    bytesDown = 2_000,
    screenOn = screenOn,
    closeReason = closeReason,
    appLabel = appLabel,
    appPackage = appPackage,
)
