package com.miswolf.app.separation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.miswolf.separation.OrtSessionHolder
import java.util.concurrent.atomic.AtomicReference

/**
 * Exclusive lifecycle states for BD-2 audio vs. separation coordination (DD-5 §5).
 */
enum class ExclusivityState {
    IDLE,
    SEPARATING,
    PAUSING_FOR_AUDIO,
    AUDIO_ACTIVE,
}

/**
 * Explicit reason for pausing or stopping an active separation session (DD-5 §4).
 */
enum class PauseReason {
    USER_PAUSE,
    AUDIO_PREEMPT,
    THERMAL,
    TIMEOUT,
}

/**
 * Session-scoped pause control handle isolating `pauseSignal` per separation session.
 */
class SeparationSessionScope(
    val jobId: String,
    private val onPauseRequested: ((PauseReason) -> Unit)? = null,
) {
    val pauseSignal: AtomicBoolean = AtomicBoolean(false)
    val pauseReason: AtomicReference<PauseReason?> = AtomicReference(null)
    val activeNativeJobId: AtomicLong = AtomicLong(0L)
    val activeOrtHolder: AtomicReference<OrtSessionHolder?> = AtomicReference(null)

    /**
     * Marks this session for pause and records the first reason atomically.
     * Callers must invoke [notifyPauseRequested] outside the coordinator [Mutex].
     */
    internal fun markPaused(reason: PauseReason): Boolean {
        val firstReason = pauseReason.compareAndSet(null, reason)
        pauseSignal.set(true)
        return firstReason
    }

    internal fun notifyPauseRequested(reason: PauseReason) {
        onPauseRequested?.invoke(reason)
    }
}

sealed interface AudioStartResult {
    data object Started : AudioStartResult
    data object BusyPausing : AudioStartResult
}

sealed interface SeparationStartResult {
    data class Started(val sessionScope: SeparationSessionScope) : SeparationStartResult
    data object DeferredAudioActive : SeparationStartResult
    data object AlreadyRunning : SeparationStartResult
}

/**
 * Deadlock-free BD-2 exclusivity coordinator (DD-5 §5).
 *
 * Invariants:
 * - Single [Mutex] is held strictly for non-blocking state inspection, transitions,
 *   and [CompletableDeferred] registration.
 * - `withTimeoutOrNull(pauseTimeoutMs) { pauseCompleted.await() }` is always awaited
 *   after releasing [Mutex].
 * - Multiple concurrent [requestStartAudio] calls during [ExclusivityState.PAUSING_FOR_AUDIO]
 *   coalesce onto the single in-flight deferred.
 * - On timeout, state never transitions to [ExclusivityState.AUDIO_ACTIVE]; returns
 *   [AudioStartResult.BusyPausing] until a delayed [onSeparationStopped] transitions to [ExclusivityState.IDLE].
 */
