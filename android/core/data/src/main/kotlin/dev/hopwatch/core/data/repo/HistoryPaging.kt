// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.sqlite.SQLiteException
import dev.hopwatch.core.data.db.dao.FlowDao
import dev.hopwatch.core.data.db.dao.FlowListRow

/**
 * A place in the History (ADR-092): the sort key of a row, `(startTs, id)`
 * in descending order, which says where the row is whatever was written
 * since. [index] is only a layout hint: the place the row had in the list
 * when it was last seen, used as the number of placeholders before it so
 * that a list scrolled down keeps its rows at the same positions across
 * refreshes. It is never counted: a wrong hint moves the rows by a few
 * places once the top is reached, it never shows a row twice or skips one.
 */
data class HistoryKey(
    val startTs: Long,
    val id: Long,
    val index: Int = 0,
) {
    companion object {
        fun of(
            row: FlowListRow,
            index: Int,
        ): HistoryKey = HistoryKey(row.startTs, row.id, index)
    }
}

/** The rows of one History query, in the History order: `startTs DESC, id DESC`. */
interface HistoryRows {
    /** The first [limit] rows. */
    suspend fun newest(limit: Int): List<FlowListRow>

    /** At most [limit] rows after [key] (older), in order; with [inclusive] the row of the key too, if it exists. */
    suspend fun after(
        key: HistoryKey,
        inclusive: Boolean,
        limit: Int,
    ): List<FlowListRow>

    /** At most [limit] rows before [key] (newer), **the nearest first** (reverse order). */
    suspend fun before(
        key: HistoryKey,
        limit: Int,
    ): List<FlowListRow>
}

/**
 * The History with keyset paging on `(startTs, id)` (finding 80, ADR-092):
 * every page is one query on the `startTs` index starting at a key, never a
 * `COUNT` and never an `OFFSET`. Refresh starts from the top or from a key
 * (the row of the key first, if it still exists), append goes to older rows,
 * prepend to newer rows (to find a saved place again and to show what came
 * in above it). Positions are kept stable with [HistoryKey.index] as the
 * number of placeholders before the first page.
 *
 * It does not watch the database: whoever creates it invalidates it
 * (`DelayedInvalidationPagingSource` of the connections screen, ADR-089).
 */
class HistoryPagingSource(
    private val rows: HistoryRows,
) : PagingSource<HistoryKey, FlowListRow>() {
    // Keys are not positions: Paging cannot jump to a placeholder.
    override val jumpingSupported: Boolean get() = false

    override suspend fun load(params: LoadParams<HistoryKey>): LoadResult<HistoryKey, FlowListRow> =
        try {
            val key = params.key
            when (params) {
                is LoadParams.Refresh -> if (key == null) top(params.loadSize) else from(key, params.loadSize)
                is LoadParams.Append -> append(checkNotNull(key), params.loadSize)
                is LoadParams.Prepend -> prepend(checkNotNull(key), params.loadSize)
            }
        } catch (e: SQLiteException) {
            LoadResult.Error(e)
        }

    private suspend fun top(limit: Int): LoadResult<HistoryKey, FlowListRow> {
        val data = rows.newest(limit)
        return LoadResult.Page(
            data = data,
            prevKey = null,
            nextKey = nextKey(data, limit),
            itemsBefore = 0,
            itemsAfter = 0,
        )
    }

    /**
     * From [key]: the row of the key (or the next older one) at
     * [HistoryKey.index]. With nothing at or after the key in the range
     * (older than the whole range, or every older row gone), the nearest
     * rows before it, that is the end of the list.
     */
    private suspend fun from(
        key: HistoryKey,
        limit: Int,
    ): LoadResult<HistoryKey, FlowListRow> {
        val index = key.index.coerceAtLeast(0)
        val data = rows.after(key, inclusive = true, limit)
        if (data.isEmpty()) return prepended(rows.before(key, limit), index, limit)
        return LoadResult.Page(
            data = data,
            prevKey = HistoryKey.of(data.first(), index),
            nextKey = nextKey(data, limit),
            itemsBefore = index,
            itemsAfter = 0,
        )
    }

    private suspend fun append(
        key: HistoryKey,
        limit: Int,
    ): LoadResult<HistoryKey, FlowListRow> {
        val data = rows.after(key, inclusive = false, limit)
        return LoadResult.Page(
            data = data,
            prevKey = null,
            nextKey = nextKey(data, limit),
            itemsBefore = LoadResult.Page.COUNT_UNDEFINED,
            itemsAfter = 0,
        )
    }

    private suspend fun prepend(
        key: HistoryKey,
        limit: Int,
    ): LoadResult<HistoryKey, FlowListRow> = prepended(rows.before(key, limit), key.index, limit)

    /**
     * A page of the rows just before the row at [endIndex] ([nearestFirst]
     * comes from [HistoryRows.before]). Fewer rows than asked: the top is
     * reached and the page starts at 0, whatever the hint said.
     */
    private fun prepended(
        nearestFirst: List<FlowListRow>,
        endIndex: Int,
        limit: Int,
    ): LoadResult.Page<HistoryKey, FlowListRow> {
        val data = nearestFirst.asReversed()
        val top = data.size < limit
        val firstIndex = if (top) 0 else (endIndex - data.size).coerceAtLeast(0)
        return LoadResult.Page(
            data = data,
            prevKey = if (top) null else HistoryKey.of(data.first(), firstIndex),
            nextKey = null,
            itemsBefore = firstIndex,
            itemsAfter = 0,
        )
    }

    /**
     * The key of the next older page. It carries no [HistoryKey.index]: only
     * refresh and prepend keys read it (append pages have no placeholders
     * before them), and [getRefreshKey] counts the places from the pages.
     */
    private fun nextKey(
        data: List<FlowListRow>,
        limit: Int,
    ): HistoryKey? = if (data.size < limit) null else data.last().let { HistoryKey(it.startTs, it.id) }

    /**
     * Where a refresh starts (an invalidation): the loaded row half an
     * initial load above the last row the list read, so the new first page
     * covers the screen, at the place it has now. Near the top, the top
     * itself (rows that came in are loaded too).
     */
    override fun getRefreshKey(state: PagingState<HistoryKey, FlowListRow>): HistoryKey? {
        val anchor = state.anchorPosition ?: return null
        val target = anchor - state.config.initialLoadSize / 2
        if (target <= 0) return null
        // Placeholders before the first page: the itemsBefore this source gave it (refresh and prepend pages).
        var index =
            state.pages
                .firstOrNull()
                ?.itemsBefore
                ?.takeIf { it != LoadResult.Page.COUNT_UNDEFINED } ?: 0
        var chosen: HistoryKey? = null
        for (page in state.pages) {
            for (row in page.data) {
                if (chosen == null || index <= target) chosen = HistoryKey.of(row, index)
                if (index >= target) return chosen
                index++
            }
        }
        return chosen
    }
}

