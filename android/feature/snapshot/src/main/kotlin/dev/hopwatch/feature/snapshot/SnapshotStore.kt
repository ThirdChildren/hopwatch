// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.snapshot

import android.content.ContentResolver
import androidx.core.net.toUri
import dev.hopwatch.core.data.snapshot.CreateResult
import dev.hopwatch.core.data.snapshot.ImportResult
import dev.hopwatch.core.data.snapshot.SnapshotRepository
import dev.hopwatch.core.data.snapshot.SnapshotSummary
import dev.hopwatch.core.model.snapshot.SnapshotCoverage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.IOException

/** What [SnapshotViewModel] needs from the data layer (a fake in the tests). */
interface SnapshotStore {
    val summaries: Flow<List<SnapshotSummary>>

    fun creatableAt(fromTs: Long): Long

    suspend fun startRecording(
        name: String,
        durationMs: Long,
    ): Long?

    suspend fun progress(summary: SnapshotSummary): SnapshotCoverage

    suspend fun create(id: Long): CreateResult

    suspend fun exportJson(id: Long): String?

    fun exportFileName(name: String): String

    suspend fun import(bytes: ByteArray): ImportResult

    suspend fun delete(id: Long)
}

/** [SnapshotStore] on [SnapshotRepository]; [flush] writes the ingestor's buffer before a snapshot is aggregated. */
class RepositorySnapshotStore(
    private val repository: SnapshotRepository,
    private val flush: suspend () -> Unit,
) : SnapshotStore {
    override val summaries: Flow<List<SnapshotSummary>> = repository.summaries

    override fun creatableAt(fromTs: Long): Long = repository.creatableAt(fromTs)

    override suspend fun startRecording(
        name: String,
        durationMs: Long,
    ): Long? = repository.startRecording(name, durationMs)

    override suspend fun progress(summary: SnapshotSummary): SnapshotCoverage = repository.progress(summary)

    override suspend fun create(id: Long): CreateResult = repository.create(id, beforeAggregate = flush)

    override suspend fun exportJson(id: Long): String? = repository.exportJson(id)

    override fun exportFileName(name: String): String = repository.exportFileName(name)

    override suspend fun import(bytes: ByteArray): ImportResult = repository.import(bytes)

    override suspend fun delete(id: Long) = repository.delete(id)
}

/**
 * Files chosen by the user in the system picker (SAF), as `content://` URI
 * strings. HopWatch never picks a location by itself: export and import
 * happen only on the user's action.
 */
interface DocumentIo {
    suspend fun write(
        uri: String,
        text: String,
    )

    /** At most [limit] + 1 bytes: one more than [limit] means "too large". */
    suspend fun read(
        uri: String,
        limit: Int,
    ): ByteArray
}

class ContentResolverDocumentIo(
    private val resolver: ContentResolver,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : DocumentIo {
    override suspend fun write(
        uri: String,
        text: String,
    ) = withContext(io) {
        // "wt": an existing file chosen again is truncated, not partly overwritten.
        val stream = resolver.openOutputStream(uri.toUri(), "wt") ?: throw IOException("no stream")
        stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
    }

    override suspend fun read(
        uri: String,
        limit: Int,
    ): ByteArray =
        withContext(io) {
            val stream = resolver.openInputStream(uri.toUri()) ?: throw IOException("no stream")
            stream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(BUFFER)
                while (out.size() <= limit) {
                    val n = input.read(buffer, 0, minOf(buffer.size, limit + 1 - out.size()))
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
        }

    private companion object {
        const val BUFFER = 64 * 1024
    }
}
