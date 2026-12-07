// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.cachedIn
import androidx.paging.map
import dev.hopwatch.core.data.db.dao.AppOptionRow
import dev.hopwatch.core.data.db.dao.CountryOptionRow
import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.data.repo.AppIcons
import dev.hopwatch.core.data.repo.FlowListFilter
import dev.hopwatch.core.data.repo.FlowRepository
import dev.hopwatch.core.data.repo.HistoryKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.Collator
import java.time.ZoneId

enum class ConnectionsTab { LIVE, HISTORY }

/** The Live tab: open flows from Room, newest first. */
sealed interface LiveState {
    data object Loading : LiveState

    data class Ready(
        val rows: List<FlowRowModel>,
    ) : LiveState
}

/** What the History tab asks the database. */
data class HistoryQuery(
    val fromTs: Long,
    val toTs: Long,
    val includeFailed: Boolean = false,
    val filter: FlowListFilter = FlowListFilter.NONE,
)

/** The texts of the two tabs that depend on the filters. */
data class ListTexts(
    val liveHint: String = "",
    val liveEmpty: String = "",
    val historyHint: String = "",
    val historyEmpty: String = "",
)

/**
 * Connection lists (docs/plans/M1.md §P9a, §P9b). Two tabs:
 * - **Live**: the open flows (`endTs IS NULL`) as a Room `Flow`, emitted
 *   again after every flush of the ingestor. Shown at most once per second
 *   and again only when a visible duration changes ([paced]); an unchanged
 *   row keeps its instance ([RowModelCache], finding 53). Collected only
 *   while the tab is on screen (`WhileSubscribed(0)`).
 * - **History**: Paging 3 with keyset pages on `(startTs, id)` over the
 *   chosen range (1 h, 24 h, 7 days or whole days), failed attempts hidden
 *   unless asked, never a `COUNT` (finding 80, ADR-092). Room reports a
 *   change at every flush: the list follows at most once per
 *   [HISTORY_REFRESH_MS] ([DelayedInvalidationPagingSource]). The pager runs
 *   only while [onHistoryVisible] says the list is on screen (tab selected,
 *   no detail on top, app in the foreground); it restarts at the row that
 *   was first on screen, found by its key, not by its index (finding 52, 84).
 *
 * Filters (app, name, country, protocol for both tabs; range and failed
 * attempts for the History) live in the [SavedStateHandle]; the name filter
 * reaches the queries 300 ms after the last key. Mapping, formatting and
 * comparison run on [computeDispatcher] (ADR-062): the main thread gets a
 * value only when something visible changed.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ConnectionsViewModel(
    private val openFlows: (FlowListFilter) -> Flow<List<FlowListRow>>,
    private val historySource: (HistoryQuery) -> PagingSource<HistoryKey, FlowListRow>,
    /** Room's changes of the History tables: a first value once watched, then one per write (`historyChanges`). */
    private val historyChanges: () -> Flow<*> = { flowOf(Unit) },
    private val appChoices: suspend (fromTs: Long, toTs: Long) -> List<AppOptionRow>,
    private val countryChoices: suspend (fromTs: Long, toTs: Long) -> List<CountryOptionRow>,
    icons: suspend (packageName: String) -> ImageBitmap?,
    private val iconsVersion: () -> Long = { 0 },
    private val texts: ConnectionsTexts,
    private val savedState: SavedStateHandle,
    private val now: () -> Long = System::currentTimeMillis,
    private val clock: () -> Long = ::monotonicMs,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val mapper = FlowRowMapper(texts, icons)
    private val selectedTab =
        MutableStateFlow(
            savedState.get<String>(KEY_TAB)?.let { name -> ConnectionsTab.entries.firstOrNull { it.name == name } }
                ?: ConnectionsTab.LIVE,
        )
    private val historyVisible = MutableStateFlow(false)
    private val selection = MutableStateFlow(FilterSelection.restore(savedState))

    /**
     * The text of the name field, written synchronously on the main thread at
     * every key: a value that went through `flowOn` and `stateIn` would come
     * back late to the `TextField` (lost characters, jumping cursor).
     */
    var domainText: String by mutableStateOf(selection.value.domain)
        private set

    /** The name filter as the queries see it: 300 ms after the last key, at once when cleared. */
    private val appliedDomain = MutableStateFlow(selection.value.domain)

    /**
     * First row of the History on screen when it was last hidden, by key:
     * where its next pager starts (null: the top). Saved as its three values;
     * any of them missing, of the wrong type or out of range is the top.
     */
    private var historyAnchor: HistoryKey? = restoreAnchor(savedState)

    /** The query of the last History pager: another query starts from the top. */
    private var pagerQuery: FilterSelection? = null

    private val historyScope = CoroutineScope(viewModelScope.coroutineContext + computeDispatcher)
    private var choicesJob: Job? = null
    private val choicesState = MutableStateFlow<ChoicesState>(ChoicesState.Closed)

    init {
        viewModelScope.launch {
            selection
                .map { it.domain }
                .distinctUntilChanged()
                // Not drop(1): a name typed before this collector starts is its first value.
                // Only the leading names already applied (the restored one) are skipped.
                .dropWhile { it == appliedDomain.value }
                .debounce(DOMAIN_DEBOUNCE_MS)
                .collect { applyDomain(it) }
        }
    }

    val tab: StateFlow<ConnectionsTab> = selectedTab.asStateFlow()

    /** What the queries use: the selection with the debounced name. */
    private val applied: StateFlow<FilterSelection> =
        combine(selection, appliedDomain) { s, domain -> s.copy(domain = domain, appLabel = null) }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, selection.value.copy(appLabel = null))

    private var listKey = 0
    private var lastApplied: FilterSelection? = null

    val filters: StateFlow<FiltersUiState> =
        combine(selection, applied) { s, a -> filtersUi(s, a) }
            .distinctUntilChanged()
            .flowOn(computeDispatcher)
            .stateIn(viewModelScope, SharingStarted.Eagerly, FiltersUiState())

    val listTexts: StateFlow<ListTexts> =
        applied
            .map { listTexts(it) }
            .distinctUntilChanged()
            .flowOn(computeDispatcher)
            .stateIn(viewModelScope, SharingStarted.Eagerly, ListTexts())

    val choices: StateFlow<ChoicesState> = choicesState.asStateFlow()

    val live: StateFlow<LiveState> =
        applied
            .map { it.listFilter() }
            .distinctUntilChanged()
            .flatMapLatest { filter -> liveRows(filter) }
            .map<List<FlowRowModel>, LiveState> { LiveState.Ready(it) }
            .flowOn(computeDispatcher)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 0), LiveState.Loading)

    /**
     * History pages, already mapped. The window of a preset range is
     * recomputed at every new `PagingSource` (every refresh): always the last
     * hour, 24 hours or 7 days.
     */
    val history: Flow<PagingData<FlowRowModel>> =
        combine(historyVisible, applied) { visible, query -> if (visible) query else null }
            .distinctUntilChanged()
            .flatMapLatest { query ->
                if (query == null) {
                    emptyFlow()
                } else {
                    // Other filters: the list starts from the top (the screen resets its state too).
                    if (pagerQuery != null && pagerQuery != query) historyAnchor = null
                    pagerQuery = query
                    pager(query)
                }
            }
            // The cache runs on computeDispatcher: PagingData.map transforms run there, not on main.
            .cachedIn(historyScope)

    fun onTabSelected(tab: ConnectionsTab) {
        selectedTab.value = tab
        savedState[KEY_TAB] = tab.name
    }

    /**
     * The History list entered (true) or left (false) the screen: tab
     * changed, detail opened on top, app in the background. [firstVisible]
     * is the first loaded row on screen when it leaves, with its index: the
     * next pager starts at its key, with as many placeholders before it as
     * its index, so the list shows it where it was (finding 52, 84). Index 0
     * is the top; null (nothing loaded on screen) keeps the last place.
     */
    fun onHistoryVisible(
        visible: Boolean,
        firstVisible: IndexedValue<FlowRowModel>? = null,
    ) {
        if (!visible && firstVisible != null) {
            val (index, row) = firstVisible
            historyAnchor = if (index <= 0) null else HistoryKey(row.startTs, row.id, index)
            saveAnchor()
        }
        historyVisible.value = visible
    }

    fun onDomainChanged(text: String) {
        domainText = text.take(MAX_DOMAIN_LENGTH)
        select { it.copy(domain = domainText) }
    }

    fun onDomainCleared() {
        domainText = ""
        select { it.copy(domain = "") }
        applyDomain("")
    }

    private fun applyDomain(domain: String) {
        if (appliedDomain.value != domain) resetHistoryAnchor()
        appliedDomain.value = domain
    }

    fun onProtoSelected(proto: ProtoFilter) = select { it.copy(proto = proto) }

    fun onRangeSelected(range: TimeRange) {
        if (range == TimeRange.CUSTOM) return // chosen with onCustomRange
        select { it.copy(range = range, customFromTs = null, customToTs = null) }
    }

    /** Days chosen in the date range picker (UTC midnights, as the picker gives them). */
    fun onCustomRange(
        startUtcMs: Long,
        endUtcMs: Long,
    ) {
        val (from, to) = CustomDays.fromPicker(startUtcMs, endUtcMs, zone())
        select { it.copy(range = TimeRange.CUSTOM, customFromTs = from, customToTs = to) }
    }

    fun onIncludeFailedChanged(include: Boolean) = select { it.copy(includeFailed = include) }

    /** Opens the app or country menu and reads its choices for the current range. */
    fun onOpenChoices(kind: ChoiceKind) {
        choicesJob?.cancel()
        choicesState.value = ChoicesState.Loading(kind)
        val (from, to) = selection.value.window(now())
        choicesJob =
            viewModelScope.launch {
                val choices =
                    withContext(computeDispatcher) {
                        when (kind) {
                            ChoiceKind.APP -> appChoices(from, to).map(::appChoice)
                            ChoiceKind.COUNTRY -> countryChoices(from, to).map(::countryChoice)
                        }.sortedWith(compareBy(Collator.getInstance()) { it.label })
                    }
                choicesState.value = ChoicesState.Ready(kind, choices)
            }
    }

    fun onDismissChoices() {
        choicesJob?.cancel()
        choicesState.value = ChoicesState.Closed
    }

    /** A choice of the open menu; null = all apps or all countries. */
    fun onChoice(
        kind: ChoiceKind,
        choice: FilterChoice?,
    ) {
        when (kind) {
            ChoiceKind.APP -> select { it.copy(uid = choice?.key?.toIntOrNull(), appLabel = choice?.label) }
            ChoiceKind.COUNTRY -> select { it.copy(countryCode = choice?.key) }
        }
        onDismissChoices()
    }

    fun onClearFilters() {
        domainText = ""
        select { FilterSelection() }
        applyDomain("")
    }

    /**
     * Changes the selection and saves it. Another query (the name aside,
     * applied later by [applyDomain]) puts the next History pager back at the
     * top, also when no pager ran since the process was restored.
     */
    private fun select(change: (FilterSelection) -> FilterSelection) {
        val before = selection.value
        selection.update(change)
        val after = selection.value
        after.saveTo(savedState)
        if (before.queryWithoutName() != after.queryWithoutName()) resetHistoryAnchor()
    }

    private fun FilterSelection.queryWithoutName(): FilterSelection = copy(domain = "", appLabel = null)

    private fun resetHistoryAnchor() {
        historyAnchor = null
        saveAnchor()
    }

    private fun saveAnchor() {
        val anchor = historyAnchor
        if (anchor == null) {
            ANCHOR_KEYS.forEach { savedState.remove<Any>(it) }
        } else {
            savedState[KEY_ANCHOR_TS] = anchor.startTs
            savedState[KEY_ANCHOR_ID] = anchor.id
            savedState[KEY_ANCHOR_INDEX] = anchor.index
        }
    }

    private fun appChoice(row: AppOptionRow): FilterChoice =
        FilterChoice(
            key = row.uid.toString(),
            label = appLabel(row.uid, row.label, texts),
            detail = flowsText(row.flows),
        )

    private fun countryChoice(row: CountryOptionRow): FilterChoice =
        FilterChoice(
            key = row.cc,
            label = texts.string(R.string.connections_filter_country_choice, texts.countryName(row.cc), row.cc),
            detail = flowsText(row.flows),
        )

    private fun flowsText(count: Long): String =
        texts.quantity(
            R.plurals.connections_filter_flows,
            count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            texts.number(count),
        )

    private fun filtersUi(
        s: FilterSelection,
        applied: FilterSelection,
    ): FiltersUiState {
        val previous = lastApplied
        if (previous != null && previous != applied) listKey++
        lastApplied = applied
        val picker =
            if (s.range == TimeRange.CUSTOM && s.customFromTs != null && s.customToTs != null) {
                CustomDays.toPicker(s.customFromTs, s.customToTs, zone())
            } else {
                null
            }
        return FiltersUiState(
            app = s.uid?.let { uid -> s.appLabel ?: appLabel(uid, null, texts) },
            country =
                s.countryCode?.let {
                    texts.string(
                        R.string.connections_filter_country_choice,
                        texts.countryName(it),
                        it,
                    )
                },
            proto = s.proto,
            range = s.range,
            rangeLabel = rangeLabel(s),
            customPickerStart = picker?.first,
            customPickerEnd = picker?.second,
            customPickerLatest = CustomDays.latestPickable(now(), zone()),
            includeFailed = s.includeFailed,
            narrowed = s.narrowed,
            listKey = listKey,
        )
    }

    private fun rangeLabel(s: FilterSelection): String =
        when (s.range) {
            TimeRange.HOUR -> {
                texts.string(R.string.connections_range_hour)
            }

            TimeRange.DAY -> {
                texts.string(R.string.connections_range_day)
            }

            TimeRange.WEEK -> {
                texts.string(R.string.connections_range_week)
            }

            TimeRange.CUSTOM -> {
                val from = s.customFromTs ?: 0
                val last = (s.customToTs ?: 1) - 1
                val first = texts.date(from)
                val end = texts.date(last)
                if (first == end) first else texts.string(R.string.connections_range_custom, first, end)
            }
        }

    private fun listTexts(a: FilterSelection): ListTexts {
        val narrowed = a.uid != null || a.countryCode != null || a.proto != ProtoFilter.ALL || a.domain.isNotBlank()
        val range = rangeLabel(a)
        return ListTexts(
            liveHint =
                texts.string(
                    if (narrowed) R.string.connections_live_hint_filtered else R.string.connections_live_hint,
                ),
            liveEmpty =
                texts.string(
                    if (narrowed) R.string.connections_live_empty_filtered else R.string.connections_live_empty,
                ),
            historyHint =
                texts.string(
                    when {
                        narrowed && a.includeFailed -> R.string.connections_history_hint_filtered_failed
                        narrowed -> R.string.connections_history_hint_filtered
                        a.includeFailed -> R.string.connections_history_hint_failed
                        else -> R.string.connections_history_hint
                    },
                    range,
                ),
            historyEmpty =
                texts.string(
                    if (narrowed || a.includeFailed) {
                        R.string.connections_history_empty_filtered
                    } else {
                        R.string.connections_history_empty
                    },
                    range,
                ),
        )
    }

    private fun liveRows(filter: FlowListFilter): Flow<List<FlowRowModel>> {
        val cache = RowModelCache(mapper, capacity = FlowRepository.LIVE_LIMIT * 2)
        return paced(openFlows(filter), LIVE_MIN_INTERVAL_MS, clock) { rows ->
            val t = now()
            cache.checkFormats(texts.formatKey() to iconsVersion())
            val models = rows.map { cache.model(it, t) }
            cache.retain(rows.mapTo(HashSet(rows.size)) { it.id })
            models to nextRowChangeMs(rows, t)
        }.distinctUntilChanged()
    }

    /**
     * One History pager for [query]: one Room observer of the History tables
     * for its whole life, counted in `changes` (-1 until Room watches them)
     * and read by each of its sources ([DelayedInvalidationPagingSource]).
     */
    private fun pager(query: FilterSelection): Flow<PagingData<FlowRowModel>> {
        val cache = RowModelCache(mapper, capacity = HISTORY_CACHE_ROWS)
        val lock = Mutex()
        // Placeholders keep the places of the rows (the index of HistoryKey), not jumps: keys are not positions.
        val config = PagingConfig(pageSize = PAGE_SIZE, enablePlaceholders = true)
        return flow {
            coroutineScope {
                val changes = MutableStateFlow(-1L)
                launch { historyChanges().collect { changes.update { it + 1 } } }
                // The first source starts at the row that was first on screen; Paging computes the next keys.
                val pages =
                    Pager(config, initialKey = historyAnchor) {
                        val (from, to) = query.window(now())
                        DelayedInvalidationPagingSource(
                            delegate =
                                historySource(
                                    HistoryQuery(
                                        fromTs = from,
                                        toTs = to,
                                        includeFailed = query.includeFailed,
                                        filter = query.listFilter(),
                                    ),
                                ),
                            changes = changes,
                            scope = this,
                            delayMs = HISTORY_REFRESH_MS,
                        )
                    }.flow
                emitAll(
                    pages.map { data ->
                        val t = now()
                        val formats = texts.formatKey() to iconsVersion()
                        data.map { row ->
                            lock.withLock {
                                cache.checkFormats(formats)
                                cache.model(row, t)
                            }
                        }
                    },
                )
            }
        }
    }

    companion object {
        const val PAGE_SIZE: Int = 50

        /** Mapped History rows kept for reuse across refreshes (a few loaded pages). */
        private const val HISTORY_CACHE_ROWS = 1_000

        /** The Live list changes at most once per second (docs/plans/M1.md §P9b). */
        const val LIVE_MIN_INTERVAL_MS: Long = 1_000

        /** The History follows the database at most once every 5 s while only looked at (finding 53). */
        const val HISTORY_REFRESH_MS: Long = 5_000

        /** Delay of the name filter after the last key (docs/plans/M1.md §P9b). */
        const val DOMAIN_DEBOUNCE_MS: Long = 300
        private const val MAX_DOMAIN_LENGTH = 253

        private const val KEY_TAB = "connections.tab"
        private const val KEY_ANCHOR_TS = "connections.historyAnchor.startTs"
        private const val KEY_ANCHOR_ID = "connections.historyAnchor.id"
        private const val KEY_ANCHOR_INDEX = "connections.historyAnchor.index"
        private val ANCHOR_KEYS = listOf(KEY_ANCHOR_TS, KEY_ANCHOR_ID, KEY_ANCHOR_INDEX)

        /** The place of P9b, an index: no longer read, removed at the first restore. */
        private const val KEY_ANCHOR_P9B = "connections.historyAnchor"

        /**
         * The largest place restored, far beyond a History scrolled by hand
         * (a week of a busy phone is ~60k rows): a corrupt value cannot make
         * the list allocate a huge number of placeholders.
         */
        internal const val MAX_ANCHOR_INDEX = 1_000_000

        /**
         * The saved place of the History; null (the top) if any value is
         * missing, of another type, or its index is outside 1..[MAX_ANCHOR_INDEX].
         */
        private fun restoreAnchor(savedState: SavedStateHandle): HistoryKey? {
            savedState.remove<Any>(KEY_ANCHOR_P9B)
            val startTs = savedState.get<Any>(KEY_ANCHOR_TS) as? Long ?: return null
            val id = savedState.get<Any>(KEY_ANCHOR_ID) as? Long ?: return null
            val index = savedState.get<Any>(KEY_ANCHOR_INDEX) as? Int ?: return null
            return if (index in 1..MAX_ANCHOR_INDEX) HistoryKey(startTs, id, index) else null
        }

        // Manual wiring (ADR-049).
        fun factory(
            repository: FlowRepository,
            icons: AppIcons<ImageBitmap>,
        ): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    val app = checkNotNull(this[APPLICATION_KEY])
                    icons.watchPackages(app)
                    ConnectionsViewModel(
                        openFlows = { filter -> repository.openFlows(filter) },
                        historySource = { q -> repository.historyPages(q.fromTs, q.toTs, q.includeFailed, q.filter) },
                        historyChanges = repository::historyChanges,
                        appChoices = repository::appsBetween,
                        countryChoices = repository::countriesBetween,
                        icons = icons::get,
                        iconsVersion = icons::version,
                        texts = AndroidConnectionsTexts(app),
                        savedState = createSavedStateHandle(),
                    )
                }
            }
    }
}

/** Monotonic milliseconds (pacing of the Live list; the wall clock can jump). */
internal fun monotonicMs(): Long = System.nanoTime() / NANOS_PER_MS

private const val NANOS_PER_MS = 1_000_000L
