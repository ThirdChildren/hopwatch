// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class AppIconsTest {
    private val loaded = mutableListOf<String>()

    private fun icons(
        capacity: Int = 2,
        load: (String) -> String? = { pkg -> "icon:$pkg" },
    ) = AppIcons(
        load = { pkg ->
            loaded += pkg
            load(pkg)
        },
        dispatcher = Dispatchers.Unconfined,
        capacity = capacity,
    )

    @Test
    fun loadsOncePerPackageAndKeepsTheInstance() =
        runTest {
            val icons = icons(load = { pkg -> String(pkg.toCharArray()) })

            val first = icons.get("a")
            val second = icons.get("a")

            assertSame(first, second)
            assertEquals(listOf("a"), loaded)
            assertEquals(1, icons.loads)
        }

    @Test
    fun loadsOnItsDispatcherNeverOnTheCaller() =
        runTest {
            val executor = Executors.newSingleThreadExecutor { Thread(it, "icons-io") }
            try {
                val threads = mutableListOf<String>()
                val icons =
                    AppIcons(
                        load = { pkg ->
                            threads += Thread.currentThread().name
                            "icon:$pkg"
                        },
                        dispatcher = executor.asCoroutineDispatcher(),
                    )

                assertEquals("icon:a", icons.get("a"))
                assertEquals(listOf("icons-io"), threads)
            } finally {
                executor.shutdown()
            }
        }

    @Test
    fun aMissingIconIsCachedToo() =
        runTest {
            val icons = icons(load = { null })

            assertNull(icons.get("gone"))
            assertNull(icons.get("gone"))
            assertEquals(1, icons.loads)
        }

    @Test
    fun leastRecentlyUsedGoesFirst() =
        runTest {
            val icons = icons(capacity = 2)
            icons.get("a")
            icons.get("b")
            icons.get("a")
            icons.get("c")

            icons.get("a")
            icons.get("b")

            assertEquals(listOf("a", "b", "c", "b"), loaded)
        }

    @Test
    fun aFailedLoadIsNoCrashAndIsTriedAgainAfterAMinute() =
        runTest {
            var fail = true
            var now = 0L
            val icons =
                AppIcons(
                    load = { pkg -> if (fail) throw SecurityException("binder") else "icon:$pkg" },
                    dispatcher = Dispatchers.Unconfined,
                    clock = { now },
                )

            assertNull("the row shows the initial", icons.get("a"))
            assertEquals(1, icons.failures)
            fail = false
            now = AppIcons.RETRY_AFTER_MS - 1
            assertNull("not asked again at every refresh", icons.get("a"))
            assertEquals(1, icons.loads)

            now = AppIcons.RETRY_AFTER_MS
            assertEquals("icon:a", icons.get("a"))
            assertEquals(2, icons.loads)
            now += 10 * AppIcons.RETRY_AFTER_MS
            assertEquals("a result stays", "icon:a", icons.get("a"))
            assertEquals(2, icons.loads)
        }

    @Test
    fun theVersionChangesWhenAHeldIconMayBeStale() =
        runTest {
            var fail = true
            var now = 0L
            val icons =
                AppIcons(
                    load = { pkg -> if (fail) error("binder") else "icon:$pkg" },
                    dispatcher = Dispatchers.Unconfined,
                    clock = { now },
                )
            val start = icons.version()
            icons.get("a")
            assertEquals("a failure alone changes nothing yet", start, icons.version())

            now = AppIcons.RETRY_AFTER_MS
            val due = icons.version()
            assertNotEquals("the failed icon is due: rows ask again", start, due)
            assertEquals("once", due, icons.version())
            fail = false
            assertEquals("icon:a", icons.get("a"))
            assertEquals("a result is not due again", due, icons.version())

            icons.invalidate("a")
            assertNotEquals("a package changed", due, icons.version())
        }

    @Test
    fun cancellationIsNotAFailure() =
        runTest {
            val icons = icons(load = { throw CancellationException("gone") })

            assertTrue(runCatching { icons.get("a") }.exceptionOrNull() is CancellationException)
            assertEquals(0, icons.failures)
        }

    @Test
    fun anUpdatedPackageIsLoadedAgain() =
        runTest {
            var version = 1
            val icons = icons(load = { pkg -> "icon:$pkg:v$version" })
            icons.get("a")
            icons.get("b")

            version = 2
            icons.invalidate("a")

            assertEquals("icon:a:v2", icons.get("a"))
            assertEquals("other packages keep their icon", "icon:b:v1", icons.get("b"))
        }

    @Test
    fun aLoadThatRacesAnUpdateIsNotKept() =
        runTest {
            lateinit var icons: AppIcons<String>
            var version = 1
            icons =
                icons(load = { pkg ->
                    val loaded = "icon:$pkg:v$version"
                    // The package is replaced while PackageManager draws the old icon.
                    if (version == 1) {
                        version = 2
                        icons.invalidate(pkg)
                    }
                    loaded
                })

            assertEquals("icon:a:v1", icons.get("a"))
            assertEquals("icon:a:v2", icons.get("a"))
            assertEquals(2, icons.loads)
        }

    @Test
    fun clearForgetsEverything() =
        runTest {
            val icons = icons(load = { pkg -> String(pkg.toCharArray()) })
            val before = icons.get("a")
            icons.clear()

            assertNotSame(before, icons.get("a"))
        }
}
