// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model.snapshot

import java.io.InputStream
import java.net.IDN

/**
 * Registrable domain (eTLD+1) with the Public Suffix List (ADR-046): the
 * snapshot groups host names by it, so `rr3.cdn.example.co.uk` and
 * `www.example.co.uk` count under `example.co.uk`.
 *
 * The list is `publicsuffix/public_suffix_list.dat`, a copy of
 * publicsuffix/list at a fixed commit (MPL-2.0, docs/DATA_SOURCES.md), with
 * both the ICANN and the private sections (`user.github.io` is registrable).
 * Rules are matched as in https://github.com/publicsuffix/list/wiki/Format:
 * exceptions first, then the longest rule, then the default rule `*`.
 * Unicode rules are stored in punycode, the form names have on the wire.
 * Never resolves anything; IP literals have no registrable domain.
 */
class PublicSuffixList private constructor(
    private val exact: Set<String>,
    /** `*.ck` is stored as `ck`. */
    private val wildcards: Set<String>,
    /** `!www.ck` is stored as `www.ck`. */
    private val exceptions: Set<String>,
    /** Top-level labels of the ICANN section (`com`, `uk`, `ck`, `xn--55qx5d`…). */
    private val icannTlds: Set<String>,
) {
    val ruleCount: Int get() = exact.size + wildcards.size + exceptions.size

    /**
     * The registrable domain of [host] (lowercase, ASCII), or null when
     * [host] is not a valid name, is an IP literal or is itself a public
     * suffix (`co.uk`, `github.io`).
     */
    fun registrableDomain(host: String): String? {
        val name = normalize(host) ?: return null
        val labels = name.split('.')
        val suffixLabels = publicSuffixLabels(labels)
        if (suffixLabels >= labels.size) return null
        return labels.subList(labels.size - suffixLabels - 1, labels.size).joinToString(".")
    }

    /** [registrableDomain], or the normalized name itself when it is a public suffix; null if not a name. */
    fun groupKey(host: String): String? {
        val name = normalize(host) ?: return null
        return registrableDomain(name) ?: name
    }

    /**
     * True when [host] is a valid name under a TLD of the ICANN section,
     * other than `arpa`: names under `.local`, `.lan`, `.internal`,
     * `.home.arpa` or any TLD unknown to the list (the default rule) are
     * local or private names and never leave the phone in a snapshot.
     */
    fun isIcannName(host: String): Boolean {
        val name = normalize(host) ?: return false
        val tld = name.substringAfterLast('.')
        return tld != "arpa" && tld in icannTlds
    }

    /** Number of labels of the public suffix of [labels]. */
    private fun publicSuffixLabels(labels: List<String>): Int {
        for (i in labels.indices) {
            val candidate = labels.subList(i, labels.size).joinToString(".")
            // An exception rule: the suffix is the rule without its leftmost label.
            if (candidate in exceptions) return labels.size - i - 1
            if (candidate in exact) return labels.size - i
            if (i + 1 < labels.size) {
                val parent = labels.subList(i + 1, labels.size).joinToString(".")
                if (parent in wildcards) return labels.size - i
            }
        }
        // Default rule "*": the last label.
        return 1
    }

    companion object {
        /** Classpath resource of `:core:model`. */
        const val RESOURCE: String = "/publicsuffix/public_suffix_list.dat"

        private const val MAX_NAME_LENGTH = 253
        private const val MAX_LABEL_LENGTH = 63

        @Volatile
        private var bundled: PublicSuffixList? = null

        /** The bundled list, parsed once per process (a few ms: call it off the main thread). */
        fun bundled(): PublicSuffixList =
            bundled ?: synchronized(this) {
                bundled ?: load(
                    checkNotNull(PublicSuffixList::class.java.getResourceAsStream(RESOURCE)) {
                        "missing $RESOURCE"
                    },
                ).also { bundled = it }
            }

        fun load(input: InputStream): PublicSuffixList =
            input.bufferedReader(Charsets.UTF_8).use { parse(it.lineSequence()) }

        fun parse(lines: Sequence<String>): PublicSuffixList {
            val exact = HashSet<String>()
            val wildcards = HashSet<String>()
            val exceptions = HashSet<String>()
            val icannTlds = HashSet<String>()
            // Lists without section markers (tests) count as all ICANN.
            var icann = true
            for (raw in lines) {
                val line = raw.trim()
                when {
                    line.startsWith("// ===BEGIN ICANN DOMAINS===") -> icann = true
                    line.startsWith("// ===BEGIN PRIVATE DOMAINS===") -> icann = false
                }
                if (line.isEmpty() || line.startsWith("//")) continue
                // Only the first whitespace-delimited token is the rule.
                val rule = line.substringBefore(' ').substringBefore('\t')
                when {
                    rule.startsWith("!") -> toAscii(rule.substring(1))?.let(exceptions::add)
                    rule.startsWith("*.") -> toAscii(rule.substring(2))?.let(wildcards::add)
                    rule == "*" -> Unit
                    else -> toAscii(rule)?.let(exact::add)
                }
                if (icann &&
                    rule != "*"
                ) {
                    toAscii(rule.removePrefix("!").removePrefix("*."))?.let {
                        icannTlds +=
                            it.substringAfterLast('.')
                    }
                }
            }
            return PublicSuffixList(exact, wildcards, exceptions, icannTlds)
        }

        /** Lowercase ASCII without the trailing dot, or null for anything that is not a DNS name. */
        fun normalize(host: String): String? {
            var name = host.trim().trimEnd('.')
            if (name.isEmpty() || name.length > MAX_NAME_LENGTH * 4) return null
            if (isIpLiteral(name)) return null
            if (name.any { it.code > 0x7F }) name = toAscii(name) ?: return null
            name = name.lowercase()
            if (name.length > MAX_NAME_LENGTH) return null
            val labels = name.split('.')
            if (labels.any { it.isEmpty() || it.length > MAX_LABEL_LENGTH || !it.all(::isNameChar) }) return null
            // A name made of digits and dots only would be a (partial) IPv4 literal.
            if (labels.last().all { it.isDigit() }) return null
            return name
        }

        /** IPv4 dotted quad, IPv6 (with or without brackets or zone). Names never contain ':'. */
        fun isIpLiteral(text: String): Boolean {
            val t = text.trim()
            if (':' in t || t.startsWith("[")) return true
            val parts = t.split('.')
            return parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } }
        }

        private fun isNameChar(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_'

        private fun toAscii(name: String): String? =
            try {
                IDN.toASCII(name, IDN.ALLOW_UNASSIGNED).lowercase().takeIf { it.isNotEmpty() }
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}
