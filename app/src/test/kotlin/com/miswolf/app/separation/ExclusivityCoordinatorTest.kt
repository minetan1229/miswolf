package com.miswolf.app.separation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ExclusivityCoordinatorTest {

    @Test
    fun requestStartAudioDuringSeparatingAwaitsWithoutDeadlockAndTransitionsToAudioActive() = runBlocking {
        val cancelledNativeJobIds = mutableListOf<Long>()
        val coordinator = AudioSeparationExclusivityCoordinator(
            pauseTimeoutMs = 2_000L,
            cancelNativeJob = { id -> cancelledNativeJobIds.add(id) },
        )
        val pauseNotified = CompletableDeferred<PauseReason>()

        val sepStart = coordinator.requestStartSeparation("job_1") { reason ->
            pauseNotified.complete(reason)
        }
        assertTrue(sepStart is SeparationStartResult.Started)
        val session = (sepStart as SeparationStartResult.Started).sessionScope
        session.activeNativeJobId.set(77L)
        assertEquals(ExclusivityState.SEPARATING, coordinator.state.value)

        val audioJob = async(Dispatchers.Default) {
            coordinator.requestStartAudio()
        }

        val reason = withTimeout(1_000L) { pauseNotified.await() }
        assertEquals(PauseReason.AUDIO_PREEMPT, reason)
        assertEquals(ExclusivityState.PAUSING_FOR_AUDIO, coordinator.state.value)
        assertTrue(session.pauseSignal.get())
        assertEquals(PauseReason.AUDIO_PREEMPT, session.pauseReason.get())
        assertEquals(listOf(77L), cancelledNativeJobIds)

        // Must not deadlock against the awaiting requestStartAudio().
        coordinator.onSeparationStopped()

        val result = withTimeout(1_000L) { audioJob.await() }
        assertEquals(AudioStartResult.Started, result)
        assertEquals(ExclusivityState.AUDIO_ACTIVE, coordinator.state.value)
    }

    @Test
    fun concurrentRequestStartAudioCallsCoalesceWithoutDuplicatePause() = runBlocking {
        val cancelCalls = AtomicInteger(0)
        val pauseCalls = AtomicInteger(0)
        val pauseEntered = CompletableDeferred<Unit>()
        val coordinator = AudioSeparationExclusivityCoordinator(
            pauseTimeoutMs = 2_000L,
            cancelNativeJob = { cancelCalls.incrementAndGet() },
        )

        val start = coordinator.requestStartSeparation("job_coalesce") {
            pauseCalls.incrementAndGet()
            pauseEntered.complete(Unit)
        }
        assertTrue(start is SeparationStartResult.Started)
        (start as SeparationStartResult.Started).sessionScope.activeNativeJobId.set(123L)

        val firstAudio = async(Dispatchers.Default) { coordinator.requestStartAudio() }
        withTimeout(1_000L) { pauseEntered.await() }
        assertEquals(ExclusivityState.PAUSING_FOR_AUDIO, coordinator.state.value)

        // Issue two more concurrent requests while already PAUSING_FOR_AUDIO.
        val secondAudio = async(Dispatchers.Default) { coordinator.requestStartAudio() }
        val thirdAudio = async(Dispatchers.Default) { coordinator.requestStartAudio() }
        yield()

        assertEquals(ExclusivityState.PAUSING_FOR_AUDIO, coordinator.state.value)
        assertEquals(1, pauseCalls.get())
        assertEquals(1, cancelCalls.get())

        coordinator.onSeparationStopped()

        assertEquals(AudioStartResult.Started, withTimeout(1_000L) { firstAudio.await() })
        assertEquals(AudioStartResult.Started, withTimeout(1_000L) { secondAudio.await() })
        assertEquals(AudioStartResult.Started, withTimeout(1_000L) { thirdAudio.await() })
        assertEquals(ExclusivityState.AUDIO_ACTIVE, coordinator.state.value)
        assertEquals(1, pauseCalls.get())
        assertEquals(1, cancelCalls.get())
    }

    @Test
    fun timeoutReturnsBusyPausingNeverEntersAudioActiveAndLateStopRestoresIdle() = runBlocking {
        val coordinator = AudioSeparationExclusivityCoordinator(pauseTimeoutMs = 80L)
        val start = coordinator.requestStartSeparation("job_timeout")
        assertTrue(start is SeparationStartResult.Started)

        val audioResult = coordinator.requestStartAudio()
        assertEquals(AudioStartResult.BusyPausing, audioResult)
        // Crucial invariant: MUST NEVER transition to AUDIO_ACTIVE after timeout.
        assertEquals(ExclusivityState.PAUSING_FOR_AUDIO, coordinator.state.value)

        // Delayed separation stop should cleanly recover state to IDLE.
        coordinator.onSeparationStopped()
        assertEquals(ExclusivityState.IDLE, coordinator.state.value)
    }

    @Test
    fun requestStartSeparationDuringAudioActiveReturnsDeferredAudioActive() = runBlocking {
        val coordinator = AudioSeparationExclusivityCoordinator()
        assertEquals(AudioStartResult.Started, coordinator.requestStartAudio())
        assertEquals(ExclusivityState.AUDIO_ACTIVE, coordinator.state.value)
        assertFalse(coordinator.hasPendingSeparationRequest())

        val sepResult = coordinator.requestStartSeparation("job_deferred")
        assertEquals(SeparationStartResult.DeferredAudioActive, sepResult)
        assertTrue(coordinator.hasPendingSeparationRequest())
        assertEquals(ExclusivityState.AUDIO_ACTIVE, coordinator.state.value)

        coordinator.onAudioStopped()
        assertEquals(ExclusivityState.IDLE, coordinator.state.value)
        coordinator.clearPendingSeparationRequest()
        assertFalse(coordinator.hasPendingSeparationRequest())
    }
}
