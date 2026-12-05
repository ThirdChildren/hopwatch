// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

/**
 * Public or not, for the B8 measure of `dumpsys` (≥ 95 % of the flows towards
 * public IPs with country and ASN). Works on the text written by the engine
 * (Go `netip` form: lowercase, compressed IPv6); it never resolves anything.
 * The same special ranges as the engine's GeoIP (P6), close enough for a
 * diagnostic.
 */
internal object IpClass {
    fun isPublic(ip: String): Boolean {
        val text = ip.substringBefore('%').lowercase()
        return if (':' in text) isPublicV6(text) else ipv4(text)?.let(::isPublicV4) ?: false
    }

    private fun isPublicV6(text: String): Boolean {
        // IPv4-mapped (::ffff:a.b.c.d) and NAT64 (64:ff9b::/96): the embedded IPv4 decides.
        embeddedV4(text, "::ffff:")?.let { return isPublicV4(it) }
        embeddedV4(text, "64:ff9b::")?.let { return isPublicV4(it) }
        val groups = text.split(':')
        val first = groups[0].ifEmpty { "0" }.toIntOrNull(radix = 16) ?: return false
        val second = groups.getOrNull(1)?.ifEmpty { "0" }?.toIntOrNull(radix = 16) ?: 0
        return when {
            // Only 2000::/3 is global unicast: this excludes ::, ::1, ULA, link-local, multicast.
            first and 0xE000 != 0x2000 -> false

            // 2001::/23 (IETF protocol assignments, Teredo included) and 2001:db8::/32 (documentation).
            first == 0x2001 && (second < 0x200 || second == 0xdb8) -> false

            // 3fff::/20 (documentation, RFC 9637).
            first == 0x3fff && second < 0x1000 -> false

            else -> true
        }
    }

    private fun embeddedV4(
        text: String,
        prefix: String,
    ): IntArray? {
        if (!text.startsWith(prefix)) return null
        val rest = text.removePrefix(prefix)
        if ('.' in rest) return ipv4(rest)
        val groups = rest.split(':')
        if (groups.size != 2) return null
        val hi = groups[0].toIntOrNull(radix = 16)?.takeIf { it <= 0xFFFF } ?: return null
        val lo = groups[1].toIntOrNull(radix = 16)?.takeIf { it <= 0xFFFF } ?: return null
        return intArrayOf(hi shr 8, hi and 0xFF, lo shr 8, lo and 0xFF)
    }

    private fun isPublicV4(a: IntArray): Boolean {
        val (b0, b1, b2) = Triple(a[0], a[1], a[2])
        // 192.88.99.0/24: 6to4 relay anycast (RFC 7526), not one host and no meaningful geo.
        return when {
            b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224 -> false
            b0 == 100 && b1 in 64..127 -> false
            b0 == 169 && b1 == 254 -> false
            b0 == 172 && b1 in 16..31 -> false
            b0 == 192 && b1 == 168 -> false
            b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2) -> false
            b0 == 192 && b1 == 88 && b2 == 99 -> false
            b0 == 198 && (b1 == 18 || b1 == 19) -> false
            b0 == 198 && b1 == 51 && b2 == 100 -> false
            b0 == 203 && b1 == 0 && b2 == 113 -> false
            else -> true
        }
    }

    private fun ipv4(text: String): IntArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for ((i, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            out[i] = part.toInt().takeIf { it <= 255 } ?: return null
        }
        return out
    }
}
