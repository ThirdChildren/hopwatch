// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import dev.hopwatch.core.data.context.registerSystemReceiver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * App icons for the connection lists (P9a, finding 54 in P9b): loaded on
 * [dispatcher] (never the main thread) and kept in an LRU cache of
 * [capacity] packages. A package without an icon (uninstalled, not visible)
 * is cached too, so a list full of its flows does not ask `PackageManager`
 * again on every refresh.
 *
 * A load that throws (anything but a missing package, which [loadBitmap]
 * turns into null) never reaches the caller: the row shows the initial, and
 * the load is tried again after [retryAfterMs] ([clock], monotonic ms).
 *
 * [T] is the image type of the caller (an `ImageBitmap` in the app, built
 * once per package, so equal rows keep the same instance and compare equal).
 * [watchPackages] follows installs, updates and removals: the icon of a
 * package that changed is loaded again.
 */
class AppIcons<T : Any>(
    private val load: (packageName: String) -> T?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val retryAfterMs: Long = RETRY_AFTER_MS,
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MS },
) {
    private class Entry<T>(
        val value: T?,
        /** Clock of a failed load (retry after [retryAfterMs]); null for a result. */
        val failedAt: Long?,
    )

    // Access order: a hit moves the package to the end, the eldest goes first.
    private val cache =
        object : LinkedHashMap<String, Entry<T>>(INITIAL_SIZE, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry<T>>): Boolean = size > capacity
        }

    // Bumped by every invalidation: a load started before it is not cached (it may hold the old icon).
    private var generation = 0L
    private val loadCount = AtomicInteger()
    private val failureCount = AtomicInteger()
    private val watching = AtomicBoolean()

    /** Loads done so far (tests). */
    val loads: Int get() = loadCount.get()

    /** Loads that threw so far (tests). */
    val failures: Int get() = failureCount.get()

    /**
     * The icon of [packageName], or null if it has none or its load failed.
     * Two callers asking for the same missing package at once may both load
     * it: harmless, the second result replaces the first.
     */
    suspend fun get(packageName: String): T? {
        val started: Long
        synchronized(cache) {
            val entry = cache[packageName]
            if (entry != null && (entry.failedAt == null || clock() - entry.failedAt < retryAfterMs)) {
                return entry.value
            }
            started = generation
        }
        val entry =
            try {
                Entry(
                    withContext(dispatcher) {
                        loadCount.incrementAndGet()
                        load(packageName)
                    },
                    failedAt = null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A broken icon, a dead binder, a security exception: never a crash of the list (finding 54).
                failureCount.incrementAndGet()
                Entry<T>(null, failedAt = clock())
            }
        synchronized(cache) { if (generation == started) cache[packageName] = entry }
        return entry.value
    }

    /**
     * Changes whenever an icon the caller holds may be stale: after every
     * invalidation, and when a failed load is due again (its entry is then
     * dropped). Callers that keep icons in rows (the lists) map their rows
     * again when it changes; it costs a pass over at most [capacity] entries.
     */
    fun version(): Long =
        synchronized(cache) {
            val now = clock()
            val due = cache.entries.filter { (_, e) -> e.failedAt != null && now - e.failedAt >= retryAfterMs }
            if (due.isNotEmpty()) {
                generation++
                due.forEach { cache.remove(it.key) }
            }
            generation
        }

    /** Forgets the icon of [packageName] (installed, updated or removed). */
    fun invalidate(packageName: String) {
        synchronized(cache) {
            generation++
            cache.remove(packageName)
        }
    }

    fun clear() {
        synchronized(cache) {
            generation++
            cache.clear()
        }
    }

    /**
     * Follows package changes for the life of the process (idempotent): a
     * package added, updated, changed or removed loses its cached icon. The
     * receiver is registered before the first icon is loaded (from the
     * factories of the lists), so every cached icon is covered; nothing
     * survives the process.
     */
    fun watchPackages(context: Context) {
        if (!watching.compareAndSet(false, true)) return
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
        registerSystemReceiver(
            context.applicationContext,
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    intent.data?.schemeSpecificPart?.let(::invalidate) ?: clear()
                }
            },
            filter,
        )
    }

    companion object {
        /**
         * Packages kept. A phone rarely has more apps with traffic in the
         * lists; at 40 dp on a 420 dpi screen (105 px, ARGB 8888) an icon
         * takes ≈ 43 KiB, so the cache stays under ≈ 11 MiB when full.
         * 64 (P9a) made the History miss on every refresh with more distinct
         * apps in its loaded pages (finding 54).
         */
        const val DEFAULT_CAPACITY: Int = 256

        /** A failed load is tried again after a minute. */
        const val RETRY_AFTER_MS: Long = 60_000
        private const val NANOS_PER_MS = 1_000_000L
        private const val INITIAL_SIZE = 64
        private const val LOAD_FACTOR = 0.75f

        /**
         * The launcher icon of [packageName] drawn into a [sizePx] square
         * bitmap; null when the package is not installed or not visible.
         * Other failures throw (the cache retries them later). Blocking
         * (PackageManager, drawing): call it on a background thread.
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
