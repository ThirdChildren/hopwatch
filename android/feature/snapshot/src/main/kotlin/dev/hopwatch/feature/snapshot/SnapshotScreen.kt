// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.snapshot

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.hopwatch.core.data.snapshot.SnapshotStatus

/**
 * Collects the state while visible, forwards the actions to
 * [SnapshotViewModel] and runs its effects: the system file pickers (SAF),
 * the only way a snapshot leaves or enters the app.
 */
@Composable
fun SnapshotRoute(
    viewModel: SnapshotViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(MIME_JSON)) { uri ->
            viewModel.onExportTargetPicked(uri?.toString())
        }
    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            viewModel.onImportFilePicked(uri?.toString())
        }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.effects.collect { effect ->
                when (effect) {
                    is SnapshotEffect.PickExportTarget -> exportLauncher.launch(effect.fileName)
                    SnapshotEffect.PickImportFile -> importLauncher.launch(arrayOf(MIME_JSON, MIME_ANY))
                }
            }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onResumed() }
    SnapshotScreen(
        state = state,
        actions =
            SnapshotActions(
                onBack = onBack,
                onStartRecording = viewModel::onStartRecordingClicked,
                onWizardNameChanged = viewModel::onWizardNameChanged,
                onWizardDurationSelected = viewModel::onWizardDurationSelected,
                onWizardConfirmed = viewModel::onWizardConfirmed,
                onWizardDismissed = viewModel::onWizardDismissed,
                onCreateNow = viewModel::onCreateNowClicked,
                onCancelRecording = viewModel::onCancelRecordingClicked,
                onCancelRecordingConfirmed = viewModel::onCancelRecordingConfirmed,
                onCancelRecordingDismissed = viewModel::onCancelRecordingDismissed,
                onExport = viewModel::onExportClicked,
                onExportConfirmed = viewModel::onExportConfirmed,
                onExportDismissed = viewModel::onExportDismissed,
                onImport = viewModel::onImportClicked,
                onDelete = viewModel::onDeleteClicked,
                onDeleteConfirmed = viewModel::onDeleteConfirmed,
                onDeleteDismissed = viewModel::onDeleteDismissed,
                onMessageShown = viewModel::onMessageShown,
            ),
        modifier = modifier,
    )
}

private const val MIME_JSON = "application/json"

// Some file managers report .json files as generic binary.
private const val MIME_ANY = "application/octet-stream"

data class SnapshotActions(
    val onBack: () -> Unit = {},
    val onStartRecording: () -> Unit = {},
    val onWizardNameChanged: (String) -> Unit = {},
    val onWizardDurationSelected: (DurationOption) -> Unit = {},
    val onWizardConfirmed: () -> Unit = {},
    val onWizardDismissed: () -> Unit = {},
    val onCreateNow: (Long) -> Unit = {},
    val onCancelRecording: () -> Unit = {},
    val onCancelRecordingConfirmed: (Long) -> Unit = {},
    val onCancelRecordingDismissed: () -> Unit = {},
    val onExport: (Long) -> Unit = {},
    val onExportConfirmed: () -> Unit = {},
    val onExportDismissed: () -> Unit = {},
    val onImport: () -> Unit = {},
    val onDelete: (Long) -> Unit = {},
    val onDeleteConfirmed: () -> Unit = {},
    val onDeleteDismissed: () -> Unit = {},
    val onMessageShown: () -> Unit = {},
)

