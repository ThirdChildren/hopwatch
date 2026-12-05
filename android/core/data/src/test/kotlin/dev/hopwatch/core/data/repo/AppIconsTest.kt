// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun aFailedLoadIsTriedAgain() =
        runTest {
            var fail = true
            val icons =
                icons(load = { pkg ->
                    if (fail) error("binder") else "icon:$pkg"
                })

            runCatching { icons.get("a") }
            fail = false

            assertEquals("icon:a", icons.get("a"))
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
