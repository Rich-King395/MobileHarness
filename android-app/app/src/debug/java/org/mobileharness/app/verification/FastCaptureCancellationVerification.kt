package org.mobileharness.app.verification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.mobileharness.app.core.PlannerDecision
import org.mobileharness.app.core.RunState
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PlatformDiagnosticObserver
import org.mobileharness.app.platform.PngEncodingMode
import org.mobileharness.app.platform.PngEncodingRoute
import org.mobileharness.app.platform.PngEncodingResult
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Functional candidate regression of the real AccessibilityService capture path on the fixed fixture.
 * The deterministic callback barrier is instrumentation, not a latency/CPU measurement.
 * Pixel/PNG comparisons happen only in memory, before a barrier requests human ownership.
 */
class FastCaptureCancellationVerification(context: Context) {
    private val context = context.applicationContext

    data class CaseResult(
        val id: String,
        val status: String = "NOT_RUN",
        val code: String = "PENDING",
        val capturesStarted: Int = 0,
        val captureCallsReturned: Int = 0,
        val controlledCancellations: Int = 0,
        val rejectedEncodings: Int = 0,
        val nativeFalseCancellations: Int = 0,
        val controlledExceptionCancellations: Int = 0,
        val capturesReleased: Int = 0,
        val normalFramesVerified: Int = 0,
        val pngBytesEqual: Boolean = false,
        val pngDimensionsEqual: Boolean = false,
        val pngPixelsEqual: Boolean = false,
        val pngSourcePixelsEqual: Boolean = false,
        val callbackBarrierReached: Boolean = false,
        val callbackBarrierTimedOut: Boolean = false,
        val manualReached: Boolean = false,
        val manualNoObservation: Boolean = false,
        val staleNotDelivered: Boolean = false,
        val freshFrameAfterReturn: Boolean = false,
        val overlappingReturnVerified: Boolean = false,
        val budgetPreserved: Boolean = false,
        val plannerBounded: Boolean = false,
        val noNativeInput: Boolean = false,
        val controlsRestored: Boolean = false,
        val modeRestored: Boolean = false,
        val fastRoutes: Int = 0,
        val fallbackRoutes: Int = 0,
        val colorsEqual: Boolean = false,
        val pngRawPixelsEqual: Boolean = false,
        val pngSourceRawPixelsEqual: Boolean = false,
        val colorMetadataValid: Boolean = false,
        /** Last completed observation's fixed platform classification, not a dynamic name/id. */
        val sourceColorSpace: String = "UNKNOWN",
        /** Most recent non-NONE fallback; success does not erase earlier fallback evidence. */
        val fallbackReason: String = "NONE",
    )

    data class Result(
        val status: String = "RUNNING",
        val code: String = "PENDING",
        val cases: List<CaseResult> = IDS.map { CaseResult(it) },
    )

    private var uncertainCleanup = false

    private enum class Mode { NORMAL, WRITE_BARRIER, LATE_OUTPUT_BARRIER }

