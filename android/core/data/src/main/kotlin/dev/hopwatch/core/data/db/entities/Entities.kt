// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.entities

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey

// Schema version 1 of docs/DATA_MODEL.md (docs/plans/M1.md §4.6, ADR-044).
// Frozen at gate G1: after that every change needs a new version and a tested
// migration. Enumerations are stored as their wire text, so values added by a
// later engine survive. No foreign keys (retention deletes flows only).

/** One engine run. */
@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startTs: Long,
    val endTs: Long? = null,
    val engineVersion: String,
    val appVersionName: String,
    /** `stop`, `revoke`, `fatal`, `lost`. */
    val endReason: String? = null,
)

/** Filled from P8b (AppResolver). */
@Entity(tableName = "apps")
data class AppEntity(
    @PrimaryKey val uid: Int,
    val packageName: String?,
    val name: String,
    val label: String,
    val userId: Int,
    val isSystem: Boolean,
    val firstSeen: Long,
)

/** Filled from P8b. */
@Entity(tableName = "app_versions", primaryKeys = ["packageName", "versionCode"])
data class AppVersionEntity(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val firstSeen: Long,
)

@Entity(
    tableName = "flows",
    indices = [
        Index("startTs"),
        Index("uid", "startTs"),
        Index("domain"),
        Index("dstIp"),
        Index("cc", "startTs"),
        Index("endTs", "startTs"),
        Index("sessionId"),
    ],
)
data class FlowEntity(
    /** `sessionId shl 32 or engineId` ([dev.hopwatch.core.model.FlowId]). */
    @PrimaryKey val id: Long,
    val sessionId: Long,
    val uid: Int,
    val appVersionCode: Long? = null,
    val proto: Int,
    val srcPort: Int,
    val dstIp: String,
    val dstPort: Int,
    val domain: String? = null,
    val domainSrc: String,
    val alpn: String? = null,
    val ech: Boolean = false,
    val echFront: String? = null,
    val cc: String? = null,
    val asn: Long? = null,
    val asOrg: String? = null,
    val startTs: Long,
    val endTs: Long? = null,
    val bytesUp: Long = 0,
    val bytesDown: Long = 0,
    val screenOn: Boolean,
    val appForeground: Boolean? = null,
    val upstream: String,
    val closeReason: String? = null,
    val dialError: String? = null,
)

@Entity(
    tableName = "dns_queries",
    indices = [Index("ts"), Index("qname")],
)
data class DnsQueryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val ts: Long,
    val qname: String,
    val qtype: String,
    val rcode: Int,
    /** JSON array of strings, at most 16. */
    val answers: String,
    val ttl: Long,
    val uid: Int? = null,
    /** `owner`, `correlated`, `none`. */
    val uidSrc: String,
    val via: String,
    val upstream: String? = null,
    val origin: String,
    val latencyMs: Long? = null,
)

/** Used from P10a (card 11). */
@Entity(tableName = "reference_snapshots")
data class ReferenceSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** `recording`, `complete`, `imported`. */
    val status: String,
    val fromTs: Long,
    val toTs: Long,
    val createdTs: Long? = null,
    val userId: Int,
    val json: String? = null,
)
