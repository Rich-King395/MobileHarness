package org.mobileharness.app.platform

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayCaptureSettlingTest {
    @Test fun normalRefreshRatesReceiveTheMinimumSettlingInterval() {
        for (rate in listOf(60f, 90f, 120f, 144f, 240f)) {
            assertEquals(50L, OverlayCaptureSettling.durationMs(rate))
        }
    }

    @Test fun slowerRefreshRatesRoundTwoPeriodsUpWithinTheBound() {
        assertEquals(67L, OverlayCaptureSettling.durationMs(30f))
        assertEquals(84L, OverlayCaptureSettling.durationMs(24f))
        assertEquals(200L, OverlayCaptureSettling.durationMs(10f))
    }

    @Test fun missingAndInvalidRefreshRatesUseTheSameFiniteFallback() {
        for (rate in listOf(null, 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, 1f, 241f)) {
            assertEquals(50L, OverlayCaptureSettling.durationMs(rate))
        }
    }

    @Test fun settlingCompletesAtTheScheduledBoundary() = runTest {
        var ready = false
        val job = launch {
            OverlayCaptureSettling.await(60f)
            ready = true
        }
        runCurrent()
        advanceTimeBy(49)
        runCurrent()
        assertFalse(ready)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(ready)
        job.join()
    }

    @Test fun cancellationDuringSettlingCannotReachTheCaptureContinuation() = runTest {
        var captureRequests = 0
        val job = launch {
            OverlayCaptureSettling.await(60f)
            captureRequests++
        }
        runCurrent()
        advanceTimeBy(25)
        job.cancelAndJoin()
        advanceUntilIdle()
        assertEquals(0, captureRequests)
        assertTrue(job.isCancelled)
    }

    @Test fun cancellationAtTheDeadlineWinsBeforeTheContinuationRuns() = runTest {
        var captureRequests = 0
        val job = launch {
            OverlayCaptureSettling.await(60f)
            captureRequests++
        }
        runCurrent()
        advanceTimeBy(50)
        job.cancelAndJoin()
        runCurrent()
        assertEquals(0, captureRequests)
        assertTrue(job.isCancelled)
    }
}
