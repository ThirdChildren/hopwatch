// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/plans/M0-P7.md, "Da correggere" #3. */
class NetworkAccessTest {
    private var probes = 0

    private fun access(
        granted: Boolean = true,
        errno: Int? = null,
    ) = NetworkAccess(
        permissionGranted = { granted },
        probe = {
            probes++
            errno
        },
    )

    @Test
    fun grantedAndSocketCreatedIsAllowed() {
        assertFalse(access().isDenied())
        assertEquals(1, probes)
    }

    @Test
    fun grapheneOsRevocationIsDetectedDespiteGrantedPermission() {
        // Pixel 9a, GrapheneOS, Network revoked: checkSelfPermission(INTERNET)
        // still GRANTED, socket(AF_INET) -> EPERM ("Operation not permitted").
        assertTrue(access(granted = true, errno = NetworkAccess.EPERM).isDenied())
    }

    @Test
    fun eaccesFromTheInetGroupCheckIsDenied() {
        assertTrue(access(errno = NetworkAccess.EACCES).isDenied())
    }

    @Test
    fun otherSocketErrorsDoNotBlockTheVpn() {
        // EMFILE: out of descriptors is not a permission problem.
        assertFalse(access(errno = 24).isDenied())
    }

    @Test
    fun deniedPermissionSkipsTheProbe() {
        assertTrue(access(granted = false).isDenied())
        assertEquals(0, probes)
    }
}
