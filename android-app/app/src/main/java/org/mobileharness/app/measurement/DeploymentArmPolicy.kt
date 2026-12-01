package org.mobileharness.app.measurement

import org.mobileharness.app.core.RunState

/** Opaque identities are compared in RAM only; they never enter a measurement report. */
internal object DeploymentArmPolicy {
    fun resourceAllowed(state: RunState, completedMeasuredIdentity: String?, currentIdentity: String): Boolean =
        state == RunState.IDLE || state == RunState.ENDED && !completedMeasuredIdentity.isNullOrBlank() &&
            completedMeasuredIdentity == currentIdentity
}
