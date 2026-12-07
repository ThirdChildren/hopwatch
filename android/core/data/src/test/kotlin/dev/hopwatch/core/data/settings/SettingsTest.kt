// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.settings

import app.cash.turbine.test
import dev.hopwatch.core.engine.DnsUpstreamConfig
import dev.hopwatch.core.engine.DotPresets
import dev.hopwatch.core.engine.DotServer
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory [PreferenceStore] (the app uses SharedPreferences). */
class MemoryPreferenceStore : PreferenceStore {
    val values = HashMap<String, Any>()
    private val listeners = mutableListOf<() -> Unit>()

    override fun getInt(
        key: String,
        default: Int,
    ): Int = values[key] as? Int ?: default

    override fun getBoolean(
        key: String,
        default: Boolean,
    ): Boolean = values[key] as? Boolean ?: default

    override fun putInt(
        key: String,
        value: Int,
    ) {
        values[key] = value
        listeners.toList().forEach { it() }
    }

    override fun putBoolean(
        key: String,
        value: Boolean,
    ) {
        values[key] = value
        listeners.toList().forEach { it() }
    }

    override fun getString(key: String): String? = values[key] as? String

    override fun putString(
        key: String,
        value: String,
    ) {
        values[key] = value
        listeners.toList().forEach { it() }
    }

    override fun observe(onChange: () -> Unit): () -> Unit {
        listeners += onChange
        return { listeners -= onChange }
    }
}

class SettingsTest {
    @Test
    fun privacyFirstDefaults() {
        val settings = Settings({ MemoryPreferenceStore() })

        // ADR-044: 30 days; ADR-045: no usage access by default; ADR-039: fake DNS on;
        // ADR-051: DoT to Quad9, no fallback in clear.
        assertEquals(
            SettingsValues(
                retentionDays = 30,
                foregroundAppsEnabled = false,
                interceptDns = true,
                dnsResolver = DnsResolver.QUAD9,
                customDot = null,
                dnsFallback = false,
            ),
            settings.current(),
        )
        assertEquals(
            DnsUpstreamConfig.Dot(DotPresets.QUAD9, fallbackToNetwork = false),
            settings.current().dnsUpstream(),
        )
    }

    @Test
    fun everyResolverChoiceGivesItsUpstream() =
        runTest {
            val settings = Settings({ MemoryPreferenceStore() }, io = StandardTestDispatcher(testScheduler))
            val presets =
                mapOf(
                    DnsResolver.QUAD9 to DotPresets.QUAD9,
                    DnsResolver.QUAD9_UNFILTERED to DotPresets.QUAD9_UNFILTERED,
                    DnsResolver.CLOUDFLARE to DotPresets.CLOUDFLARE,
                )
            for ((resolver, server) in presets) {
                assertTrue(settings.setDnsResolver(resolver))
                assertEquals(DnsUpstreamConfig.Dot(server), settings.current().dnsUpstream())
            }
            settings.setDnsFallback(true)
            assertEquals(
                DnsUpstreamConfig.Dot(DotPresets.CLOUDFLARE, fallbackToNetwork = true),
                settings.current().dnsUpstream(),
            )
            assertTrue(settings.setDnsResolver(DnsResolver.NETWORK))
            assertEquals(DnsUpstreamConfig.Network, settings.current().dnsUpstream())
        }

