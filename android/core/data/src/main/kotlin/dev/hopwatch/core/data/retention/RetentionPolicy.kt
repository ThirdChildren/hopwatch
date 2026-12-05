// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.retention

import dev.hopwatch.core.data.db.HopDatabase
import kotlinx.coroutines.CancellationException

/**
 * Retention of the raw capture (ADR-044 point 4, ADR-075; docs/DATA_MODEL.md
 * "Retention"): flows and DNS queries older than [days] go, never those of
 * the period of a reference recording in progress ([RecordingWindow], from
 * its start to its planned end: a recording never created does not stop the
 * retention after its end); ECH public names not seen
 * for min([days], 30) days go even during a recording (they are not part of
 * the snapshot). Sessions, apps, versions and snapshots stay.
 */
object RetentionPolicy {
    const val DAY_MS: Long = 24L * 60 * 60 * 1000
    const val MIN_DAYS: Int = 7
    const val MAX_DAYS: Int = 365
    const val DEFAULT_DAYS: Int = 30

    /** Cap of the ECH public names (ADR-075). */
    const val ECH_MAX_DAYS: Int = 30

    /** At most one run per [INTERVAL_MS], plus one at every session start. */
    const val INTERVAL_MS: Long = DAY_MS

    /** After a failed run the next one waits this long (not every flush). */
    const val RETRY_MS: Long = 60L * 60 * 1000

    /** Rows per delete statement: short transactions, the ingestor writes in between. */
    const val BLOCK_ROWS: Int = 5_000

    fun coerceDays(days: Int): Int = days.coerceIn(MIN_DAYS, MAX_DAYS)

    /** Flows and DNS queries before this instant are deleted (except those in a [RecordingWindow]). */
    fun captureCutoff(
        nowTs: Long,
        days: Int,
    ): Long = nowTs - coerceDays(days) * DAY_MS

    /** ECH public names last seen before this instant are deleted (and never passed to the engine). */
    fun echCutoff(
        nowTs: Long,
        days: Int,
    ): Long = nowTs - minOf(coerceDays(days), ECH_MAX_DAYS) * DAY_MS

    /** Due when it never ran in this process, after [INTERVAL_MS], or when the clock went back. */
    fun isDue(
        nowTs: Long,
        lastRunTs: Long?,
    ): Boolean = lastRunTs == null || nowTs - lastRunTs >= INTERVAL_MS || nowTs < lastRunTs
}

/** The period of the reference recording in progress, [fromTs, toTs): the retention keeps it. */
data class RecordingWindow(
    val fromTs: Long,
    val toTs: Long,
)

/** The deletions of one retention run (`dumpsys`). */
data class RetentionResult(
    val flows: Long,
    val dnsQueries: Long,
    val echNames: Long,
)

/** Database side of [Retention]; every call is one short transaction. */
interface RetentionStore {
    suspend fun activeRecording(): RecordingWindow?

    /** Closed flows started before [cutoff] and outside [keep]. */
    suspend fun deleteFlowsBefore(
        cutoff: Long,
        keep: RecordingWindow?,
        limit: Int,
    ): Int

    suspend fun deleteDnsQueriesBefore(
        cutoff: Long,
        keep: RecordingWindow?,
        limit: Int,
    ): Int

    suspend fun deleteEchPublicNamesBefore(cutoff: Long): Int
}

class RoomRetentionStore(
    db: HopDatabase,
) : RetentionStore {
    private val dao = db.retentionDao()

    override suspend fun activeRecording(): RecordingWindow? {
        val row = dao.activeRecordingWindow()
        val from = row.fromTs ?: return null
        return RecordingWindow(from, row.toTs ?: Long.MAX_VALUE)
    }

    override suspend fun deleteFlowsBefore(
        cutoff: Long,
        keep: RecordingWindow?,
        limit: Int,
    ): Int = dao.deleteFlowsBefore(cutoff, keep?.fromTs ?: Long.MAX_VALUE, keep?.toTs ?: Long.MAX_VALUE, limit)

    override suspend fun deleteDnsQueriesBefore(
        cutoff: Long,
        keep: RecordingWindow?,
        limit: Int,
    ): Int = dao.deleteDnsQueriesBefore(cutoff, keep?.fromTs ?: Long.MAX_VALUE, keep?.toTs ?: Long.MAX_VALUE, limit)

    override suspend fun deleteEchPublicNamesBefore(cutoff: Long): Int = dao.deleteEchPublicNamesBefore(cutoff)
}

/**
 * One retention run, block by block. [step] wraps every database call: the
 * ingestor passes its lock, so event writes interleave with the deletions
 * instead of waiting for all of them. No WorkManager and no timer: a run
 * starts at the process start, at every session start, at a change of the
 * days and at a flush when [isDue]. [lastRunTs] moves only after a run that
 * completed; after a failure [isDue] waits [RetentionPolicy.RETRY_MS].
 */
class Retention(
    private val store: RetentionStore,
    private val days: () -> Int,
    private val blockRows: Int = RetentionPolicy.BLOCK_ROWS,
) {
    @Volatile
    var lastRunTs: Long? = null
        private set

    @Volatile
    var runs: Long = 0
        private set

    @Volatile
    var lastResult: RetentionResult? = null
        private set

    @Volatile
    var errors: Long = 0
        private set

    @Volatile
    private var lastFailureTs: Long? = null

    fun isDue(nowTs: Long): Boolean {
        if (!RetentionPolicy.isDue(nowTs, lastRunTs)) return false
        val failed = lastFailureTs ?: return true
        return nowTs - failed >= RetentionPolicy.RETRY_MS || nowTs < failed
    }

    /** Returns null when a database call failed (counted in [errors]; the next run tries again). */
    suspend fun run(
        nowTs: Long,
        step: suspend (suspend () -> Unit) -> Unit,
    ): RetentionResult? =
        try {
            val days = days()
            var recording: RecordingWindow? = null
            step { recording = store.activeRecording() }
            val keep = recording
            val cutoff = RetentionPolicy.captureCutoff(nowTs, days)
            val flows = deleteInBlocks(step) { store.deleteFlowsBefore(cutoff, keep, blockRows) }
            val queries = deleteInBlocks(step) { store.deleteDnsQueriesBefore(cutoff, keep, blockRows) }
            var names = 0
            step { names = store.deleteEchPublicNamesBefore(RetentionPolicy.echCutoff(nowTs, days)) }
            RetentionResult(flows, queries, names.toLong()).also {
                runs++
                lastResult = it
                lastRunTs = nowTs
                lastFailureTs = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            errors++
            lastFailureTs = nowTs
            null
        }

    private suspend fun deleteInBlocks(
        step: suspend (suspend () -> Unit) -> Unit,
        delete: suspend () -> Int,
    ): Long {
        var total = 0L
        while (true) {
            var deleted = 0
            step { deleted = delete() }
            total += deleted
            if (deleted < blockRows) return total
        }
    }
}
