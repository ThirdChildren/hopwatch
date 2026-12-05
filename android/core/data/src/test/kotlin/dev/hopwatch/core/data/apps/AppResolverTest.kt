// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppResolverTest {
    /** A fake `PackageManager`: UID → packages, names and package details, with call counters. */
    private class FakePackages : PackageSource {
        val packages = HashMap<Int, List<String>>()
        val names = HashMap<Int, String>()
        val details = HashMap<String, PackageDetails>()
        var calls = 0
        var failing = false

        override fun packagesForUid(uid: Int): List<String>? {
            calls++
            if (failing) throw IllegalStateException("binder died")
            return packages[uid]
        }

        override fun nameForUid(uid: Int): String? {
            if (failing) throw IllegalStateException("binder died")
            return names[uid]
        }

        override fun details(packageName: String): PackageDetails? = details[packageName]
    }

    private val pm =
        FakePackages().apply {
            packages[10_123] = listOf("org.example.app")
            names[10_123] = "org.example.app"
            details["org.example.app"] =
                PackageDetails("Example", isSystem = false, versionCode = 42, versionName = "4.2")
        }
    private val resolver = AppResolver(pm)

    @Test
    fun normalApp() {
        val app = resolver.resolve(10_123)

        assertEquals("org.example.app", app.packageName)
        assertEquals("Example", app.label)
        assertEquals(0, app.userId)
        assertFalse(app.isSystem)
        assertEquals(42L, app.versionCode)
        assertEquals(listOf(PackageVersion("org.example.app", 42, "4.2")), app.versions)
        val entity = app.toEntity(firstSeen = 7)
        assertEquals(10_123, entity.uid)
        assertEquals(7L, entity.firstSeen)
        assertEquals(listOf(7L), app.versionEntities(firstSeen = 7).map { it.firstSeen })
    }

    @Test
    fun systemUidHasANameAndNoPackage() {
        pm.names[1_000] = "android.uid.system:1000"
        pm.packages[1_000] = listOf("android", "com.android.settings")

        val app = resolver.resolve(1_000)

        assertNull(app.packageName)
        assertEquals("android.uid.system:1000", app.name)
        assertEquals("android.uid.system:1000", app.label)
        assertTrue(app.isSystem)
        assertNull(app.versionCode)
        assertTrue(app.versions.isEmpty())
        assertEquals("kept for appForeground", listOf("android", "com.android.settings"), app.packages)
    }

    @Test
    fun systemUidOfAnotherProfile() {
        val app = resolver.resolve(1_001_051)

        assertTrue(app.isSystem)
        assertEquals(10, app.userId)
        assertEquals("uid:1001051", app.name)
    }

    @Test
    fun sharedUidUsesTheFirstPackageByName() {
        pm.packages[10_200] = listOf("org.example.z", "org.example.a")
        pm.names[10_200] = "org.example.shared:10200"
        pm.details["org.example.a"] = PackageDetails("A", isSystem = false, versionCode = 1, versionName = "1")
        pm.details["org.example.z"] = PackageDetails("Z", isSystem = true, versionCode = 9, versionName = "9")

        val app = resolver.resolve(10_200)

        assertNull("no single package", app.packageName)
        assertEquals(listOf("org.example.a", "org.example.z"), app.packages)
        assertEquals("org.example.shared:10200", app.name)
        assertEquals("A", app.label)
        assertTrue("any package preinstalled", app.isSystem)
        assertNull("ambiguous version", app.versionCode)
        assertEquals(2, app.versionEntities(firstSeen = 1).size)
    }

    @Test
    fun unknownUid() {
        val app = resolver.resolve(-1)

        assertSame(ResolvedApp.UNKNOWN, app)
        assertTrue(app.isUnknown)
        assertEquals(0, pm.calls)
    }

    @Test
    fun appUidWithoutVisiblePackages() {
        // Isolated processes, or another app without QUERY_ALL_PACKAGES (package visibility).
        val app = resolver.resolve(99_001)

        assertNull(app.packageName)
        assertFalse(app.isSystem)
        assertEquals("uid:99001", app.label)
    }

    @Test
    fun packageGoneBetweenCallsKeepsThePackageName() {
        pm.packages[10_300] = listOf("org.example.gone")

        val app = resolver.resolve(10_300)

        assertEquals("org.example.gone", app.packageName)
        assertEquals("org.example.gone", app.label)
        assertNull(app.versionCode)
    }

    @Test
    fun resultsAreCachedUntilInvalidated() {
        resolver.resolve(10_123)
        resolver.resolve(10_123)
        assertEquals(1, pm.calls)
        assertEquals(1L, resolver.lookups)

        // An update: PACKAGE_REPLACED invalidates the cache.
        pm.details["org.example.app"] =
            PackageDetails("Example", isSystem = false, versionCode = 43, versionName = "4.3")
        assertEquals(42L, resolver.resolve(10_123).versionCode)
        resolver.invalidate()

        assertEquals(43L, resolver.resolve(10_123).versionCode)
        assertEquals(2, pm.calls)
    }

    @Test
    fun binderFailureGivesAnUnknownValueWithoutThrowing() {
        pm.failing = true

        val app = resolver.resolve(10_400)

        assertEquals("uid:10400", app.name)
        assertNull(app.packageName)
        assertTrue(app.degraded)
    }

    @Test
    fun aTransientBinderFailureIsNotCached() {
        pm.failing = true
        assertTrue(resolver.resolve(10_123).degraded)
        assertTrue("tried again", resolver.resolve(10_123).degraded)
        assertEquals(2, pm.calls)

        pm.failing = false
        val app = resolver.resolve(10_123)
        assertFalse(app.degraded)
        assertEquals("org.example.app", app.packageName)
        resolver.resolve(10_123)
        assertEquals("cached once good", 3, pm.calls)
    }

    @Test
    fun cacheIsBounded() {
        val small = AppResolver(pm, maxEntries = 2)
        small.resolve(10_001)
        small.resolve(10_002)
        small.resolve(10_003)
        small.resolve(10_003)
        assertEquals(3, pm.calls)
        small.resolve(10_001)
        assertEquals("the eldest was evicted", 4, pm.calls)
    }
}
