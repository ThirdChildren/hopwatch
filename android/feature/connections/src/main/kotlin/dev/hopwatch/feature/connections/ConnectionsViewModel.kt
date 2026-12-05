// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.cachedIn
import androidx.paging.map
import dev.hopwatch.core.data.db.dao.FlowListRow
import dev.hopwatch.core.data.repo.AppIcons
import dev.hopwatch.core.data.repo.FlowRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn

enum class ConnectionsTab { LIVE, HISTORY }

/** The Live tab: open flows from Room, newest first. */
sealed interface LiveState {
    data object Loading : LiveState

    data class Ready(
        val rows: List<FlowRowModel>,
    ) : LiveState
}

/** What the History tab asks the database (P9b adds the filters). */
data class HistoryQuery(
    val fromTs: Long,
    val toTs: Long,
    val includeFailed: Boolean = false,
)

/**
 * Connection lists (docs/plans/M1.md §P9a). Two tabs:
 * - **Live**: the open flows (`endTs IS NULL`) as a Room `Flow`, emitted
 *   again after every flush of the ingestor and re-formatted once per [ticks]
 *   (the duration of an open flow grows). Collected only while the tab is on
 *   screen (`WhileSubscribed(0)`).
 * - **History**: Paging 3 on the Room `PagingSource`, flows started in the
 *   last 24 h, failed attempts hidden. Room invalidates the source at every
 *   flush; the pager runs only while [onHistoryVisible] says the tab is on
 *   screen, so a hidden list (other tab, app in background) does not reload.
 *
 * Mapping, formatting and comparison run on [computeDispatcher] (ADR-062):
 * the main thread gets a value only when something visible changed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionsViewModel(
    openFlows: () -> Flow<List<FlowListRow>>,
    private val historySource: (HistoryQuery) -> PagingSource<Int, FlowListRow>,
    icons: suspend (packageName: String) -> ImageBitmap?,
    texts: ConnectionsTexts,
    private val now: () -> Long = System::currentTimeMillis,
    ticks: Flow<Unit> = everySecond(),
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val mapper = FlowRowMapper(texts, icons)
    private val selectedTab = MutableStateFlow(ConnectionsTab.LIVE)
    private val historyVisible = MutableStateFlow(false)

    val tab: StateFlow<ConnectionsTab> = selectedTab.asStateFlow()

    val live: StateFlow<LiveState> =
        combine(openFlows(), ticks) { rows, _ -> rows }
            .mapLatest { rows ->
                val t = now()
                rows.map { mapper.map(it, t) }
            }.distinctUntilChanged()
            .map<List<FlowRowModel>, LiveState> { LiveState.Ready(it) }
            .flowOn(computeDispatcher)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 0), LiveState.Loading)

    /**
     * History pages, already mapped. The window is recomputed at every new
     * `PagingSource` (every invalidation): always the last 24 h.
     */
    val history: Flow<PagingData<FlowRowModel>> =
        historyVisible
            .flatMapLatest { visible -> if (visible) pager() else emptyFlow() }
            // The cache runs on computeDispatcher: PagingData.map transforms run there, not on main.
            .cachedIn(CoroutineScope(viewModelScope.coroutineContext + computeDispatcher))

    fun onTabSelected(tab: ConnectionsTab) {
        selectedTab.value = tab
    }

    /** The History tab entered (true) or left (false) the screen, or the app went to the background. */
    fun onHistoryVisible(visible: Boolean) {
        historyVisible.value = visible
    }

    private fun pager(): Flow<PagingData<FlowRowModel>> =
        Pager(PagingConfig(pageSize = PAGE_SIZE, enablePlaceholders = false)) {
            val t = now()
            historySource(HistoryQuery(fromTs = t - HISTORY_RANGE_MS, toTs = Long.MAX_VALUE))
        }.flow.map { data ->
            val t = now()
            data.map { mapper.map(it, t) }
        }

    companion object {
        const val PAGE_SIZE: Int = 50

        /** Default range of the History tab (docs/plans/M1.md §4.6: list queries always have one). */
        const val HISTORY_RANGE_MS: Long = 24L * 60 * 60 * 1000
        const val TICK_MS: Long = 1_000

        fun everySecond(): Flow<Unit> =
            flow {
                while (true) {
                    emit(Unit)
                    delay(TICK_MS)
                }
            }

        // Manual wiring (ADR-049).
        fun factory(
            repository: FlowRepository,
            icons: AppIcons<ImageBitmap>,
        ): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    val app = checkNotNull(this[APPLICATION_KEY])
                    ConnectionsViewModel(
                        openFlows = { repository.openFlows() },
                        historySource = { q -> repository.flowList(q.fromTs, q.toTs, q.includeFailed) },
                        icons = icons::get,
                        texts = AndroidConnectionsTexts(app),
                    )
                }
            }
    }
}
