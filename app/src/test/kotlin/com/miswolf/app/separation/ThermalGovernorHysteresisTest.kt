package com.miswolf.app.separation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ThermalGovernorHysteresisTest {

    @Test
    fun registerSynchronouslyCapturesInitialStatusAndIsIdempotent() = runBlocking {
        val source = FakeThermalStatusSource(initialStatus = 2) // MODERATE
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val governor = ThermalGovernor(scope = scope, thermalSource = source)
            governor.register()
            assertEquals(ThermalLevel.MODERATE, governor.thermalLevel.value)
            assertEquals(1, source.listenerCount)
            assertEquals(1, source.currentStatusCalls)

            // Duplicate register() must be a no-op.
            governor.register()
            assertEquals(1, source.listenerCount)
            assertEquals(1, source.currentStatusCalls)

            governor.unregister()
            assertEquals(0, source.listenerCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun degradationTransitionsImmediatelyAcrossAllLevels() = runBlocking {
        val source = FakeThermalStatusSource(initialStatus = 0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val governor = ThermalGovernor(scope = scope, thermalSource = source)
            governor.register()
            assertEquals(ThermalLevel.NORMAL, governor.thermalLevel.value)

            source.emit(1)
            assertEquals(ThermalLevel.LIGHT, governor.thermalLevel.value)

            source.emit(2)
            assertEquals(ThermalLevel.MODERATE, governor.thermalLevel.value)

            source.emit(3)
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)

            // Higher OS statuses (4=CRITICAL, 5=EMERGENCY, 6=SHUTDOWN) remain SEVERE.
            source.emit(6)
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)

            governor.unregister()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun recoveryCooldownsFollowExactDurationsAndEpochGuardsStaleTimers() = runBlocking {
        val source = FakeThermalStatusSource(initialStatus = 3) // SEVERE
        val clock = ControlledDelayClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val governor = ThermalGovernor(
                scope = scope,
                thermalSource = source,
                delayFn = clock::awaitDelay,
            )
            governor.register()
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)

            // Trigger full recovery request SEVERE -> NORMAL (0).
            source.emit(0)

            // Step 1: SEVERE -> MODERATE requires 60,000ms.
            val wait1 = clock.awaitNextWait()
            assertEquals(ThermalGovernor.SEVERE_TO_MODERATE_COOLDOWN_MS, wait1.durationMs)
            assertEquals(60_000L, wait1.durationMs)
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)

            // Re-degrade while timer is pending; stale completion must be suppressed by transitionEpoch.
            source.emit(3)
            wait1.release()
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)

            // Now recover cleanly step by step: SEVERE -> MODERATE (60s) -> LIGHT (45s) -> NORMAL (45s).
            source.emit(0)

            val severeWait = clock.awaitNextWait()
            assertEquals(60_000L, severeWait.durationMs)
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)
            severeWait.release()
            assertEquals(ThermalLevel.MODERATE, governor.thermalLevel.value)

            val moderateWait = clock.awaitNextWait()
            assertEquals(45_000L, moderateWait.durationMs)
            assertEquals(ThermalLevel.MODERATE, governor.thermalLevel.value)
            moderateWait.release()
            assertEquals(ThermalLevel.LIGHT, governor.thermalLevel.value)

            val lightWait = clock.awaitNextWait()
            assertEquals(45_000L, lightWait.durationMs)
            assertEquals(ThermalLevel.LIGHT, governor.thermalLevel.value)
            lightWait.release()
            assertEquals(ThermalLevel.NORMAL, governor.thermalLevel.value)

            governor.unregister()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun interChunkCooldownMsEnforcesLightFormulaMax250Or20Pct() = runBlocking {
        val source = FakeThermalStatusSource(initialStatus = 0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val governor = ThermalGovernor(scope = scope, thermalSource = source)
            governor.register()

            assertEquals(0L, governor.interChunkCooldownMs(2_000L))

            source.emit(1) // LIGHT
            assertEquals(250L, governor.interChunkCooldownMs(0L))
            assertEquals(250L, governor.interChunkCooldownMs(500L))
            assertEquals(250L, governor.interChunkCooldownMs(1_250L))
            assertEquals(251L, governor.interChunkCooldownMs(1_251L))
            assertEquals(400L, governor.interChunkCooldownMs(2_000L))

            source.emit(2) // MODERATE
            assertEquals(0L, governor.interChunkCooldownMs(2_000L))

            source.emit(3) // SEVERE
            assertEquals(0L, governor.interChunkCooldownMs(2_000L))

            governor.unregister()
        } finally {
            scope.cancel()
        }
    }

    private class FakeThermalStatusSource(initialStatus: Int) : ThermalStatusSource {
        @Volatile
        private var status: Int = initialStatus
        private val listeners = CopyOnWriteArrayList<(Int) -> Unit>()
        var currentStatusCalls: Int = 0
            private set

        val listenerCount: Int
            get() = listeners.size

        override fun currentStatus(): Int {
            currentStatusCalls += 1
            return status
        }

        override fun addListener(listener: (Int) -> Unit) {
            listeners.add(listener)
        }

        override fun removeListener(listener: (Int) -> Unit) {
            listeners.remove(listener)
        }

        fun emit(newStatus: Int) {
            status = newStatus
            for (listener in listeners) {
                listener(newStatus)
            }
        }
    }

    private class ControlledDelayClock {
        class PendingWait(
            val durationMs: Long,
            private val gate: CompletableDeferred<Unit>,
        ) {
            fun release() {
                gate.complete(Unit)
            }
        }

        private val lock = Any()
        private val queue = ArrayDeque<PendingWait>()
        private val waiters = ArrayDeque<CompletableDeferred<PendingWait>>()

        suspend fun awaitDelay(durationMs: Long) {
            val gate = CompletableDeferred<Unit>()
            val pending = PendingWait(durationMs, gate)
            val waiterToNotify: CompletableDeferred<PendingWait>?
            synchronized(lock) {
                if (waiters.isNotEmpty()) {
                    waiterToNotify = waiters.removeFirst()
                } else {
                    queue.addLast(pending)
                    waiterToNotify = null
                }
            }
            waiterToNotify?.complete(pending)
            gate.await()
        }

        suspend fun awaitNextWait(): PendingWait {
            val existing: PendingWait?
            val waiter: CompletableDeferred<PendingWait>?
            synchronized(lock) {
                if (queue.isNotEmpty()) {
                    existing = queue.removeFirst()
                    waiter = null
                } else {
                    existing = null
                    waiter = CompletableDeferred<PendingWait>().also { waiters.addLast(it) }
                }
            }
            return existing ?: withTimeout(1_000L) {
                assertTrue(waiter != null)
                waiter!!.await()
            }
        }
    }
}
