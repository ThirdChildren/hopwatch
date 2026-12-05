// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import org.junit.Assert.assertEquals
import org.junit.Test

class IpClassTest {
    @Test
    fun classifiesTheSpecialRanges() {
        val cases =
            mapOf(
                "8.8.8.8" to true,
                "149.112.112.112" to true,
                "10.1.2.3" to false,
                "100.64.0.1" to false,
                "100.128.0.1" to true,
                "127.0.0.1" to false,
                "169.254.1.1" to false,
                "172.16.0.1" to false,
                "172.32.0.1" to true,
                "192.168.1.1" to false,
                "192.0.2.1" to false,
                "192.88.99.1" to false,
                "::ffff:192.88.99.1" to false,
                "192.88.98.1" to true,
                "198.51.100.7" to false,
                "203.0.113.5" to false,
                "224.0.0.251" to false,
                "255.255.255.255" to false,
                "2606:4700::1111" to true,
                "2001:db8::1" to false,
                "2001::1" to false,
                "2001:4860::8888" to true,
                "3fff::1" to false,
                "fd00:6877::1" to false,
                "fe80::1%wlan0" to false,
                "ff02::fb" to false,
                "::1" to false,
                "::" to false,
                "::ffff:8.8.8.8" to true,
                "::ffff:10.0.0.1" to false,
                "64:ff9b::808:808" to true,
                "64:ff9b::a00:1" to false,
                "not an ip" to false,
                "1.2.3" to false,
                "1.2.3.256" to false,
            )

        cases.forEach { (ip, public) -> assertEquals(ip, public, IpClass.isPublic(ip)) }
    }
}
