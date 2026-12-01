package org.mobileharness.app.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LaunchObservationDiagnosticTest {
    @Test fun samplesKeepOnlyClosedRelationsAndMaximumObservedStreak() {
        val diagnostic = LaunchObservationDiagnostic(1_000)
        diagnostic.sample(LaunchObservationDiagnostic.PackageRelation.SOURCE, 1_000)
        diagnostic.sample(LaunchObservationDiagnostic.PackageRelation.TARGET, 1_100)
        diagnostic.sample(LaunchObservationDiagnostic.PackageRelation.TARGET, 1_850)
        diagnostic.sample(LaunchObservationDiagnostic.PackageRelation.UNAVAILABLE, 1_900)
        diagnostic.sample(LaunchObservationDiagnostic.PackageRelation.TARGET, 2_000)
        diagnostic.sample(LaunchObservationDiagnostic.PackageRelation.OTHER_AUTHORIZED, 2_100)
        val snapshot = diagnostic.snapshot(LaunchObservationDiagnostic.Outcome.UNEXPECTED_AUTHORIZED_PACKAGE, 2_200)
        assertEquals(6, snapshot["samples"])
        assertEquals(3, snapshot["target_samples"])
        assertEquals(1, snapshot["source_samples"])
        assertEquals(1, snapshot["unavailable_samples"])
        assertEquals(1, snapshot["other_authorized_samples"])
        assertEquals(2, snapshot["max_target_streak_samples"])
        assertEquals(750L, snapshot["max_target_observed_span_ms"])
        assertEquals(1_200L, snapshot["elapsed_ms"])
        assertEquals("UNEXPECTED_AUTHORIZED_PACKAGE", snapshot["outcome"])
        assertFalse(snapshot.keys.any { it.contains("package_name") || it.contains("window") || it.contains("image") })
    }

    @Test fun timeoutDistinguishesAnUnreturnedFrameWait() {
        val diagnostic = LaunchObservationDiagnostic(0)
        diagnostic.sample(LaunchObservationDiagnostic.PackageRelation.TARGET, 0)
        diagnostic.frameWaitStarted()
        val snapshot = diagnostic.snapshot(LaunchObservationDiagnostic.Outcome.TIMEOUT, 3_000)
        assertEquals(1, snapshot["frame_waits_requested"])
        assertEquals(0, snapshot["frame_waits_completed"])
        assertEquals(0L, snapshot["max_target_observed_span_ms"])
        assertEquals(3_000L, snapshot["elapsed_ms"])
    }

    @Test fun finalizedSnapshotDoesNotChangeWithLaterCounterUpdates() {
        val diagnostic = LaunchObservationDiagnostic(0)
        diagnostic.frameWaitStarted()
        diagnostic.frameWaitCompleted()
        val before = diagnostic.snapshot(LaunchObservationDiagnostic.Outcome.CANCELLED, 1)
        diagnostic.frameWaitStarted()
        assertEquals(1, before["frame_waits_requested"])
        assertEquals(1, before["frame_waits_completed"])
    }
}
