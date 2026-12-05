// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.apps

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.AppVersionEntity
import dev.hopwatch.core.model.Uids
import java.util.concurrent.atomic.AtomicInteger

/** What [AppResolver] asks `PackageManager`; a fake in the tests. Calls may block (binder). */
interface PackageSource {
    /** The packages of [uid], or null when none is visible (system UID without packages, isolated process). */
    fun packagesForUid(uid: Int): List<String>?

    /** `getNameForUid`: the package, `sharedUserId:uid` or `android.uid.system:1000`. */
    fun nameForUid(uid: Int): String?

    /** Label, flags and version of an installed package; null if it is gone. */
    fun details(packageName: String): PackageDetails?
}

data class PackageDetails(
    val label: String,
    /** `ApplicationInfo.FLAG_SYSTEM`: preinstalled in the system image (updated or not). */
    val isSystem: Boolean,
    val versionCode: Long,
    val versionName: String,
)

data class PackageVersion(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
)

/**
 * The app behind a UID, as resolved now. [packageName] is set only for a
 * UID of exactly one package; [packages] lists all of them (a
 * `sharedUserId` has several: the label is the first one's, sorted by
 * name). [UNKNOWN] for UID -1, which is never written to `apps`.
 */
data class ResolvedApp(
    val uid: Int,
    val packageName: String?,
    val packages: List<String>,
    val name: String,
    val label: String,
    val userId: Int,
    val isSystem: Boolean,
    val versions: List<PackageVersion>,
    /**
     * A `PackageManager` call failed (binder error): the value is partial.
     * It is not cached, and it never replaces a row of `apps` with a package.
     */
    val degraded: Boolean = false,
) {
    val isUnknown: Boolean get() = uid < 0

    /** `flows.appVersionCode`: only for a single-package UID. */
    val versionCode: Long? get() = if (packageName == null) null else versions.singleOrNull()?.versionCode

    fun toEntity(firstSeen: Long): AppEntity =
        AppEntity(
            uid = uid,
            packageName = packageName,
            name = name,
            label = label,
            userId = userId,
            isSystem = isSystem,
            firstSeen = firstSeen,
        )

    fun versionEntities(firstSeen: Long): List<AppVersionEntity> =
        versions.map { AppVersionEntity(it.packageName, it.versionCode, it.versionName, firstSeen) }

    companion object {
        val UNKNOWN: ResolvedApp =
            ResolvedApp(
                uid = Uids.UNKNOWN,
                packageName = null,
                packages = emptyList(),
                name = "",
                label = "",
                userId = -1,
                isSystem = false,
                versions = emptyList(),
            )
    }
}

/**
 * UID → app (docs/plans/M1.md §P8b): profile = `uid / 100000`; a UID below
 * 10000 in its profile is a system UID, named by `getNameForUid`
 * (`android.uid.system:1000`) with no package name nor version (its
 * packages are kept, for `appForeground`); otherwise the packages of
 * the UID, with label, `FLAG_SYSTEM` and version. Results are cached;
 * [invalidate] (from the package broadcasts, any thread) clears the cache
 * before the next [resolve]. `PackageManager` sees the other apps only with
 * `QUERY_ALL_PACKAGES` (package visibility); without it a UID would look
 * like one without packages.
 *
 * [resolve] runs on the ingestor's writer only (it may block on binder).
 */
class AppResolver(
    private val source: PackageSource,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private val generation = AtomicInteger()
    private var cachedGeneration = 0
    private val cache = LinkedHashMap<Int, ResolvedApp>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    /** Lookups that went to `PackageManager` (`dumpsys`). */
    @Volatile
    var lookups: Long = 0
        private set

    /** Any thread: a package was added, replaced or removed. */
    fun invalidate() {
        generation.incrementAndGet()
    }

    fun resolve(uid: Int): ResolvedApp {
        if (uid < 0) return ResolvedApp.UNKNOWN
        val gen = generation.get()
        if (gen != cachedGeneration) {
            cache.clear()
            cachedGeneration = gen
        }
        cache[uid]?.let { return it }
        val app = lookup(uid)
        if (app.degraded) return app
        cache[uid] = app
        if (cache.size > maxEntries) cache.remove(cache.keys.first())
        return app
    }

    private fun lookup(uid: Int): ResolvedApp {
        lookups++
        failed = false
        val app = lookupParts(uid)
        return if (failed) app.copy(degraded = true) else app
    }

    // Set by safe(): the current lookup hit a binder failure (writer thread only).
    private var failed = false

    private fun lookupParts(uid: Int): ResolvedApp {
        val userId = Uids.userId(uid)
        val name = safe { source.nameForUid(uid) } ?: "uid:$uid"
        val packages = safe { source.packagesForUid(uid) }.orEmpty().sorted()
        if (Uids.isSystem(uid)) {
            // No package name nor version (many packages share a system UID), but the
            // packages stay known for appForeground (Settings runs as UID 1000).
            return ResolvedApp(uid, null, packages, name, name, userId, true, emptyList())
        }
        if (packages.isEmpty()) {
            return ResolvedApp(uid, null, emptyList(), name, name, userId, false, emptyList())
        }
        val details = packages.associateWith { safe { source.details(it) } }
        val first = details[packages.first()]
        return ResolvedApp(
            uid = uid,
            packageName = packages.singleOrNull(),
            packages = packages,
            name = name,
            label = first?.label?.takeIf { it.isNotBlank() } ?: packages.first(),
            userId = userId,
            isSystem = details.values.any { it?.isSystem == true },
            versions =
                packages.mapNotNull { pkg ->
                    details[pkg]?.let { PackageVersion(pkg, it.versionCode, it.versionName) }
                },
        )
    }

    // PackageManager wraps binder failures in RuntimeException; a failed lookup is an unknown value.
    private inline fun <T> safe(block: () -> T): T? =
        try {
            block()
        } catch (_: RuntimeException) {
            failed = true
            null
        }

    private companion object {
        const val MAX_ENTRIES = 2048
        const val INITIAL_CAPACITY = 64
        const val LOAD_FACTOR = 0.75f
    }
}

/** [PackageSource] on the system `PackageManager`. */
class AndroidPackageSource(
    private val pm: PackageManager,
) : PackageSource {
    override fun packagesForUid(uid: Int): List<String>? = pm.getPackagesForUid(uid)?.toList()

    override fun nameForUid(uid: Int): String? = pm.getNameForUid(uid)

    override fun details(packageName: String): PackageDetails? {
        val info =
            try {
                packageInfo(packageName)
            } catch (_: PackageManager.NameNotFoundException) {
                return null
            }
        val app: ApplicationInfo? = info.applicationInfo
        return PackageDetails(
            label = app?.let { pm.getApplicationLabel(it).toString() } ?: packageName,
            isSystem = app != null && (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
            versionCode = info.longVersionCode,
            versionName = info.versionName.orEmpty(),
        )
    }

    private fun packageInfo(packageName: String): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, 0)
        }
}
