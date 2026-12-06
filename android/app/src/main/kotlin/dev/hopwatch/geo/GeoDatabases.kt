// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.geo

import dev.hopwatch.core.engine.GeoDbMetadata
import dev.hopwatch.core.engine.GeoDbStatus
import dev.hopwatch.core.model.snapshot.SnapshotGeoVersions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** One GeoIP database of the engine (`LoadGeoDB` kind) and its asset in `assets/geo/`. */
enum class GeoKind(
    val wire: String,
    val assetName: String,
) {
    COUNTRY("country", "dbip-country-lite.mmdb"),
    ASN("asn", "dbip-asn-lite.mmdb"),
    ;

    /** Prefix of the copies in `noBackupFilesDir/geo/`. */
    internal val base: String get() = assetName.removeSuffix(MMDB)

    internal companion object {
        const val MMDB = ".mmdb"
    }
}

/** State of one database. */
sealed interface GeoDbState {
    /** Not looked at yet, or being copied and loaded. */
    data object Pending : GeoDbState

    /** This build has no such asset (a local build without `make geodata`; ADR-048: CI builds always have it). */
    data object Absent : GeoDbState

    /**
     * Loaded in the engine. [month]: release month (`YYYY-MM`, UTC) from
     * `buildEpoch`, null if the metadata has none.
     */
    data class Loaded(
        val type: String,
        val month: String?,
    ) : GeoDbState

    /** The engine refused the file even after a fresh copy, or the copy failed (no space). */
    data object Failed : GeoDbState
}

data class GeoStatus(
    val country: GeoDbState = GeoDbState.Pending,
    val asn: GeoDbState = GeoDbState.Pending,
) {
    operator fun get(kind: GeoKind): GeoDbState =
        when (kind) {
            GeoKind.COUNTRY -> country
            GeoKind.ASN -> asn
        }

    fun with(
        kind: GeoKind,
        state: GeoDbState,
    ): GeoStatus =
        when (kind) {
            GeoKind.COUNTRY -> copy(country = state)
            GeoKind.ASN -> copy(asn = state)
        }

    /** `producer.geo` of a snapshot (finding 61): the months of the loaded databases, null if none is. */
    fun snapshotVersions(): SnapshotGeoVersions? {
        val country = (country as? GeoDbState.Loaded)?.month
        val asn = (asn as? GeoDbState.Loaded)?.month
        return if (country == null && asn == null) null else SnapshotGeoVersions(country = country, asn = asn)
    }
}

/** The assets of the APK (`assets/geo/`); a directory of files in the tests. */
interface GeoAssets {
    /** File names in `assets/geo/`; empty if the directory is missing. */
    fun names(): Set<String>

    fun open(name: String): InputStream
}

/** The engine side: `LoadGeoDB` and the `geo` of `Stats()`. */
interface GeoEngine {
    /** Metadata JSON, or null if the engine refused the file (or is unavailable). */
    suspend fun load(
        kind: String,
        path: String,
    ): String?

    /** Which databases are loaded and usable now; null if the engine cannot tell. */
    suspend fun loaded(): GeoDbStatus?
}

/**
 * The GeoIP databases of the engine (ADR-043, ADR-070; docs/plans/M1.md
 * §P7b, findings 22 and 26 of §13).
 *
 * - The assets are compressed in the APK and cannot be mapped: each one is
 *   copied once to `noBackupFilesDir/geo/<name>-<sha256, 8 digits>.mmdb`
 *   (temporary file, fsync, rename) and loaded with `LoadGeoDB`. A marker
 *   next to it remembers the APK ([sourceStamp]) it came from, so an app
 *   start with the copy in place reads nothing.
 * - A loaded file is never rewritten nor deleted (it is mapped): a new copy
 *   gets a new name, is loaded, then the old ones are deleted.
 * - A database the engine refuses, or that it disabled after loading it
 *   (`Stats.geo` false: the file changed under the mapping), is copied again
 *   under a new name and loaded again, once per [prepare]; then
 *   [GeoDbState.Failed] ("GeoIP not available").
 * - No asset: [GeoDbState.Absent], no error.
 *
 * [prepare] runs at the app start and before every VPN start (finding 22:
 * the service waits for both databases, with a timeout, so that the flows
 * do not get only `cc` or only `asn`). One run at a time; all file work on
 * [io].
 */
