// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model.snapshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicSuffixListTest {
    private val psl = PublicSuffixList.bundled()

    @Test
    fun bundledListIsTheFullFileWithBothSections() {
        // ICANN and private sections: thousands of rules, wildcards and exceptions.
        assertTrue(psl.ruleCount > 9_000)
        val header =
            PublicSuffixList::class.java
                .getResourceAsStream(PublicSuffixList.RESOURCE)!!
                .bufferedReader()
                .use { it.readLine() }
        assertTrue("MPL-2.0 header kept", header.contains("Mozilla Public"))
    }

    @Test
    fun icannSuffixes() {
        assertEquals("example.co.uk", psl.registrableDomain("example.co.uk"))
        assertEquals("example.co.uk", psl.registrableDomain("www.cdn.example.co.uk"))
        assertEquals("example.com", psl.registrableDomain("a.b.example.com"))
        assertEquals("grapheneos.org", psl.registrableDomain("releases.grapheneos.org"))
        assertNull(psl.registrableDomain("co.uk"))
        assertNull(psl.registrableDomain("com"))
    }

    @Test
    fun privateSuffixes() {
        assertEquals("user.github.io", psl.registrableDomain("user.github.io"))
        assertEquals("user.github.io", psl.registrableDomain("www.user.github.io"))
        assertNull(psl.registrableDomain("github.io"))
    }

    @Test
    fun wildcardAndExceptionRules() {
        // *.ck and !www.ck
        assertNull(psl.registrableDomain("anything.ck"))
        assertEquals("shop.anything.ck", psl.registrableDomain("a.shop.anything.ck"))
        assertEquals("www.ck", psl.registrableDomain("www.ck"))
        assertEquals("www.ck", psl.registrableDomain("sub.www.ck"))
        // *.kawasaki.jp and !city.kawasaki.jp
        assertNull(psl.registrableDomain("foo.kawasaki.jp"))
        assertEquals("bar.foo.kawasaki.jp", psl.registrableDomain("bar.foo.kawasaki.jp"))
        assertEquals("city.kawasaki.jp", psl.registrableDomain("www.city.kawasaki.jp"))
    }

    @Test
    fun syntheticListFollowsTheAlgorithm() {
        val list =
            PublicSuffixList.parse(
                sequenceOf(
                    "// comment",
                    "",
                    "uk",
                    "co.uk",
                    "*.sch.uk",
                    "!special.sch.uk",
                    "公司.cn   trailing text is ignored",
                ),
            )
        assertEquals(5, list.ruleCount)
        assertEquals("a.b.sch.uk", list.registrableDomain("x.a.b.sch.uk"))
        assertEquals("special.sch.uk", list.registrableDomain("x.special.sch.uk"))
        assertEquals("example.xn--55qx5d.cn", list.registrableDomain("www.example.公司.cn"))
        // The default rule "*": unknown TLDs are one label.
        assertEquals("example.unknowntld", list.registrableDomain("a.example.unknowntld"))
    }

    @Test
    fun idnInPunycodeAndUnicode() {
        // 公司.cn is a public suffix; the same name in both forms gives the same key.
        assertEquals("example.xn--55qx5d.cn", psl.registrableDomain("www.example.xn--55qx5d.cn"))
        assertEquals("example.xn--55qx5d.cn", psl.registrableDomain("www.example.公司.cn"))
        assertEquals("xn--mnchen-3ya.de", psl.registrableDomain("www.münchen.de"))
        assertNull(psl.registrableDomain("xn--55qx5d.cn"))
    }

    @Test
    fun normalization() {
        assertEquals("example.com", psl.registrableDomain("WWW.Example.COM."))
        assertEquals("example.com", psl.groupKey(" www.example.com "))
        // A public suffix used as a host name groups under itself.
        assertEquals("github.io", psl.groupKey("github.io"))
    }

    @Test
    fun onlyIcannTldsAreShareable() {
        for (name in listOf(
            "www.example.com",
            "a.b.example.co.uk",
            "user.github.io",
            "x.anything.ck",
            "www.münchen.de",
        )) {
            assertTrue(name, psl.isIcannName(name))
        }
        val local =
            listOf(
                "printer.local",
                "router.lan",
                "nas.home.arpa",
                "1.0.168.192.in-addr.arpa",
                "db.internal",
                "box.fritz",
                "host.corp.unknowntld",
                "pages.github.io.lan",
                "192.0.2.1",
            )
        for (name in local) assertFalse(name, psl.isIcannName(name))
    }

    @Test
    fun ipLiteralsAndInvalidNamesHaveNoDomain() {
        for (ip in listOf(
            "192.0.2.1",
            "10.0.0.1",
            "2001:db8::1",
            "[2001:db8::1]",
            "::ffff:192.0.2.1",
            "fe80::1%wlan0",
        )) {
            assertTrue(ip, PublicSuffixList.isIpLiteral(ip))
            assertNull(ip, psl.registrableDomain(ip))
            assertNull(ip, psl.groupKey(ip))
        }
        for (bad in listOf(
            "",
            ".",
            "a..b",
            "exa mple.com",
            "1.2.3",
            "example.123",
            "-a.com/x",
            "a".repeat(64) + ".com",
        )) {
            assertNull(bad, psl.groupKey(bad))
        }
        assertFalse(PublicSuffixList.isIpLiteral("1.example.com"))
    }
}
