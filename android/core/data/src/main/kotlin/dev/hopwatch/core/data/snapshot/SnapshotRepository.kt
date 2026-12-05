// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.snapshot

import androidx.room3.withReadTransaction
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.dao.SnapshotSummaryRow
import dev.hopwatch.core.data.db.entities.ReferenceSnapshotEntity
import dev.hopwatch.core.model.snapshot.SnapshotCodec
import dev.hopwatch.core.model.snapshot.SnapshotCoverage
import dev.hopwatch.core.model.snapshot.SnapshotDecodeResult
import dev.hopwatch.core.model.snapshot.SnapshotError
import dev.hopwatch.core.model.snapshot.SnapshotV1
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** `reference_snapshots.status`. */
enum class SnapshotStatus(
    val wire: String,
) {
    RECORDING("recording"),
    COMPLETE("complete"),
    IMPORTED("imported"),
    OTHER(""),
    ;

    companion object {
        fun fromWire(value: String): SnapshotStatus = entries.firstOrNull { it != OTHER && it.wire == value } ?: OTHER
    }
}

/** A row of the list, without the JSON. For a recording, [toTs] is the planned end. */
data class SnapshotSummary(
    val id: Long,
    val name: String,
    val status: SnapshotStatus,
    val fromTs: Long,
    val toTs: Long,
    val createdTs: Long?,
    /** Characters of the JSON (0 while recording). */
    val jsonChars: Long,
)

sealed interface CreateResult {
    data class Created(
        val id: Long,
    ) : CreateResult

    /** The minimum recording time has not passed yet. */
    data class TooEarly(
        val availableTs: Long,
    ) : CreateResult

    /** The row is not a recording any more (created or deleted meanwhile). */
    data object NotRecording : CreateResult

    /** The snapshot would be larger than an import accepts ([SnapshotCodec.MAX_BYTES]): not saved. */
    data object TooLarge : CreateResult

    data object Failed : CreateResult
}

sealed interface ImportResult {
    data class Imported(
        val id: Long,
        val name: String,
    ) : ImportResult

    data class Rejected(
        val error: SnapshotError,
    ) : ImportResult

    data object Failed : ImportResult
}

/**
 * Reference recordings and snapshots (card 11, docs/plans/M1.md §P10a).
 * - One recording at a time: a `recording` row, which the retention never
 *   cuts into (ADR-044). "Create now" only after [minRecordingMs] (24 h;
 *   less only in debug builds, to try the flow without touching the clock).
 * - A snapshot is the aggregate of [SnapshotAggregator] over the recording,
 *   saved as canonical JSON with `status = complete`; the period ends at the
 *   planned end or now, whichever comes first.
 * - Import: [SnapshotCodec.decode] (20 MB, v1 only, unknown fields dropped),
 *   saved re-encoded with `status = imported`.
 * Every write goes through [exclusive] (the ingestor's lock), so the
 * database keeps one writer. Never on the main thread.
 */