    @Test
    fun customResolverIsSavedValidatedAndKept() =
        runTest {
            val store = MemoryPreferenceStore()
            val settings = Settings({ store }, io = StandardTestDispatcher(testScheduler))
            val custom = DotServer("dns.example.org", listOf("192.0.2.53", "2001:db8::53"))

            // Custom without a saved resolver is not chosen.
            assertFalse(settings.setDnsResolver(DnsResolver.CUSTOM))
            assertEquals(DnsResolver.QUAD9, settings.current().dnsResolver)
            // An invalid resolver is never saved.
            assertFalse(settings.setCustomDot(DotServer("dns.example.org", listOf("127.0.0.1"))))
            assertNull(settings.current().customDot)

            assertTrue(settings.setCustomDot(custom))
            assertEquals(DnsResolver.CUSTOM, settings.current().dnsResolver)
            assertEquals(DnsUpstreamConfig.Dot(custom), settings.current().dnsUpstream())
            // Another choice keeps the custom resolver for later.
            settings.setDnsResolver(DnsResolver.CLOUDFLARE)
            assertEquals(custom, settings.current().customDot)
            assertTrue(settings.setDnsResolver(DnsResolver.CUSTOM))
            assertEquals(DnsUpstreamConfig.Dot(custom), settings.current().dnsUpstream())
        }

    @Test
    fun damagedDnsSettings() {
        val store = MemoryPreferenceStore()
        val settings = Settings({ store })

        // An unknown choice (a later version, or by hand) is the default, never clear text.
        store.values[Settings.KEY_DNS_RESOLVER] = "doh"
        assertEquals(DnsResolver.QUAD9, settings.current().dnsResolver)
        // A damaged custom resolver: no upstream, the VPN runs without interception.
        store.values[Settings.KEY_DNS_RESOLVER] = "custom"
        store.values[Settings.KEY_CUSTOM_DOT] = "dns.example.org|127.0.0.1"
        assertNull(settings.current().customDot)
        assertNull(settings.current().dnsUpstream())
        store.values[Settings.KEY_CUSTOM_DOT] = "dns.example.org"
        assertNull(settings.current().dnsUpstream())
        store.values[Settings.KEY_CUSTOM_DOT] = "dns.example.org|192.0.2.1,192.0.2.2"
        assertEquals(
            DnsUpstreamConfig.Dot(DotServer("dns.example.org", listOf("192.0.2.1", "192.0.2.2"))),
            settings.current().dnsUpstream(),
        )
    }

    @Test
    fun presetOfAServer() {
        assertEquals(DnsResolver.QUAD9, DnsResolver.presetOf(DotPresets.QUAD9))
        assertEquals(DnsResolver.CLOUDFLARE, DnsResolver.presetOf(DotPresets.CLOUDFLARE))
        assertNull(DnsResolver.presetOf(DotServer("one.one.one.one", listOf("1.1.1.1"))))
    }

    @Test
    fun retentionIsClampedOnWriteAndOnRead() =
        runTest {
            val store = MemoryPreferenceStore()
            val settings = Settings({ store }, io = StandardTestDispatcher(testScheduler))

            settings.setRetentionDays(3)
            assertEquals(7, settings.current().retentionDays)
            settings.setRetentionDays(1_000)
            assertEquals(365, settings.current().retentionDays)
            // A value written by an older version or by hand.
            store.values[Settings.KEY_RETENTION_DAYS] = 0
            assertEquals(7, settings.current().retentionDays)
        }

    @Test
    fun valuesEmitTheCurrentStateThenEveryChange() =
        runTest {
            val settings = Settings({ MemoryPreferenceStore() }, io = StandardTestDispatcher(testScheduler))

            settings.values.test {
                assertEquals(SettingsValues(), awaitItem())
                settings.setForegroundAppsEnabled(true)
                assertEquals(SettingsValues(foregroundAppsEnabled = true), awaitItem())
                settings.setInterceptDns(false)
                assertEquals(SettingsValues(foregroundAppsEnabled = true, interceptDns = false), awaitItem())
                settings.setRetentionDays(90)
                assertEquals(SettingsValues(90, foregroundAppsEnabled = true, interceptDns = false), awaitItem())
                // The same value again is not a new state.
                settings.setRetentionDays(90)
                expectNoEvents()
            }
        }

    @Test
    fun theStoreIsOpenedOnFirstUse() {
        var opened = 0
        val settings =
            Settings({
                opened++
                MemoryPreferenceStore()
            })

        assertEquals(0, opened)
        settings.current()
        settings.current()
        assertEquals(1, opened)
    }
}
