// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.settings

import app.cash.turbine.test
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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

    override fun observe(onChange: () -> Unit): () -> Unit {
        listeners += onChange
        return { listeners -= onChange }
    }
}

class SettingsTest {
    @Test
    fun privacyFirstDefaults() {
        val settings = Settings({ MemoryPreferenceStore() })

        // ADR-044: 30 days; ADR-045: no usage access by default; ADR-039: fake DNS on.
        assertEquals(
            SettingsValues(retentionDays = 30, foregroundAppsEnabled = false, interceptDns = true),
            settings.current(),
        )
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