    suspend fun run(report: (Result) -> Unit) {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            report(Result(status = "BLOCKED", code = "VERIFICATION_ALREADY_RUNNING"))
            return
        }
        uncertainCleanup = false
        var result = Result()
        try {
            report(result)
            for (id in IDS) {
                val value = runCase(id)
                result = result.copy(cases = result.cases.map { if (it.id == id) value else it })
                report(result)
                if (value.status != "PASS") {
                    report(result.copy(status = if (value.status == "UNCERTAIN") "UNCERTAIN" else "FAIL", code = value.code))
                    return
                }
                // Planned independent-capture pacing, never an automatic retry.
                delay(700)
            }
            report(result.copy(status = "PASS", code = "OK"))
        } catch (cancelled: CancellationException) {
            report(result.copy(status = if (uncertainCleanup) "UNCERTAIN" else "CANCELLED",
                code = if (uncertainCleanup) "CLEANUP_UNCONFIRMED" else "CANCELLED"))
            throw cancelled
        } catch (_: Exception) {
            report(result.copy(status = if (uncertainCleanup) "UNCERTAIN" else "FAIL",
                code = if (uncertainCleanup) "CLEANUP_UNCONFIRMED" else "VERIFICATION_FAILURE"))
        } finally {
            if (!uncertainCleanup) DeviceVerification.RUNNING.set(false)
        }
    }

    private suspend fun runCase(id: String): CaseResult {
        val mode = when (id) {
            "NORMAL" -> Mode.NORMAL
            "LATE_OUTPUT_OFF" -> Mode.LATE_OUTPUT_BARRIER
            else -> Mode.WRITE_BARRIER
        }
        val harness = id == "WRITE_CANCEL_ON"
        val fastReturn = id == "FAST_RETURN_OFF"
        val evidence = Observer(mode)
        var value = CaseResult(id, status = "RUNNING")
        var failure: String? = null
        var originalControls: org.mobileharness.app.core.RuntimeControls? = null
        var observedService: HarnessAccessibilityService? = null
        var originalMode: PngEncodingMode? = null
        var modeSaved = false
        var modeWasRestored = false
        try {
            withContext(Dispatchers.Main.immediate) {
                val service = HarnessAccessibilityService.instance ?: fail("SERVICE_UNAVAILABLE")
                if (!service.connected || service.inputInFlight ||
                    service.controls?.snapshot?.value?.state !in setOf(RunState.IDLE, RunState.ENDED)) {
                    fail("SERVICE_NOT_IDLE_OR_CONNECTED")
                }
                if (service.diagnosticObserver != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
                originalControls = service.controls
                observedService = service
                originalMode = service.diagnosticPngMode
                modeSaved = true
            }
            DeviceVerification(context).withFixture { f ->
                val previous = f.real.diagnosticObserver
                if (previous != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
                if (f.real !== observedService || f.real.diagnosticPngMode != originalMode) fail("ENCODER_OWNER_CHANGED")
                f.real.diagnosticPngMode = PngEncodingMode.FAST_LOSSLESS
                f.real.diagnosticObserver = evidence
                try {
                    f.start(harness = harness, budget = 8)
                    if (mode == Mode.NORMAL) {
                        val call = f.gui(0)
                        if (call.width <= 0 || call.height <= 0) fail("FRAME_GEOMETRY_INVALID")
                        await("CAPTURE_RELEASE_TIMEOUT") { evidence.released.get() == 1 }
                        value = value.copy(
                            staleNotDelivered = f.phone.frameCount.get() == 1 && f.gateway.guiCalls.size == 1,
                            budgetPreserved = f.state().budget == 8 && f.state().guiUsed == 1,
                            plannerBounded = f.gateway.plannerCalls.isEmpty() && f.state().plannerUsed == 0,
                            noNativeInput = f.phone.performCalls.get() == 0 && !f.real.inputInFlight,
                        )
                    } else {
                        await("CALLBACK_BARRIER_NOT_REACHED") { evidence.barrierReached.isCompleted }
                        withContext(Dispatchers.Main.immediate) { f.coordinator.takeover() }
                        await("MANUAL_BARRIER_TIMEOUT") { f.state().state == RunState.MANUAL }
                        val observeCount = f.phone.observeCalls.get()
                        val started = evidence.started.get()
                        val frameCount = f.phone.frameCount.get()
                        val guiCount = f.gateway.guiCalls.size
                        val budget = f.state().budget
                        val guiUsed = f.state().guiUsed
                        val plannerUsed = f.state().plannerUsed
                        value = value.copy(manualReached = !f.real.captureEnabled)
                        // No root, pixels, input, or trajectory reads while MANUAL is held.
                        if (!fastReturn) {
                            evidence.release.countDown()
                            await("CAPTURE_RELEASE_TIMEOUT") { evidence.released.get() == 1 }
                        }
                        delay(650)
                        value = value.copy(
                            manualNoObservation = f.state().state == RunState.MANUAL &&
                                f.phone.observeCalls.get() == observeCount && evidence.started.get() == started,
                            staleNotDelivered = frameCount == 0 && guiCount == 0 &&
                                f.phone.frameCount.get() == 0 && f.gateway.guiCalls.isEmpty(),
                            budgetPreserved = budget == 8 && guiUsed == 0 && plannerUsed == 0 &&
                                f.state().budget == budget && f.state().guiUsed == guiUsed && f.state().plannerUsed == plannerUsed,
                        )
                        f.giveBack()
                        if (harness) {
                            val planner = f.planner(0)
                            f.gateway.answer(planner, PlannerDecision("INCOMPLETE", "FALLBACK", "", emptyList()))
                        }
                        val returned = f.gui(0)
                        if (fastReturn) {
                            // The fresh frame is delivered while the old native callback still
                            // holds its original generation. Reopening capture cannot revive it.
                            await("FRESH_CAPTURE_RELEASE_TIMEOUT") { evidence.released.get() == 1 }
                            value = value.copy(overlappingReturnVerified = evidence.barrierHeld.get() &&
                                evidence.release.count == 1L && !evidence.barrierTimedOut.get() &&
                                evidence.started.get() == 2 && evidence.returned.get() == 1 &&
                                evidence.cancelled.get() == 0 && f.real.captureEnabled &&
                                f.phone.observeCalls.get() == 2 && f.phone.frameCount.get() == 1 &&
                                f.gateway.guiCalls.size == 1)
                            evidence.release.countDown()
                        }
                        await("CAPTURE_RELEASE_TIMEOUT") { evidence.released.get() == 2 }
                        value = value.copy(
                            freshFrameAfterReturn = f.phone.observeCalls.get() == 2 && f.phone.frameCount.get() == 1 &&
                                evidence.started.get() == 2 && returned.width > 0 && returned.height > 0,
                            budgetPreserved = value.budgetPreserved && f.state().budget == 8 && f.state().guiUsed == 1,
                            plannerBounded = f.gateway.plannerCalls.size == (if (harness) 1 else 0) &&
                                f.state().plannerUsed == (if (harness) 1 else 0),
                            noNativeInput = f.phone.performCalls.get() == 0 && !f.real.inputInFlight,
                        )
                        // Releasing the old callback must not publish another stale frame.
                        if (fastReturn && (f.phone.frameCount.get() != 1 || f.gateway.guiCalls.size != 1)) {
                            fail("OLD_FRAME_PUBLISHED_AFTER_FAST_RETURN")
                        }
                    }
                    if (!value.staleNotDelivered || !value.budgetPreserved || !value.plannerBounded || !value.noNativeInput) {
                        fail("CAPTURE_OR_CONTROL_ASSERTION_FAILED")
                    }
                    if (mode != Mode.NORMAL && (!value.manualReached || !value.manualNoObservation || !value.freshFrameAfterReturn)) {
                        fail("HANDOFF_ASSERTION_FAILED")
                    }
                    if (fastReturn && !value.overlappingReturnVerified) fail("OVERLAPPING_RETURN_NOT_VERIFIED")
                    if (mode == Mode.WRITE_BARRIER && (evidence.cancelled.get() != 1 ||
                        evidence.rejected.get() != 1 ||
                        evidence.nativeFalseCancellations.get() + evidence.controlledExceptionCancellations.get() != 1)) {
                        fail("CONTROLLED_CANCEL_NOT_OBSERVED")
                    }
                    if (mode != Mode.WRITE_BARRIER && (evidence.cancelled.get() != 0 ||
                        evidence.rejected.get() != 0 || evidence.nativeFalseCancellations.get() != 0 ||
                        evidence.controlledExceptionCancellations.get() != 0)) {
                        fail("UNEXPECTED_CONTROLLED_CANCEL")
                    }
                    if (evidence.released.get() != evidence.started.get()) fail("RESOURCE_RELEASE_MISMATCH")
                    if (evidence.fastRoutes.get() != evidence.started.get() || evidence.fallbackRoutes.get() != 0) fail("CANDIDATE_ROUTE_NOT_CONFIRMED")
                    if (!evidence.equivalencePassed()) fail("PNG_EQUIVALENCE_FAILED")
                    if (evidence.barrierTimedOut.get()) fail("CALLBACK_BARRIER_TIMEOUT")
                } finally {
                    evidence.release.countDown()
                    // Restoring an observer does not recycle an in-flight native encoder.
                    withContext(NonCancellable) {
                        var retired = false
                        try {
                            // Count requested observations as well as entered encoders. A callback
                            // may still be copying pixels before pngEncodingStarted is published.
                            // A missing resource terminal remains uncertain instead of authorizing
                            // a mode/observer restoration based on the accidental 0 == 0 case.
                            await("CAPTURE_RELEASE_TIMEOUT") {
                                evidence.released.get() == f.phone.observeCalls.get()
                            }
                            retired = true
                        } finally {
                            if (retired && HarnessAccessibilityService.instance === f.real &&
                                f.real.diagnosticObserver === evidence &&
                                f.real.diagnosticPngMode == PngEncodingMode.FAST_LOSSLESS) {
                                f.real.diagnosticObserver = previous
                                f.real.diagnosticPngMode = originalMode
                                modeWasRestored = f.real.diagnosticPngMode == originalMode
                            } else uncertainCleanup = true
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: Failure) {
            failure = problem.code
        } catch (_: Exception) {
            failure = "VERIFICATION_FAILURE"
        } finally {
            evidence.release.countDown()
            value = value.copy(
                capturesStarted = evidence.started.get(), captureCallsReturned = evidence.returned.get(),
                controlledCancellations = evidence.cancelled.get(), capturesReleased = evidence.released.get(),
                rejectedEncodings = evidence.rejected.get(), nativeFalseCancellations = evidence.nativeFalseCancellations.get(),
                controlledExceptionCancellations = evidence.controlledExceptionCancellations.get(),
                normalFramesVerified = evidence.verified.get(), pngBytesEqual = evidence.bytesEqual.get(),
                pngDimensionsEqual = evidence.dimensionsEqual.get(), pngPixelsEqual = evidence.pixelsEqual.get(),
                pngSourcePixelsEqual = evidence.sourcePixelsEqual.get(), callbackBarrierReached = evidence.barrierReached.isCompleted,
                callbackBarrierTimedOut = evidence.barrierTimedOut.get(),
                controlsRestored = originalControls != null && observedService?.controls === originalControls &&
                    observedService?.diagnosticObserver == null,
                modeRestored = modeSaved && modeWasRestored && observedService?.diagnosticPngMode == originalMode,
                fastRoutes = evidence.fastRoutes.get(), fallbackRoutes = evidence.fallbackRoutes.get(),
                colorsEqual = evidence.colorsEqual.get(),
                pngRawPixelsEqual = evidence.rawPixelsEqual.get(),
                pngSourceRawPixelsEqual = evidence.sourceRawPixelsEqual.get(),
                colorMetadataValid = evidence.colorMetadataValid.get(),
                sourceColorSpace = evidence.sourceColorSpace.get(),
                fallbackReason = evidence.fallbackReason.get(),
            )
        }
        val clean = value.controlsRestored && value.modeRestored
        return value.copy(status = if (failure == null && clean) "PASS" else if (uncertainCleanup) "UNCERTAIN" else "FAIL",
            code = failure ?: if (clean) "OK" else "CONTROLS_NOT_RESTORED")
    }

    private class Observer(private val mode: Mode) : PlatformDiagnosticObserver {
        val started = AtomicInteger()
        val returned = AtomicInteger()
        val cancelled = AtomicInteger()
        val rejected = AtomicInteger()
        val nativeFalseCancellations = AtomicInteger()
        val controlledExceptionCancellations = AtomicInteger()
        val released = AtomicInteger()
        val verified = AtomicInteger()
        val bytesEqual = AtomicBoolean(true)
        val dimensionsEqual = AtomicBoolean(true)
        val pixelsEqual = AtomicBoolean(true)
        val sourcePixelsEqual = AtomicBoolean(true)
        val colorsEqual = AtomicBoolean(true)
        val rawPixelsEqual = AtomicBoolean(true)
        val sourceRawPixelsEqual = AtomicBoolean(true)
        val colorMetadataValid = AtomicBoolean(true)
        private val srgbSourcePixelsEqual = AtomicBoolean(true)
        val fastRoutes = AtomicInteger()
        val fallbackRoutes = AtomicInteger()
        val sourceColorSpace = AtomicReference("UNKNOWN")
        val fallbackReason = AtomicReference("NONE")
        val barrierTimedOut = AtomicBoolean(false)
        val barrierHeld = AtomicBoolean(false)
        val barrierReached = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        private val writes = AtomicInteger()

        override fun pngEncodingStarted() { started.incrementAndGet(); writes.set(0) }
        override fun pngEncodingSelected(route: PngEncodingRoute) {
            when (route) {
                PngEncodingRoute.FAST_LOSSLESS -> fastRoutes.incrementAndGet()
                PngEncodingRoute.SYSTEM_BASELINE, PngEncodingRoute.SYSTEM_FALLBACK -> fallbackRoutes.incrementAndGet()
            }
        }
        override fun pngEncodingResult(result: PngEncodingResult) {
            result.fallbackReason?.let { fallbackReason.set(it.name) }
        }
        override fun pngWriteCheckpoint() {
            val ordinal = writes.incrementAndGet()
            if (mode == Mode.WRITE_BARRIER && started.get() == 1 && ordinal == 2) hold()
        }
        override fun pngEncodingFinished(cancelled: Boolean, encoded: Boolean, rejected: Boolean,
            nativeReturned: Boolean, controlledExceptionCaught: Boolean) {
            returned.incrementAndGet()
            if (cancelled) this.cancelled.incrementAndGet()
            if (rejected) this.rejected.incrementAndGet()
            if (cancelled && rejected && nativeReturned && !encoded) nativeFalseCancellations.incrementAndGet()
            if (cancelled && rejected && !nativeReturned && controlledExceptionCaught) controlledExceptionCancellations.incrementAndGet()
        }
        override fun screenshotResourcesReleased() { released.incrementAndGet() }
        override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
            sourceColorSpace.set(classify(source.colorSpace))
            verify(source, png)
            if (mode == Mode.LATE_OUTPUT_BARRIER && started.get() == 1) hold()
        }
        private fun hold() {
            barrierHeld.set(true)
            barrierReached.complete(Unit)
            try {
                if (!release.await(8, TimeUnit.SECONDS)) barrierTimedOut.set(true)
            } finally { barrierHeld.set(false) }
        }
        // Different DEFLATE/filter bytes are expected; decoded semantics are the contract.
        fun equivalencePassed() = verified.get() > 0 && dimensionsEqual.get() &&
            pixelsEqual.get() && srgbSourcePixelsEqual.get() && colorsEqual.get() &&
            rawPixelsEqual.get() && sourceRawPixelsEqual.get() && colorMetadataValid.get()

        /** Stable platform IDs are compared internally; neither ID nor display name is exported. */
        private fun classify(space: ColorSpace?): String {
            if (space == null) return "UNKNOWN"
            return when (space.id) {
                ColorSpace.get(ColorSpace.Named.SRGB).id -> "SRGB"
                ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB).id -> "EXTENDED_SRGB"
                ColorSpace.get(ColorSpace.Named.LINEAR_SRGB).id -> "LINEAR_SRGB"
                ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB).id -> "LINEAR_EXTENDED_SRGB"
                ColorSpace.get(ColorSpace.Named.DISPLAY_P3).id -> "DISPLAY_P3"
                ColorSpace.get(ColorSpace.Named.BT709).id -> "BT709"
                ColorSpace.get(ColorSpace.Named.SMPTE_C).id -> "SMPTE_C"
                else -> "OTHER"
            }
        }

        private fun verify(source: Bitmap, actual: ByteArray) {
            val output = ClearingOutput()
            var reference: ByteArray? = null
            var decoded: Bitmap? = null
            var decodedReference: Bitmap? = null
            var sourceRow: IntArray? = null
            var actualRow: IntArray? = null
            var referenceRow: IntArray? = null
            try {
                if (!source.compress(Bitmap.CompressFormat.PNG, 100, output)) throw Failure("REFERENCE_ENCODING_FAILED")
                val expected = output.toByteArray().also { reference = it }
                if (!expected.contentEquals(actual)) bytesEqual.set(false)
                val current = BitmapFactory.decodeByteArray(actual, 0, actual.size) ?: throw Failure("PNG_DECODE_FAILED")
                decoded = current
                val previous = BitmapFactory.decodeByteArray(expected, 0, expected.size) ?: throw Failure("PNG_DECODE_FAILED")
                decodedReference = previous
                val sourceSpace = source.colorSpace
                if ((sourceSpace?.isSrgb != true && sourceSpace != ColorSpace.get(ColorSpace.Named.DISPLAY_P3)) ||
                    current.colorSpace != previous.colorSpace) colorsEqual.set(false)
                if (!PngColorContract.rawPixelsEqual(current, previous)) rawPixelsEqual.set(false)
                if (!PngColorContract.sourceRawPixelsEqual(actual, source)) sourceRawPixelsEqual.set(false)
                if (!PngColorContract.metadataValid(actual, sourceSpace)) colorMetadataValid.set(false)
                if (source.width != current.width || source.height != current.height ||
                    source.width != previous.width || source.height != previous.height) {
                    dimensionsEqual.set(false)
                } else {
                    val first = IntArray(source.width).also { sourceRow = it }
                    val second = IntArray(source.width).also { actualRow = it }
                    val third = IntArray(source.width).also { referenceRow = it }
                    for (row in 0 until source.height) {
                        source.getPixels(first, 0, source.width, 0, row, source.width, 1)
                        current.getPixels(second, 0, source.width, 0, row, source.width, 1)
                        previous.getPixels(third, 0, source.width, 0, row, source.width, 1)
                        if (!second.contentEquals(third)) pixelsEqual.set(false)
                        if (!first.contentEquals(second) || !first.contentEquals(third)) {
                            sourcePixelsEqual.set(false)
                            // Preserve the existing strict sRGB source gate. P3 source getPixels
                            // undergoes color conversion separately; exact A/B and raw source gates still apply.
                            if (sourceSpace?.isSrgb == true) srgbSourcePixelsEqual.set(false)
                        }
                    }
                }
                verified.incrementAndGet()
            } catch (_: Exception) {
                bytesEqual.set(false); dimensionsEqual.set(false); pixelsEqual.set(false); sourcePixelsEqual.set(false)
                colorsEqual.set(false)
                rawPixelsEqual.set(false); sourceRawPixelsEqual.set(false); colorMetadataValid.set(false)
            } finally {
                sourceRow?.fill(0); actualRow?.fill(0); referenceRow?.fill(0)
                decoded?.recycle(); decodedReference?.recycle(); reference?.fill(0); output.clear()
            }
        }
    }

    private class ClearingOutput : ByteArrayOutputStream() {
        fun clear() { buf.fill(0); reset() }
    }
    private class Failure(val code: String) : Exception()

    companion object {
        private val IDS = listOf("NORMAL", "WRITE_CANCEL_OFF", "WRITE_CANCEL_ON", "LATE_OUTPUT_OFF", "FAST_RETURN_OFF")
        private fun fail(code: String): Nothing = throw Failure(code)
        private suspend fun await(code: String, predicate: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (!predicate()) {
                if (SystemClock.elapsedRealtime() >= deadline) fail(code)
                delay(20)
            }
        }
    }
}
