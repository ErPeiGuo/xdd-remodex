package com.remodex.mobile.core.notification

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import java.io.IOException
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundSessionIdleTest {
    @Test fun fifteenMinutesInBackgroundSleepsOnceAndForegroundResumes() = runTest {
        val foreground = MutableStateFlow(true)
        val gate = BackgroundWorkGate()
        var sleeps = 0; var wakes = 0
        BackgroundSessionIdle(backgroundScope, foreground, gate,
            onSleep = { sleeps++ }, onWake = { wakes++ }, onFailure = { throw it })
        runCurrent()
        advanceTimeBy(30 * 60_000L); runCurrent()
        assertEquals(0, sleeps)
        foreground.value = false; runCurrent()
        advanceTimeBy(15 * 60_000L - 1); runCurrent()
        assertFalse(gate.isSleeping)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, sleeps); assertTrue(gate.isSleeping)
        advanceTimeBy(60 * 60_000L); runCurrent()
        assertEquals(1, sleeps)
        foreground.value = true; runCurrent()
        assertEquals(1, wakes); assertFalse(gate.isSleeping)
    }

    @Test fun foregroundResetsDeadlineAndTransferFinishesBeforeIdleTimerRestarts() = runTest {
        val foreground = MutableStateFlow(false)
        val gate = BackgroundWorkGate()
        var sleeps = 0
        BackgroundSessionIdle(backgroundScope, foreground, gate, 100,
            { sleeps++ }, {}, { throw it })
        runCurrent(); advanceTimeBy(99)
        foreground.value = true; runCurrent()
        advanceTimeBy(1000); assertEquals(0, sleeps)
        foreground.value = false; runCurrent()
        val finish = CompletableDeferred<Unit>()
        val transfer = launch { gate.withWork { finish.await() } }
        runCurrent(); advanceTimeBy(1000); runCurrent()
        assertEquals(0, sleeps)
        finish.complete(Unit); transfer.join(); runCurrent()
        advanceTimeBy(99); runCurrent(); assertEquals(0, sleeps)
        advanceTimeBy(1); runCurrent(); assertEquals(1, sleeps)
    }

    @Test fun foregroundWaitsForShutdownAndLateTransferWaitsForWake() = runTest {
        val foreground = MutableStateFlow(false)
        val gate = BackgroundWorkGate()
        val close = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        BackgroundSessionIdle(backgroundScope, foreground, gate, 10,
            { events += "closing"; close.await(); events += "closed" },
            { events += "wake" }, { throw it })
        runCurrent(); advanceTimeBy(10); runCurrent()
        val transfer = launch { gate.withWork { events += "transfer" } }
        runCurrent(); assertEquals(listOf("closing"), events)
        foreground.value = true; runCurrent()
        assertEquals(listOf("closing"), events)
        close.complete(Unit); runCurrent(); transfer.join()
        assertEquals(listOf("closing", "closed", "wake", "transfer"), events)
    }

    @Test fun transferFailureAndCancellationReleaseLeaseAndRetainOriginalErrors() = runTest {
        val gate = BackgroundWorkGate()
        val cause = IOException("source failed")
        val error = IOException("upload failed", cause).apply { addSuppressed(IOException("cleanup")) }
        assertSame(error, assertFailsWith<IOException> { gate.withWork { throw error } })
        assertSame(cause, error.cause); assertEquals("cleanup", error.suppressed.single().message)
        assertEquals(0, gate.active.value)
        val job = launch { gate.withWork { awaitCancellation() } }
        runCurrent(); assertEquals(1, gate.active.value)
        job.cancelAndJoin(); assertEquals(0, gate.active.value)
        assertTrue(gate.trySleep())
        var ran = false
        val waiting = launch { gate.withWork { ran = true } }
        runCurrent(); waiting.cancelAndJoin(); gate.wake(); runCurrent()
        assertFalse(ran); assertEquals(0, gate.active.value)
    }

    @Test fun sleepFailureIsReportedOnceWithoutAutomaticReconnectLoop() = runTest {
        val foreground = MutableStateFlow(false)
        val gate = BackgroundWorkGate()
        val error = IOException("cache write failed", IOException("disk unavailable"))
        val failures = mutableListOf<Exception>()
        var wakes = 0
        BackgroundSessionIdle(backgroundScope, foreground, gate, 10,
            { throw error }, { wakes++ }, { failures += it })
        runCurrent(); advanceTimeBy(1000); runCurrent()
        assertEquals(1, failures.size); assertSame(error, failures.single()); assertTrue(gate.isSleeping)
        assertEquals("disk unavailable", failures.single().cause?.message)
        foreground.value = true; runCurrent()
        assertEquals(1, wakes); assertFalse(gate.isSleeping)
    }
}
