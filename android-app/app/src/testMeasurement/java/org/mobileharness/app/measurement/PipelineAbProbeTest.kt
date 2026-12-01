package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.model.PreparationControl
import org.mobileharness.app.model.PreparationRole

class PipelineAbProbeTest {
    @Test fun calibrationRequiresItsClosedNonTaskOptions() {
        for (payload in listOf(PipelineAbPayload.EMPTY, PipelineAbPayload.SMALL, PipelineAbPayload.LARGE)) {
            assertFalse(calibration(payload).planner)
        }
        fails { calibration(PipelineAbPayload.NONE) }
        fails { calibration(PipelineAbPayload.SMALL).copy(path = PipelineAbPath.TIMING) }
        fails { calibration(PipelineAbPayload.SMALL).copy(profile = PipelineAbProfile.G_PATTERN) }
        fails { calibration(PipelineAbPayload.SMALL).copy(mode = PipelineAbMode.REFERENCE) }
        fails { calibration(PipelineAbPayload.SMALL).copy(scenario = PipelineAbScenario.NORMAL) }
        assertEquals(262_144, PipelineAbPayload.SMALL.bytes)
        assertEquals(4_194_304, PipelineAbPayload.LARGE.bytes)
    }

    @Test fun preparationAdmitsOnlyTheTwoNewArmsAndCommonExternalDelays() {
        var normal = 0
        var cancellation = 0
        for (profile in PipelineAbProfile.entries.filter { it != PipelineAbProfile.NONE }) {
            for (mode in listOf(PipelineAbMode.REFERENCE, PipelineAbMode.PIPELINED)) for (path in PipelineAbPath.entries) {
                val selected = preparation(profile, mode, path)
                assertEquals(profile in setOf(PipelineAbProfile.P1_PATTERN, PipelineAbProfile.P1_MIXED), selected.planner)
                normal++
                if (profile in setOf(PipelineAbProfile.G_NOISE, PipelineAbProfile.P1_MIXED)) {
                    for (delay in listOf(2, 20)) { selected.copy(scenario = PipelineAbScenario.CANCEL, delayMs = delay); cancellation++ }
                } else fails { selected.copy(scenario = PipelineAbScenario.CANCEL, delayMs = 2) }
            }
        }
        assertEquals(16, normal); assertEquals(16, cancellation)
        fails { preparation().copy(mode = PipelineAbMode.NONE) }
        fails { preparation().copy(payload = PipelineAbPayload.EMPTY) }
        fails { preparation().copy(delayMs = 2) }
        for (delay in listOf(-1, 0, 1, 3, 19, 21)) {
            fails { preparation(PipelineAbProfile.G_NOISE).copy(scenario = PipelineAbScenario.CANCEL, delayMs = delay) }
        }
    }

    @Test fun contractIsClosedAndDoesNotContainImageContentOrIdentities() {
        val groups = listOf(PipelineAbProbeContract.strings, PipelineAbProbeContract.booleans,
            PipelineAbProbeContract.numbers, PipelineAbProbeContract.nullable)
        assertEquals(groups.sumOf { it.size }, PipelineAbProbeContract.fields.size)
        assertTrue(PipelineAbProbeContract.fields.intersect(setOf("body", "request", "response", "png", "image_hash",
            "task", "api_key", "endpoint", "coordinates", "trajectory", "thread_id", "serial", "session_id")).isEmpty())
        assertTrue(PipelineAbProbeContract.fields.containsAll(setOf("scope", "allocated_bytes_delta", "worker_cpu_ns",
            "prepare_wall_ns", "gate_position", "gate_to_owned_clean_ns")))
    }

    @Test fun approximateCountersDoNotTurnUnsupportedOrZeroNonemptyIntoSavings() {
        assertEquals(25L, PipelineAllocationCounter.delta(100, 125))
        assertEquals(0L, PipelineAllocationCounter.delta(100, 100))
        assertNull(PipelineAllocationCounter.delta(100, 99))
        assertNull(PipelineAllocationCounter.delta(null, 125))
        assertEquals("NOT_INSTRUMENTED", PipelineAllocationCounter.availability(false, null, null, true))
        assertEquals("UNAVAILABLE", PipelineAllocationCounter.availability(true, null, 100, true))
        assertEquals("COUNTER_DECREASE", PipelineAllocationCounter.availability(true, 101, 100, true))
        assertEquals("ZERO_NONEMPTY", PipelineAllocationCounter.availability(true, 100, 100, true))
        assertEquals("AVAILABLE", PipelineAllocationCounter.availability(true, 100, 100, false))
    }