/**
 * [HistoryRows] of one History query in Room (ADR-090 filters, range
 * [fromTs, toTs)). A key outside the range is moved to its edge, so the SQL
 * always bounds the `startTs` index on the side of the key.
 */
internal class DaoHistoryRows(
    private val dao: FlowDao,
    private val fromTs: Long,
    private val toTs: Long,
    private val includeFailed: Boolean,
    private val filter: FlowListFilter,
) : HistoryRows {
    private val namePattern = filter.namePattern()

    override suspend fun newest(limit: Int): List<FlowListRow> =
        dao.historyNewest(fromTs, toTs, includeFailed, filter.uid, filter.countryCode, filter.proto, namePattern, limit)

    override suspend fun after(
        key: HistoryKey,
        inclusive: Boolean,
        limit: Int,
    ): List<FlowListRow> {
        if (key.startTs < fromTs) return emptyList()
        if (key.startTs >= toTs) return newest(limit) // every row of the range comes after the key
        // Inclusive: rows before (startTs, id + 1), the same set for integer ids. With
        // startTs + 1 == toTs the query is the newest page itself (startTs < toTs).
        val (ts, id) =
            when {
                !inclusive -> key.startTs to key.id
                key.id == Long.MAX_VALUE -> key.startTs + 1 to Long.MIN_VALUE
                else -> key.startTs to key.id + 1
            }
        return dao.historyOlder(
            fromTs = fromTs,
            ts = ts,
            id = id,
            includeFailed = includeFailed,
            uid = filter.uid,
            cc = filter.countryCode,
            proto = filter.proto,
            namePattern = namePattern,
            limit = limit,
        )
    }

    override suspend fun before(
        key: HistoryKey,
        limit: Int,
    ): List<FlowListRow> {
        if (key.startTs >= toTs) return emptyList()
        // Below the range: every row of the range comes before the key (no flow has the smallest id).
        val (ts, id) = if (key.startTs < fromTs) fromTs to Long.MIN_VALUE else key.startTs to key.id
        return dao.historyNewer(
            ts = ts,
            id = id,
            toTs = toTs,
            includeFailed = includeFailed,
            uid = filter.uid,
            cc = filter.countryCode,
            proto = filter.proto,
            namePattern = namePattern,
            limit = limit,
        )
    }
}
