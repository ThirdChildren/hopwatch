// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.snapshot

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hopwatch.core.data.snapshot.CreateResult
import dev.hopwatch.core.data.snapshot.ImportResult
import dev.hopwatch.core.data.snapshot.SnapshotStatus
import dev.hopwatch.core.data.snapshot.SnapshotSummary
import dev.hopwatch.core.model.snapshot.SnapshotCodec
import dev.hopwatch.core.model.snapshot.SnapshotError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** A choice of length for a recording. [minutes] only in debug builds, to try the flow quickly. */
data class DurationOption(
    val days: Int = 0,
    val minutes: Int = 0,
) {
    val durationMs: Long get() = days * DAY_MS + minutes * MINUTE_MS

    companion object {
        const val DAY_MS: Long = 24L * 60 * 60 * 1000
        const val MINUTE_MS: Long = 60L * 1000
    }
}

/** Something the user should fix before a reference recording (card 11, "Prima di iniziare"). */
enum class RecordingWarning {
    /** Debug builds expose the data to adb: never record the reference with them. */
    DEBUG_BUILD,

    /** "Usage access" not enabled: the reference cannot tell foreground from background. */
    USAGE_ACCESS_OFF,

    /** Retention under 30 days. */
    RETENTION_SHORT,

    /** Less than 2 GB free. */
    LOW_SPACE,

    /** The VPN is off: nothing is recorded until it starts. */
    VPN_OFF,
}

/** Device facts the screen shows or checks; read off the main thread. */
class SnapshotEnvironment(
    val debugBuild: Boolean,
    val durationOptions: List<DurationOption>,
    val defaultDuration: DurationOption,
    val freeBytes: () -> Long,
    val databaseBytes: () -> Long,
    val usageAccessEnabled: () -> Boolean,
    val retentionDays: () -> Int,
    val vpnActive: () -> Boolean,
)

data class RecordingUi(
    val id: Long,
    val name: String,
    val started: String,
    val plannedEnd: String,
    /** Whole days elapsed since the start. */
    val daysElapsed: Long,
    /** VPN coverage of the time elapsed, 0..100; null while unknown. */
    val coveragePercent: Int?,
    val sessions: Int,
    val databaseSize: String?,
    val freeSpace: String?,
    /** Under 1 GB free (card 11). */
    val lowSpace: Boolean,
    val canCreate: Boolean,
    /** When "Create now" becomes available (null once available). */
    val creatableAt: String?,
    /** The planned end has passed: time to create the snapshot. */
    val periodOver: Boolean,
)

data class SnapshotRowUi(
    val id: Long,
    val name: String,
    val status: SnapshotStatus,
    val period: String,
    val created: String?,
    val size: String,
)

data class WizardUi(
    val name: String = "",
    val duration: DurationOption,
    val options: List<DurationOption>,
    val warnings: List<RecordingWarning> = emptyList(),
)

enum class Busy { STARTING, CREATING, EXPORTING, IMPORTING, DELETING }

/** One-line outcome shown in a snackbar. */
enum class SnapshotMessage {
    RECORDING_STARTED,
    ALREADY_RECORDING,
    CREATED,
    TOO_EARLY,
    CREATE_FAILED,
    CREATE_TOO_LARGE,
    EXPORTED,
    EXPORT_FAILED,
    IMPORTED,
    IMPORT_TOO_LARGE,
    IMPORT_NOT_JSON,
    IMPORT_NOT_SNAPSHOT,
    IMPORT_NEWER_VERSION,
    IMPORT_INVALID,
    IMPORT_FAILED,
    DELETED,

    /** Starting, stopping or deleting failed (storage error). */
    ACTION_FAILED,
}

data class SnapshotUiState(
    val loading: Boolean = true,
    val recording: RecordingUi? = null,
    val snapshots: List<SnapshotRowUi> = emptyList(),
    val wizard: WizardUi? = null,
    /** Export waiting for the user to read what the file contains. */
    val exportConfirm: SnapshotRowUi? = null,
    val deleteConfirm: SnapshotRowUi? = null,
    /** Stop the recording without creating the snapshot. */
    val cancelRecordingConfirm: Boolean = false,
    val busy: Busy? = null,
    val message: SnapshotMessage? = null,
    val debugBuild: Boolean = false,
)

