// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.repo

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource.LoadResult
import androidx.paging.testing.TestPager
import androidx.room3.useWriterConnection
import dev.hopwatch.core.data.TestDatabases
import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.data.db.entities.FlowEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The keyset History of P9c (finding 80, ADR-092) on Room: contiguous pages
 * in the `(startTs DESC, id DESC)` order with many flows of the same
 * millisecond, writes during the scroll, filters, an empty range, a saved
 * key that no longer exists, loading upwards, the refresh key, and no
 * `COUNT` nor `OFFSET` in any load (every statement prepared through the
 * driver is recorded). Tests of the P9c review: placeholders counted down by
 * the prepend pages, prepend inside the range and the filters, the refresh
 * key of a keyed start, the largest id, random writes on a real pager.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryPagingTest {
    private val driver = TestDatabases.RecordingDriver()
    private val db = TestDatabases.inMemory(driver = driver)
    private val flows = db.flowDao()
    private val repository = FlowRepository(db)

    @After
    fun close() = db.close()

    private val config = PagingConfig(pageSize = PAGE, initialLoadSize = PAGE, enablePlaceholders = true)

    private fun flow(
        id: Long,
        startTs: Long,
        uid: Int = APP_UID,
        closeReason: String? = "fin",
    ) = FlowEntity(
        id = id,
        sessionId = 1,
        uid = uid,
        proto = 6,
        srcPort = 40_000,
        dstIp = "192.0.2.1",
        dstPort = 443,
        domainSrc = "none",
        startTs = startTs,
        endTs = startTs + 10,
        screenOn = true,
        upstream = "direct",
        closeReason = closeReason,
    )

    /**
     * [COUNT] flows, seven per millisecond, ids not in time order (a later
     * session has larger ids, an earlier flow of the same session smaller
     * ones), every 11th a failed attempt, two apps.
     */
    private val fixture: List<FlowEntity> =
        (0 until COUNT).map { i ->
            flow(
                id = ((i * 37) % 1_009 + 1).toLong(),
                startTs = 1_000L + i / 7,
                uid = if (i % 3 == 0) OTHER_UID else APP_UID,
                closeReason = if (i % 11 == 0) "dial_failed" else "fin",
            )
        }

    private val historyOrder = compareByDescending<FlowEntity> { it.startTs }.thenByDescending { it.id }

    private fun expected(
        rows: List<FlowEntity>,
        includeFailed: Boolean = false,
        keep: (FlowEntity) -> Boolean = { true },
    ): List<Long> =
        rows
            .filter { (includeFailed || it.closeReason != "dial_failed") && keep(it) }
            .sortedWith(historyOrder)
            .map { it.id }

    private fun pager(
        fromTs: Long = 0,
        toTs: Long = Long.MAX_VALUE,
        includeFailed: Boolean = false,
        filter: FlowListFilter = FlowListFilter.NONE,
    ) = TestPager(config, repository.historyPages(fromTs, toTs, includeFailed, filter))

    private suspend fun TestPager<HistoryKey, FlowListRow>.appendAll(): List<FlowListRow> {
        while (append() != null) Unit
        return getPages().flatMap { it.data }
    }

    private suspend fun TestPager<HistoryKey, FlowListRow>.prependAll(): List<FlowListRow> {
        while (prepend() != null) Unit
        return getPages().flatMap { it.data }
    }

    @Test
    fun pagesAreContiguousWithoutGapsOrDuplicatesAcrossEqualStartTimes() =
        runTest {
            flows.insertAll(fixture)
            for (includeFailed in listOf(false, true)) {
                val p = pager(includeFailed = includeFailed)
                val first = p.refresh() as LoadResult.Page
                assertEquals(0, first.itemsBefore)
                assertNull("the top has nothing before it", first.prevKey)

                val ids = p.appendAll().map { it.id }

                assertEquals("failed=$includeFailed", expected(fixture, includeFailed), ids)
                assertTrue("several pages", p.getPages().size > 5)
            }
        }

    @Test
    fun filtersAndTheRangeHoldOnEveryPage() =
        runTest {
            flows.insertAll(fixture)

            val app = pager(filter = FlowListFilter(uid = OTHER_UID)).also { it.refresh() }.appendAll()
            assertEquals(expected(fixture) { it.uid == OTHER_UID }, app.map { it.id })

            val range = pager(fromTs = 1_010, toTs = 1_050, includeFailed = true).also { it.refresh() }.appendAll()
            assertEquals(
                expected(fixture, includeFailed = true) { it.startTs in 1_010 until 1_050 },
                range.map { it.id },
            )
        }

    @Test
    fun anEmptyRangeHasNoPagesAndNoPlaceholders() =
        runTest {
            flows.insertAll(fixture)
            val top = pager(fromTs = 50_000, toTs = 60_000).refresh() as LoadResult.Page
            assertEquals(emptyList<FlowListRow>(), top.data)
            assertNull(top.prevKey)
            assertNull(top.nextKey)

            val keyed = pager(fromTs = 50_000, toTs = 60_000).refresh(HistoryKey(55_000, 3, index = 120))
            with(keyed as LoadResult.Page) {
                assertEquals(emptyList<FlowListRow>(), data)
                assertEquals("no row at all: no placeholders either", 0, itemsBefore)
                assertNull(prevKey)
                assertNull(nextKey)
            }
        }

    @Test
    fun aSavedKeyStartsAtItsRowAndLoadsUpwardsToTheTop() =
        runTest {
            flows.insertAll(fixture)
            val all = expected(fixture)
            val row = fixture.first { it.id == all[230] }

            val p = pager()
            val page = p.refresh(HistoryKey(row.startTs, row.id, index = 230)) as LoadResult.Page
            assertEquals("the row of the key first", all.subList(230, 230 + PAGE), page.data.map { it.id })
            assertEquals("at the place it had", 230, page.itemsBefore)

            val loaded = p.prependAll()
            assertEquals("upwards without gaps or duplicates", all.subList(0, 230 + PAGE), loaded.map { it.id })
            assertEquals("the top reached: no placeholder left", 0, p.getPages().first().itemsBefore)
            assertNull(p.getPages().first().prevKey)
        }

    @Test
    fun aSavedKeyThatNoLongerExistsStartsAtTheNextOlderRow() =
        runTest {
            flows.insertAll(fixture)
            val all = expected(fixture)
            val gone = fixture.first { it.id == all[100] }
            db.useWriterConnection { it.usePrepared("DELETE FROM flows WHERE id = ${gone.id}") { s -> s.step() } }

            val page = pager().refresh(HistoryKey(gone.startTs, gone.id, index = 100)) as LoadResult.Page
            assertEquals(all[101], page.data.first().id)
            assertEquals(100, page.itemsBefore)
        }

    @Test
    fun aSavedKeyOlderThanTheRangeShowsTheEndOfTheList() =
        runTest {
            flows.insertAll(fixture)
            // The 1 h window moved past the saved row: the nearest rows are the oldest of the range.
            val inRange = expected(fixture) { it.startTs >= 1_060 }
            val p = pager(fromTs = 1_060)
            val page = p.refresh(HistoryKey(1_010, 1, index = 300)) as LoadResult.Page

            assertEquals(inRange.takeLast(PAGE), page.data.map { it.id })
            assertEquals("just above the place of the key", 300 - PAGE, page.itemsBefore)
            assertNull(page.nextKey)
            assertEquals(inRange, p.prependAll().map { it.id })
            assertEquals(0, p.getPages().first().itemsBefore)
        }

    @Test
    fun aSavedKeyNewerThanTheRangeShowsTheTopOfTheRange() =
        runTest {
            flows.insertAll(fixture)
            // A day range that ends before the saved row: never a row of the following days.
            val inRange = expected(fixture) { it.startTs < 1_050 }
            val p = pager(toTs = 1_050)
            val page = p.refresh(HistoryKey(1_060, 1, index = 40)) as LoadResult.Page

            assertEquals(inRange.take(PAGE), page.data.map { it.id })
            assertEquals(inRange.take(PAGE), p.prependAll().map { it.id })
            assertEquals("nothing above the top of the range", 0, p.getPages().first().itemsBefore)
        }

    @Test
    fun aNegativeIndexStartsWithoutPlaceholders() =
        runTest {
            flows.insertAll(fixture)
            val all = expected(fixture)
            val page = pager().refresh(keyAt(all, 230).copy(index = -5)) as LoadResult.Page
            assertEquals(all[230], page.data.first().id)
            assertEquals(0, page.itemsBefore)
        }

    @Test
    fun rowsWrittenDuringTheScrollAreNeitherRepeatedNorSkipped() =
        runTest {
            flows.insertAll(fixture)
            val p = pager()
            p.refresh()
            p.append()
            val seen = p.getPages().flatMap { it.data }
            val last = seen.last()

            val newest = flow(id = 5_001, startTs = 9_000) // above everything: next refresh
            val aboveTheKey = flow(id = 5_002, startTs = seen[10].startTs) // in the loaded part
            val belowTheKey = flow(id = 5_003, startTs = last.startTs - 3) // still to load
            val sameMsBelow = flow(id = 0, startTs = last.startTs) // same millisecond, smaller id: after the key
            flows.insertAll(listOf(newest, aboveTheKey, belowTheKey, sameMsBelow))

            val ids = p.appendAll().map { it.id }
            val after = fixture + listOf(newest, aboveTheKey, belowTheKey, sameMsBelow)
            val expectedAfterKey =
                expected(after).dropWhile { it != last.id }.drop(1)
            assertEquals(seen.map { it.id } + expectedAfterKey, ids)
            assertEquals("no duplicates", ids.size, ids.toSet().size)
            assertTrue(belowTheKey.id in ids)
            assertTrue(sameMsBelow.id in ids)
            assertFalse("newer than the key: shown by the next refresh", newest.id in ids)
        }

    @Test
    fun aRefreshKeepsTheRowsOnScreenAtTheirPlaces() =
        runTest {
            flows.insertAll(fixture)
            val old = pager()
            old.refresh()
            repeat(4) { old.append() }
            val before = old.getPages().flatMap { it.data }
            val anchor = 180

            // Rows came in at the top meanwhile: the new pages still put the rows on screen where they were.
            flows.insertAll((1..7L).map { flow(id = 6_000 + it, startTs = 20_000 + it) })
            val state = old.getPagingState(anchor)
            val source = repository.historyPages(0, Long.MAX_VALUE)
            val key = source.getRefreshKey(state)!!
            val target = anchor - PAGE / 2
            assertEquals(HistoryKey(before[target].startTs, before[target].id, target), key)

            val p = TestPager(config, source)
            val page = p.refresh(key) as LoadResult.Page
            assertEquals(target, page.itemsBefore)
            assertEquals(before.subList(target, target + PAGE), page.data)

            // Upwards the new rows come at the top, nothing twice.
            val loaded = p.prependAll().map { it.id }
            assertEquals(
                expected(fixture + (1..7L).map { flow(id = 6_000 + it, startTs = 20_000 + it) }).take(loaded.size),
                loaded,
            )
        }

    @Test
    fun nearTheTopARefreshStartsFromTheTop() =
        runTest {
            flows.insertAll(fixture)
            val p = pager()
            p.refresh()
            p.append()
            assertNull(repository.historyPages(0, Long.MAX_VALUE).getRefreshKey(p.getPagingState(PAGE / 2)))
        }

    @Test
    fun noLoadCountsTheRows() =
        runTest {
            flows.insertAll(fixture)
            val all = expected(fixture)
            val row = fixture.first { it.id == all[200] }

            driver.clear()
            val p = pager(filter = FlowListFilter(nameContains = "x"))
            p.refresh()
            pager().apply {
                refresh(HistoryKey(row.startTs, row.id, index = 200))
                appendAll()
                prependAll()
            }
            val statements = driver.statements
            assertTrue("the loads ran on this driver: $statements", statements.any { "FROM flows f" in it })
            for (word in listOf("COUNT", "OFFSET")) {
                assertFalse(
                    "no $word while paging: ${statements.filter { word in it.uppercase() }}",
                    statements.any { word in it.uppercase() },
                )
            }

            // Control: the offset source of room3-paging (P9b) counts at every refresh and pages by offset; the recorder sees both.
            driver.clear()
            TestPager(config, flows.pageByStart(0, Long.MAX_VALUE)).apply {
                refresh()
                append()
            }
            assertTrue(driver.statements.any { "COUNT(*)" in it.uppercase() })
            assertTrue(driver.statements.any { "OFFSET" in it.uppercase() })
        }

    @Test
    fun aRefreshAfterAKeyedStartKeepsThePlace() =
        runTest {
            flows.insertAll(fixture)
            val all = expected(fixture)
            val p = pager()
            p.refresh(keyAt(all, 230))
            p.append()
            val anchor = 260

            // The first page has itemsBefore = 230: the places are counted from there.
            val key = repository.historyPages(0, Long.MAX_VALUE).getRefreshKey(p.getPagingState(anchor))
            val target = anchor - PAGE / 2
            assertEquals(keyAt(all, target), key)
        }

    @Test
    fun prependPagesCountDownThePlaceholders() =
        runTest {
            flows.insertAll(fixture)
            val p = pager()
            p.refresh(keyAt(expected(fixture), 230))
            val before = mutableListOf<Int>()
            while (p.prepend() != null) before += p.getPages().first().itemsBefore
            assertEquals("by the rows of each page, not all at once at the top", listOf(180, 130, 80, 30, 0), before)
        }

    @Test
    fun loadingUpwardsStaysInsideTheRange() =
        runTest {
            flows.insertAll(fixture)
            val inRange = expected(fixture) { it.startTs in 1_010 until 1_050 }
            val p = pager(fromTs = 1_010, toTs = 1_050)
            p.refresh(keyAt(inRange, 60))
            assertEquals(
                "never a row started at or after the end of the range",
                inRange.take(
                    60 + PAGE,
                ),
                p.prependAll().map {
                    it.id
                },
            )
            assertEquals(0, p.getPages().first().itemsBefore)
        }

    @Test
    fun loadingUpwardsKeepsTheFilters() =
        runTest {
            flows.insertAll(fixture)
            val mine = expected(fixture) { it.uid == OTHER_UID }
            val p = pager(filter = FlowListFilter(uid = OTHER_UID))
            p.refresh(keyAt(mine, 100))
            assertEquals(mine.take(100 + PAGE), p.prependAll().map { it.id })
        }

    @Test
    fun aKeyWithTheLargestIdStartsAtItsRow() =
        runTest {
            val largest = flow(id = Long.MAX_VALUE, startTs = 1_030)
            flows.insertAll(fixture + largest)
            val all = expected(fixture + largest)
            val at = all.indexOf(Long.MAX_VALUE)
            val key = HistoryKey(largest.startTs, largest.id, index = at)

            val p = pager()
            val page = p.refresh(key) as LoadResult.Page
            assertEquals("the row of the key first", all.subList(at, at + PAGE), page.data.map { it.id })
            assertEquals(all.subList(0, at + PAGE), p.prependAll().map { it.id })

            // Its millisecond is the last of the range: the key is the newest row.
            val range = pager(toTs = largest.startTs + 1)
            val last = range.refresh(key.copy(index = 0)) as LoadResult.Page
            val inRange = expected(fixture + largest) { it.startTs <= largest.startTs }
            assertEquals(inRange.take(PAGE), last.data.map { it.id })
            val above = range.prepend() as LoadResult.Page
            assertEquals(emptyList<FlowListRow>(), above.data)
            assertNull(above.prevKey)
        }

    /**
     * Random writes, deletions (retention), scroll accesses and refreshes on
     * a real Pager and presenter, without the stale guard of the screen: the
     * loaded rows are always in strict History order, so never the same id
     * twice (the LazyColumn crash of the offset paging of P9b). Fixed seed.
     */
    @Test
    fun randomWritesNeverBreakTheOrderOfTheLoadedRows() {
        val dispatcher = StandardTestDispatcher()
        val live = TestDatabases.inMemory(queryContext = dispatcher)
        try {
            runTest(dispatcher) {
                val dao = live.flowDao()
                val source = FlowRepository(live)
                val rnd = Random(92)
                var nextId = 10_000L
                var now = 5_000L
                dao.insertAll(fixture)
                val all = expected(fixture)
                var current: HistoryPagingSource? = null
                val pager =
                    Pager(PagingConfig(pageSize = PAGE, enablePlaceholders = true), initialKey = keyAt(all, 200)) {
                        source.historyPages(0, Long.MAX_VALUE).also { current = it }
                    }
                val presenter =
                    object : PagingDataPresenter<FlowListRow>(dispatcher) {
                        override suspend fun presentPagingDataEvent(event: PagingDataEvent<FlowListRow>) = Unit
                    }
                backgroundScope.launch { pager.flow.collectLatest { presenter.collectFrom(it) } }
                runCurrent()
                repeat(2_000) { step ->
                    when (rnd.nextInt(10)) {
                        0 -> {
                            dao.insertAll(listOf(flow(nextId++, now++)))
                        }

                        // a new flow at the top
                        // A late row in the past, maybe in the millisecond of another.
                        1 -> {
                            dao.insertAll(listOf(flow(rnd.nextLong(1, 2_000_000), 1_000L + rnd.nextInt(80))))
                        }

                        2 -> {
                            live.useWriterConnection {
                                it.usePrepared(
                                    "DELETE FROM flows WHERE startTs < ${1_000 + step / 40}",
                                ) { s -> s.step() }
                            }
                        }

                        3 -> {
                            current?.invalidate()
                        }

                        else -> {
                            presenter.size.takeIf { it > 0 }?.let { presenter[rnd.nextInt(it)] }
                        }
                    }
                    runCurrent()
                    val loaded = presenter.snapshot().items
                    for (i in 1 until loaded.size) {
                        val a = loaded[i - 1]
                        val b = loaded[i]
                        assertTrue(
                            "step $step: ${a.startTs}/${a.id} then ${b.startTs}/${b.id}",
                            a.startTs > b.startTs || (a.startTs == b.startTs && a.id > b.id),
                        )
                    }
                }
                assertTrue("rows were loaded", presenter.snapshot().items.isNotEmpty())
            }
        } finally {
            live.close()
        }
    }

    /** The key of the row at [index] of [ids] (an [expected] list), with that index. */
    private fun keyAt(
        ids: List<Long>,
        index: Int,
    ): HistoryKey {
        val row = fixture.first { it.id == ids[index] }
        return HistoryKey(row.startTs, row.id, index)
    }

    private companion object {
        const val PAGE = 50
        const val COUNT = 523
        const val APP_UID = 10_123
        const val OTHER_UID = 10_456
    }
}
