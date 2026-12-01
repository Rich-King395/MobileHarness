package org.mobileharness.app.model

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PreparationControlTest {
    @Test fun allModesRetainOriginalBoundaryCancellation() {
        for (mode in PreparationMode.entries) {
            val control = PreparationControl(mode)
            control.invalidate()
            cancelled { control.boundary() }
        }
    }

    @Test fun referenceAndBridgeKeepWorkingInsideButCannotCommitAfterInvalidation() {
        for (mode in listOf(PreparationMode.REFERENCE, PreparationMode.CHUNKED)) {
            val control = PreparationControl(mode)
            control.invalidate()
            control.checkpoint(PreparationStage.BASE64)
            cancelled { control.boundary() }
        }
    }

    @Test fun candidateInvalidationIsStickyAndOnlyObservedOnce() {
        val observations = AtomicInteger()
        val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
            override fun cancellationObserved(control: PreparationControl, stage: PreparationStage, internalCheck: Boolean) {
                assertTrue(internalCheck); observations.incrementAndGet()
            }
        })
        control.invalidate(); control.invalidate()
        repeat(3) { cancelled { control.checkpoint(PreparationStage.JSON) } }
        assertEquals(1, observations.get())
    }

    @Test fun ownerCancellationAndOrdinaryOwnerFailuresKeepTheirIdentity() {
        val cancellation = CancellationException("SYNTHETIC_CANCEL")
        val cancelledControl = PreparationControl(PreparationMode.CANCELLABLE, { throw cancellation })
        try { cancelledControl.checkpoint(PreparationStage.COPY); fail() }
        catch (seen: CancellationException) { assertSame(cancellation, seen) }
        val ordinary = IllegalStateException("SYNTHETIC_FAILURE")
        val failedControl = PreparationControl(PreparationMode.CANCELLABLE, { throw ordinary })
        try { failedControl.checkpoint(PreparationStage.COPY); fail() }
        catch (seen: IllegalStateException) { assertSame(ordinary, seen) }
    }

    @Test fun diagnosticFailuresCannotChangeThePreparedResult() {
        val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                throw IllegalStateException("SYNTHETIC_OBSERVER_FAILURE")
            }
        })
        assertEquals(42, control.stage(PreparationStage.JSON) { 42 })
    }

    private fun cancelled(block: () -> Unit) {
        try { block(); fail("Expected cancellation") } catch (_: CancellationException) { }
    }
}
