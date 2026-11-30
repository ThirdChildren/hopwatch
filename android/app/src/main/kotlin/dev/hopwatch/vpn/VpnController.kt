// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.VpnService
import android.system.OsConstants
import dev.hopwatch.core.engine.EngineController
import java.net.InetSocketAddress

/**
 * [EngineController] backed by the running [VpnService]. Both methods are
 * called on Go threads, concurrently: they hold no lock and do no I/O apart
 * from the platform call itself.
 */
class VpnController(
    @Volatile private var service: VpnService?,
    private val connectivity: ConnectivityManager,
) : EngineController {
    /** After the service is destroyed every protect fails, so the engine aborts instead of looping. */
    fun detach() {
        service = null
    }

    override fun protect(fd: Int): Boolean = service?.protect(fd) ?: false

    /**
     * `getConnectionOwnerUid` (API 29, only callable by the active VPN), with
     * the 5-tuple as seen by the app on the TUN. Since api.2 the engine calls
     * it once per flow, in parallel to the upstream dial (ADR-041).
     */
    override fun ownerUid(
        proto: Int,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int,
    ): Int {
        if (proto != OsConstants.IPPROTO_TCP && proto != OsConstants.IPPROTO_UDP) return UNKNOWN_UID
        return try {
            // parseNumericAddress never resolves names: a non-literal is an error, not a DNS query.
            val local = InetSocketAddress(InetAddresses.parseNumericAddress(srcIp), srcPort)
            val remote = InetSocketAddress(InetAddresses.parseNumericAddress(dstIp), dstPort)
            connectivity.getConnectionOwnerUid(proto, local, remote)
        } catch (_: SecurityException) {
            UNKNOWN_UID
        } catch (_: IllegalArgumentException) {
            UNKNOWN_UID
        }
    }

    private companion object {
        const val UNKNOWN_UID = -1
    }
}
