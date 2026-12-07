// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.serialization.Serializable

/**
 * `dotServer` of the engine config (docs/ENGINE_API.md, ADR-051): the TLS
 * name the resolver's certificate must match and 1 to [MAX_ADDRS] IP
 * literals, port 853 implied. The addresses are literals: the engine never
 * resolves a name to find its resolver.
 */
@Serializable
public data class DotServer(
    public val name: String,
    public val addrs: List<String>,
) {
    public companion object {
        /** The engine refuses more (docs/ENGINE_API.md, `dotServer`). */
        public const val MAX_ADDRS: Int = 4

        /** The engine refuses longer names. */
        public const val MAX_NAME_LENGTH: Int = 253

        private const val MAX_LABEL_LENGTH = 63

        /**
         * Validates what the user typed for a custom resolver: [name] (a host
         * name) and [addresses] (1 to [MAX_ADDRS] IP literals separated by
         * commas, spaces or new lines). Stricter than the engine, so a saved
         * resolver never makes `Start` fail: no `%zone`, no link-local,
         * loopback, unspecified, multicast, broadcast or reserved address,
         * no IPv4-mapped form, nothing in the TUN subnets (`10.111.222.0/30`,
         * `fd00:6877::/126`). The name is kept in lower case, the addresses
         * in lower case without duplicates.
         */
        public fun parse(
            name: String,
            addresses: String,
        ): DotServerParse {
            val host = normalizeName(name) ?: return DotServerParse.Invalid(DotServerError.NAME)
            val parts = addresses.split(',', ' ', '\n', '\t', ';').map(String::trim).filter(String::isNotEmpty)
            if (parts.isEmpty()) return DotServerParse.Invalid(DotServerError.NO_ADDRESS)
            val addrs = mutableListOf<String>()
            // Duplicates by address, not by spelling (2001:db8::1 = 2001:0db8:0:0::1).
            val seen = mutableListOf<ByteArray>()
            for (part in parts) {
                val literal = part.lowercase()
                val bytes = IpLiteral.parse(literal) ?: return DotServerParse.Invalid(DotServerError.ADDRESS)
                if (!IpLiteral.isAllowedResolver(bytes)) {
                    return DotServerParse.Invalid(DotServerError.ADDRESS_NOT_ALLOWED)
                }
                if (seen.none { it.contentEquals(bytes) }) {
                    seen += bytes
                    addrs += literal
                }
            }
            if (addrs.size > MAX_ADDRS) return DotServerParse.Invalid(DotServerError.TOO_MANY_ADDRESSES)
            return DotServerParse.Valid(DotServer(host, addrs))
        }

        /** [server] would pass [parse] unchanged (a saved value read back from the settings). */
        public fun isValid(server: DotServer): Boolean =
            (parse(server.name, server.addrs.joinToString(",")) as? DotServerParse.Valid)?.server == server

        /**
         * The name the engine accepts (`validDoTName`): labels of 1 to 63
         * ASCII letters, digits and hyphens (not at either end), at most
         * [MAX_NAME_LENGTH] characters, no trailing dot, not an IP literal
         * (the last label is not all digits). Lower case; null if invalid.
         */
        public fun normalizeName(raw: String): String? {
            val name = raw.trim().lowercase()
            if (name.isEmpty() || name.length > MAX_NAME_LENGTH) return null
            val labels = name.split('.')
            val validLabels =
                labels.all { label ->
                    label.length in 1..MAX_LABEL_LENGTH &&
                        label.first() != '-' &&
                        label.last() != '-' &&
                        label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
                }
            return name.takeIf { validLabels && !labels.last().all { it in '0'..'9' } }
        }
    }
}

/** Outcome of [DotServer.parse]. */
public sealed interface DotServerParse {
    public data class Valid(
        public val server: DotServer,
    ) : DotServerParse

    public data class Invalid(
        public val error: DotServerError,
    ) : DotServerParse
}