@Composable
fun SnapshotScreen(
    state: SnapshotUiState,
    actions: SnapshotActions,
    modifier: Modifier = Modifier,
) {
    val snackbar = remember { SnackbarHostState() }
    val message = state.message?.let { stringResource(it.text()) }
    LaunchedEffect(message) {
        if (message != null) {
            snackbar.showSnackbar(message)
            actions.onMessageShown()
        }
    }
    Scaffold(modifier = modifier.fillMaxSize(), snackbarHost = { SnackbarHost(snackbar) }) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TextButton(onClick = actions.onBack) { Text(text = stringResource(R.string.snapshot_back)) }
            Text(
                text = stringResource(R.string.snapshot_title),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() },
            )
            if (state.busy != null) {
                val busy = stringResource(R.string.snapshot_busy)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().semantics { contentDescription = busy })
            }
            Text(text = stringResource(R.string.snapshot_intro), style = MaterialTheme.typography.bodyMedium)
            if (state.loading) return@Column
            val recording = state.recording
            when {
                recording != null -> {
                    RecordingCard(recording, state.busy == null, actions)
                }

                state.wizard != null -> {
                    WizardCard(state.wizard, state.busy == null, actions)
                }

                else -> {
                    Button(onClick = actions.onStartRecording, enabled = state.busy == null) {
                        Text(text = stringResource(R.string.snapshot_start))
                    }
                }
            }
            SnapshotList(state.snapshots, state.busy == null, actions)
            OutlinedButton(onClick = actions.onImport, enabled = state.busy == null) {
                Text(text = stringResource(R.string.snapshot_import))
            }
        }
    }
    state.exportConfirm?.let { ExportDialog(actions) }
    state.deleteConfirm?.let { DeleteDialog(it, actions) }
    if (state.cancelRecordingConfirm && state.recording != null) CancelRecordingDialog(state.recording.id, actions)
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            content()
        }
    }
}

