// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** Lifecycle of the engine as seen by the app. */
public sealed interface EngineState {
    public data object Stopped : EngineState

    /** [runId] identifies one `start`; it lets callers ignore a stale failure. */
    public data class Running(
        public val runId: Long,
    ) : EngineState

    /**
     * The engine stopped by itself after a fatal `engine_error` (TUN failure).
     * The client has already called `stop()` (idempotent) off the callback thread.
     */
    public data class Failed(
        public val runId: Long,
        public val code: EngineErrorCode,
    ) : EngineState
}

/** Outcome of [EngineClient.start]. */
public sealed interface StartResult {
    public data class Started(
        public val runId: Long,
    ) : StartResult

    /** The engine speaks another API level; the TUN was never opened. */
    public data class Incompatible(
        public val engineVersion: String,
    ) : StartResult

    /** `libgojni.so` could not be loaded or `version()` failed; the TUN was never opened. */
    public data object Unavailable : StartResult

    /** `openTun` returned null (consent revoked, `establish()` failed). */
    public data object TunUnavailable : StartResult

    /** `start` returned an error (or a run is still live). The engine has closed any fd it got. */
    public data object Failed : StartResult
}

/**
 * Receives the decoded engine events (docs/plans/M1.md, P7a; the ingestor of
 * P8a). Every call comes from one coroutine of [EngineClient], in engine
 * order, so an implementation needs no lock of its own for its state.
 *
 * A slow consumer slows the engine down (backpressure, ADR-040) and loses
 * nothing. It must never call [EngineClient.start] or [EngineClient.stop]:
 * `stop()` waits for the consumer to drain the last payloads of the run.
 */
public interface EngineEventConsumer {
    /** The known, well-formed events of one payload of run [runId]; never empty. */
    public suspend fun consume(
        runId: Long,
        events: List<EngineEvent>,
    )

    /**
     * Every event of [runId] has been passed to [consume]: the engine
     * returned from `Stop` (asked by the app or after a fatal error). Later
     * payloads of that run are dropped (ADR-068). Not called for a run
     * whose `start` failed.
     */
    public suspend fun runEnded(runId: Long) {}
}

/** Counters of the event pipeline, for `dumpsys` (never addresses or names). */
public data class EventPipelineStats(
    /** Payloads of a live run that were decoded (also those with no known event). */
    public val payloads: Long,
    public val events: Long,
    /** `onEvents` calls that found the channel full and blocked the Go thread. */
    public val blockedSends: Long,
    /** Payloads of a run that had already ended (finding 14 of docs/plans/M1.md §13), dropped. */
    public val stalePayloads: Long,
    /** Exceptions thrown by the [EngineEventConsumer]; the payload is lost, the pipeline goes on. */
    public val consumerErrors: Long,
)

/**
 * Safe wrapper around [EngineBinding] (docs/ENGINE_API.md, api.2):
 * - every blocking call runs on [ioDispatcher], never on the caller's thread;
 * - [start] and [stop] are serialised by a mutex;
 * - the API level is checked **before** the TUN is opened, so a detached fd is
 *   always handed to the engine (which then owns and closes it);
 * - events go through a channel of [CHANNEL_CAPACITY] payloads (ADR-040). The
 *   Go thread only enqueues: `trySend`, and when the channel is full a
 *   blocking `send`, which slows the engine's batcher down (its own queue then
 *   absorbs the burst, and counts what it drops in `eventsDropped`);
 * - one consumer coroutine on [ioDispatcher] decodes the payloads and hands
 *   them to [consumer]. It never takes the mutex, so `stop()` (which holds it
 *   while Go delivers the last `flow_close(stop)` payload) cannot deadlock;
 * - a fatal `engine_error` stops the engine in a separate coroutine;
 * - payloads of a run that has ended are dropped, also when they arrive after
 *   a `Stop` that timed out and a new `Start` (ADR-068).
 *
 * [scope] must outlive any single VPN session (process scope): the event
 * consumer runs in it.
 */
