package com.miswolf.app.separation

import com.miswolf.separation.SeparationThermalMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.ceil

/**
 * Normalized thermal severity levels mapped from OS thermal status 0..6 (DD-5 §6).
 */
enum class ThermalLevel {
    NORMAL,
    LIGHT,
    MODERATE,
    SEVERE,
    ;

    fun toSeparationThermalMode(): SeparationThermalMode? = when (this) {
        NORMAL -> SeparationThermalMode.NORMAL
        LIGHT -> SeparationThermalMode.LIGHT
        MODERATE, SEVERE -> null
    }

    companion object {
        /**
         * Maps Android PowerManager thermal status integers (0=NONE .. 6=SHUTDOWN)
         * to [ThermalLevel].
         */
        fun fromOsThermalStatus(osStatus: Int): ThermalLevel = when {
            osStatus <= 0 -> NORMAL
            osStatus == 1 -> LIGHT
            osStatus == 2 -> MODERATE
            else -> SEVERE
        }
    }
}

/**
 * Pure-JVM abstraction over OS thermal monitoring (`PowerManager.ThermalStatusListener`).
 */
interface ThermalStatusSource {
    fun currentStatus(): Int
    fun addListener(listener: (Int) -> Unit)
    fun removeListener(listener: (Int) -> Unit)
}

/**
 * Unified thermal governor with synchronous initial state capture, immediate degradation,
 * and epoch-guarded hysteresis recovery via coroutine [delay] (DD-5 §6).
 */