class GeoDatabases(
    private val assets: GeoAssets,
    private val dir: File,
    private val sourceStamp: () -> String,
    private val engine: GeoEngine,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _status = MutableStateFlow(GeoStatus())
    val status: StateFlow<GeoStatus> = _status.asStateFlow()

    private val mutex = Mutex()

    // Guarded by mutex: the file each kind was loaded from.
    private val loadedPaths = HashMap<GeoKind, File>()

    // The run in progress, shared by every caller.
    @Volatile
    private var running: Deferred<GeoStatus>? = null

    /** Copies (if needed) and loads both databases; a run already in progress is joined. */
    fun prepareAsync(): Deferred<GeoStatus> =
        synchronized(this) {
            running?.takeIf { it.isActive }
                ?: scope.async(io) { mutex.withLock { prepareOrFail() } }.also { running = it }
        }

    /**
     * Never fails (privacy review of P7b, L10): an unexpected error marks the
     * kinds still pending as [GeoDbState.Failed] ("GeoIP not available"); the
     * next call tries again.
     */
    private suspend fun prepareOrFail(): GeoStatus =
        try {
            prepareLocked()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            for (kind in GeoKind.entries) {
                if (_status.value[kind] ==
                    GeoDbState.Pending
                ) {
                    _status.value = _status.value.with(kind, GeoDbState.Failed)
                }
            }
            _status.value
        }

    suspend fun prepare(): GeoStatus = prepareAsync().await()

    /**
     * Before `Start` (finding 22): waits for [prepare] at most [timeoutMs].
     * The run goes on after a timeout; the snapshot completes the flows
     * opened meanwhile with `LookupGeo` (ADR-083).
     */
    suspend fun awaitReady(timeoutMs: Long): GeoStatus? =
        try {
            withTimeoutOrNull(timeoutMs) { prepare() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // GeoIP must never prevent the VPN from starting (privacy review of P7b, L10); the
            // next call starts a new run (a failed one is no longer active).
            null
        }

    private suspend fun prepareLocked(): GeoStatus {
        dir.mkdirs()
        val names = assets.names()
        val loaded = engine.loaded()
        for (kind in GeoKind.entries) {
            val state =
                when {
                    kind.assetName !in names -> GeoDbState.Absent
                    isStillLoaded(kind, loaded) -> _status.value[kind]
                    else -> install(kind)
                }
            _status.value = _status.value.with(kind, state)
        }
        withContext(io) { deleteLeftovers(names) }
        return _status.value
    }

    private fun isStillLoaded(
        kind: GeoKind,
        loaded: GeoDbStatus?,
    ): Boolean {
        if (_status.value[kind] !is GeoDbState.Loaded || loadedPaths[kind] == null) return false
        val usable =
            when (kind) {
                GeoKind.COUNTRY -> loaded?.country
                GeoKind.ASN -> loaded?.asn
            }
        // Unknown (engine unavailable): keep it; false: the engine disabled it (finding 26).
        return usable != false
    }

    /**
     * The current copy (or a new one) is loaded. After a file was mapped
     * once in this process, or when the engine refuses the copy, a fresh
     * copy under a new name is loaded instead (finding 26), once.
     */
    private suspend fun install(kind: GeoKind): GeoDbState {
        // A file loaded before and now disabled by the engine: it is mapped, never reuse its name.
        if (loadedPaths[kind] == null) {
            val file = copyOrNull { existingCopy(kind) ?: copy(kind) } ?: return GeoDbState.Failed
            load(kind, file)?.let { return it }
            withContext(io) { file.delete() }
        }
        val fresh = copyOrNull { copy(kind, fresh = true) } ?: return GeoDbState.Failed
        load(kind, fresh)?.let { return it }
        withContext(io) {
            fresh.delete()
            marker(kind).delete()
        }
        return GeoDbState.Failed
    }

    private suspend fun copyOrNull(block: () -> File): File? =
        try {
            withContext(io) { block() }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

    private suspend fun load(
        kind: GeoKind,
        file: File,
    ): GeoDbState.Loaded? {
        val meta =
            try {
                engine.load(kind.wire, file.path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return null
        loadedPaths[kind] = file
        return parseMeta(meta)
    }

    /** The copy named by the marker, if it is from this APK and has the recorded size. */
    private fun existingCopy(kind: GeoKind): File? {
        val lines = marker(kind).takeIf { it.isFile }?.readLines() ?: return null
        val (stamp, name, size) = lines.takeIf { it.size == MARKER_LINES } ?: return null
        if (stamp != sourceStamp() || !name.startsWith("${kind.base}-") || '/' in name) return null
        return File(dir, name).takeIf { it.isFile && it.length() == size.toLongOrNull() }
    }

    /**
     * Copies the asset to a temporary file while hashing it, then renames it
     * to `<base>-<sha8>.mmdb` (with [fresh], to the first free
     * `<base>-<sha8>-<n>.mmdb`, never a name in use) and writes the marker.
     */
    private fun copy(
        kind: GeoKind,
        fresh: Boolean = false,
    ): File {
        val tmp = File(dir, ".${kind.base}$TMP")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            assets.open(kind.assetName).use { input ->
                FileOutputStream(tmp).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                    output.fd.sync()
                }
            }
            val sha8 = digest.digest().joinToString("") { "%02x".format(it) }.take(SHA_DIGITS)
            val target = target(kind, sha8, fresh)
            if (!target.exists() || target.length() != tmp.length() || fresh) {
                if (!tmp.renameTo(target)) throw IOException("rename failed")
            }
            writeMarker(kind, target)
            return target
        } finally {
            tmp.delete()
        }
    }

    private fun target(
        kind: GeoKind,
        sha8: String,
        fresh: Boolean,
    ): File {
        val plain = File(dir, "${kind.base}-$sha8${GeoKind.MMDB}")
        if (!fresh || (!plain.exists() && plain != loadedPaths[kind])) return plain
        return generateSequence(1) { it + 1 }
            .map { File(dir, "${kind.base}-$sha8-$it${GeoKind.MMDB}") }
            .first { !it.exists() && it != loadedPaths[kind] }
    }

    private fun writeMarker(
        kind: GeoKind,
        file: File,
    ) {
        val tmp = File(dir, ".${kind.base}$MARKER$TMP")
        tmp.writeText("${sourceStamp()}\n${file.name}\n${file.length()}\n")
        if (!tmp.renameTo(marker(kind))) {
            tmp.delete()
            throw IOException("marker not written")
        }
    }

    private fun marker(kind: GeoKind): File = File(dir, ".${kind.base}$MARKER")

    /**
     * Copies of older builds, of a previous repair and of kinds this build
     * does not ship, and temporary files: everything in the directory except
     * the files mapped by the engine (also a disabled one: never delete a
     * loaded file) and the markers of the shipped kinds.
     */
    private fun deleteLeftovers(names: Set<String>) {
        val keep = HashSet<String>()
        loadedPaths.values.forEach { keep += it.name }
        GeoKind.entries.filter { it.assetName in names }.forEach { keep += marker(it).name }
        dir.listFiles()?.forEach { if (it.name !in keep) it.delete() }
    }

    companion object {
        private const val MARKER = ".src"
        private const val TMP = ".tmp"
        private const val MARKER_LINES = 3
        private const val SHA_DIGITS = 8
        private const val BUFFER_BYTES = 64 * 1024
        private val MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC)

        /** The metadata of `LoadGeoDB` ([GeoDbMetadata]) → [GeoDbState.Loaded]; the file is loaded even if it is malformed. */
        internal fun parseMeta(json: String): GeoDbState.Loaded {
            val meta = GeoDbMetadata.parseOrNull(json)
            return GeoDbState.Loaded(
                type = meta?.type?.take(MAX_TYPE).orEmpty(),
                month = meta?.buildEpoch?.let(::monthOf),
            )
        }

        /** UTC month of a `buildEpoch` (seconds); DB-IP builds its monthly release on the first day. */
        internal fun monthOf(epochSeconds: Long): String? =
            if (epochSeconds in 1..MAX_EPOCH) MONTH.format(Instant.ofEpochSecond(epochSeconds)) else null

        private const val MAX_TYPE = 128

        /** Year 9999: a larger value is not a date. */
        private const val MAX_EPOCH = 253_402_300_799L
    }
}
