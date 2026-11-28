// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

/**
 * Whether HopWatch's own sockets can work (ADR-037, docs/plans/M0-P7.md #3).
 *
 * With the GrapheneOS "Network" permission revoked, `checkSelfPermission(INTERNET)`
 * still answers GRANTED to the app (verified on a Pixel 9a), while
 * `socket(AF_INET)` fails with EPERM (netd's BPF check, Android 10+; EACCES
 * with the older `inet` group check). Starting the VPN then would leave the
 * whole profile without network, so both checks are needed.
 */
class NetworkAccess(
    private val permissionGranted: () -> Boolean,
    private val probe: SocketProbe = PosixSocketProbe,
) {
    /** Two syscalls, no packet and no blocking I/O: fine on the main thread. */
    fun isDenied(): Boolean {
        if (!permissionGranted()) return true
        val errno = probe.tryCreateSocket() ?: return false
        // Other errors (EMFILE, ENOBUFS...) are not a permission problem: let the VPN start.
        return errno == EPERM || errno == EACCES
    }

    companion object {
        // Linux errno values, the same on every Android ABI.
        const val EPERM = 1
        const val EACCES = 13
    }
}

fun interface SocketProbe {
    /** Creates and closes an AF_INET socket: null on success, otherwise the errno. */
    fun tryCreateSocket(): Int?
}

/** Never connects or binds: nothing leaves the phone. */
object PosixSocketProbe : SocketProbe {
    override fun tryCreateSocket(): Int? =
        try {
            Os.close(Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_UDP))
            null
        } catch (e: ErrnoException) {
            e.errno
        }
}