/** Why a custom resolver was refused; the UI explains each one. */
public enum class DotServerError {
    NAME,
    NO_ADDRESS,
    TOO_MANY_ADDRESSES,

    /** Not an IP literal (names are not resolved; `%zone` and ports are not accepted). */
    ADDRESS,

    /** A literal that cannot be a DoT resolver of the phone (loopback, multicast, the TUN, …). */
    ADDRESS_NOT_ALLOWED,
}

/**
 * The resolvers offered by the settings (ADR-051, verified on 2026-11-29 on
 * https://docs.quad9.net/services/ and
 * https://developers.cloudflare.com/1.1.1.1/encryption/dns-over-tls/).
 */
public object DotPresets {
    /** The default: Quad9 with its filter of malicious domains (answered as NXDOMAIN). */
    public val QUAD9: DotServer =
        DotServer("dns.quad9.net", listOf("9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9"))

    /** Quad9 "No Threat Blocking" (update of ADR-051 of 2026-11-29). */
    public val QUAD9_UNFILTERED: DotServer =
        DotServer("dns10.quad9.net", listOf("9.9.9.10", "149.112.112.10", "2620:fe::10", "2620:fe::fe:10"))

    public val CLOUDFLARE: DotServer =
        DotServer(
            "one.one.one.one",
            listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001"),
        )

    public val DEFAULT: DotServer = QUAD9
}

/**
 * How the fake DNS forwards the queries: the keys `dnsUpstream`,
 * `dotServer` and `dnsFallback` (ADR-051), always written together, so the
 * engine never falls back on its own default (`network`, finding 47).
 */
public sealed interface DnsUpstreamConfig {
    public val wireUpstream: String
    public val wireFallback: String

    /** In clear to the DNS servers of the underlying network (ADR-039): the user's explicit choice. */
    public data object Network : DnsUpstreamConfig {
        override val wireUpstream: String get() = EngineConfig.DNS_UPSTREAM_NETWORK
        override val wireFallback: String get() = EngineConfig.DNS_FALLBACK_NONE
    }

    /**
     * DNS over TLS to [server]. With [fallbackToNetwork] a query that fails
     * over DoT goes in clear to the DNS servers of the network: whoever
     * blocks port 853 or forges the certificate then gets the queries in
     * clear (finding 47). Off by default.
     */
    public data class Dot(
        public val server: DotServer,
        public val fallbackToNetwork: Boolean = false,
    ) : DnsUpstreamConfig {
        override val wireUpstream: String get() = EngineConfig.DNS_UPSTREAM_DOT
        override val wireFallback: String
            get() = if (fallbackToNetwork) EngineConfig.DNS_FALLBACK_NETWORK else EngineConfig.DNS_FALLBACK_NONE
    }

    public companion object {
        /** DoT to Quad9, no fallback in clear (ADR-051). */
        public val DEFAULT: DnsUpstreamConfig = Dot(DotPresets.DEFAULT)
    }
}

/** `dotState` of `Stats()` and `state` of `dns_upstream` (docs/ENGINE_API.md). */
public enum class DotState(
    internal val wire: String,
) {
    /** `dnsUpstream: network`, or the fake DNS is off. */
    OFF("off"),

    /** No connection open and no failure since the last answer: working (finding 47). */
    IDLE("idle"),
    OK("ok"),

    /** The last query or handshake failed on every address. */
    FAILING("failing"),

    /** Not sent by this engine, or a state added later. */
    UNKNOWN(""),
    ;

    public companion object {
        public fun fromWire(value: String?): DotState =
            entries.firstOrNull { it != UNKNOWN && it.wire == value } ?: UNKNOWN
    }
}

/**
 * IP literals checked without any lookup (`InetAddress.getByName` would
 * resolve a name, `InetAddresses` is not on the JVM of the unit tests). The
 * grammar is the one of Go's `netip.ParseAddr`, without zones: IPv4 dotted
 * decimal without leading zeros; IPv6 with at most one `::`, which stands
 * for at least one group, and an optional dotted IPv4 tail.
 */