    @Test fun warmupAndWrongRoleAreOutsideTheTargetObservation() {
        val fixture = Fixture(allocation = true, planner = true)
        val observation = fixture.observation
        val warm = PreparationControl()
        observation.started(warm, PreparationRole.PLANNER)
        observation.workerCleaned(warm)
        assertEquals(0, observation.cpuReads); assertEquals(0, observation.allocationReads)
        observation.armed = true
        observation.started(warm, PreparationRole.GUI)
        assertEquals(0L, observation.start)
        val target = PreparationControl()
        observation.started(target, PreparationRole.PLANNER)
        assertTrue(observation.started.isCompleted)
        assertEquals(1, observation.cpuReads); assertEquals(1, observation.allocationReads)
        observation.started(PreparationControl(), PreparationRole.PLANNER)
        assertEquals(1, observation.cpuReads)
    }

    @Test fun normalCounterEndIsIndependentOfTheLaterNecessaryBodyCleanup() {
        val fixture = Fixture(allocation = true)
        val observation = fixture.observation
        val target = fixture.start()
        observation.bodyCreated(target)
        observation.workerCleaned(target)
        observation.callerExitAt = 160
        observation.finishAllocation()
        assertEquals(2, observation.cpuReads); assertEquals(2, observation.allocationReads)
        assertEquals(10L, observation.workerCpu())
        assertNull(observation.ownedClean()) // A complete body is still alive for the later fake exchange.
        observation.bodyCleared(target)
        assertNotNull(observation.ownedClean())
        assertEquals("NOT_REQUESTED", observation.gatePosition())
        assertNull(observation.residualWall())
        assertEquals(1_000L, observation.allocationBefore)
        assertEquals(2_000L, observation.allocationAfter)
    }

    @Test fun cancellationRetainsCallerCleanupAndDoesNotReplaceFinishedMissesByZero() {
        val fixture = Fixture()
        val observation = fixture.observation
        val target = fixture.start()
        observation.bodyCreated(target)
        observation.gateAt = 105; observation.gateWorkerRunning = true
        observation.workerCleaned(target)
        observation.callerExitAt = 180
        assertNull(observation.ownedClean())
        observation.bodyCleared(target)
        assertEquals(180L, observation.ownedClean())
        assertEquals(75L, observation.residualWall())
        observation.gateWorkerRunning = false
        assertEquals("WORKER_FINISHED", observation.gatePosition())
        assertNull(observation.residualWall())
        observation.gateWorkerRunning = true; observation.gateAt = 180
        assertNull(observation.residualWall())
    }

    @Test fun wrongWorkerAndBackwardCpuAreNotValidCpuEvidence() {
        val fixture = Fixture()
        val target = fixture.start()
        fixture.thread = 2
        fixture.observation.workerCleaned(target)
        assertFalse(fixture.observation.sameThread)
        assertNull(fixture.observation.workerCpu())
        val backward = Fixture()
        val second = backward.start()
        backward.cpu = -100
        backward.observation.workerCleaned(second)
        assertFalse(backward.observation.monotonic)
        assertNull(backward.observation.workerCpu())
    }

    @Test fun recordedWorkerEndWinsOverAStaleRunningSnapshot() {
        val fixture = Fixture()
        val control = fixture.start()
        val observation = fixture.observation
        observation.workerCleaned(control)
        observation.callerExitAt = observation.end
        observation.gateWorkerRunning = true
        observation.gateAt = observation.end + 1
        assertEquals("WORKER_FINISHED", observation.gatePosition())
        assertNull(observation.residualWall())
    }

    private class Fixture(allocation: Boolean = false, planner: Boolean = false) {
        var wall = 90L
        var cpu = 10L
        var thread = 1L
        var allocated = 0L
        val observation = PipelineAbObservation(planner, allocation,
            clock = { wall += 10; wall }, cpu = { cpu += 10; cpu }, thread = { thread },
            counter = { allocated += 1_000; allocated })
        fun start(): PreparationControl = PreparationControl().also {
            observation.armed = true
            observation.started(it, PreparationRole.GUI)
        }
    }

    private fun calibration(payload: PipelineAbPayload) = PipelineAbSelection(PipelineAbKind.CALIBRATION,
        PipelineAbProfile.NONE, PipelineAbMode.NONE, PipelineAbScenario.NONE, PipelineAbPath.ALLOCATION, payload, 0)
    private fun preparation(profile: PipelineAbProfile = PipelineAbProfile.G_PATTERN,
        mode: PipelineAbMode = PipelineAbMode.REFERENCE, path: PipelineAbPath = PipelineAbPath.TIMING) = PipelineAbSelection(
        PipelineAbKind.PREPARATION, profile, mode, PipelineAbScenario.NORMAL, path, PipelineAbPayload.NONE, 0)
    private fun fails(body: () -> Unit) {
        try { body(); fail("Expected closed selection rejection") } catch (_: IllegalArgumentException) { }
    }
}
