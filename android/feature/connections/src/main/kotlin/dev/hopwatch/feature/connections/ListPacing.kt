// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.paging.PagingSource
import androidx.paging.PagingState
import dev.hopwatch.core.data.db.dao.FlowListRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

/**
 * Reuses the [FlowRowModel] of a row that did not change (finding 53): an
 * unchanged row keeps the same instance, so the list does not recompose it
 * and nothing is formatted again; a row whose only change is the duration
 * gets a copy with the new time text. Not thread safe: one per pipeline.
 */
internal class RowModelCache(
    private val mapper: FlowRowMapper,
    private val capacity: Int,
) {
    private class Entry(
        val row: FlowListRow,
        val durationKey: Long,
        val model: FlowRowModel,
    )

    // Access order, so the History (many pages) keeps the rows seen last.
    private val entries =
        object : LinkedHashMap<Long, Entry>(INITIAL_SIZE, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Entry>): Boolean = size > capacity
        }

    private var formatKey: Any? = null

    /** Rows formatted from scratch so far (tests, finding 53). */
    var mapped: Int = 0
        private set

    /**
     * Called before each batch of rows with the formats and the icons version:
     * a new language or 12/24 h setting, or an icon that may have changed
     * (package updated, failed load due again), maps every row again.
     */
    fun checkFormats(key: Any) {
        if (key != formatKey) {
            entries.clear()
            formatKey = key
        }
    }

    suspend fun model(
        row: FlowListRow,
        now: Long,
    ): FlowRowModel {
        val key = Durations.rowKey(durationOf(row, now))
        val cached = entries[row.id]
        val model =
            when {
                cached == null || cached.row != row -> {
                    mapped++
                    mapper.map(row, now)
                }

                cached.durationKey == key -> {
                    cached.model
                }

                else -> {
                    cached.model.copy(time = mapper.timeText(row, now))
                }
            }
        entries[row.id] = Entry(row, key, model)
        return model
    }

    /** Forgets the rows not in [ids] (the Live list: closed flows leave it). */
    fun retain(ids: Set<Long>) {
        entries.keys.retainAll(ids)
    }

    private companion object {
        const val INITIAL_SIZE = 64
        const val LOAD_FACTOR = 0.75f
    }
}

internal fun durationOf(
    row: FlowListRow,
    now: Long,
): Long = (row.endTs ?: now) - row.startTs

/**
 * Milliseconds until the text of one of the open [rows] changes (their
 * duration); [MAX_WAIT_MS] without open rows or if the clock jumps.
 */
internal fun nextRowChangeMs(
    rows: List<FlowListRow>,
    now: Long,
): Long {
    var next = MAX_WAIT_MS
    for (row in rows) {
        if (row.endTs != null) continue
        next = minOf(next, Durations.rowNextChangeMs(durationOf(row, now)))
    }
    return next.coerceIn(1, MAX_WAIT_MS)
}

/** Longest wait without a new value: covers a wall clock that jumps. */
internal const val MAX_WAIT_MS: Long = 60_000

/**
 * The Live pipeline (finding 53, ADR-062): [source] is Room's `Flow`, new
 * after every flush. Emits [render] of the latest value at most once per
 * [minIntervalMs], and again when a visible duration changes (once per
 * second for flows younger than a minute, then once per minute), never on
 * a fixed tick: an idle list of long flows wakes up once a minute.
 * [render] returns the value and the milliseconds until it changes by
 * itself. [clock] is monotonic (ms).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T, R> paced(
    source: Flow<T>,
    minIntervalMs: Long,
    clock: () -> Long,
    render: suspend (T) -> Pair<R, Long>,
): Flow<R> =
    channelFlow {
        val latest = Channel<T>(Channel.CONFLATED)
        launch { source.collect { latest.send(it) } }
        var value = latest.receive()
        while (true) {
            val renderedAt = clock()
            val (rendered, changesInMs) = render(value)
            send(rendered)
            // select, not withTimeoutOrNull: a value received as the timeout fires is never dropped.
            val next =
                select<T?> {
                    latest.onReceive { it }
                    onTimeout(changesInMs) { null }
                }
            if (next != null) {
                value = next
                val wait = minIntervalMs - (clock() - renderedAt)
                if (wait > 0) delay(wait.coerceAtMost(minIntervalMs))
            }
            // A value that arrived meanwhile (or as the timeout fired) is not lost.
            latest.tryReceive().getOrNull()?.let { value = it }
        }
    }

/**
 * Room's `PagingSource` with its invalidation delayed by [delayMs]
 * (finding 53): Room invalidates the History at every flush (every second
 * with the screen on), and every refresh counts the whole range again.
 * The list follows the database at most once per [delayMs] while it is only
 * looked at; a load that needs the invalidated source (scrolling) refreshes
 * at once, because Room answers `Invalid`. Invalidating this source
 * invalidates the delegate.
 */
internal class DelayedInvalidationPagingSource<Value : Any>(
    private val delegate: PagingSource<Int, Value>,
    private val scope: CoroutineScope,
    private val delayMs: Long,
) : PagingSource<Int, Value>() {
    // Room calls back on its own thread, Paging on another.
    private val lock = Any()
    private var pending: Job? = null

    init {
        delegate.registerInvalidatedCallback {
            synchronized(lock) {
                if (pending == null && !invalid) {
                    pending =
                        scope.launch {
                            delay(delayMs)
                            invalidate()
                        }
                }
            }
        }
        registerInvalidatedCallback {
            synchronized(lock) { pending?.cancel() }
            delegate.invalidate()
        }
    }

    override val jumpingSupported: Boolean get() = delegate.jumpingSupported

    override val keyReuseSupported: Boolean get() = delegate.keyReuseSupported

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Value> = delegate.load(params)

    override fun getRefreshKey(state: PagingState<Int, Value>): Int? = delegate.getRefreshKey(state)
}