class SnapshotRepository(
    private val db: HopDatabase,
    private val aggregator: SnapshotAggregator,
    private val meta: suspend (name: String, createdTs: Long) -> SnapshotMeta,
    private val userId: Int,
    private val minRecordingMs: Long,
    private val exclusive: suspend (suspend () -> Unit) -> Unit = { it() },
    private val due: RecordingDueWatcher? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The largest snapshot saved: what an import accepts (smaller in tests). */
    private val maxBytes: Int = SnapshotCodec.MAX_BYTES,
    /** Characters per piece when reading the JSON back (smaller in tests). */
    private val jsonChunkChars: Int = JSON_CHUNK_CHARS,
) {
    private val dao = db.snapshotDao()

    val summaries: Flow<List<SnapshotSummary>> = dao.observeSummaries().map { rows -> rows.map { it.toSummary() } }

    /** The earliest time "Create now" is allowed for a recording started at [fromTs]. */
    fun creatableAt(fromTs: Long): Long = fromTs + minRecordingMs

    /** Starts a recording now; null when one is already in progress. */
    suspend fun startRecording(
        name: String,
        durationMs: Long,
    ): Long? {
        require(durationMs >= minRecordingMs) { "recording shorter than the minimum" }
        var id: Long? = null
        exclusive {
            if (dao.activeRecording() == null) {
                val now = clock()
                id =
                    dao.insert(
                        ReferenceSnapshotEntity(
                            name = cleanName(name),
                            status = SnapshotStatus.RECORDING.wire,
                            fromTs = now,
                            toTs = now + durationMs,
                            userId = userId,
                        ),
                    )
            }
        }
        refreshDue()
        return id
    }

    /** VPN coverage of the recording so far (from its start to now or its planned end). */
    suspend fun progress(summary: SnapshotSummary): SnapshotCoverage {
        val to = minOf(clock(), summary.toTs).coerceAtLeast(summary.fromTs)
        return aggregator.coverage(summary.fromTs, to)
    }

    /**
     * Aggregates the recording [id] into a snapshot and saves it
     * (`complete`). [beforeAggregate]: writes the ingestor's buffer, so the
     * last seconds are in.
     */
    suspend fun create(
        id: Long,
        beforeAggregate: suspend () -> Unit = {},
    ): CreateResult =
        try {
            val recording = dao.info(id)
            if (recording == null || recording.status != SnapshotStatus.RECORDING.wire) {
                CreateResult.NotRecording
            } else {
                val now = clock()
                if (now < creatableAt(recording.fromTs)) {
                    CreateResult.TooEarly(creatableAt(recording.fromTs))
                } else {
                    beforeAggregate()
                    val to = minOf(now, recording.toTs)
                    val snapshot = aggregator.aggregate(recording.fromTs, to, meta(recording.name, now))
                    when (val stored = storable(snapshot)) {
                        is Storable.Refused -> {
                            if (stored.error == SnapshotError.TOO_LARGE) CreateResult.TooLarge else CreateResult.Failed
                        }

                        is Storable.Json -> {
                            var changed = 0
                            exclusive { changed = dao.complete(id, to, now, stored.json) }
                            refreshDue()
                            if (changed == 1) CreateResult.Created(id) else CreateResult.NotRecording
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            CreateResult.Failed
        }

    /**
     * The JSON to export (complete or imported snapshots only); null
     * otherwise. Read in pieces of [jsonChunkChars] characters in one read
     * transaction: the Android driver cannot read a row larger than its
     * `CursorWindow` (about 2 MB), and a snapshot can be up to 20 MB.
     */
    suspend fun exportJson(id: Long): String? =
        db.withReadTransaction {
            val info = dao.info(id)
            if (info == null || info.status == SnapshotStatus.RECORDING.wire || info.jsonChars == 0L) {
                null
            } else {
                val out = StringBuilder(info.jsonChars.toInt())
                var start = 1L
                while (start <= info.jsonChars) {
                    val chunk = dao.jsonChunk(id, start, jsonChunkChars) ?: break
                    if (chunk.isEmpty()) break
                    out.append(chunk)
                    // SQLite counts characters (code points), Kotlin UTF-16 units.
                    start += chunk.codePointCount(0, chunk.length)
                }
                out.toString()
            }
        }

    /** The file name proposed to the system picker: `hopwatch-snapshot-<name>.json`. */
    fun exportFileName(name: String): String {
        val slug =
            name
                .lowercase()
                .replace(Regex("[^a-z0-9.]+"), "-")
                .replace(Regex("[.]{2,}"), ".")
                .trim('-', '.')
                .take(MAX_SLUG)
                .trim('-', '.')
        return if (slug.isEmpty()) "hopwatch-snapshot.json" else "hopwatch-snapshot-$slug.json"
    }

    suspend fun import(bytes: ByteArray): ImportResult =
        when (val decoded = SnapshotCodec.decode(bytes)) {
            is SnapshotDecodeResult.Failed -> {
                ImportResult.Rejected(decoded.error)
            }

            is SnapshotDecodeResult.Ok -> {
                try {
                    val s = decoded.snapshot
                    // Encoded before taking the ingestor's lock, and checked like a file to import.
                    val json =
                        when (val stored = storable(s)) {
                            is Storable.Refused -> return ImportResult.Rejected(stored.error)
                            is Storable.Json -> stored.json
                        }
                    var id = 0L
                    exclusive {
                        id =
                            dao.insert(
                                ReferenceSnapshotEntity(
                                    name = cleanName(s.name),
                                    status = SnapshotStatus.IMPORTED.wire,
                                    fromTs = s.period.from,
                                    toTs = s.period.to,
                                    createdTs = s.createdTs,
                                    userId = s.userId,
                                    json = json,
                                ),
                            )
                    }
                    ImportResult.Imported(id, s.name)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ImportResult.Failed
                }
            }
        }

    private sealed interface Storable {
        data class Json(
            val json: String,
        ) : Storable

        data class Refused(
            val error: SnapshotError,
        ) : Storable
    }

    /**
     * The canonical JSON of [snapshot] when HopWatch can import it again:
     * at most [maxBytes] of UTF-8 and accepted by [SnapshotCodec.decode]
     * (tokens, nesting, validation). Never inside the ingestor's lock.
     */
    private fun storable(snapshot: SnapshotV1): Storable =
        try {
            val json = SnapshotCodec.encode(snapshot)
            when {
                json.length.toLong() * 3 > maxBytes && json.toByteArray().size > maxBytes -> {
                    Storable.Refused(SnapshotError.TOO_LARGE)
                }

                else -> {
                    when (val again = SnapshotCodec.decode(json)) {
                        is SnapshotDecodeResult.Ok -> Storable.Json(json)
                        is SnapshotDecodeResult.Failed -> Storable.Refused(again.error)
                    }
                }
            }
        } catch (_: OutOfMemoryError) {
            Storable.Refused(SnapshotError.TOO_LARGE)
        }

    /** Deletes a snapshot, or stops a recording without creating it (the retention applies again). */
    suspend fun delete(id: Long) {
        exclusive { dao.delete(id) }
        refreshDue()
    }

    /** Loads the recording in progress into the end-of-period watcher (process start, after changes). */
    suspend fun refreshDue() {
        val watcher = due ?: return
        val active = dao.activeRecording()
        if (active == null) watcher.set(null) else watcher.set(active.id, active.name, active.toTs)
    }

    private fun SnapshotSummaryRow.toSummary() =
        SnapshotSummary(
            id = id,
            name = name,
            status = SnapshotStatus.fromWire(status),
            fromTs = fromTs,
            toTs = toTs,
            createdTs = createdTs,
            jsonChars = jsonChars,
        )

    companion object {
        /** Minimum length of a recording in release builds (card 11). */
        const val MIN_RECORDING_MS: Long = 24L * 60 * 60 * 1000

        /** Suggested length (card 11). */
        const val RECOMMENDED_DAYS: Int = 7
        private const val MAX_SLUG = 60

        /** At most 1 MB of UTF-8 per piece (4 bytes per character at worst): well inside a `CursorWindow`. */
        const val JSON_CHUNK_CHARS: Int = 256 * 1024

        fun cleanName(name: String): String =
            name
                .replace(Regex("\\p{Cntrl}"), " ")
                .trim()
                .take(SnapshotCodec.MAX_NAME_LENGTH)
    }
}
