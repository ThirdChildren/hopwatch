// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.erase

import androidx.room3.Transactor
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import dev.hopwatch.core.data.db.HopDatabase
import kotlinx.coroutines.CancellationException

/** What "Delete all data" would remove besides the capture (the confirmation dialog names them). */
data class EraseSummary(
    /** A reference recording is in progress. */
    val recordingActive: Boolean,
    /** Snapshots saved (created or imported). */
    val snapshots: Long,
)

sealed interface EraseResult {
    /** Every table is empty; [compacted]: the file was rewritten (VACUUM) and the WAL truncated. */
    data class Done(
        val compacted: Boolean,
    ) : EraseResult

    /** The VPN is on (or a session is still open): nothing was deleted. */
    data object VpnActive : EraseResult

    /** The deletion failed: nothing was deleted (one transaction). */
    data object Failed : EraseResult
}

/**
 * "Delete all data" (finding 42 of docs/plans/M1.md §13, ADR-044, ADR-078):
 * flows, DNS queries, sessions, apps and versions, ECH public names,
 * snapshots and the recording in progress, and the AUTOINCREMENT counters
 * (`sqlite_sequence`). The settings (SharedPreferences) stay; [afterErase]
 * resets the state of the snapshot feature (the id already notified).
 * - Only with the VPN off: [vpnActive] for the UI's view, then
 *   [runWhenIdle] (the ingestor's lock, refusing while a run is live), so no
 *   event can be written between the check and the deletion.
 * - One transaction for the deletion, then `VACUUM` and
 *   `wal_checkpoint(TRUNCATE)`: the deleted rows must not survive in free
 *   pages of the file or in old frames of the WAL. A failed compaction leaves
 *   the tables empty and is reported ([EraseResult.Done.compacted] false).
 * Never on the main thread.
 */
class DataEraser(
    private val db: HopDatabase,
    private val vpnActive: () -> Boolean,
    private val runWhenIdle: suspend (suspend () -> Unit) -> Boolean,
    /** After a deletion (the snapshot watcher forgets the recording). */
    private val afterErase: suspend () -> Unit = {},
) {
    suspend fun summary(): EraseSummary {
        val row = db.retentionDao().referenceSummary()
        return EraseSummary(recordingActive = row.recordings > 0, snapshots = row.snapshots)
    }

    suspend fun eraseAll(): EraseResult {
        if (vpnActive()) return EraseResult.VpnActive
        var compacted = false
        val ran =
            try {
                runWhenIdle {
                    deleteRows()
                    compacted = compact()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return EraseResult.Failed
            }
        if (!ran) return EraseResult.VpnActive
        try {
            afterErase()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The data is gone; a stale watcher only means no end-of-period notification.
        }
        return EraseResult.Done(compacted)
    }

    private suspend fun deleteRows() {
        val dao = db.retentionDao()
        db.withWriteTransaction {
            dao.deleteAllFlows()
            dao.deleteAllDnsQueries()
            dao.deleteAllSessions()
            dao.deleteAllApps()
            dao.deleteAllAppVersions()
            dao.deleteAllEchPublicNames()
            dao.deleteAllReferenceSnapshots()
            // The AUTOINCREMENT counters too: their values tell how much was ever captured.
            usePrepared("DELETE FROM sqlite_sequence") { it.step() }
        }
    }

    /**
     * Moves the WAL into the file, rebuilds the file without free pages and
     * empties the WAL. True when the last checkpoint completed (no reader
     * kept old frames alive).
     */
    private suspend fun compact(): Boolean =
        try {
            db.useWriterConnection { connection ->
                checkpoint(connection)
                connection.usePrepared("VACUUM") { it.step() }
                var done = false
                for (attempt in 1..CHECKPOINT_ATTEMPTS) {
                    if (checkpoint(connection)) {
                        done = true
                        break
                    }
                }
                done
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    /** `PRAGMA wal_checkpoint(TRUNCATE)`: first column 0 = not blocked by a reader. */
    private suspend fun checkpoint(connection: Transactor): Boolean =
        connection.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { statement ->
            !statement.step() || statement.getLong(0) == 0L
        }

    private companion object {
        const val CHECKPOINT_ATTEMPTS = 3
    }
}
