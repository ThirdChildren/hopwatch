// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.snapshot

import app.cash.turbine.test
import dev.hopwatch.core.data.snapshot.CreateResult
import dev.hopwatch.core.data.snapshot.ImportResult
import dev.hopwatch.core.data.snapshot.SnapshotStatus
import dev.hopwatch.core.data.snapshot.SnapshotSummary
import dev.hopwatch.core.model.snapshot.SnapshotCodec
import dev.hopwatch.core.model.snapshot.SnapshotCoverage
import dev.hopwatch.core.model.snapshot.SnapshotError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.ZoneId
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class SnapshotViewModelTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val store = FakeStore()
    private val documents = FakeDocuments()
    private var now = START
    private var debug = false
    private var vpnOn = true
    private var usageAccess = true
    private var retention = 30
    private var free = 10_000_000_000L

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() =
        SnapshotViewModel(
            store = store,
            documents = documents,
            environment =
                SnapshotEnvironment(
                    debugBuild = debug,
                    durationOptions = listOf(DurationOption(days = 1), DurationOption(days = 7)),
                    defaultDuration = DurationOption(days = 7),
                    freeBytes = { free },
                    databaseBytes = { 5_000_000 },
                    usageAccessEnabled = { usageAccess },
                    retentionDays = { retention },
                    vpnActive = { vpnOn },
                ),
            formatBytes = { "$it B" },
            clock = { now },
            zone = { ZoneId.of("UTC") },
            locale = { Locale.ITALY },
            io = dispatcher,
        )

    @Test
    fun wizardWarnsAndStartsARecordingWithADefaultName() =
        runTest(dispatcher) {
            debug = true
            vpnOn = false
            usageAccess = false
            retention = 7
            free = 1_500_000_000
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onStartRecordingClicked()
                advanceUntilIdle()
                val wizard = expectMostRecentItem().wizard!!
                assertEquals(
                    listOf(
                        RecordingWarning.DEBUG_BUILD,
                        RecordingWarning.VPN_OFF,
                        RecordingWarning.USAGE_ACCESS_OFF,
                        RecordingWarning.RETENTION_SHORT,
                        RecordingWarning.LOW_SPACE,
                    ),
                    wizard.warnings,
                )
                assertEquals(DurationOption(days = 7), wizard.duration)

                vm.onWizardDurationSelected(DurationOption(days = 1))
                vm.onWizardConfirmed()
                advanceUntilIdle()
                val state = expectMostRecentItem()
                assertNull(state.wizard)
                assertEquals(SnapshotMessage.RECORDING_STARTED, state.message)
                assertEquals("2026-12-01" to DurationOption.DAY_MS, store.started.single())
                val recording = state.recording!!
                assertFalse(recording.canCreate)
                assertNotNull(recording.creatableAt)
                assertEquals(50, recording.coveragePercent)
                assertEquals(2, recording.sessions)
            }
        }

    @Test
    fun noWarningsOnAGoodSetup() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onStartRecordingClicked()
                advanceUntilIdle()
                assertEquals(emptyList<RecordingWarning>(), expectMostRecentItem().wizard!!.warnings)
            }
        }

    @Test
    fun createNowWhenAvailable() =
        runTest(dispatcher) {
            store.add(SnapshotStatus.RECORDING, id = 1)
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                assertFalse(expectMostRecentItem().recording!!.canCreate)

                now = START + DurationOption.DAY_MS
                vm.onResumed()
                advanceUntilIdle()
                assertTrue(expectMostRecentItem().recording!!.canCreate)

                vm.onCreateNowClicked(1)
                advanceUntilIdle()
                val state = expectMostRecentItem()
                assertEquals(SnapshotMessage.CREATED, state.message)
                assertNull(state.recording)
                assertEquals(listOf(1L), state.snapshots.map { it.id })
                assertNull(state.busy)
            }
        }

    @Test
    fun exportShowsWhatTheFileContainsBeforeThePicker() =
        runTest(dispatcher) {
            store.add(SnapshotStatus.COMPLETE, id = 4, name = "Pixel pulito")
            val vm = viewModel()
            vm.effects.test {
                vm.uiState.test {
                    advanceUntilIdle()
                    vm.onExportClicked(4)
                    advanceUntilIdle()
                    assertEquals(4L, expectMostRecentItem().exportConfirm!!.id)
                    cancelAndIgnoreRemainingEvents()
                }
                expectNoEvents()
                vm.onExportConfirmed()
                assertEquals(SnapshotEffect.PickExportTarget("hopwatch-snapshot-pixel-pulito.json"), awaitItem())
            }
            vm.onExportTargetPicked("content://doc/1")
            advanceUntilIdle()
            assertEquals("{\"id\":4}", documents.written["content://doc/1"])
            assertEquals(SnapshotMessage.EXPORTED, vm.uiState.value.message)
        }

    @Test
    fun exportCancelledInThePickerWritesNothing() =
        runTest(dispatcher) {
            store.add(SnapshotStatus.COMPLETE, id = 4)
            val vm = viewModel()
            vm.effects.test {
                vm.onExportClicked(4)
                vm.onExportConfirmed()
                awaitItem()
            }
            vm.onExportTargetPicked(null)
            vm.onExportTargetPicked("content://late")
            advanceUntilIdle()
            assertTrue(documents.written.isEmpty())
        }

    @Test
    fun exportWriteFailureIsReported() =
        runTest(dispatcher) {
            store.add(SnapshotStatus.COMPLETE, id = 4)
            documents.failWrite = true
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onExportClicked(4)
                vm.onExportConfirmed()
                vm.onExportTargetPicked("content://doc/1")
                advanceUntilIdle()
                assertEquals(SnapshotMessage.EXPORT_FAILED, expectMostRecentItem().message)
            }
        }

    @Test
    fun importReadsAtMostTheLimitAndMapsErrors() =
        runTest(dispatcher) {
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                documents.files["content://big"] = ByteArray(SnapshotCodec.MAX_BYTES + 10)
                vm.onImportFilePicked("content://big")
                advanceUntilIdle()
                assertEquals(SnapshotMessage.IMPORT_TOO_LARGE, expectMostRecentItem().message)
                assertEquals(SnapshotCodec.MAX_BYTES, documents.lastLimit)
                assertTrue(store.imported.isEmpty())

                documents.files["content://v2"] = "v2".toByteArray()
                store.importResult = ImportResult.Rejected(SnapshotError.NEWER_VERSION)
                vm.onImportFilePicked("content://v2")
                advanceUntilIdle()
                assertEquals(SnapshotMessage.IMPORT_NEWER_VERSION, expectMostRecentItem().message)

                documents.files["content://ok"] = "ok".toByteArray()
                store.importResult = ImportResult.Imported(9, "x")
                vm.onImportFilePicked("content://ok")
                advanceUntilIdle()
                assertEquals(SnapshotMessage.IMPORTED, expectMostRecentItem().message)

                vm.onImportFilePicked("content://missing")
                advanceUntilIdle()
                assertEquals(SnapshotMessage.IMPORT_FAILED, expectMostRecentItem().message)
            }
        }

    @Test
    fun deleteAsksFirst() =
        runTest(dispatcher) {
            store.add(SnapshotStatus.IMPORTED, id = 2)
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onDeleteClicked(2)
                advanceUntilIdle()
                assertEquals(2L, expectMostRecentItem().deleteConfirm!!.id)
                vm.onDeleteDismissed()
                vm.onDeleteConfirmed()
                advanceUntilIdle()
                assertEquals(listOf(2L), expectMostRecentItem().snapshots.map { it.id })

                vm.onDeleteClicked(2)
                vm.onDeleteConfirmed()
                advanceUntilIdle()
                val state = expectMostRecentItem()
                assertEquals(emptyList<SnapshotRowUi>(), state.snapshots)
                assertEquals(SnapshotMessage.DELETED, state.message)
            }
        }

    @Test
    fun storageErrorsAreMessagesNotCrashes() =
        runTest(dispatcher) {
            store.failStart = true
            val vm = viewModel()
            vm.uiState.test {
                advanceUntilIdle()
                vm.onStartRecordingClicked()
                advanceUntilIdle()
                vm.onWizardConfirmed()
                advanceUntilIdle()
                val state = expectMostRecentItem()
                assertEquals(SnapshotMessage.ACTION_FAILED, state.message)
                assertNull(state.busy)
                vm.onMessageShown()
                advanceUntilIdle()
                assertNull(expectMostRecentItem().message)
            }
        }

    private inner class FakeStore : SnapshotStore {
        private val rows = MutableStateFlow<List<SnapshotSummary>>(emptyList())
        override val summaries: StateFlow<List<SnapshotSummary>> = rows
        val started = mutableListOf<Pair<String, Long>>()
        val imported = mutableListOf<ByteArray>()
        var importResult: ImportResult = ImportResult.Failed
        var failStart = false

        fun add(
            status: SnapshotStatus,
            id: Long,
            name: String = "ref",
        ) {
            rows.value += SnapshotSummary(id, name, status, START, START + 7 * DurationOption.DAY_MS, null, 10)
        }

        override fun creatableAt(fromTs: Long): Long = fromTs + DurationOption.DAY_MS

        override suspend fun startRecording(
            name: String,
            durationMs: Long,
        ): Long? {
            if (failStart) throw IOException("disk")
            if (rows.value.any { it.status == SnapshotStatus.RECORDING }) return null
            started += name to durationMs
            add(SnapshotStatus.RECORDING, id = 1, name = name)
            return 1
        }

        override suspend fun progress(summary: SnapshotSummary) =
            SnapshotCoverage(vpnActiveMs = 50, periodMs = 100, sessions = 2)

        override suspend fun create(id: Long): CreateResult {
            if (now < creatableAt(START)) return CreateResult.TooEarly(creatableAt(START))
            rows.value = rows.value.map { if (it.id == id) it.copy(status = SnapshotStatus.COMPLETE) else it }
            return CreateResult.Created(id)
        }

        override suspend fun exportJson(id: Long): String? = "{\"id\":$id}"

        override fun exportFileName(name: String): String =
            "hopwatch-snapshot-${name.lowercase().replace(' ', '-')}.json"

        override suspend fun import(bytes: ByteArray): ImportResult {
            imported += bytes
            return importResult
        }

        override suspend fun delete(id: Long) {
            rows.value = rows.value.filterNot { it.id == id }
        }
    }

    private class FakeDocuments : DocumentIo {
        val written = HashMap<String, String>()
        val files = HashMap<String, ByteArray>()
        var failWrite = false
        var lastLimit = -1

        override suspend fun write(
            uri: String,
            text: String,
        ) {
            if (failWrite) throw IOException("gone")
            written[uri] = text
        }

        override suspend fun read(
            uri: String,
            limit: Int,
        ): ByteArray {
            lastLimit = limit
            val bytes = files[uri] ?: throw IOException("missing")
            return bytes.copyOf(minOf(bytes.size, limit + 1))
        }
    }

    private companion object {
        // 2026-12-01T00:00:00Z
        const val START = 1_796_083_200_000L
    }
}
