// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.ingest

import androidx.room3.withWriteTransaction
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.entities.EchPublicNameEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import dev.hopwatch.core.model.CloseReason

/** [IngestStore] on Room: one write transaction per call. */
class RoomIngestStore(
    private val db: HopDatabase,
) : IngestStore {
    private val sessions = db.sessionDao()
    private val flows = db.flowDao()
    private val dns = db.dnsQueryDao()
    private val apps = db.appDao()
    private val echNames = db.echPublicNameDao()

    override suspend fun createSession(
        startTs: Long,
        engineVersion: String,
        appVersionName: String,
    ): Long =
        sessions.insert(
            SessionEntity(startTs = startTs, engineVersion = engineVersion, appVersionName = appVersionName),
        )

    override suspend fun write(batch: IngestBatch): IngestWriteResult =
        db.withWriteTransaction {
            val inserted = if (batch.newFlows.isEmpty()) emptyList() else flows.insertAll(batch.newFlows)
            var orphans = 0
            for (c in batch.flowChanges) {
                val rows =
                    flows.applyChanges(
                        id = c.id,
                        bytesUp = c.bytesUp,
                        bytesDown = c.bytesDown,
                        domain = c.domain,
                        domainSrc = c.domainSrc,
                        dnsName = c.dnsName,
                        alpn = c.alpn,
                        ech = c.ech,
                        sniOuter = c.sniOuter,
                        echFront = c.echFront,
                        cc = c.cc,
                        asn = c.asn,
                        asOrg = c.asOrg,
                        endTs = c.endTs,
                        closeReason = c.closeReason,
                        dialError = c.dialError,
                    )
                if (rows == 0) orphans++
            }
            val ids = if (batch.dnsQueries.isEmpty()) emptyList() else dns.insertAll(batch.dnsQueries)
            for (c in batch.dnsCorrelations) dns.setCorrelatedUid(c.queryId, c.uid)
            writeApps(batch)
            writeEchNames(batch.echNames)
            IngestWriteResult(
                dnsIds = ids,
                orphanChanges = orphans,
                // insertAll with IGNORE returns -1 for a row that already existed.
                duplicateFlows = inserted.count { it == -1L },
            )
        }

    override suspend fun endSession(
        sessionId: Long,
        endTs: Long,
        endReason: String,
    ): Int =
        db.withWriteTransaction {
            sessions.close(sessionId, endTs, endReason)
            flows.closeOpenFlows(sessionId, endTs, CloseReason.LOST.wire)
        }

    override suspend fun openSessionIds(): List<Long> = sessions.openSessionIds()

    override suspend fun amendEndReason(
        sessionId: Long,
        fromReason: String,
        toReason: String,
    ): Int = sessions.amendEndReason(sessionId, fromReason, toReason)

    /** Inside the flush transaction. A known app is updated, its `firstSeen` kept. */
    private suspend fun writeApps(batch: IngestBatch) {
        if (batch.apps.isNotEmpty()) {
            val inserted = apps.insertIgnore(batch.apps)
            batch.apps.forEachIndexed { i, app ->
                if (inserted[i] == -1L) {
                    apps.update(app.uid, app.packageName, app.name, app.label, app.userId, app.isSystem)
                }
            }
        }
        if (batch.appVersions.isNotEmpty()) apps.insertVersionsIgnore(batch.appVersions)
    }

    /** Upsert without UPSERT (SQLite 3.22 on API 29). */
    private suspend fun writeEchNames(seen: List<EchNameSeen>) {
        if (seen.isEmpty()) return
        val inserted = echNames.insertIgnore(seen.map { EchPublicNameEntity(it.name, it.firstSeen, it.lastSeen) })
        seen.forEachIndexed { i, name ->
            if (inserted[i] == -1L) echNames.touch(name.name, name.firstSeen, name.lastSeen)
        }
    }

    override suspend fun lastKnownTs(sessionId: Long): Long? = sessions.lastKnownTs(sessionId)
}