sealed interface SnapshotEffect {
    /** Open the system "create document" picker (SAF) with a proposed file name. */
    data class PickExportTarget(
        val fileName: String,
    ) : SnapshotEffect

    /** Open the system "open document" picker (SAF). */
    data object PickImportFile : SnapshotEffect
}

/**
 * Reference recording, snapshots, export and import (card 11, ADR-046;
 * docs/plans/M1.md §P10a). No timer: the progress of a recording is read
 * when the screen resumes and after every action. Every I/O runs on [io].
 */
class SnapshotViewModel(
    private val store: SnapshotStore,
    private val documents: DocumentIo,
    private val environment: SnapshotEnvironment,
    private val formatBytes: (Long) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val locale: () -> Locale = Locale::getDefault,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private data class Local(
        val progress: Map<Long, Progress> = emptyMap(),
        val wizard: WizardUi? = null,
        val exportConfirm: Long? = null,
        val deleteConfirm: Long? = null,
        val cancelRecordingConfirm: Boolean = false,
        val busy: Busy? = null,
        val message: SnapshotMessage? = null,
        val databaseSize: String? = null,
        val freeSpace: String? = null,
        val lowSpace: Boolean = false,
    )

    private data class Progress(
        val coveragePercent: Int?,
        val sessions: Int,
    )

    private val local = MutableStateFlow(Local())
    private val effectChannel = Channel<SnapshotEffect>(Channel.BUFFERED)
    val effects: Flow<SnapshotEffect> = effectChannel.receiveAsFlow()

    /** Export target waiting for the picker's answer. */
    private var pendingExport: Long? = null

    @Volatile
    private var lastSummaries: List<SnapshotSummary> = emptyList()

    val uiState: StateFlow<SnapshotUiState> =
        combine(store.summaries, local) { summaries, l ->
            lastSummaries = summaries
            toUiState(summaries, l)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = STOP_TIMEOUT_MS),
            initialValue = SnapshotUiState(debugBuild = environment.debugBuild),
        )

    /** The screen is visible again: progress, database size and free space are read again. */
    fun onResumed() {
        viewModelScope.launch { refresh() }
    }

    fun onStartRecordingClicked() {
        viewModelScope.launch {
            val warnings = withContext(io) { warnings() }
            local.update {
                it.copy(
                    wizard =
                        WizardUi(
                            duration = environment.defaultDuration,
                            options = environment.durationOptions,
                            warnings = warnings,
                        ),
                )
            }
        }
    }

    fun onWizardNameChanged(name: String) {
        local.update { l -> l.copy(wizard = l.wizard?.copy(name = name.take(SnapshotCodec.MAX_NAME_LENGTH))) }
    }

    fun onWizardDurationSelected(option: DurationOption) {
        local.update { l -> l.copy(wizard = l.wizard?.copy(duration = option)) }
    }

    fun onWizardDismissed() {
        local.update { it.copy(wizard = null) }
    }

    fun onWizardConfirmed() {
        val wizard = local.value.wizard ?: return
        if (local.value.busy != null) return
        val name = wizard.name.trim().ifEmpty { defaultName() }
        runBusy(Busy.STARTING) {
            val id = withContext(io) { store.startRecording(name, wizard.duration.durationMs) }
            local.update {
                it.copy(
                    wizard = null,
                    message = if (id == null) SnapshotMessage.ALREADY_RECORDING else SnapshotMessage.RECORDING_STARTED,
                )
            }
            refresh()
        }
    }

    fun onCreateNowClicked(id: Long) {
        if (local.value.busy != null) return
        runBusy(Busy.CREATING) {
            val message =
                when (withContext(io) { store.create(id) }) {
                    is CreateResult.Created -> SnapshotMessage.CREATED
                    is CreateResult.TooEarly -> SnapshotMessage.TOO_EARLY
                    CreateResult.TooLarge -> SnapshotMessage.CREATE_TOO_LARGE
                    CreateResult.NotRecording, CreateResult.Failed -> SnapshotMessage.CREATE_FAILED
                }
            local.update { it.copy(message = message) }
            refresh()
        }
    }

    fun onCancelRecordingClicked() {
        local.update { it.copy(cancelRecordingConfirm = true) }
    }

    fun onCancelRecordingDismissed() {
        local.update { it.copy(cancelRecordingConfirm = false) }
    }

    fun onCancelRecordingConfirmed(id: Long) {
        local.update { it.copy(cancelRecordingConfirm = false) }
        runBusy(Busy.DELETING) {
            withContext(io) { store.delete(id) }
            refresh()
        }
    }

    /** First the dialog with what the file contains (card 11): the export starts only after it. */
    fun onExportClicked(id: Long) {
        local.update { it.copy(exportConfirm = id) }
    }

    fun onExportDismissed() {
        local.update { it.copy(exportConfirm = null) }
    }

    fun onExportConfirmed() {
        val id = local.value.exportConfirm ?: return
        val name = lastSummaries.firstOrNull { it.id == id }?.name.orEmpty()
        pendingExport = id
        local.update { it.copy(exportConfirm = null) }
        effectChannel.trySend(SnapshotEffect.PickExportTarget(store.exportFileName(name)))
    }

    /** The picker's answer: null when the user went back without choosing. */
    fun onExportTargetPicked(uri: String?) {
        val id = pendingExport ?: return
        pendingExport = null
        if (uri == null) return
        runBusy(Busy.EXPORTING) {
            val ok =
                withContext(io) {
                    val json = store.exportJson(id) ?: return@withContext false
                    try {
                        documents.write(uri, json)
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                }
            local.update { it.copy(message = if (ok) SnapshotMessage.EXPORTED else SnapshotMessage.EXPORT_FAILED) }
        }
    }

    fun onImportClicked() {
        if (local.value.busy != null) return
        effectChannel.trySend(SnapshotEffect.PickImportFile)
    }

    fun onImportFilePicked(uri: String?) {
        if (uri == null) return
        runBusy(Busy.IMPORTING) {
            val message =
                withContext(io) {
                    val bytes =
                        try {
                            documents.read(uri, SnapshotCodec.MAX_BYTES)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            return@withContext SnapshotMessage.IMPORT_FAILED
                        }
                    if (bytes.size > SnapshotCodec.MAX_BYTES) return@withContext SnapshotMessage.IMPORT_TOO_LARGE
                    when (val result = store.import(bytes)) {
                        is ImportResult.Imported -> SnapshotMessage.IMPORTED
                        is ImportResult.Rejected -> result.error.toMessage()
                        ImportResult.Failed -> SnapshotMessage.IMPORT_FAILED
                    }
                }
            local.update { it.copy(message = message) }
        }
    }

    fun onDeleteClicked(id: Long) {
        local.update { it.copy(deleteConfirm = id) }
    }

    fun onDeleteDismissed() {
        local.update { it.copy(deleteConfirm = null) }
    }

    fun onDeleteConfirmed() {
        val id = local.value.deleteConfirm ?: return
        local.update { it.copy(deleteConfirm = null) }
        runBusy(Busy.DELETING) {
            withContext(io) { store.delete(id) }
            local.update { it.copy(message = SnapshotMessage.DELETED) }
        }
    }

    fun onMessageShown() {
        local.update { it.copy(message = null) }
    }

    private fun runBusy(
        busy: Busy,
        block: suspend () -> Unit,
    ) {
        local.update { it.copy(busy = busy) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Storage errors: say so instead of crashing the app.
                local.update { it.copy(message = SnapshotMessage.ACTION_FAILED) }
            } finally {
                local.update { it.copy(busy = null) }
            }
        }
    }

    private suspend fun refresh() {
        val values =
            withContext(io) {
                val summaries = safe { store.summaries.first() }.orEmpty()
                val free = safe { environment.freeBytes() }
                val db = safe { environment.databaseBytes() }
                val progress = HashMap<Long, Progress>()
                for (s in summaries) {
                    if (s.status != SnapshotStatus.RECORDING) continue
                    val coverage = safe { store.progress(s) }
                    progress[s.id] =
                        Progress(
                            coveragePercent =
                                coverage
                                    ?.takeIf { it.periodMs > 0 }
                                    ?.let { (it.vpnActiveMs * PERCENT / it.periodMs).toInt().coerceIn(0, PERCENT) },
                            sessions = coverage?.sessions ?: 0,
                        )
                }
                Triple(free, db, progress)
            }
        val (free, db, progress) = values
        local.update {
            it.copy(
                progress = progress,
                freeSpace = free?.let(formatBytes),
                databaseSize = db?.let(formatBytes),
                lowSpace = free != null && free < LOW_SPACE_BYTES,
            )
        }
    }

    private fun warnings(): List<RecordingWarning> =
        buildList {
            if (environment.debugBuild) add(RecordingWarning.DEBUG_BUILD)
            if (!environment.vpnActive()) add(RecordingWarning.VPN_OFF)
            if (safe { environment.usageAccessEnabled() } == false) add(RecordingWarning.USAGE_ACCESS_OFF)
            if ((safe { environment.retentionDays() } ?: RECOMMENDED_RETENTION_DAYS) < RECOMMENDED_RETENTION_DAYS) {
                add(RecordingWarning.RETENTION_SHORT)
            }
            val free = safe { environment.freeBytes() }
            if (free != null && free < RECOMMENDED_FREE_BYTES) add(RecordingWarning.LOW_SPACE)
        }

    private fun toUiState(
        summaries: List<SnapshotSummary>,
        l: Local,
    ): SnapshotUiState {
        val now = clock()
        val recording = summaries.firstOrNull { it.status == SnapshotStatus.RECORDING }
        val rows = summaries.filter { it.status != SnapshotStatus.RECORDING }.map(::row)
        return SnapshotUiState(
            loading = false,
            recording = recording?.let { recordingUi(it, l, now) },
            snapshots = rows,
            wizard = l.wizard,
            exportConfirm = l.exportConfirm?.let { id -> rows.firstOrNull { it.id == id } },
            deleteConfirm = l.deleteConfirm?.let { id -> rows.firstOrNull { it.id == id } },
            cancelRecordingConfirm = l.cancelRecordingConfirm && recording != null,
            busy = l.busy,
            message = l.message,
            debugBuild = environment.debugBuild,
        )
    }

    private fun recordingUi(
        s: SnapshotSummary,
        l: Local,
        now: Long,
    ): RecordingUi {
        val creatable = store.creatableAt(s.fromTs)
        val progress = l.progress[s.id]
        return RecordingUi(
            id = s.id,
            name = s.name,
            started = dateTime(s.fromTs),
            plannedEnd = dateTime(s.toTs),
            daysElapsed = ((now - s.fromTs).coerceAtLeast(0)) / DurationOption.DAY_MS,
            coveragePercent = progress?.coveragePercent,
            sessions = progress?.sessions ?: 0,
            databaseSize = l.databaseSize,
            freeSpace = l.freeSpace,
            lowSpace = l.lowSpace,
            canCreate = now >= creatable,
            creatableAt = if (now >= creatable) null else dateTime(creatable),
            periodOver = now >= s.toTs,
        )
    }

    private fun row(s: SnapshotSummary) =
        SnapshotRowUi(
            id = s.id,
            name = s.name,
            status = s.status,
            period = "${dateTime(s.fromTs)} – ${dateTime(s.toTs)}",
            created = s.createdTs?.let(::dateTime),
            // JSON is ASCII apart from names: characters ≈ bytes.
            size = formatBytes(s.jsonChars),
        )

    private fun dateTime(ts: Long): String =
        DateTimeFormatter
            .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale())
            .format(Instant.ofEpochMilli(ts).atZone(zone()))

    private fun defaultName(): String =
        DateTimeFormatter.ISO_LOCAL_DATE.format(Instant.ofEpochMilli(clock()).atZone(zone()))

    private inline fun <T> safe(block: () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun SnapshotError.toMessage(): SnapshotMessage =
        when (this) {
            SnapshotError.TOO_LARGE -> SnapshotMessage.IMPORT_TOO_LARGE
            SnapshotError.NOT_JSON -> SnapshotMessage.IMPORT_NOT_JSON
            SnapshotError.NOT_A_SNAPSHOT -> SnapshotMessage.IMPORT_NOT_SNAPSHOT
            SnapshotError.NEWER_VERSION -> SnapshotMessage.IMPORT_NEWER_VERSION
            SnapshotError.INVALID -> SnapshotMessage.IMPORT_INVALID
        }

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L
        private const val PERCENT = 100
        const val RECOMMENDED_RETENTION_DAYS: Int = 30
        const val RECOMMENDED_FREE_BYTES: Long = 2_000_000_000L
        const val LOW_SPACE_BYTES: Long = 1_000_000_000L
    }
}
