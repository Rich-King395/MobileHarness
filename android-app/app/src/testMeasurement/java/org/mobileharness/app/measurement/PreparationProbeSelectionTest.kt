package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.model.PreparationMode

class PreparationProbeSelectionTest {
    private val legacyModes = listOf(PreparationMode.REFERENCE, PreparationMode.CHUNKED, PreparationMode.CANCELLABLE)

    @Test fun fixedNormalAndCancellationMatrixHasThirtySixDistinctArmConditions() {
        val conditions = mutableSetOf<PreparationProbeSelection>()
        for (profile in PreparationProbeProfile.entries) for (mode in legacyModes) {
            conditions += PreparationProbeSelection(profile, mode, PreparationProbeTarget.NONE, 0, true)
        }
        for (profile in listOf(PreparationProbeProfile.G_NOISE, PreparationProbeProfile.P1_MIXED)) {
            for (mode in legacyModes) for (target in listOf(PreparationProbeTarget.BASE64, PreparationProbeTarget.JSON)) {
                for (delay in listOf(2, 20)) conditions += PreparationProbeSelection(profile, mode, target, delay, true)
            }
        }
        assertEquals(36, conditions.size)
        assertEquals(12, conditions.count { it.target == PreparationProbeTarget.NONE })
        assertEquals(24, conditions.count { it.target != PreparationProbeTarget.NONE })
    }

    @Test fun fusedPipelineCannotBeRunUnderTheFrozenThreeArmVersion() {
        fails { PreparationProbeSelection(PreparationProbeProfile.G_NOISE, PreparationMode.PIPELINED, PreparationProbeTarget.NONE, 0, false) }
        fails { PreparationProbeSelection(PreparationProbeProfile.G_NOISE, PreparationMode.PIPELINED, PreparationProbeTarget.BASE64, 2, true) }
    }

    @Test fun noArbitraryDelaysOrPatternCancellationCanBeRequested() {
        for (delay in listOf(-1, 1, 3, 19, 21, Int.MAX_VALUE)) {
            fails { PreparationProbeSelection(PreparationProbeProfile.G_NOISE, PreparationMode.CANCELLABLE, PreparationProbeTarget.JSON, delay, true) }
        }
        for (profile in listOf(PreparationProbeProfile.G_PATTERN, PreparationProbeProfile.P1_PATTERN)) {
            fails { PreparationProbeSelection(profile, PreparationMode.CANCELLABLE, PreparationProbeTarget.BASE64, 2, true) }
        }
        fails { PreparationProbeSelection(PreparationProbeProfile.G_NOISE, PreparationMode.REFERENCE, PreparationProbeTarget.NONE, 2, true) }
    }

    @Test fun samplingSwitchDoesNotChangeControlSelectionAndPlannerRole() {
        val on = PreparationProbeSelection(PreparationProbeProfile.P1_MIXED, PreparationMode.CHUNKED, PreparationProbeTarget.JSON, 2, true)
        val off = on.copy(sampling = false)
        assertTrue(on.planner); assertTrue(off.planner)
        assertEquals(on.copy(sampling = false), off)
        assertFalse(PreparationProbeSelection(PreparationProbeProfile.G_NOISE, PreparationMode.REFERENCE, PreparationProbeTarget.NONE, 0, true).planner)
    }

    @Test fun fieldsAreDisjointAndDoNotAdmitPayloadsOrIdentityFields() {
        val groups = listOf(PreparationProbeContract.strings, PreparationProbeContract.booleans,
            PreparationProbeContract.counts, PreparationProbeContract.nullableCounts, PreparationProbeContract.nullableBooleans)
        assertEquals(groups.sumOf { it.size }, PreparationProbeContract.fields.size)
        assertTrue(PreparationProbeContract.fields.containsAll(setOf("prompt_bundle_version", "gate_worker_cpu_availability",
            "worker_clean_from_prepare_ns", "owned_clean_from_prepare_ns", "body_created", "body_cleared", "input_unchanged")))
        assertTrue(PreparationProbeContract.fields.intersect(setOf("body", "request", "response", "api_key", "endpoint",
            "png", "image_hash", "task", "coordinates", "trajectory", "session_id", "thread_id", "serial")).isEmpty())
    }

    @Test fun equalityAndAlreadyFinishedEndpointsHaveNoResidualWallSample() {
        assertNull(PreparationProbeTail.remainingWall(100, 100))
        assertNull(PreparationProbeTail.remainingWall(99, 100))
        assertNull(PreparationProbeTail.remainingWall(null, 100))
        assertNull(PreparationProbeTail.remainingWall(101, null))
        assertEquals(1L, PreparationProbeTail.remainingWall(101, 100))
    }

    @Test fun workExitDoesNotEraseCleanupStillRunningAtGate() {
        val gate = 100L
        assertNull(PreparationProbeTail.remainingWall(100, gate)) // construction already exited
        assertEquals(5L, PreparationProbeTail.remainingWall(105, gate)) // worker cleanup remains
        assertEquals(9L, PreparationProbeTail.remainingWall(109, gate)) // caller-owned body remains
    }

    private fun fails(body: () -> Unit) {
        try { body(); fail("Expected fixed-condition rejection") } catch (_: IllegalArgumentException) { }
    }
}