public class EngineClient(
    private val binding: EngineBinding,
    private val scope: CoroutineScope,
    private val consumer: EngineEventConsumer,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    // Guarded by mutex. Ids are never reused, so a smaller id is an older run.
    private var lastRunId = 0L

    // Guarded by mutex. The run whose engine has not been stopped yet; 0 when none.
    private var liveRunId = 0L

    // Highest run whose Stop has returned. Written under the mutex, read on Go
    // threads: a payload of this run or an older one is late and dropped.
    @Volatile
    private var endedRunId = 0L

    private val _state = MutableStateFlow<EngineState>(EngineState.Stopped)
    public val state: StateFlow<EngineState> = _state.asStateFlow()

    private val items = Channel<Item>(CHANNEL_CAPACITY)

    private val payloads = AtomicLong()
    private val events = AtomicLong()
    private val blockedSends = AtomicLong()
    private val stalePayloads = AtomicLong()
    private val consumerErrors = AtomicLong()

    init {
        scope.launch(ioDispatcher) { consumeLoop() }
    }

    /**
     * Checks the engine API level, then calls [openTun] (which establishes the
     * TUN and returns a **detached** fd, or null) and starts the engine on it.
     * [openTun] must not throw.
     */
    public suspend fun start(
        config: EngineConfig,
        controller: EngineController,
        openTun: () -> Int?,
    ): StartResult =
        withContext(ioDispatcher) {
            mutex.withLock {
                // A stop() requested meanwhile may already have run: never open the TUN then.
                currentCoroutineContext().ensureActive()
                // Never a second TUN while the engine still owns one.
                if (liveRunId != 0L) return@withLock StartResult.Failed
                val raw = readVersion() ?: return@withLock StartResult.Unavailable
                if (EngineVersion.parse(raw)?.isCompatible != true) {
                    return@withLock StartResult.Incompatible(raw)
                }
                val fd = openTun() ?: return@withLock StartResult.TunUnavailable
                val id = ++lastRunId
                try {
                    // Owns fd from here on, also when it throws. A failed Start
                    // never calls the sink.
                    binding.start(fd, config.toJson(), controller, Sink(id))
                } catch (_: EngineException) {
                    _state.value = EngineState.Stopped
                    return@withLock StartResult.Failed
                }
                liveRunId = id
                _state.value = EngineState.Running(id)
                StartResult.Started(id)
            }
        }

    /** Stops the engine. Idempotent; safe to call after a fatal error. */
    public suspend fun stop() {
        withContext(ioDispatcher) {
            mutex.withLock {
                stopEngineAndEndRun()
                if (_state.value is EngineState.Running) _state.value = EngineState.Stopped
            }
        }
    }

    /** Resets every upstream connection (the underlying network changed). No-op when stopped. */
    public suspend fun onNetworkChanged() {
        withContext(ioDispatcher) {
            if (_state.value !is EngineState.Running) return@withContext
            try {
                binding.onNetworkChanged()
            } catch (_: EngineException) {
                // Nothing to recover: the next connections use the new network anyway.
            }
        }
    }

    /**
     * Changes the DNS servers or the update interval of the running engine
     * (call it before [onNetworkChanged] when the network changes). Returns
     * false if the engine rejected a value (its config is unchanged). A no-op
     * returning true when stopped.
     */
    public suspend fun updateConfig(update: EngineConfigUpdate): Boolean =
        withContext(ioDispatcher) {
            try {
                binding.updateConfig(update.toJson())
                true
            } catch (_: EngineException) {
                false
            }
        }

    /**
     * Loads a GeoIP database ([kind] `country` or `asn`) in the process-wide
     * registry, or unloads it with an empty [path]. Returns the metadata JSON,
     * or null if the engine refused the file or could not be loaded.
     */
    public suspend fun loadGeoDb(
        kind: String,
        path: String,
    ): String? =
        withContext(ioDispatcher) {
            nativeCall { binding.loadGeoDb(kind, path) }
        }

    /** Batch GeoIP lookup (JSON array of IP literals → JSON array); `[]` if the engine is unavailable. */
    public suspend fun lookupGeo(ipsJson: String): String =
        withContext(ioDispatcher) {
            nativeCall { binding.lookupGeo(ipsJson) } ?: "[]"
        }

    /** Current counters, or null when the engine is not running or the JSON is malformed. */
    public suspend fun stats(): EngineStats? =
        withContext(ioDispatcher) {
            if (_state.value !is EngineState.Running) null else EngineStats.parseOrNull(binding.stats())
        }

    public fun isRunning(): Boolean = _state.value is EngineState.Running && binding.isRunning()

    /** Snapshot of the event pipeline counters; callable from any thread. */
    public fun pipelineStats(): EventPipelineStats =
        EventPipelineStats(
            payloads = payloads.get(),
            events = events.get(),
            blockedSends = blockedSends.get(),
            stalePayloads = stalePayloads.get(),
            consumerErrors = consumerErrors.get(),
        )

    private fun readVersion(): String? = nativeCall { binding.version() }

    private inline fun <T> nativeCall(block: () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            // UnsatisfiedLinkError / ExceptionInInitializerError from System.loadLibrary.
            null
        }

    /**
     * Under the mutex. When `Stop` returns, the engine has delivered every
     * event of the run (or gave up after its timeout): the end marker goes
     * into the channel behind them, so the consumer sees the whole run first.
     */
    private suspend fun stopEngineAndEndRun() {
        try {
            binding.stop()
        } catch (_: EngineException) {
            // Stop only fails on a teardown timeout; the engine is gone either
            // way, but its batcher may still call the sink: endedRunId drops that.
        }
        val id = liveRunId
        if (id == 0L) return
        liveRunId = 0L
        endedRunId = id
        // Must reach the consumer even if the caller is cancelled meanwhile.
        withContext(NonCancellable) { items.send(Item.End(id)) }
    }

    private suspend fun consumeLoop() {
        // Highest run whose end marker was consumed: its later payloads are late.
        var ended = 0L
        for (item in items) {
            when (item) {
                is Item.End -> {
                    ended = maxOf(ended, item.runId)
                    deliver { consumer.runEnded(item.runId) }
                }

                is Item.Batch -> {
                    if (item.runId <= ended) stalePayloads.incrementAndGet() else handle(item)
                }
            }
        }
    }

    private suspend fun handle(batch: Item.Batch) {
        val decoded = EngineEvents.decode(batch.payload)
        payloads.incrementAndGet()
        events.addAndGet(decoded.size.toLong())
        decoded
            .firstOrNull { it is EngineError && it.fatal }
            ?.let { onFatal(batch.runId, (it as EngineError).code) }
        if (decoded.isNotEmpty()) deliver { consumer.consume(batch.runId, decoded) }
    }

    /**
     * The engine has already stopped itself and is delivering the last
     * `flow_close(stop)` events: stop it in another coroutine, so that this
     * consumer keeps draining while `stop()` waits for the engine.
     */
    private fun onFatal(
        runId: Long,
        code: EngineErrorCode,
    ) {
        scope.launch(ioDispatcher) {
            mutex.withLock {
                if (runId != liveRunId) return@withLock
                stopEngineAndEndRun()
                _state.value = EngineState.Failed(runId, code)
            }
        }
    }

    private inline fun deliver(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // One bad payload must not stop the pipeline: the Go thread would block forever.
            consumerErrors.incrementAndGet()
        }
    }

    private sealed interface Item {
        class Batch(
            val runId: Long,
            val payload: ByteArray,
        ) : Item

        class End(
            val runId: Long,
        ) : Item
    }

    // Called on one Go thread per run: enqueue only, never decode here.
    private inner class Sink(
        private val runId: Long,
    ) : EngineEventSink {
        override fun onEvents(payload: ByteArray) {
            if (runId <= endedRunId) {
                stalePayloads.incrementAndGet()
                return
            }
            val item = Item.Batch(runId, payload)
            if (items.trySend(item).isSuccess) return
            // Full: hold the engine's batcher until the consumer catches up (ADR-040).
            blockedSends.incrementAndGet()
            try {
                runBlocking { items.send(item) }
            } catch (_: ClosedSendChannelException) {
                // Never closed in practice.
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    public companion object {
        /** Payloads (up to 1000 events each) buffered between the Go thread and the consumer (ADR-040). */
        public const val CHANNEL_CAPACITY: Int = 16
    }
}
