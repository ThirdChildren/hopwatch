// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.context

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import java.util.concurrent.CopyOnWriteArrayList

/** What the ingestor needs to know about the screen; read from memory, never a binder call. */
interface ScreenTimeline {
    /** The state now. */
    val isOn: Boolean

    /** The state at [ts] (ms since the epoch), from the recent history. */
    fun isOnAt(ts: Long): Boolean
}

/**
 * Screen on/off with a short history (ADR-045; docs/plans/M1.md §P8b and
 * finding 40): `flows.screenOn` is the state at the flow's `startTs`, while
 * its events reach the ingestor up to ~10 s later. The service feeds it with
 * `PowerManager.isInteractive` at start and the `SCREEN_ON`/`SCREEN_OFF`
 * broadcasts ([ScreenMonitor]). Thread safe: written on the main thread, read
 * on the ingestor's writer.
 *
 * The history keeps the last [maxChanges] changes; before the oldest one the
 * state is the one it replaced. Before any record the screen counts as on.
 */
class ScreenState(
    private val maxChanges: Int = MAX_CHANGES,
) : ScreenTimeline {
    private class Change(
        val ts: Long,
        val on: Boolean,
    )

    private val lock = Any()
    private val changes = ArrayDeque<Change>()

    // State before the oldest change kept.
    private var before = true
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @Volatile
    private var current = true

    @Volatile
    var changeCount: Long = 0
        private set

    override val isOn: Boolean get() = current

    override fun isOnAt(ts: Long): Boolean =
        synchronized(lock) {
            // Newest first: the events being ingested are recent.
            for (i in changes.indices.reversed()) {
                val change = changes[i]
                if (change.ts <= ts) return change.on
            }
            before
        }

    /** The screen is [on] since [ts]. A record equal to the current state changes nothing. */
    fun record(
        on: Boolean,
        ts: Long,
    ) {
        synchronized(lock) {
            if (on == current) return
            changes.addLast(Change(ts, on))
            while (changes.size > maxChanges) before = changes.removeFirst().on
            current = on
            changeCount++
        }
        listeners.forEach { it(on) }
    }

    /** Called after each change, on the thread that recorded it (the main thread for the broadcasts). */
    fun addListener(listener: (on: Boolean) -> Unit) {
        listeners += listener
    }

    private companion object {
        // Changes come with the user's actions: 64 cover far more than the ~10 s of delay.
        const val MAX_CHANGES = 64
    }
}

/**
 * Registers the `SCREEN_ON`/`SCREEN_OFF` receiver (dynamic: they are never
 * delivered to manifest receivers) and reads `isInteractive` once at [start].
 * Main thread only; the VPN service calls [start] and [stop].
 */
class ScreenMonitor(
    private val context: Context,
    private val state: ScreenState,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var registered = false

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> state.record(true, clock())
                    Intent.ACTION_SCREEN_OFF -> state.record(false, clock())
                }
            }
        }

    fun start() {
        if (registered) return
        val power = context.getSystemService(PowerManager::class.java)
        state.record(power?.isInteractive ?: true, clock())
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
        registerSystemReceiver(context, receiver, filter)
        registered = true
    }

    fun stop() {
        if (!registered) return
        context.unregisterReceiver(receiver)
        registered = false
    }
}

/**
 * Dynamic receiver for system broadcasts only: not exported to other apps
 * (the system still delivers its own broadcasts to it). Before API 33 the
 * flag does not exist; the filters passed here (SCREEN_ON/OFF, PACKAGE_*)
 * hold only protected broadcasts, which other apps cannot send.
 */
@SuppressLint("UnspecifiedRegisterReceiverFlag")
internal fun registerSystemReceiver(
    context: Context,
    receiver: BroadcastReceiver,
    filter: IntentFilter,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        context.registerReceiver(receiver, filter)
    }
}