class ThermalGovernor(
    private val scope: CoroutineScope,
    private val thermalSource: ThermalStatusSource,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val lifecycleLock = Any()
    private val stateLock = Any()
    private val _thermalLevel = MutableStateFlow(ThermalLevel.NORMAL)
    val thermalLevel: StateFlow<ThermalLevel> = _thermalLevel.asStateFlow()

    private var registered: Boolean = false
    private var transitionEpoch: Long = 0L
    private var recoveryJob: Job? = null
    private var latestObservedLevel: ThermalLevel = ThermalLevel.NORMAL
    private var callbackReceivedEpoch: Long = 0L

    private val listener: (Int) -> Unit = { status ->
        onOsThermalStatusChanged(status, fromCallback = true)
    }

    /**
     * Registers the listener idempotently and immediately queries [ThermalStatusSource.currentStatus]
     * to deterministically initialize [thermalLevel]. Discards the initial reading if an OS callback
     * already arrived between listener registration and applying the initial status.
     */
    fun register() {
        synchronized(lifecycleLock) {
            if (registered) return
            val epochBeforeAdd = synchronized(stateLock) { callbackReceivedEpoch }
            thermalSource.addListener(listener)
            registered = true
            val initialStatus = thermalSource.currentStatus()
            val shouldApplyInitial = synchronized(stateLock) {
                callbackReceivedEpoch == epochBeforeAdd
            }
            if (shouldApplyInitial) {
                onOsThermalStatusChanged(initialStatus, fromCallback = false)
            }
        }
    }

    /**
     * Unregisters the listener and cancels any pending recovery cooldown coroutine.
     */
    fun unregister() {
        val jobToCancel: Job?
        synchronized(lifecycleLock) {
            val shouldUnregister = registered
            registered = false
            jobToCancel = synchronized(stateLock) {
                transitionEpoch += 1L
                val job = recoveryJob
                recoveryJob = null
                job
            }
            if (shouldUnregister) {
                thermalSource.removeListener(listener)
            }
        }
        jobToCancel?.cancel()
    }

    /**
     * Returns the inter-chunk cooldown duration required for the current [ThermalLevel].
     * Per DD-5 §6, [ThermalLevel.LIGHT] enforces `max(250ms, 20% of lastChunkDurationMs)`.
     */
    fun interChunkCooldownMs(lastChunkDurationMs: Long): Long {
        val clampedDuration = lastChunkDurationMs.coerceAtLeast(0L)
        return when (_thermalLevel.value) {
            ThermalLevel.LIGHT -> maxOf(LIGHT_MIN_COOLDOWN_MS, ceil(clampedDuration * LIGHT_COOLDOWN_RATIO).toLong())
            ThermalLevel.NORMAL,
            ThermalLevel.MODERATE,
            ThermalLevel.SEVERE,
            -> 0L
        }
    }

    internal fun onOsThermalStatusChanged(osStatus: Int, fromCallback: Boolean = false) {
        val incoming = ThermalLevel.fromOsThermalStatus(osStatus)
        val jobToCancel: Job?
        val scheduleNextEpoch: Long?

        synchronized(stateLock) {
            if (fromCallback) {
                callbackReceivedEpoch += 1L
            }
            latestObservedLevel = incoming
            val current = _thermalLevel.value

            when {
                incoming.ordinal > current.ordinal -> {
                    // Immediate degradation; cancel any pending recovery timer.
                    transitionEpoch += 1L
                    jobToCancel = recoveryJob
                    recoveryJob = null
                    _thermalLevel.value = incoming
                    scheduleNextEpoch = null
                }
                incoming.ordinal == current.ordinal -> {
                    // Condition reverted before recovery timer finished.
                    transitionEpoch += 1L
                    jobToCancel = recoveryJob
                    recoveryJob = null
                    scheduleNextEpoch = null
                }
                else -> {
                    // Recovery requested. If a timer is already running for the current level,
                    // keep it running so stepping down completes without resetting unnecessarily.
                    if (recoveryJob?.isActive == true) {
                        jobToCancel = null
                        scheduleNextEpoch = null
                    } else {
                        transitionEpoch += 1L
                        jobToCancel = recoveryJob
                        scheduleNextEpoch = transitionEpoch
                    }
                }
            }
        }

        jobToCancel?.cancel()

        if (scheduleNextEpoch != null) {
            val newJob = scope.launch {
                runRecoveryLoop(expectedEpoch = scheduleNextEpoch)
            }
            synchronized(stateLock) {
                if (transitionEpoch == scheduleNextEpoch) {
                    recoveryJob = newJob
                } else {
                    newJob.cancel()
                }
            }
        }
    }

    private suspend fun runRecoveryLoop(expectedEpoch: Long) {
        while (true) {
            val step = synchronized(stateLock) {
                if (transitionEpoch != expectedEpoch) return
                val current = _thermalLevel.value
                val observed = latestObservedLevel
                if (observed.ordinal >= current.ordinal) {
                    recoveryJob = null
                    return
                }
                nextRecoveryStep(current)
            } ?: return

            delayFn(step.cooldownMs)

            val continueStepping = synchronized(stateLock) {
                if (transitionEpoch != expectedEpoch) {
                    return@synchronized false
                }
                val observed = latestObservedLevel
                if (observed.ordinal >= _thermalLevel.value.ordinal) {
                    recoveryJob = null
                    return@synchronized false
                }
                _thermalLevel.value = step.targetLevel
                if (observed.ordinal < step.targetLevel.ordinal) {
                    true
                } else {
                    recoveryJob = null
                    false
                }
            }

            if (!continueStepping) return
        }
    }

    private data class RecoveryStep(
        val targetLevel: ThermalLevel,
        val cooldownMs: Long,
    )

    private fun nextRecoveryStep(current: ThermalLevel): RecoveryStep? = when (current) {
        ThermalLevel.SEVERE -> RecoveryStep(ThermalLevel.MODERATE, SEVERE_TO_MODERATE_COOLDOWN_MS)
        ThermalLevel.MODERATE -> RecoveryStep(ThermalLevel.LIGHT, MODERATE_TO_LIGHT_COOLDOWN_MS)
        ThermalLevel.LIGHT -> RecoveryStep(ThermalLevel.NORMAL, LIGHT_TO_NORMAL_COOLDOWN_MS)
        ThermalLevel.NORMAL -> null
    }

    companion object {
        const val LIGHT_TO_NORMAL_COOLDOWN_MS: Long = 45_000L
        const val MODERATE_TO_LIGHT_COOLDOWN_MS: Long = 45_000L
        const val SEVERE_TO_MODERATE_COOLDOWN_MS: Long = 60_000L
        const val LIGHT_MIN_COOLDOWN_MS: Long = 250L
        const val LIGHT_COOLDOWN_RATIO: Double = 0.20
    }
}
