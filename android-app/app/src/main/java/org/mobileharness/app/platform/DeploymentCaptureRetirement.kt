package org.mobileharness.app.platform

import org.mobileharness.app.measurement.DeploymentProbe
import org.mobileharness.app.measurement.DeploymentWork

/** Active-recorder metadata only; retains neither pixels nor the delivery callback. */
internal class DeploymentCaptureRetirement(private val owner: DeploymentWork) {
    private var deliveryExpected = false
    private var delivered = false
    private var resourcesReleased = false
    private var retired = false

    @Synchronized fun expectDelivery() { deliveryExpected = true }
    @Synchronized fun deliveryDone() { delivered = true; retireIfComplete() }
    @Synchronized fun resourcesDone() { resourcesReleased = true; retireIfComplete() }

    private fun retireIfComplete() {
        if (!retired && resourcesReleased && (!deliveryExpected || delivered)) {
            retired = true
            DeploymentProbe.endOwned(owner)
        }
    }
}
