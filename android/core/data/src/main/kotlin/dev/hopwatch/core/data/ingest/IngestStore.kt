// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.AppVersionEntity
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.FlowEntity

/**
 * Changes to a flow written by an earlier flush (merged `flow_update` and
 * `flow_close` events). Null fields leave the column unchanged.
 */
data class FlowChanges(
    val id: Long,
    val bytesUp: Long,
    val bytesDown: Long,
    val domain: String? = null,
    val domainSrc: String? = null,
    val dnsName: String? = null,
    val alpn: String? = null,
    val ech: Boolean? = null,
    val sniOuter: String? = null,
    val echFront: String? = null,
    val cc: String? = null,
    val asn: Long? = null,
    val asOrg: String? = null,
    val endTs: Long? = null,
    val closeReason: String? = null,
    val dialError: String? = null,
)

/** A DNS query whose UID was found by correlation after its row was written. */
data class DnsCorrelation(
    val queryId: Long,
    val uid: Int,
)

/** An ECH `public_name` seen in the DNS answers of one flush, between [firstSeen] and [lastSeen] (ADR-075). */
data class EchNameSeen(
    val name: String,
    val firstSeen: Long,
    val lastSeen: Long,
)

/** Everything one flush writes, in a single transaction. */
data class IngestBatch(
    val newFlows: List<FlowEntity> = emptyList(),
    val flowChanges: List<FlowChanges> = emptyList(),
    val dnsQueries: List<DnsQueryEntity> = emptyList(),
    val dnsCorrelations: List<DnsCorrelation> = emptyList(),
    /** Apps new to this process or changed since they were written: inserted, or updated keeping `firstSeen`. */
    val apps: List<AppEntity> = emptyList(),
    /** Inserted unless already known (the first `firstSeen` stays). */
    val appVersions: List<AppVersionEntity> = emptyList(),
    val echNames: List<EchNameSeen> = emptyList(),
) {
    val isEmpty: Boolean
        get() =
            newFlows.isEmpty() && flowChanges.isEmpty() && dnsQueries.isEmpty() && dnsCorrelations.isEmpty() &&
                apps.isEmpty() && appVersions.isEmpty() && echNames.isEmpty()
}

/** Result of [IngestStore.write]. */
data class IngestWriteResult(
    /** Row ids of [IngestBatch.dnsQueries], in the same order. */
    val dnsIds: List<Long>,
    /** Changes that found no flow (its `flow_open` was lost). */
    val orphanChanges: Int,
    /** `flow_open` of a flow already in the table, ignored. */
    val duplicateFlows: Int,
)

/**
 * The writes of the ingestor. Every function runs one transaction; the
 * ingestor calls them from its single writer, never concurrently.
 */
interface IngestStore {
    suspend fun createSession(
        startTs: Long,
        engineVersion: String,
        appVersionName: String,
    ): Long

    suspend fun write(batch: IngestBatch): IngestWriteResult

    /**
     * Closes the session (if still open) with [endReason] and closes every
     * flow of it still open with `lost`, at [endTs]. Returns the flows closed.
     */
    suspend fun endSession(
        sessionId: Long,
        endTs: Long,
        endReason: String,
    ): Int

    suspend fun openSessionIds(): List<Long>

    /** Changes the reason of a closed session from [fromReason] to [toReason]; returns the rows changed. */
    suspend fun amendEndReason(
        sessionId: Long,
        fromReason: String,
        toReason: String,
    ): Int

    /** Last instant the session is known to be alive (see [dev.hopwatch.core.data.db.dao.SessionDao.lastKnownTs]). */
    suspend fun lastKnownTs(sessionId: Long): Long?
}
