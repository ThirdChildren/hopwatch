// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey

/**
 * The connections destination: the two lists and, on top of them, the
 * detail of the flow tapped (saved UI state, so it survives rotation). The
 * list states live here, so returning from the detail keeps the position.
 */
@Composable
fun ConnectionsRoute(
    viewModel: ConnectionsViewModel,
    detailViewModel: FlowDetailViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var detailId by rememberSaveable { mutableStateOf<Long?>(null) }
    val tab by viewModel.tab.collectAsStateWithLifecycle()
    val liveListState = rememberLazyListState()
    val historyListState = rememberLazyListState()
    val history = viewModel.history.collectAsLazyPagingItems()

    // The history pager runs only while its tab is selected and the app is in
    // the foreground (Room invalidates it at every flush); the detail on top
    // keeps it, so the list is still there when the user comes back.
    LifecycleStartEffect(tab) {
        viewModel.onHistoryVisible(tab == ConnectionsTab.HISTORY)
        onStopOrDispose { viewModel.onHistoryVisible(false) }
    }

    // Set before showing the detail, so it never starts with the previous flow.
    val openFlow: (Long) -> Unit = { id ->
        detailViewModel.show(id)
        detailId = id
    }

    val openId = detailId
    if (openId != null) {
        BackHandler { detailId = null }
        FlowDetailRoute(
            viewModel = detailViewModel,
            flowId = openId,
            onBack = { detailId = null },
            modifier = modifier,
        )
    } else {
        ConnectionsScreen(
            tab = tab,
            onTabSelected = viewModel::onTabSelected,
            onBack = onBack,
            modifier = modifier,
        ) {
            when (tab) {
                ConnectionsTab.LIVE -> {
                    val live by viewModel.live.collectAsStateWithLifecycle()
                    LiveList(state = live, listState = liveListState, onOpen = openFlow)
                }

                ConnectionsTab.HISTORY -> {
                    HistoryList(items = history, listState = historyListState, onOpen = openFlow)
                }
            }
        }
    }
}

@Composable
fun ConnectionsScreen(
    tab: ConnectionsTab,
    onTabSelected: (ConnectionsTab) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding)) {
            TextButton(onClick = onBack, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(text = stringResource(R.string.connections_back))
            }
            Text(
                text = stringResource(R.string.connections_title),
                style = MaterialTheme.typography.headlineMedium,
                modifier =
                    Modifier
                        .padding(horizontal = 16.dp)
                        .semantics { heading() },
            )
            PrimaryTabRow(selectedTabIndex = tab.ordinal, modifier = Modifier.padding(top = 8.dp)) {
                ConnectionsTab.entries.forEach { entry ->
                    Tab(
                        selected = entry == tab,
                        onClick = { onTabSelected(entry) },
                        text = {
                            Text(
                                text =
                                    stringResource(
                                        when (entry) {
                                            ConnectionsTab.LIVE -> R.string.connections_tab_live
                                            ConnectionsTab.HISTORY -> R.string.connections_tab_history
                                        },
                                    ),
                            )
                        },
                    )
                }
            }
            content()
        }
    }
}

@Composable
private fun LiveList(
    state: LiveState,
    listState: LazyListState,
    onOpen: (Long) -> Unit,
) {
    when (state) {
        LiveState.Loading -> {
            Message(R.string.connections_loading)
        }

        is LiveState.Ready -> {
            if (state.rows.isEmpty()) {
                Message(R.string.connections_live_empty)
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    item(key = "hint", contentType = "hint") { Hint(R.string.connections_live_hint) }
                    items(state.rows, key = { it.id }, contentType = { "flow" }) { row ->
                        FlowListItem(row = row, onClick = { onOpen(row.id) })
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryList(
    items: LazyPagingItems<FlowRowModel>,
    listState: LazyListState,
    onOpen: (Long) -> Unit,
) {
    val refresh = items.loadState.refresh
    when {
        items.itemCount == 0 && refresh is LoadState.Loading -> {
            Message(R.string.connections_loading)
        }

        items.itemCount == 0 && refresh is LoadState.Error -> {
            Message(R.string.connections_history_error)
        }

        items.itemCount == 0 -> {
            Message(R.string.connections_history_empty)
        }

        else -> {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                item(key = "hint", contentType = "hint") { Hint(R.string.connections_history_hint) }
                items(count = items.itemCount, key = items.itemKey { it.id }, contentType = { "flow" }) { index ->
                    items[index]?.let { row ->
                        FlowListItem(row = row, onClick = { onOpen(row.id) })
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun Message(
    @StringRes text: Int,
) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.padding(16.dp),
    )
}

@Composable
private fun Hint(
    @StringRes text: Int,
) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

/** One flow; the whole row is one accessibility node (clickable merges its texts). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowListItem(
    row: FlowRowModel,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(icon = row.icon, initial = row.appInitial)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = row.name,
                style = MaterialTheme.typography.titleMedium,
                fontStyle = if (row.nameKind == NameKind.ENCRYPTED) FontStyle.Italic else FontStyle.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (row.nameKind == NameKind.UNCERTAIN || row.otherDnsName || row.failed) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (row.nameKind == NameKind.UNCERTAIN) Badge(R.string.connections_name_uncertain)
                    if (row.otherDnsName) Badge(R.string.connections_other_dns_name)
                    if (row.failed) Badge(R.string.connections_failed)
                }
            }
            Text(text = row.app, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = row.details,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = row.traffic,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { contentDescription = row.trafficDescription },
                )
                Text(text = row.time, style = MaterialTheme.typography.bodySmall)
                if (row.screenOff) {
                    Icon(
                        painter = painterResource(R.drawable.ic_screen_off),
                        contentDescription = stringResource(R.string.connections_screen_off),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Badge(
    @StringRes text: Int,
) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
        Text(
            text = stringResource(text),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/** The app icon, or its initial on a circle when it has none (decorative: the label is next to it). */
@Composable
internal fun AppIcon(
    icon: ImageBitmap?,
    initial: String,
    modifier: Modifier = Modifier,
) {
    if (icon != null) {
        Image(bitmap = icon, contentDescription = null, modifier = modifier.size(40.dp))
    } else {
        Box(
            modifier =
                modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clearAndSetSemantics {},
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initial,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Preview
@Composable
private fun FlowRowPreview() {
    MaterialTheme {
        Column {
            FlowListItem(
                row =
                    FlowRowModel(
                        id = 1,
                        app = "Vanadium",
                        appInitial = "V",
                        icon = null,
                        name = "example.org",
                        nameKind = NameKind.UNCERTAIN,
                        otherDnsName = true,
                        destination = "TCP 443",
                        country = "US",
                        asOrg = "Example Org",
                        details = "TCP 443 · US · Example Org",
                        traffic = "↑ 1.2 kB  ↓ 30 kB",
                        trafficDescription = "",
                        time = "14:03:12 · 2 min",
                        screenOff = true,
                        failed = false,
                    ),
                onClick = {},
            )
        }
    }
}
