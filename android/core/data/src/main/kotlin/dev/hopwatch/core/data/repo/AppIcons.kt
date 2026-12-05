// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * App icons for the connection lists (P9a): loaded on [dispatcher] (never
 * the main thread) and kept in an LRU cache of [capacity] packages. A
 * package without an icon (uninstalled, not visible) is cached too, so a list
 * full of its flows does not ask `PackageManager` again on every refresh; a
 * load that throws is not cached and is tried again next time.
 *
 * [T] is the image type of the caller (an `ImageBitmap` in the app, built
 * once per package, so equal rows keep the same instance and compare equal).
 * The cache does not follow package updates: an icon changed by an update
 * shows up once it leaves the cache or the process restarts.
 */
class AppIcons<T : Any>(
    private val load: (packageName: String) -> T?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private class Entry<T>(
        val value: T?,
    )

    // Access order: a hit moves the package to the end, the eldest goes first.
    private val cache =
        object : LinkedHashMap<String, Entry<T>>(INITIAL_SIZE, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry<T>>): Boolean = size > capacity
        }

    private val loadCount = AtomicInteger()

    /** Loads done so far (tests). */
    val loads: Int get() = loadCount.get()

    /**
     * The icon of [packageName], or null if it has none. Two callers asking
     * for the same missing package at once may both load it: harmless, the
     * second result replaces the first.
     */
    suspend fun get(packageName: String): T? {
        synchronized(cache) { cache[packageName] }?.let { return it.value }
        val value =
            withContext(dispatcher) {
                loadCount.incrementAndGet()
                load(packageName)
            }
        synchronized(cache) { cache[packageName] = Entry(value) }
        return value
    }

    fun clear() = synchronized(cache) { cache.clear() }

    companion object {
        const val DEFAULT_CAPACITY: Int = 64
        private const val INITIAL_SIZE = 16
        private const val LOAD_FACTOR = 0.75f

        /**
         * The launcher icon of [packageName] drawn into a [sizePx] square
         * bitmap; null when the package is not installed or not visible.
         * Blocking (PackageManager, drawing): call it on a background thread.
         */
        fun loadBitmap(
            packageManager: PackageManager,
            packageName: String,
            sizePx: Int,
        ): Bitmap? {
            val drawable =
                try {
                    packageManager.getApplicationIcon(packageName)
                } catch (_: PackageManager.NameNotFoundException) {
                    return null
                }
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            drawable.mutate().apply {
                setBounds(0, 0, sizePx, sizePx)
                draw(Canvas(bitmap))
            }
            return bitmap
        }
    }
}
