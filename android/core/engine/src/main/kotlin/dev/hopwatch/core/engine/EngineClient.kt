// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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

    /** `start` returned an error. The engine has already closed the fd. */
    public data object Failed : StartResult
}

/**
 * Safe wrapper around [EngineBinding] (docs/ENGINE_API.md, api.1):
 * - every blocking call runs on [ioDispatcher], never on the caller's thread;
 * - [start] and [stop] are serialised by a mutex;
 * - the API level is checked **before** the TUN is opened, so a detached fd is
 *   always handed to the engine (which then owns and closes it);
 * - events are only enqueued on the Go thread that delivers them; decoding and
 *   the reaction to a fatal error (calling `stop()`) happen on [ioDispatcher].
 *
 * [scope] must outlive any single VPN session (process scope): the event
 * consumer runs in it.
 */
public class EngineClient(
    private val binding: EngineBinding,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    // Guarded by mutex. Bumped by start and stop: events of an older run are ignored.
    private var runId = 0L

    private val _state = MutableStateFlow<EngineState>(EngineState.Stopped)
    public val state: StateFlow<EngineState> = _state.asStateFlow()

    // Unlimited: in api.1 only engine_error goes through here, and a fatal
    // error must never be dropped. Revisit with the flow events of M1.
    private val batches = Channel<Batch>(Channel.UNLIMITED)

    init {
        scope.launch(ioDispatcher) {
            for (batch in batches) handle(batch)
        }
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
                val raw = readVersion() ?: return@withLock StartResult.Unavailable
                if (EngineVersion.parse(raw)?.isCompatible != true) {
                    return@withLock StartResult.Incompatible(raw)
                }
                val fd = openTun() ?: return@withLock StartResult.TunUnavailable
                val id = ++runId
                try {
                    // Owns fd from here on, also when it throws.
                    binding.start(fd, config.toJson(), controller, Sink(id))
                } catch (_: EngineException) {
                    _state.value = EngineState.Stopped
                    return@withLock StartResult.Failed
                }
                _state.value = EngineState.Running(id)
                StartResult.Started(id)
            }
        }

    /** Stops the engine. Idempotent; safe to call after a fatal error. */
    public suspend fun stop() {
        withContext(ioDispatcher) {
            mutex.withLock {
                runId++
                stopQuietly()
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

    /** Current counters, or null when the engine is not running or the JSON is malformed. */
    public suspend fun stats(): EngineStats? =
        withContext(ioDispatcher) {
            if (_state.value !is EngineState.Running) null else EngineStats.parseOrNull(binding.stats())
        }

    public fun isRunning(): Boolean = _state.value is EngineState.Running && binding.isRunning()

    private fun readVersion(): String? =
        try {
            binding.version()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            // UnsatisfiedLinkError / ExceptionInInitializerError from System.loadLibrary.
            null
        }

    private fun stopQuietly() {
        try {
            binding.stop()
        } catch (_: EngineException) {
            // Stop only fails on a teardown timeout; the engine is gone either way.
        }
    }

    private suspend fun handle(batch: Batch) {
        val fatal = EngineEvents.decode(batch.payload).filterIsInstance<EngineError>().firstOrNull { it.fatal }
        if (fatal == null) return
        mutex.withLock {
            if (batch.runId != runId || _state.value !is EngineState.Running) return@withLock
            // The engine already stopped itself; stop() finishes the teardown.
            stopQuietly()
            _state.value = EngineState.Failed(batch.runId, fatal.code)
        }
    }

    private class Batch(
        val runId: Long,
        val payload: ByteArray,
    )

    // Called on Go threads: enqueue only (docs/ENGINE_API.md).
    private inner class Sink(
        private val id: Long,
    ) : EngineEventSink {
        override fun onEvents(payload: ByteArray) {
            batches.trySend(Batch(id, payload))
        }
    }
}
