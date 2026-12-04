// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

/**
 * Attributes DNS queries without an app UID (most come from `netd`) to the
 * first flow towards one of their answers (ADR-039 point 6): IP of the answer
 * → query, for [windowMs] (30 s) and at most [maxEntries] IPs (4096; the
 * oldest go first). Times are the engine's event timestamps. Not thread
 * safe: used only by the ingestor's writer.
 */
class DnsCorrelator(
    private val windowMs: Long = WINDOW_MS,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    /** One query waiting for its flow. [rowId] is 0 until the query row is written. */
    class Query(
        val ts: Long,
    ) {
        var rowId: Long = 0
        var uid: Int? = null
            private set

        val isResolved: Boolean get() = uid != null

        internal fun resolve(uid: Int) {
            this.uid = uid
        }
    }

    // Insertion order is (almost) time order: the eldest entry expires first.
    private val byIp = LinkedHashMap<String, Query>()

    val size: Int get() = byIp.size

    /** Registers [query] for every IP literal in [answers]; a later query for the same IP replaces it. */
    fun register(
        query: Query,
        answers: List<String>,
    ) {
        for (ip in answers) {
            if (!looksLikeIpLiteral(ip)) continue
            byIp.remove(ip)
            byIp[ip] = query
        }
        while (byIp.size > maxEntries) byIp.remove(byIp.keys.first())
        expire(query.ts)
    }

    /**
     * A flow opened at [ts] towards [dstIp] with [uid]: returns the query it
     * resolves, or null. A query is resolved once, by its first flow with a
     * known UID (>= 0) within the window.
     */
    fun onFlow(
        dstIp: String,
        ts: Long,
        uid: Int,
    ): Query? {
        expire(ts)
        if (uid < 0) return null
        val query = byIp[dstIp] ?: return null
        if (query.isResolved || ts - query.ts > windowMs || query.ts - ts > CLOCK_SLACK_MS) return null
        query.resolve(uid)
        return query
    }

    fun clear() = byIp.clear()

    private fun expire(now: Long) {
        val iterator = byIp.values.iterator()
        while (iterator.hasNext()) {
            val query = iterator.next()
            if (now - query.ts <= windowMs) break
            iterator.remove()
        }
    }

    companion object {
        const val WINDOW_MS: Long = 30_000
        const val MAX_ENTRIES: Int = 4096

        /** The engine stamps the answer when it writes it; the flow's first packet can carry an earlier ms. */
        private const val CLOCK_SLACK_MS = 1_000L

        /** IPv4 or IPv6 text (no resolution ever happens here); CNAME targets are skipped. */
        internal fun looksLikeIpLiteral(value: String): Boolean =
            value.isNotEmpty() &&
                value.length <= MAX_IP_TEXT &&
                (
                    (':' in value && value.all { it.isHexDigitOrPunct() }) ||
                        (value.count { it == '.' } == 3 && value.all { it in '0'..'9' || it == '.' })
                )

        private const val MAX_IP_TEXT = 45

        private fun Char.isHexDigitOrPunct(): Boolean =
            this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F' || this == ':' || this == '.'
    }
}