class AudioSeparationExclusivityCoordinator(
    private val pauseTimeoutMs: Long = DEFAULT_PAUSE_TIMEOUT_MS,
    private val cancelNativeJob: (Long) -> Unit = {},
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(ExclusivityState.IDLE)
    val state: StateFlow<ExclusivityState> = _state.asStateFlow()

    private var activeSession: SeparationSessionScope? = null
    private var pauseCompleted: CompletableDeferred<Unit>? = null
    private var pendingSeparationRequested: Boolean = false

    init {
        require(pauseTimeoutMs > 0L) {
            "pauseTimeoutMs must be positive, got $pauseTimeoutMs"
        }
    }

    suspend fun requestStartSeparation(
        jobId: String,
        onPauseRequested: ((PauseReason) -> Unit)? = null,
    ): SeparationStartResult {
        return mutex.withLock {
            when (_state.value) {
                ExclusivityState.IDLE -> {
                    val session = SeparationSessionScope(jobId = jobId, onPauseRequested = onPauseRequested)
                    activeSession = session
                    pendingSeparationRequested = false
                    _state.value = ExclusivityState.SEPARATING
                    SeparationStartResult.Started(session)
                }
                ExclusivityState.AUDIO_ACTIVE -> {
                    pendingSeparationRequested = true
                    SeparationStartResult.DeferredAudioActive
                }
                ExclusivityState.SEPARATING,
                ExclusivityState.PAUSING_FOR_AUDIO,
                -> SeparationStartResult.AlreadyRunning
            }
        }
    }

    suspend fun requestStartAudio(): AudioStartResult {
        var sessionToPause: SeparationSessionScope? = null
        var shouldNotifyPause = false
        var nativeJobToCancel = 0L
        var deferredToAwait: CompletableDeferred<Unit>? = null

        val immediateResult: AudioStartResult? = mutex.withLock {
            when (_state.value) {
                ExclusivityState.IDLE -> {
                    _state.value = ExclusivityState.AUDIO_ACTIVE
                    return@withLock AudioStartResult.Started
                }
                ExclusivityState.AUDIO_ACTIVE -> {
                    return@withLock AudioStartResult.Started
                }
                ExclusivityState.SEPARATING -> {
                    val deferred = CompletableDeferred<Unit>()
                    pauseCompleted = deferred
                    _state.value = ExclusivityState.PAUSING_FOR_AUDIO
                    sessionToPause = activeSession
                    if (sessionToPause != null) {
                        shouldNotifyPause = sessionToPause!!.markPaused(PauseReason.AUDIO_PREEMPT)
                        nativeJobToCancel = sessionToPause!!.activeNativeJobId.get()
                    }
                    deferredToAwait = deferred
                    null
                }
                ExclusivityState.PAUSING_FOR_AUDIO -> {
                    val existing = pauseCompleted ?: CompletableDeferred<Unit>().also { pauseCompleted = it }
                    deferredToAwait = existing
                    null
                }
            }
        }

        if (immediateResult != null) {
            return immediateResult
        }

        try {
            if (nativeJobToCancel != 0L) {
                cancelNativeJob(nativeJobToCancel)
            }
        } finally {
            if (shouldNotifyPause) {
                sessionToPause?.notifyPauseRequested(PauseReason.AUDIO_PREEMPT)
            }
        }

        // Wait strictly outside Mutex to prevent deadlocks with onSeparationStopped().
        val completed = withTimeoutOrNull(pauseTimeoutMs) {
            deferredToAwait!!.await()
        }
        if (completed == null) {
            return AudioStartResult.BusyPausing
        }

        return mutex.withLock {
            when (_state.value) {
                ExclusivityState.IDLE -> {
                    _state.value = ExclusivityState.AUDIO_ACTIVE
                    AudioStartResult.Started
                }
                ExclusivityState.AUDIO_ACTIVE -> AudioStartResult.Started
                ExclusivityState.PAUSING_FOR_AUDIO,
                ExclusivityState.SEPARATING,
                -> AudioStartResult.BusyPausing
            }
        }
    }

    suspend fun onSeparationStopped() {
        val deferredToComplete: CompletableDeferred<Unit>? = mutex.withLock {
            val completedDeferred = pauseCompleted
            when (_state.value) {
                ExclusivityState.SEPARATING,
                ExclusivityState.PAUSING_FOR_AUDIO,
                -> {
                    activeSession = null
                    pauseCompleted = null
                    _state.value = ExclusivityState.IDLE
                    completedDeferred
                }
                ExclusivityState.IDLE,
                ExclusivityState.AUDIO_ACTIVE,
                -> null
            }
        }
        deferredToComplete?.complete(Unit)
    }

    suspend fun onAudioStopped() {
        mutex.withLock {
            if (_state.value == ExclusivityState.AUDIO_ACTIVE) {
                _state.value = ExclusivityState.IDLE
            }
        }
    }

    suspend fun hasPendingSeparationRequest(): Boolean = mutex.withLock {
        pendingSeparationRequested
    }

    suspend fun clearPendingSeparationRequest() {
        mutex.withLock {
            pendingSeparationRequested = false
        }
    }

    companion object {
        const val DEFAULT_PAUSE_TIMEOUT_MS: Long = 3_000L
    }
}
