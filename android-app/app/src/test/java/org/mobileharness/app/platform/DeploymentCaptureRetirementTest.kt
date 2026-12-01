package org.mobileharness.app.platform

import org.junit.Assert.assertEquals
import org.junit.Test
import org.mobileharness.app.measurement.DeploymentWork

class DeploymentCaptureRetirementTest {
    @Test fun queuedPngDeliveryMustRetireAfterHardwareRelease() {
        var ended = 0
        val capture = DeploymentCaptureRetirement(DeploymentWork { ended++ })
        capture.expectDelivery()
        capture.resourcesDone()
        assertEquals(0, ended)
        capture.deliveryDone()
        assertEquals(1, ended)
        capture.deliveryDone()
        capture.resourcesDone()
        assertEquals(1, ended)
    }

    @Test fun completedMainDeliveryCannotRetireWhileNativeResourcesRemain() {
        var ended = 0
        val capture = DeploymentCaptureRetirement(DeploymentWork { ended++ })
        capture.expectDelivery()
        capture.deliveryDone()
        assertEquals(0, ended)
        capture.resourcesDone()
        assertEquals(1, ended)
    }

    @Test fun failedCaptureWithoutPublicationNeedsOnlyItsResourceTerminal() {
        var ended = 0
        val capture = DeploymentCaptureRetirement(DeploymentWork { ended++ })
        capture.resourcesDone()
        capture.resourcesDone()
        assertEquals(1, ended)
    }
}
