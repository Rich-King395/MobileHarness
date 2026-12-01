package org.mobileharness.app.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ObservationFailureDiagnosticTest {
    @Test fun timeoutIdentifiesTheFirstFrameWithoutACompletedCallback() {
        val diagnostic = ObservationFailureDiagnostic(100)
        diagnostic.overlayHideStarted(200)
        diagnostic.overlayHideReturned()
        diagnostic.frameStarted(first = true, nowMs = 250)
        diagnostic.timedOut()
        val snapshot = diagnostic.snapshot(ObservationFailureDiagnostic.Failure.SCREENSHOT_FAILED, 5_250)
        assertEquals("FIRST_DISPLAY_FRAME", snapshot["stage"])
        assertEquals(true, snapshot["timed_out"])
        assertEquals(5_150L, snapshot["elapsed_ms"])
        assertEquals(5_000L, snapshot["stage_elapsed_ms"])
        assertEquals(true, snapshot["overlay_hide_returned"])
        assertEquals(true, snapshot["first_frame_requested"])
        assertEquals(false, snapshot["first_frame_completed"])
        assertEquals(false, snapshot["second_frame_requested"])
        assertEquals(false, snapshot["capture_entered"])
    }

    @Test fun secondFrameStallPreservesTheFirstCompletedCallback() {
        val diagnostic = ObservationFailureDiagnostic(0)
        diagnostic.frameStarted(first = true, nowMs = 0)
        diagnostic.frameCompleted(first = true)
        diagnostic.frameStarted(first = false, nowMs = 16)
        diagnostic.timedOut()
        val snapshot = diagnostic.snapshot(ObservationFailureDiagnostic.Failure.SCREENSHOT_FAILED, 5_000)
        assertEquals("SECOND_DISPLAY_FRAME", snapshot["stage"])
        assertEquals(true, snapshot["first_frame_completed"])
        assertEquals(true, snapshot["second_frame_requested"])
        assertEquals(false, snapshot["second_frame_completed"])
        assertEquals(false, snapshot["capture_entered"])
    }

    @Test fun captureFailureSnapshotContainsOnlyDetachedPipelineValues() {
        val diagnostic = ObservationFailureDiagnostic(0)
        diagnostic.frameStarted(first = true, nowMs = 0)
        diagnostic.frameCompleted(first = true)
        diagnostic.frameStarted(first = false, nowMs = 16)
        diagnostic.frameCompleted(first = false)
        diagnostic.captureStarted(32)
        val snapshot = diagnostic.snapshot(ObservationFailureDiagnostic.Failure.AUTHORIZATION_UNAVAILABLE, 40)
        diagnostic.enter(ObservationFailureDiagnostic.Stage.BEGIN, 50)
        assertEquals("CAPTURE", snapshot["stage"])
        assertEquals(true, snapshot["capture_entered"])
        assertEquals(false, snapshot["timed_out"])
        assertFalse(snapshot.keys.any { it.contains("package") || it.contains("window") || it.contains("image") })
    }

    @Test fun settlingTimerDoesNotClaimASecondDisplayCallback() {
        val diagnostic = ObservationFailureDiagnostic(0)
        diagnostic.frameStarted(first = true, nowMs = 0)
        diagnostic.frameCompleted(first = true)
        diagnostic.enter(ObservationFailureDiagnostic.Stage.OVERLAY_SETTLE, 16)
        val snapshot = diagnostic.snapshot(ObservationFailureDiagnostic.Failure.SCREENSHOT_FAILED, 66)
        assertEquals("OVERLAY_SETTLE", snapshot["stage"])
        assertEquals(true, snapshot["first_frame_completed"])
        assertEquals(false, snapshot["second_frame_requested"])
        assertEquals(false, snapshot["second_frame_completed"])
        assertEquals(false, snapshot["capture_entered"])
    }
}
