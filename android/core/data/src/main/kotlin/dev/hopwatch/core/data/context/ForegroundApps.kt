// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.context

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean

/** One activity transition of `UsageStatsManager.queryEvents`, reduced to what [ForegroundTimeline] needs. */
data class ActivityEvent(
    val ts: Long,
    val kind: Kind,
    val packageName: String,
    val className: String,
) {
    enum class Kind { RESUMED, PAUSED, STOPPED }
}

/**
 * Packages with a resumed activity over time, from activity events in time
 * order. Unknown (null) until the first `RESUMED` is seen: an app resumed
 * before the first query would otherwise look like "no app in foreground".
 * Several packages can be resumed at once (split screen, picture in
 * picture). Keeps the last [maxEntries] states. Not thread safe.
 */
class ForegroundTimeline(
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private class Entry(
        val ts: Long,
        val packages: Set<String>,
    )

    private val resumed = LinkedHashMap<String, String>()
    private val entries = ArrayDeque<Entry>()
    private var known = false

    fun apply(events: List<ActivityEvent>) {
        for (event in events.sortedBy { it.ts }) {
            val key = event.packageName + "/" + event.className
            when (event.kind) {
                ActivityEvent.Kind.RESUMED -> {
                    known = true
                    resumed[key] = event.packageName
                }

                ActivityEvent.Kind.PAUSED, ActivityEvent.Kind.STOPPED -> {
                    resumed.remove(key)
                }
            }
            if (!known) continue
            val packages = resumed.values.toSet()
            if (entries.lastOrNull()?.packages == packages) continue
            entries.addLast(Entry(event.ts, packages))
            while (entries.size > maxEntries) entries.removeFirst()
        }
    }

    /** Packages in the foreground at [ts]; null when not known. */
    fun at(ts: Long): Set<String>? {
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            if (entry.ts <= ts) return entry.packages
        }
        return null
    }

    fun clear() {
        resumed.clear()
        entries.clear()
        known = false
    }

    private companion object {
        const val MAX_ENTRIES = 512
    }
}

/** The system side of [ForegroundApps]: usage access and the activity events. */
interface UsageEventSource {
    /** "Usage access" granted to HopWatch by the user (special access, ADR-045). */
    fun isGranted(): Boolean

    /** Activity events with `fromTs <= ts < toTs`. */
    fun query(
        fromTs: Long,
        toTs: Long,
    ): List<ActivityEvent>
}

/**
 * The app in the foreground for `flows.appForeground` (ADR-045): only when
 * the user enabled it in HopWatch ([enabled], off by default) **and** granted
 * "Usage access"; otherwise the value is null (unknown), never false.
 * `queryEvents` runs at the flush, on the ingestor's writer, only when the
 * flush has a flow started with the screen on, from the end of the previous
 * query (at most [lookbackMs] back). Only the two values per flow are
 * stored, never a history of app usage. Not thread safe: writer only,
 * except [recheckGrant] and [queries].
 */
class ForegroundApps(
    private val source: UsageEventSource,
    private val enabled: () -> Boolean,
    private val lookbackMs: Long = LOOKBACK_MS,
    private val grantCacheMs: Long = GRANT_CACHE_MS,
) {
    private val timeline = ForegroundTimeline()
    private var lastQueryTs: Long? = null
    private var grantCheckedTs: Long? = null
    private var granted = false
    private val recheck = AtomicBoolean(false)

    /** `queryEvents` calls (read by `dumpsys` from another thread). */
    @Volatile
    var queries: Long = 0
        private set

    /** Enabled and granted (the grant is re-read at most every [grantCacheMs]). */
    fun isAvailable(nowTs: Long): Boolean {
        if (!enabled()) return off()
        val checked = grantCheckedTs
        if (recheck.getAndSet(false) || checked == null || nowTs - checked >= grantCacheMs || nowTs < checked) {
            granted = runCatching { source.isGranted() }.getOrDefault(false)
            grantCheckedTs = nowTs
        }
        return if (granted) true else off()
    }

    /** Brings the timeline up to [nowTs]; null when [isAvailable] is false or the query fails. */
    fun timeline(nowTs: Long): ForegroundTimeline? {
        if (!isAvailable(nowTs)) return null
        val last = lastQueryTs
        val from =
            if (last == null || nowTs - last > lookbackMs || last > nowTs) {
                // A gap (first query, a long pause, the clock went back): start again.
                timeline.clear()
                nowTs - lookbackMs
            } else {
                last
            }
        val events =
            try {
                source.query(from, nowTs)
            } catch (_: RuntimeException) {
                return null
            }
        queries++
        timeline.apply(events)
        lastQueryTs = nowTs
        return timeline
    }

    /**
     * Any thread: the grant is read again at the next flush (the settings
     * screen calls it when it comes back, the user may have changed the
     * grant in the system settings).
     */
    fun recheckGrant() {
        recheck.set(true)
    }

    /** Forgets the activity history kept in memory ("Delete all data"); writer only. */
    fun forget() {
        timeline.clear()
        lastQueryTs = null
    }

    private fun off(): Boolean {
        if (lastQueryTs != null) {
            timeline.clear()
            lastQueryTs = null
        }
        return false
    }

    companion object {
        /** How far back the first query looks: an app resumed earlier stays unknown until the next switch. */
        const val LOOKBACK_MS: Long = 30L * 60 * 1000
        const val GRANT_CACHE_MS: Long = 30_000
    }
}

/** [UsageEventSource] on `UsageStatsManager` and `AppOpsManager`. */
class AndroidUsageEventSource(
    private val context: Context,
) : UsageEventSource {
    override fun isGranted(): Boolean = isUsageAccessGranted(context)

    // PACKAGE_USAGE_STATS is declared by the :app manifest, not by this library,
    // and it is an app op the user grants in the system settings: ForegroundApps
    // calls query() only after isGranted(), and a revoke in between throws
    // SecurityException, caught there.
    @SuppressLint("MissingPermission")
    override fun query(
        fromTs: Long,
        toTs: Long,
    ): List<ActivityEvent> {
        val manager = context.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
        val events = manager.queryEvents(fromTs, toTs) ?: return emptyList()
        val out = ArrayList<ActivityEvent>()
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val kind =
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> ActivityEvent.Kind.RESUMED
                    UsageEvents.Event.ACTIVITY_PAUSED -> ActivityEvent.Kind.PAUSED
                    UsageEvents.Event.ACTIVITY_STOPPED -> ActivityEvent.Kind.STOPPED
                    else -> null
                } ?: continue
            out += ActivityEvent(event.timeStamp, kind, event.packageName.orEmpty(), event.className.orEmpty())
        }
        return out
    }
}

/**
 * "Usage access" (`OPSTR_GET_USAGE_STATS`) granted to this app. With the
 * mode left at default the permission decides (as `UsageStatsService` does).
 */
fun isUsageAccessGranted(context: Context): Boolean {
    val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
    val mode =
        try {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } catch (_: RuntimeException) {
            return false
        }
    return when (mode) {
        AppOpsManager.MODE_ALLOWED -> {
            true
        }

        AppOpsManager.MODE_DEFAULT -> {
            context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
        }

        else -> {
            false
        }
    }
}
