// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneOffset

/** What the filter bar can ask the ViewModel. */
class FilterActions(
    val onDomainChanged: (String) -> Unit,
    val onDomainCleared: () -> Unit,
    val onOpenChoices: (ChoiceKind) -> Unit,
    val onDismissChoices: () -> Unit,
    val onChoice: (ChoiceKind, FilterChoice?) -> Unit,
    val onProtoSelected: (ProtoFilter) -> Unit,
    val onRangeSelected: (TimeRange) -> Unit,
    val onCustomRange: (startUtcMs: Long, endUtcMs: Long) -> Unit,
    val onIncludeFailedChanged: (Boolean) -> Unit,
    val onClearFilters: () -> Unit,
)

/**
 * Filters of the connection lists (docs/plans/M1.md §P9b): a name field and
 * chips for app, country and protocol (both tabs), range and failed attempts
 * (History only). Stateless: the values come from [FiltersUiState] and [domain]
 * (the text as typed, from a snapshot state of the ViewModel), the menus
 * of app and country from [ChoicesState]; only whether a static menu is open
 * is local UI state.
 */
@Composable
internal fun FilterBar(
    state: FiltersUiState,
    domain: String,
    tab: ConnectionsTab,
    choices: ChoicesState,
    actions: FilterActions,
) {
    Column(modifier = Modifier.padding(top = 8.dp)) {
        OutlinedTextField(
            value = domain,
            onValueChange = actions.onDomainChanged,
            label = { Text(stringResource(R.string.connections_filter_name)) },
            placeholder = { Text(stringResource(R.string.connections_filter_name_hint)) },
            singleLine = true,
            keyboardOptions =
                KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Search,
                ),
            trailingIcon = {
                if (domain.isNotEmpty()) {
                    IconButton(onClick = actions.onDomainCleared) {
                        Icon(
                            painter = painterResource(R.drawable.ic_clear),
                            contentDescription = stringResource(R.string.connections_filter_name_clear),
                        )
                    }
                }
            },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
        )
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // First, so it is visible without scrolling the chips.
            if (state.narrowed) {
                TextButton(onClick = actions.onClearFilters) {
                    Text(stringResource(R.string.connections_filter_clear))
                }
            }
            ChoiceChip(
                kind = ChoiceKind.APP,
                selected = state.app,
                label = R.string.connections_filter_app,
                all = R.string.connections_filter_app_all,
                choices = choices,
                actions = actions,
            )
            ChoiceChip(
                kind = ChoiceKind.COUNTRY,
                selected = state.country,
                label = R.string.connections_filter_country,
                all = R.string.connections_filter_country_all,
                choices = choices,
                actions = actions,
            )
            ProtoChip(selected = state.proto, onSelected = actions.onProtoSelected)
            if (tab == ConnectionsTab.HISTORY) {
                RangeChip(state = state, actions = actions)
                FilterChip(
                    selected = state.includeFailed,
                    onClick = { actions.onIncludeFailedChanged(!state.includeFailed) },
                    label = { Text(stringResource(R.string.connections_filter_failed)) },
                )
            }
        }
    }
}

/** App or country: the menu is read from the database when it opens. */
@Composable
private fun ChoiceChip(
    kind: ChoiceKind,
    selected: String?,
    label: Int,
    all: Int,
    choices: ChoicesState,
    actions: FilterActions,
) {
    val selectedText = selected?.let { stringResource(R.string.connections_filter_selected, it) }
    Box {
        FilterChip(
            selected = selected != null,
            onClick = { actions.onOpenChoices(kind) },
            label = { Text(selected ?: stringResource(label)) },
            modifier = Modifier.semantics { selectedText?.let { stateDescription = it } },
        )
        val open =
            when (choices) {
                is ChoicesState.Loading -> choices.kind == kind
                is ChoicesState.Ready -> choices.kind == kind
                ChoicesState.Closed -> false
            }
        DropdownMenu(expanded = open, onDismissRequest = actions.onDismissChoices) {
            DropdownMenuItem(
                text = { Text(stringResource(all)) },
                onClick = { actions.onChoice(kind, null) },
            )
            when (choices) {
                is ChoicesState.Loading -> {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.connections_loading)) },
                        onClick = {},
                        enabled = false,
                    )
                }

                is ChoicesState.Ready -> {
                    if (choices.choices.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.connections_filter_no_choices)) },
                            onClick = {},
                            enabled = false,
                        )
                    }
                    choices.choices.forEach { choice ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(choice.label)
                                    Text(choice.detail)
                                }
                            },
                            onClick = { actions.onChoice(kind, choice) },
                        )
                    }
                }

                ChoicesState.Closed -> {}
            }
        }
    }
}

