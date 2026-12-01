package org.mobileharness.app.platform

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PngEncoderRouterTest {
    private class Operations : PngEncodingOperations {
        var eligibility: PngFallbackReason? = null
        var metadataCalls = 0
        var baselineCalls = 0
        var candidateCalls = 0
        var systemResult = true
        var fastResult = FastPngStatus.ENCODED
        var onMetadata: () -> Unit = {}
        var onSystem: () -> Unit = {}
        var onFast: (FastPngGuard) -> Unit = {}
        override fun unsupportedReason(): PngFallbackReason? {
            metadataCalls++; onMetadata(); return eligibility
        }
        override fun encodeSystem(): Boolean {
            baselineCalls++; onSystem(); return systemResult
        }
        override fun encodeFast(guard: FastPngGuard): FastPngStatus {
            candidateCalls++; onFast(guard); return fastResult
        }
    }

    @Test fun explicitSystemReferenceNeverTouchesCandidate() {
        val ops = Operations().apply { onMetadata = { error("Candidate metadata was evaluated") } }
        val result = PngEncoderRouter.encode(PngEncodingMode.SYSTEM_BASELINE, { false }, { false }, ops)
        assertEquals(PngEncodingRoute.SYSTEM_BASELINE, result.route)
        assertEquals(PngEncodingStatus.ENCODED, result.status)
        assertEquals(1, ops.baselineCalls)
        assertEquals(0, ops.metadataCalls)
        assertEquals(0, ops.candidateCalls)
    }

    @Test fun acceptedShippingDefaultUsesCandidateWhenSupported() {
        assertEquals(PngEncodingMode.FAST_LOSSLESS, PngEncodingDefaults.productionMode)
        val ops = Operations().apply { onSystem = { error("Unexpected system encoding") } }
        val result = PngEncoderRouter.encode(PngEncodingDefaults.productionMode, { false }, { false }, ops)
        assertEquals(PngEncodingRoute.FAST_LOSSLESS, result.route)
        assertEquals(PngEncodingStatus.ENCODED, result.status)
        assertEquals(1, ops.metadataCalls)
        assertEquals(1, ops.candidateCalls)
        assertEquals(0, ops.baselineCalls)
    }

    @Test fun explicitEligibleCandidateDoesNotRunSystem() {
        val ops = Operations()
        val result = run(ops)
        assertEquals(PngEncodingRoute.FAST_LOSSLESS, result.route)
        assertEquals(PngEncodingStatus.ENCODED, result.status)
        assertNull(result.fallbackReason)
        assertEquals(1, ops.candidateCalls)
        assertEquals(0, ops.baselineCalls)
    }

    @Test fun preflightUnsupportedReasonsAreExplicitAndRunOnlySystem() {
        for (reason in PngFallbackReason.entries.filter { it != PngFallbackReason.NATIVE_INPUT }) {
            val ops = Operations().apply { eligibility = reason }
            val result = run(ops)
            assertEquals(PngEncodingRoute.SYSTEM_FALLBACK, result.route)
            assertEquals(reason, result.fallbackReason)
            assertEquals(PngEncodingStatus.ENCODED, result.status)
            assertEquals(0, ops.candidateCalls)
            assertEquals(1, ops.baselineCalls)
        }
    }

    @Test fun nativeUnsupportedMayFallbackExactlyOnce() {
        val ops = Operations().apply { fastResult = FastPngStatus.UNSUPPORTED }
        val routes = mutableListOf<PngEncodingRoute>()
        val result = PngEncoderRouter.encode(PngEncodingMode.FAST_LOSSLESS, { false }, { false }, ops, routes::add)
        assertEquals(listOf(PngEncodingRoute.FAST_LOSSLESS, PngEncodingRoute.SYSTEM_FALLBACK), routes)
        assertEquals(PngFallbackReason.NATIVE_INPUT, result.fallbackReason)
        assertEquals(1, ops.candidateCalls)
        assertEquals(1, ops.baselineCalls)
    }

    @Test fun nativeFailureDoesNotBecomeHiddenSystemRetry() {
        val ops = Operations().apply { fastResult = FastPngStatus.FAILED }
        assertEquals(PngEncodingStatus.FAILED, run(ops).status)
        assertEquals(0, ops.baselineCalls)
    }

    @Test fun nativeCancellationDoesNotBecomeFallbackEvenWhenGuardIsCurrentlyFalse() {
        val ops = Operations().apply { fastResult = FastPngStatus.CANCELLED }
        assertEquals(PngEncodingStatus.CANCELLED, run(ops).status)
        assertEquals(0, ops.baselineCalls)
    }

    @Test fun invalidBeforeEntrySuppressesBothCodecsAndMetadata() {
        for (mode in PngEncodingMode.entries) {
            val ops = Operations()
            assertEquals(PngEncodingStatus.CANCELLED, PngEncoderRouter.encode(mode, { true }, { false }, ops).status)
            assertEquals(0, ops.metadataCalls + ops.baselineCalls + ops.candidateCalls)
        }
    }

    @Test fun invalidationDuringMetadataWinsBeforeCandidateOrFallback() {
        for (reason in listOf(null, PngFallbackReason.COLOR_SPACE)) {
            var invalid = false
            val ops = Operations().apply { eligibility = reason; onMetadata = { invalid = true } }
            assertEquals(PngEncodingStatus.CANCELLED, run(ops, { invalid }).status)
            assertEquals(0, ops.baselineCalls + ops.candidateCalls)
        }
    }

    @Test fun invalidationAfterNativeUnsupportedPreventsSystemRetry() {
        var invalid = false
        val ops = Operations().apply { fastResult = FastPngStatus.UNSUPPORTED; onFast = { invalid = true } }
        assertEquals(PngEncodingStatus.CANCELLED, run(ops, { invalid }).status)
        assertEquals(0, ops.baselineCalls)
    }

    @Test fun guardObservationIsStickyEvenIfSyntheticPredicateChangesBack() {
        var invalid = false
        val ops = Operations().apply {
            onFast = { guard ->
                invalid = true
                assertTrue(guard.isInvalid())
                invalid = false
                assertTrue(guard.isInvalid())
            }
        }
        assertEquals(PngEncodingStatus.CANCELLED, run(ops, { invalid }).status)
        assertEquals(0, ops.baselineCalls)
    }

    @Test fun outputRejectionPreventsPublicationOrFallback() {
        var rejected = false
        val ops = Operations().apply { fastResult = FastPngStatus.UNSUPPORTED; onFast = { rejected = true } }
        val result = PngEncoderRouter.encode(PngEncodingMode.FAST_LOSSLESS, { false }, { rejected }, ops)
        assertEquals(PngEncodingStatus.CANCELLED, result.status)
        assertEquals(0, ops.baselineCalls)
    }

    @Test fun systemFalseIsFailureUnlessOwnershipRetired() {
        val ops = Operations().apply { systemResult = false }
        assertEquals(PngEncodingStatus.FAILED, run(ops, mode = PngEncodingMode.SYSTEM_BASELINE).status)
        var invalid = false
        val retired = Operations().apply { systemResult = false; onSystem = { invalid = true } }
        assertEquals(PngEncodingStatus.CANCELLED, run(retired, { invalid }, PngEncodingMode.SYSTEM_BASELINE).status)
    }

    @Test fun completedEncodingKeepsRawSuccessWhenOwnershipRetiresAfterReturn() {
        for (mode in PngEncodingMode.entries) {
            var invalid = false
            val ops = Operations().apply {
                onSystem = { invalid = true }
                onFast = { invalid = true }
            }
            val result = run(ops, { invalid }, mode)
            assertEquals(PngEncodingStatus.CANCELLED, result.status)
            assertTrue(result.codecReturned)
            assertEquals(true, result.codecEncoded)
        }
    }

    @Test fun cancelledBeforeCodecAndUnsupportedFallbackDoNotInventAnEncodingReturn() {
        val early = run(Operations(), { true })
        assertFalse(early.codecReturned)
        assertNull(early.codecEncoded)
        var invalid = false
        val unsupported = Operations().apply {
            fastResult = FastPngStatus.UNSUPPORTED
            onFast = { invalid = true }
        }
        val stoppedFallback = run(unsupported, { invalid })
        assertEquals(PngEncodingStatus.CANCELLED, stoppedFallback.status)
        assertEquals(PngEncodingRoute.SYSTEM_FALLBACK, stoppedFallback.route)
        assertEquals(0, unsupported.baselineCalls)
        assertFalse(stoppedFallback.codecReturned)
        assertNull(stoppedFallback.codecEncoded)
    }

    @Test fun ioAndPredicateExceptionsPropagateUnchangedWithoutRetry() {
        val expected = IOException("SYNTHETIC_IO_FAILURE")
        val ops = Operations().apply { onFast = { throw expected } }
        try { run(ops); fail("Expected codec exception") } catch (actual: IOException) { assertSame(expected, actual) }
        assertEquals(0, ops.baselineCalls)
        val predicateFailure = IllegalStateException("SYNTHETIC_GUARD_FAILURE")
        try { run(Operations(), { throw predicateFailure }); fail("Expected guard exception") }
        catch (actual: IllegalStateException) { assertSame(predicateFailure, actual) }
    }

    @Test fun oneCompletionSnapshotFollowsTheActualRouteAndCodecReturn() {
        for ((mode, unsupported) in listOf(
            PngEncodingMode.SYSTEM_BASELINE to false,
            PngEncodingMode.FAST_LOSSLESS to false,
            PngEncodingMode.FAST_LOSSLESS to true,
        )) {
            val events = mutableListOf<String>()
            val completed = mutableListOf<PngEncodingResult>()
            val ops = Operations().apply {
                if (unsupported) fastResult = FastPngStatus.UNSUPPORTED
                onFast = {
                    assertEquals("FAST_LOSSLESS", events.last())
                    events.add("fast_call")
                }
                onSystem = {
                    assertEquals(if (mode == PngEncodingMode.SYSTEM_BASELINE) "SYSTEM_BASELINE" else "SYSTEM_FALLBACK", events.last())
                    events.add("system_call")
                }
            }
            val result = PngEncoderRouter.encode(mode, { false }, { false }, ops,
                routeSelected = { events.add(it.name) }, onCompleted = { completed.add(it); events.add("complete") })
            assertEquals(1, completed.size)
            assertSame(result, completed.single())
            assertEquals("complete", events.last())
            assertTrue(result.codecReturned)
            assertEquals(true, result.codecEncoded)
            assertFalse(result.controlledExceptionCaught)
            assertEquals(if (unsupported) PngEncodingRoute.SYSTEM_FALLBACK else
                if (mode == PngEncodingMode.SYSTEM_BASELINE) PngEncodingRoute.SYSTEM_BASELINE else PngEncodingRoute.FAST_LOSSLESS,
                result.route)
            assertEquals(if (mode == PngEncodingMode.SYSTEM_BASELINE || unsupported) 1 else 0, ops.baselineCalls)
            assertEquals(if (mode == PngEncodingMode.FAST_LOSSLESS) 1 else 0, ops.candidateCalls)
        }
    }

    @Test fun rejectedOutputExceptionCancelsWithoutInventingACodecReturn() {
        for (mode in PngEncodingMode.entries) {
            var rejected = false
            val completed = mutableListOf<PngEncodingResult>()
            val ops = Operations().apply {
                val cancel = { rejected = true; throw CapturePngCancelledIOException() }
                onSystem = cancel
                onFast = { cancel() }
            }
            val result = PngEncoderRouter.encode(mode, { false }, { rejected }, ops, onCompleted = completed::add)
            assertEquals(PngEncodingStatus.CANCELLED, result.status)
            assertFalse(result.codecReturned)
            assertNull(result.codecEncoded)
            assertTrue(result.controlledExceptionCaught)
            assertEquals(listOf(result), completed)
            assertEquals(if (mode == PngEncodingMode.SYSTEM_BASELINE) 1 else 0, ops.baselineCalls)
            assertEquals(if (mode == PngEncodingMode.FAST_LOSSLESS) 1 else 0, ops.candidateCalls)
        }
    }

    @Test fun nativeFalseAfterRejectedOutputPreservesItsActualReturn() {
        var rejected = false
        val ops = Operations().apply { systemResult = false; onSystem = { rejected = true } }
        val completed = mutableListOf<PngEncodingResult>()
        val result = PngEncoderRouter.encode(PngEncodingMode.SYSTEM_BASELINE, { false }, { rejected }, ops,
            onCompleted = completed::add)
        assertEquals(PngEncodingStatus.CANCELLED, result.status)
        assertTrue(result.codecReturned)
        assertEquals(false, result.codecEncoded)
        assertFalse(result.controlledExceptionCaught)
        assertEquals(listOf(result), completed)
        assertEquals(1, ops.baselineCalls)
    }

    @Test fun unexpectedExceptionsKeepTheirIdentityAndOneFailedCompletion() {
        val ordinaryFailure = IOException("SYNTHETIC_CODEC_FAILURE")
        val unownedCancellation = CapturePngCancelledIOException()
        for (failure in listOf(ordinaryFailure, unownedCancellation)) {
            val completed = mutableListOf<PngEncodingResult>()
            val ops = Operations().apply { onFast = { throw failure } }
            try {
                PngEncoderRouter.encode(PngEncodingMode.FAST_LOSSLESS, { false }, { false }, ops,
                    onCompleted = completed::add)
                fail("Unexpected exceptions must still propagate")
            } catch (actual: IOException) { assertSame(failure, actual) }
            assertEquals(1, completed.size)
            val result = completed.single()
            assertEquals(PngEncodingRoute.FAST_LOSSLESS, result.route)
            assertEquals(PngEncodingStatus.FAILED, result.status)
            assertFalse(result.codecReturned)
            assertNull(result.codecEncoded)
            assertFalse(result.controlledExceptionCaught)
            assertEquals(0, ops.baselineCalls)
        }
    }

    @Test fun failingUnsupportedFallbackReportsTheFinalSystemRouteWithoutRetry() {
        val expected = IOException("SYNTHETIC_FALLBACK_FAILURE")
        val completed = mutableListOf<PngEncodingResult>()
        val ops = Operations().apply {
            fastResult = FastPngStatus.UNSUPPORTED
            onSystem = { throw expected }
        }
        try {
            PngEncoderRouter.encode(PngEncodingMode.FAST_LOSSLESS, { false }, { false }, ops,
                onCompleted = completed::add)
            fail("Expected system fallback failure")
        } catch (actual: IOException) { assertSame(expected, actual) }
        val result = completed.single()
        assertEquals(PngEncodingRoute.SYSTEM_FALLBACK, result.route)
        assertEquals(PngFallbackReason.NATIVE_INPUT, result.fallbackReason)
        assertEquals(PngEncodingStatus.FAILED, result.status)
        assertFalse(result.codecReturned)
        assertNull(result.codecEncoded)
        assertEquals(1, ops.baselineCalls)
        assertEquals(1, ops.candidateCalls)
    }

    @Test fun ownerRetirementNeverRewritesTheActualCodecReturn() {
        val encoded = PngEncodingResult(PngEncodingRoute.SYSTEM_FALLBACK, PngEncodingStatus.ENCODED,
            PngFallbackReason.COLOR_SPACE, codecReturned = true, codecEncoded = true)
        assertSame(encoded, encoded.withOwnerInvalidated(false))
        val retired = encoded.withOwnerInvalidated(true)
        assertEquals(PngEncodingStatus.CANCELLED, retired.status)
        assertEquals(encoded.route, retired.route)
        assertEquals(encoded.fallbackReason, retired.fallbackReason)
        assertTrue(retired.codecReturned)
        assertEquals(true, retired.codecEncoded)
        assertSame(retired, retired.withOwnerInvalidated(true))
    }

    @Test fun completionObserverCannotChangeTheCodecResultOrItsOriginalFailure() {
        val observerFailure = IllegalStateException("SYNTHETIC_COMPLETION_OBSERVER_FAILURE")
        val result = PngEncoderRouter.encode(PngEncodingMode.SYSTEM_BASELINE, { false }, { false }, Operations(),
            onCompleted = { throw observerFailure })
        assertEquals(PngEncodingStatus.ENCODED, result.status)
        val expected = IOException("SYNTHETIC_PRIMARY_CODEC_FAILURE")
        val ops = Operations().apply { onFast = { throw expected } }
        try {
            PngEncoderRouter.encode(PngEncodingMode.FAST_LOSSLESS, { false }, { false }, ops,
                onCompleted = { throw observerFailure })
            fail("Expected original codec failure")
        } catch (actual: IOException) { assertSame(expected, actual) }
    }

    private fun run(operations: Operations, invalid: () -> Boolean = { false }, mode: PngEncodingMode = PngEncodingMode.FAST_LOSSLESS) =
        PngEncoderRouter.encode(mode, invalid, { false }, operations)
}
