// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ech

import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.retention.RetentionPolicy
import dev.hopwatch.core.engine.EngineConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/** Reads the ECH public names seen since a given instant, most recent first. */
fun interface EchNameSource {
    suspend fun recent(
        sinceTs: Long,
        limit: Int,
    ): List<String>
}

/**
 * The `echFronts` key of the engine config (ADR-075): the ECH public names of
 * `ech_public_names` seen in the last min(retention, 30) days, the most
 * recent first, at most [EngineConfig.MAX_ECH_FRONTS] names and
 * [EngineConfig.MAX_ECH_FRONTS_JSON_BYTES] of JSON. Read at every VPN start,
 * before `Start`: a slow, blocked or failing database gives an empty list
 * after [timeoutMs], never a later start.
 */
class EchFronts(
    private val source: EchNameSource,
    private val retentionDays: () -> Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun load(timeoutMs: Long = TIMEOUT_MS): List<String> {
        // Not withContext: it returns only when its block does, and a read blocked
        // in SQLite ignores cancellation. The read is left behind instead (cancelled).
        val read =
            CoroutineScope(io).async {
                val since = RetentionPolicy.echCutoff(clock(), retentionDays())
                capped(source.recent(since, EngineConfig.MAX_ECH_FRONTS))
            }
        return try {
            withTimeoutOrNull(timeoutMs) { read.await() } ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        } finally {
            read.cancel()
        }
    }

    companion object {
        /** Short: the VPN start waits for it. */
        const val TIMEOUT_MS: Long = 500

        /** `ech_public_names` of [db]. */
        fun source(db: HopDatabase): EchNameSource =
            EchNameSource { since, limit -> db.echPublicNameDao().recent(since, limit) }

        /**
         * Keeps the names in order while the JSON array stays within the
         * byte cap. Names are what the engine validated (ADR-067: lowercase
         * ASCII); anything else is skipped, so the size is exact.
         */
        fun capped(names: List<String>): List<String> {
            val out = ArrayList<String>(minOf(names.size, EngineConfig.MAX_ECH_FRONTS))
            var bytes = 2 // []
            for (name in names) {
                if (out.size == EngineConfig.MAX_ECH_FRONTS) break
                if (!isPlainName(name)) continue
                val cost = name.length + 2 + if (out.isEmpty()) 0 else 1
                if (bytes + cost > EngineConfig.MAX_ECH_FRONTS_JSON_BYTES) break
                bytes += cost
                out += name
            }
            return out
        }

        private const val MAX_NAME = 253

        /** Lowercase ASCII host name of 1..253 characters: what the engine accepts in `echFronts`. */
        fun isPlainName(name: String): Boolean =
            name.length in 1..MAX_NAME &&
                name.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' || it == '_' }
    }
}
