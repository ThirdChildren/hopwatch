// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model

/**
 * Where the name of a flow comes from (`flows.domainSrc`, docs/DATA_MODEL.md).
 * Priority, decided by the engine: SNI > HTTP > SNI_OUTER > DNS (ADR-075).
 * The database keeps the wire value, so a source added by a later milestone
 * (`quic` in M2) survives as text and reads back as [OTHER].
 */
enum class DomainSource(
    val wire: String,
) {
    SNI("sni"),
    HTTP("http"),
    DNS("dns"),

    /**
     * Outer `server_name` of a ClientHello with ECH that is not a known ECH
     * front: named like a plain SNI, it wins over DNS (ADR-075).
     */
    SNI_OUTER("sni_outer"),
    NONE("none"),

    /** A value this app version does not know. */
    OTHER(""),
    ;

    companion object {
        fun fromWire(value: String?): DomainSource =
            when (value) {
                null -> NONE
                else -> entries.firstOrNull { it != OTHER && it.wire == value } ?: OTHER
            }
    }
}

/** `flows.closeReason`: the engine's `flow_close.reason` plus [LOST], added by the app. */
enum class CloseReason(
    val wire: String,
) {
    FIN("fin"),
    RST("rst"),
    IDLE("idle"),
    NETWORK_CHANGE("network_change"),
    STOP("stop"),
    ERROR("error"),
    DIAL_FAILED("dial_failed"),

    /** Still open when its session ended without a `flow_close` (ADR-068). */
    LOST("lost"),
    OTHER(""),
    ;

    companion object {
        fun fromWire(value: String?): CloseReason? =
            value?.let { v -> entries.firstOrNull { it != OTHER && it.wire == v } ?: OTHER }
    }
}

/** `sessions.endReason`. */
enum class SessionEndReason(
    val wire: String,
) {
    /** Stopped by the user or the app. */
    STOP("stop"),

    /** The system took the VPN away (another VPN app, Settings). */
    REVOKE("revoke"),

    /** A fatal `engine_error` (TUN failure). */
    FATAL("fatal"),

    /** Found open when the app started: the process died with the VPN on. */
    LOST("lost"),
    OTHER(""),
    ;

    companion object {
        fun fromWire(value: String?): SessionEndReason? =
            value?.let { v -> entries.firstOrNull { it != OTHER && it.wire == v } ?: OTHER }
    }
}

/** `dns_queries.uidSrc` (ADR-039 point 6). */
enum class DnsUidSource(
    val wire: String,
) {
    /** `OwnerUID` of the query returned an app UID (>= 10000). */
    OWNER("owner"),

    /** First flow towards an IP of the answer within 30 s. */
    CORRELATED("correlated"),
    NONE("none"),
    ;

    companion object {
        fun fromWire(value: String?): DnsUidSource = entries.firstOrNull { it.wire == value } ?: NONE
    }
}

/** UID values with a special meaning. */
object Uids {
    /** `getConnectionOwnerUid` found nothing. */
    const val UNKNOWN: Int = -1

    /** First app UID of a profile (`android.os.Process.FIRST_APPLICATION_UID`). */
    const val FIRST_APPLICATION_UID: Int = 10_000

    /** UIDs per profile (`UserHandle.PER_USER_RANGE`). */
    const val PER_USER_RANGE: Int = 100_000

    /** An app UID, as opposed to a system one or [UNKNOWN] (ADR-039 point 6). */
    fun isApp(uid: Int): Boolean = uid >= 0 && uid % PER_USER_RANGE >= FIRST_APPLICATION_UID

    /** A system UID (below 10000 in its profile: `android.uid.system:1000`, `root`, ...). */
    fun isSystem(uid: Int): Boolean = uid >= 0 && uid % PER_USER_RANGE < FIRST_APPLICATION_UID

    /** The profile of [uid] (`UserHandle.getUserId`); -1 for [UNKNOWN]. */
    fun userId(uid: Int): Int = if (uid < 0) -1 else uid / PER_USER_RANGE
}
