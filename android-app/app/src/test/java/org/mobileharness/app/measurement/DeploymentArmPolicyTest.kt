package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.RunState

class DeploymentArmPolicyTest {
    @Test fun freshRuntimePermitsFirstResourceMeasurement() {
        assertTrue(DeploymentArmPolicy.resourceAllowed(RunState.IDLE, null, ""))
    }

    @Test fun anUnmeasuredOrInterruptedPrecedingTaskCannotProveRetirement() {
        assertFalse(DeploymentArmPolicy.resourceAllowed(RunState.ENDED, null, "old"))
        assertFalse(DeploymentArmPolicy.resourceAllowed(RunState.ENDED, "measured", "unmeasured"))
        assertFalse(DeploymentArmPolicy.resourceAllowed(RunState.ENDED, "", ""))
    }

    @Test fun sameCompletedMeasuredTaskCanBeFollowedByAnotherMeasurement() {
        assertTrue(DeploymentArmPolicy.resourceAllowed(RunState.ENDED, "measured", "measured"))
        for (state in listOf(RunState.AUTO, RunState.MANUAL, RunState.PAUSING, RunState.UNCERTAIN))
            assertFalse(DeploymentArmPolicy.resourceAllowed(state, "measured", "measured"))
    }
}