internal object IpLiteral {
    private const val V4_BYTES = 4
    private const val V6_BYTES = 16
    private const val MAX_GROUP_DIGITS = 4
    private const val MAX_OCTET = 255
    private const val MAX_V6_LENGTH = 45

    fun parse(text: String): ByteArray? = if (':' in text) parseV6(text) else parseV4(text)

    private fun parseV4(text: String): ByteArray? {
        val parts = text.split('.')
        if (parts.size != V4_BYTES) return null
        val bytes = ByteArray(V4_BYTES)
        parts.forEachIndexed { i, part ->
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toInt()
            if (value > MAX_OCTET) return null
            bytes[i] = value.toByte()
        }
        return bytes
    }

    private fun parseV6(text: String): ByteArray? {
        if (text.length > MAX_V6_LENGTH) return null
        val ellipsis = text.indexOf("::")
        if (ellipsis >= 0 && text.indexOf("::", ellipsis + 1) >= 0) return null
        val head = if (ellipsis >= 0) text.substring(0, ellipsis) else text
        val tail = if (ellipsis >= 0) text.substring(ellipsis + 2) else ""
        val headBytes = groups(head, lastMayBeV4 = ellipsis < 0) ?: return null
        val tailBytes = groups(tail, lastMayBeV4 = true) ?: return null
        val total = headBytes.size + tailBytes.size
        val out = ByteArray(V6_BYTES)
        if (ellipsis < 0) {
            if (total != V6_BYTES) return null
            headBytes.copyInto(out)
        } else {
            // The :: must stand for at least one group of zeros.
            if (total > V6_BYTES - 2) return null
            headBytes.copyInto(out)
            tailBytes.copyInto(out, V6_BYTES - tailBytes.size)
        }
        return out
    }

    private fun groups(
        text: String,
        lastMayBeV4: Boolean,
    ): ByteArray? {
        if (text.isEmpty()) return ByteArray(0)
        val parts = text.split(':')
        val out = ArrayList<Byte>(V6_BYTES)
        parts.forEachIndexed { i, part ->
            if (i == parts.lastIndex && lastMayBeV4 && '.' in part) {
                parseV4(part)?.forEach { out += it } ?: return null
                return@forEachIndexed
            }
            if (part.isEmpty() || part.length > MAX_GROUP_DIGITS) return null
            if (part.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            val value = part.toInt(radix = 16)
            out += (value shr 8).toByte()
            out += value.toByte()
        }
        return if (out.size > V6_BYTES) null else out.toByteArray()
    }

    /**
     * A literal the settings accept for a DoT resolver: globally routable
     * or private unicast. Refused: `0.0.0.0/8`, `127.0.0.0/8`,
     * `169.254.0.0/16`, `224.0.0.0/3` (multicast, reserved, broadcast), the
     * TUN `10.111.222.0/30`; IPv6 `::/80` (unspecified, loopback,
     * IPv4-compatible and IPv4-mapped), `fe80::/10`, `ff00::/8`, the TUN
     * `fd00:6877::/126`.
     */
    fun isAllowedResolver(bytes: ByteArray): Boolean {
        val b = bytes.map { it.toInt() and 0xff }
        return if (b.size == V4_BYTES) {
            b[0] != 0 && b[0] != 127 && !(b[0] == 169 && b[1] == 254) && b[0] < 224 &&
                !(b[0] == 10 && b[1] == 111 && b[2] == 222 && b[3] < 4)
        } else {
            val tun = listOf(0xfd, 0x00, 0x68, 0x77)
            b.take(10).any { it != 0 } &&
                !(b[0] == 0xfe && (b[1] and 0xc0) == 0x80) &&
                b[0] != 0xff &&
                !(b.take(4) == tun && (4 until 15).all { b[it] == 0 } && b[15] < 4)
        }
    }
}
