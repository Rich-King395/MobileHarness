package org.mobileharness.app.measurement

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.platform.PngEncodingResult
import org.mobileharness.app.platform.PngEncodingRoute
import org.mobileharness.app.platform.PngEncodingStatus
import org.mobileharness.app.platform.PngFallbackReason

class DeploymentRouteObservationTest {
    @Test fun onlyFinalEncodedRouteCountsAndFailuresDoNotMasqueradeAsEncodedAttempts() {
        val receipt = DeploymentRouteObservation()
        receipt.record(encoded(PngEncodingRoute.SYSTEM_BASELINE))
        receipt.record(encoded(PngEncodingRoute.FAST_LOSSLESS))
        receipt.record(PngEncodingResult(PngEncodingRoute.SYSTEM_FALLBACK, PngEncodingStatus.ENCODED,
            PngFallbackReason.COLOR_SPACE, codecReturned = true, codecEncoded = true))
        receipt.record(PngEncodingResult(PngEncodingRoute.FAST_LOSSLESS, PngEncodingStatus.CANCELLED))
        receipt.record(PngEncodingResult(PngEncodingRoute.SYSTEM_BASELINE, PngEncodingStatus.FAILED))
        assertEquals(mapOf("SYSTEM_BASELINE" to 1, "FAST_LOSSLESS" to 1, "SYSTEM_FALLBACK" to 1, "NOT_ENCODED" to 2), receipt.snapshot())
    }

    @Test fun closeIsIdempotentAndLateRecordsCannotChangeFrozenCounts() {
        val receipt = DeploymentRouteObservation()
        receipt.record(encoded(PngEncodingRoute.SYSTEM_BASELINE))
        val before = receipt.snapshot()
        receipt.close(); receipt.close()
        assertFalse(receipt.isOpen)
        receipt.record(encoded(PngEncodingRoute.FAST_LOSSLESS))
        receipt.record(PngEncodingResult(PngEncodingRoute.FAST_LOSSLESS, PngEncodingStatus.CANCELLED))
        assertEquals(before, receipt.snapshot())
    }

    @Test fun detachedSnapshotsCannotRewriteInternalEvidence() {
        val receipt = DeploymentRouteObservation()
        receipt.record(encoded(PngEncodingRoute.FAST_LOSSLESS))
        @Suppress("UNCHECKED_CAST")
        val exported = receipt.snapshot() as MutableMap<String, Int>
        exported["FAST_LOSSLESS"] = 99
        exported["PRIVATE_CONTENT"] = 1
        assertEquals(mapOf("SYSTEM_BASELINE" to 0, "FAST_LOSSLESS" to 1, "SYSTEM_FALLBACK" to 0, "NOT_ENCODED" to 0), receipt.snapshot())
    }

    @Test fun anOldCaptureCallbackCannotWriteIntoItsClosedTrialOrTheNextTrial() {
        val previous = DeploymentRouteObservation()
        val callbackReady = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val callback = Thread {
            try {
                callbackReady.countDown()
                check(release.await(2, TimeUnit.SECONDS))
                previous.record(encoded(PngEncodingRoute.SYSTEM_BASELINE))
            } catch (error: Throwable) { failure.set(error) }
        }
        callback.start()
        try {
            assertTrue(callbackReady.await(2, TimeUnit.SECONDS))
            previous.close()
            val next = DeploymentRouteObservation()
            next.record(encoded(PngEncodingRoute.FAST_LOSSLESS))
            release.countDown()
            callback.join(2_000)
            assertFalse(callback.isAlive)
            assertNull(failure.get())
            assertTrue(previous.snapshot().values.all { it == 0 })
            assertEquals(1, next.snapshot()["FAST_LOSSLESS"])
            assertEquals(0, next.snapshot()["SYSTEM_BASELINE"])
        } finally {
            release.countDown()
            callback.join(2_000)
        }
    }

    @Test fun concurrentNumericCallbacksCannotLoseEncodedRouteCounts() {
        val receipt = DeploymentRouteObservation()
        val workers = List(4) { Thread { repeat(250) { receipt.record(encoded(PngEncodingRoute.FAST_LOSSLESS)) } } }
        workers.forEach(Thread::start)
        workers.forEach { it.join(2_000); assertFalse(it.isAlive) }
        receipt.close()
        assertEquals(1000, receipt.snapshot()["FAST_LOSSLESS"])
        assertEquals(0, receipt.snapshot()["NOT_ENCODED"])
    }

    private fun encoded(route: PngEncodingRoute) = PngEncodingResult(route, PngEncodingStatus.ENCODED,
        codecReturned = true, codecEncoded = true)
}