@Composable
private fun ProtoChip(
    selected: ProtoFilter,
    onSelected: (ProtoFilter) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = selected != ProtoFilter.ALL,
            onClick = { open = true },
            label = {
                Text(
                    if (selected == ProtoFilter.ALL) {
                        stringResource(R.string.connections_filter_proto)
                    } else {
                        protoLabel(selected)
                    },
                )
            },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ProtoFilter.entries.forEach { proto ->
                DropdownMenuItem(
                    text = { Text(protoLabel(proto)) },
                    onClick = {
                        open = false
                        onSelected(proto)
                    },
                )
            }
        }
    }
}

@Composable
private fun protoLabel(proto: ProtoFilter): String =
    stringResource(
        when (proto) {
            ProtoFilter.ALL -> R.string.connections_filter_proto_all
            ProtoFilter.TCP -> R.string.connections_proto_tcp
            ProtoFilter.UDP -> R.string.connections_proto_udp
        },
    )

/** Days up to [latestUtcMs] (UTC midnight of today): nothing was captured later. */
@OptIn(ExperimentalMaterial3Api::class)
private class NotAfter(
    private val latestUtcMs: Long,
) : SelectableDates {
    override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis <= latestUtcMs

    override fun isSelectableYear(year: Int): Boolean =
        latestUtcMs == Long.MAX_VALUE ||
            year <= Instant.ofEpochMilli(latestUtcMs).atZone(ZoneOffset.UTC).year
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangeChip(
    state: FiltersUiState,
    actions: FilterActions,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    var picking by rememberSaveable { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = state.range != TimeRange.DAY,
            onClick = { open = true },
            label = { Text(state.rangeLabel) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                TimeRange.HOUR to R.string.connections_range_hour,
                TimeRange.DAY to R.string.connections_range_day,
                TimeRange.WEEK to R.string.connections_range_week,
            ).forEach { (range, text) ->
                DropdownMenuItem(
                    text = { Text(stringResource(text)) },
                    onClick = {
                        open = false
                        actions.onRangeSelected(range)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.connections_range_pick)) },
                onClick = {
                    open = false
                    picking = true
                },
            )
        }
    }
    if (picking) {
        val pickerState =
            rememberDateRangePickerState(
                initialSelectedStartDateMillis = state.customPickerStart,
                initialSelectedEndDateMillis = state.customPickerEnd,
                selectableDates = NotAfter(state.customPickerLatest),
            )
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        picking = false
                        val start = pickerState.selectedStartDateMillis
                        if (start != null) actions.onCustomRange(start, pickerState.selectedEndDateMillis ?: start)
                    },
                    enabled = pickerState.selectedStartDateMillis != null,
                ) { Text(stringResource(R.string.connections_range_dialog_ok)) }
            },
            dismissButton = {
                TextButton(onClick = { picking = false }) {
                    Text(stringResource(R.string.connections_range_dialog_cancel))
                }
            },
        ) {
            DateRangePicker(
                state = pickerState,
                title = {
                    Text(
                        text = stringResource(R.string.connections_range_dialog_title),
                        modifier = Modifier.padding(start = 24.dp, end = 12.dp, top = 16.dp),
                    )
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}