@Composable
private fun Body(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Warning(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun RecordingCard(
    recording: RecordingUi,
    enabled: Boolean,
    actions: SnapshotActions,
) {
    SectionCard(title = stringResource(R.string.snapshot_recording_title)) {
        Body(
            stringResource(
                R.string.snapshot_recording_name,
                recording.name.ifEmpty {
                    stringResource(R.string.snapshot_unnamed)
                },
            ),
        )
        Body(stringResource(R.string.snapshot_recording_started, recording.started))
        Body(stringResource(R.string.snapshot_recording_planned_end, recording.plannedEnd))
        Body(
            pluralStringResource(
                R.plurals.snapshot_recording_days,
                recording.daysElapsed.toInt(),
                recording.daysElapsed.toInt(),
            ),
        )
        Body(
            if (recording.coveragePercent == null) {
                stringResource(R.string.snapshot_recording_coverage_unknown)
            } else {
                pluralStringResource(
                    R.plurals.snapshot_recording_coverage,
                    recording.sessions,
                    recording.coveragePercent,
                    recording.sessions,
                )
            },
        )
        if (recording.databaseSize != null && recording.freeSpace != null) {
            Body(stringResource(R.string.snapshot_recording_db, recording.databaseSize, recording.freeSpace))
        }
        if (recording.lowSpace) Warning(stringResource(R.string.snapshot_recording_low_space))
        if (recording.periodOver) Warning(stringResource(R.string.snapshot_recording_over))
        Body(stringResource(R.string.snapshot_recording_retention))
        recording.creatableAt?.let { Body(stringResource(R.string.snapshot_create_available, it)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { actions.onCreateNow(recording.id) }, enabled = enabled && recording.canCreate) {
                Text(text = stringResource(R.string.snapshot_create_now))
            }
            OutlinedButton(onClick = actions.onCancelRecording, enabled = enabled) {
                Text(text = stringResource(R.string.snapshot_cancel_recording))
            }
        }
    }
}

@Composable
private fun WizardCard(
    wizard: WizardUi,
    enabled: Boolean,
    actions: SnapshotActions,
) {
    SectionCard(title = stringResource(R.string.snapshot_wizard_title)) {
        Body(stringResource(R.string.snapshot_wizard_checklist))
        for (warning in wizard.warnings) Warning(stringResource(warning.text()))
        OutlinedTextField(
            value = wizard.name,
            onValueChange = actions.onWizardNameChanged,
            label = { Text(text = stringResource(R.string.snapshot_wizard_name)) },
            placeholder = { Text(text = stringResource(R.string.snapshot_wizard_name_hint)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = stringResource(R.string.snapshot_wizard_duration),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() },
        )
        Column(modifier = Modifier.selectableGroup()) {
            for (option in wizard.options) {
                val selected = option == wizard.duration
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = selected,
                                onClick = { actions.onWizardDurationSelected(option) },
                                role = Role.RadioButton,
                            ).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = null)
                    Text(
                        text = durationText(option),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(start = 12.dp),
                    )
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = actions.onWizardConfirmed, enabled = enabled) {
                Text(text = stringResource(R.string.snapshot_wizard_confirm))
            }
            TextButton(onClick = actions.onWizardDismissed) {
                Text(text = stringResource(R.string.snapshot_wizard_cancel))
            }
        }
    }
}

@Composable
private fun durationText(option: DurationOption): String =
    if (option.minutes > 0 && option.days == 0) {
        pluralStringResource(R.plurals.snapshot_duration_minutes, option.minutes, option.minutes)
    } else {
        val days = pluralStringResource(R.plurals.snapshot_duration_days, option.days, option.days)
        if (option.days == RECOMMENDED_DAYS) stringResource(R.string.snapshot_duration_recommended, days) else days
    }

private const val RECOMMENDED_DAYS = 7

@Composable
private fun SnapshotList(
    rows: List<SnapshotRowUi>,
    enabled: Boolean,
    actions: SnapshotActions,
) {
    SectionCard(title = stringResource(R.string.snapshot_list_title)) {
        if (rows.isEmpty()) Body(stringResource(R.string.snapshot_list_empty))
        for (row in rows) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                Text(
                    text = row.name.ifEmpty { stringResource(R.string.snapshot_unnamed) },
                    style = MaterialTheme.typography.titleSmall,
                )
                Body(stringResource(row.status.text()))
                Body(stringResource(R.string.snapshot_row_period, row.period))
                row.created?.let { Body(stringResource(R.string.snapshot_row_created, it, row.size)) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { actions.onExport(row.id) }, enabled = enabled) {
                        Text(text = stringResource(R.string.snapshot_export))
                    }
                    TextButton(onClick = { actions.onDelete(row.id) }, enabled = enabled) {
                        Text(text = stringResource(R.string.snapshot_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportDialog(actions: SnapshotActions) {
    AlertDialog(
        onDismissRequest = actions.onExportDismissed,
        title = { Text(text = stringResource(R.string.snapshot_export_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Body(stringResource(R.string.snapshot_export_contains))
                Body(stringResource(R.string.snapshot_export_excludes))
                Body(stringResource(R.string.snapshot_export_warning))
            }
        },
        confirmButton = {
            TextButton(onClick = actions.onExportConfirmed) {
                Text(text = stringResource(R.string.snapshot_export_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = actions.onExportDismissed) {
                Text(text = stringResource(R.string.snapshot_export_cancel))
            }
        },
    )
}

@Composable
private fun DeleteDialog(
    row: SnapshotRowUi,
    actions: SnapshotActions,
) {
    AlertDialog(
        onDismissRequest = actions.onDeleteDismissed,
        title = { Text(text = stringResource(R.string.snapshot_delete_title)) },
        text = { Body(stringResource(R.string.snapshot_delete_text, row.name)) },
        confirmButton = {
            TextButton(onClick = actions.onDeleteConfirmed) {
                Text(text = stringResource(R.string.snapshot_delete_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = actions.onDeleteDismissed) {
                Text(text = stringResource(R.string.snapshot_delete_cancel))
            }
        },
    )
}

@Composable
private fun CancelRecordingDialog(
    id: Long,
    actions: SnapshotActions,
) {
    AlertDialog(
        onDismissRequest = actions.onCancelRecordingDismissed,
        title = { Text(text = stringResource(R.string.snapshot_cancel_recording_title)) },
        text = { Body(stringResource(R.string.snapshot_cancel_recording_text)) },
        confirmButton = {
            TextButton(onClick = { actions.onCancelRecordingConfirmed(id) }) {
                Text(text = stringResource(R.string.snapshot_cancel_recording_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = actions.onCancelRecordingDismissed) {
                Text(text = stringResource(R.string.snapshot_wizard_cancel))
            }
        },
    )
}

private fun SnapshotStatus.text(): Int =
    when (this) {
        SnapshotStatus.COMPLETE -> R.string.snapshot_status_complete
        SnapshotStatus.IMPORTED -> R.string.snapshot_status_imported
        else -> R.string.snapshot_status_other
    }

private fun RecordingWarning.text(): Int =
    when (this) {
        RecordingWarning.DEBUG_BUILD -> R.string.snapshot_warning_debug
        RecordingWarning.USAGE_ACCESS_OFF -> R.string.snapshot_warning_usage
        RecordingWarning.RETENTION_SHORT -> R.string.snapshot_warning_retention
        RecordingWarning.LOW_SPACE -> R.string.snapshot_warning_space
        RecordingWarning.VPN_OFF -> R.string.snapshot_warning_vpn
    }

private fun SnapshotMessage.text(): Int =
    when (this) {
        SnapshotMessage.RECORDING_STARTED -> R.string.snapshot_msg_started
        SnapshotMessage.ALREADY_RECORDING -> R.string.snapshot_msg_already_recording
        SnapshotMessage.CREATED -> R.string.snapshot_msg_created
        SnapshotMessage.TOO_EARLY -> R.string.snapshot_msg_too_early
        SnapshotMessage.CREATE_FAILED -> R.string.snapshot_msg_create_failed
        SnapshotMessage.CREATE_TOO_LARGE -> R.string.snapshot_msg_create_too_large
        SnapshotMessage.EXPORTED -> R.string.snapshot_msg_exported
        SnapshotMessage.EXPORT_FAILED -> R.string.snapshot_msg_export_failed
        SnapshotMessage.IMPORTED -> R.string.snapshot_msg_imported
        SnapshotMessage.IMPORT_TOO_LARGE -> R.string.snapshot_msg_import_too_large
        SnapshotMessage.IMPORT_NOT_JSON -> R.string.snapshot_msg_import_not_json
        SnapshotMessage.IMPORT_NOT_SNAPSHOT -> R.string.snapshot_msg_import_not_snapshot
        SnapshotMessage.IMPORT_NEWER_VERSION -> R.string.snapshot_msg_import_newer
        SnapshotMessage.IMPORT_INVALID -> R.string.snapshot_msg_import_invalid
        SnapshotMessage.IMPORT_FAILED -> R.string.snapshot_msg_import_failed
        SnapshotMessage.DELETED -> R.string.snapshot_msg_deleted
        SnapshotMessage.ACTION_FAILED -> R.string.snapshot_msg_action_failed
    }

@Preview(showBackground = true)
@Composable
private fun SnapshotScreenPreview() {
    MaterialTheme {
        SnapshotScreen(
            state =
                SnapshotUiState(
                    loading = false,
                    recording =
                        RecordingUi(
                            id = 1,
                            name = "Pixel pulito",
                            started = "1 dic 2026, 10:00",
                            plannedEnd = "8 dic 2026, 10:00",
                            daysElapsed = 3,
                            coveragePercent = 99,
                            sessions = 2,
                            databaseSize = "12 MB",
                            freeSpace = "40 GB",
                            lowSpace = false,
                            canCreate = true,
                            creatableAt = null,
                            periodOver = false,
                        ),
                    snapshots =
                        listOf(
                            SnapshotRowUi(
                                id = 2,
                                name = "Riferimento",
                                status = SnapshotStatus.IMPORTED,
                                period = "1 nov – 8 nov",
                                created = "8 nov 2026",
                                size = "1.2 MB",
                            ),
                        ),
                ),
            actions = SnapshotActions(),
        )
    }
}
