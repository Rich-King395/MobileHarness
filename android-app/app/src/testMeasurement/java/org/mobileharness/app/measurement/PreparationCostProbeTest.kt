package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.model.*

class PreparationCostProbeTest {
    private val legacyModes = listOf(PreparationMode.REFERENCE, PreparationMode.CHUNKED, PreparationMode.CANCELLABLE)

    @Test fun twoBalancedPathPairsCoverExactlyFortyEightNormalTrials() {
        val trials = buildList {
            for (profile in PreparationProbeProfile.entries) for (mode in legacyModes) for (group in 0..1) {
                val paths = if (group == 0) PreparationCostPath.entries else PreparationCostPath.entries.reversed()
                paths.forEach { add(group to PreparationCostSelection(profile, mode, it)) }
            }
        }
        assertEquals(48, trials.size)
        assertEquals(24, trials.map { it.second }.toSet().size)
        trials.groupBy { Triple(it.first, it.second.profile, it.second.mode) }.values.forEach { pair ->
            assertEquals(PreparationCostPath.entries.toSet(), pair.map { it.second.path }.toSet())
        }
        assertEquals(12, trials.chunked(2).count { it.first().second.path == PreparationCostPath.COARSE })
        assertEquals(12, trials.chunked(2).count { it.first().second.path == PreparationCostPath.ENDPOINT })
    }

    @Test fun fusedPipelineCannotBeMislabeledAsAFrozenD1Condition() {
        for (path in PreparationCostPath.entries) {
            try {
                PreparationCostSelection(PreparationProbeProfile.G_NOISE, PreparationMode.PIPELINED, path)
                fail("A new pipeline requires a new measurement contract")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun endpointIgnoresPlannerSetupAndReadsCpuOnlyFourTimesForTarget() {
        val fixture = ClockFixture()
        val observation = fixture.observation(PreparationCostPath.ENDPOINT, planner = true)
        val setup = PreparationControl()
        observation.started(setup, PreparationRole.GUI)
        observation.bodyCreated(setup); observation.workExited(setup); observation.workerCleaned(setup); observation.bodyCleared(setup)
        assertEquals(0, observation.endpointReads)
        assertFalse(observation.workerDone.isCompleted)

        val target = PreparationControl()
        observation.started(target, PreparationRole.PLANNER)
        observation.bodyCreated(target); observation.workExited(target); observation.workerCleaned(target)
        fixture.thread = 2 // Caller cleanup is intentionally outside the worker CPU domain.
        observation.bodyCleared(target)
        assertTrue(observation.valid())
        assertEquals(4, observation.endpointReads)
        assertEquals(0, observation.stageReads)
        assertTrue(observation.records.isEmpty())
        assertEquals(30L, observation.workerCpu())
        assertTrue(observation.ownedClean()!! > observation.cleanAt)
    }

    @Test fun coarseRecordsInclusiveParentsAndNeverSamplesCallerBodyCleanupCpu() {
        val fixture = ClockFixture()
        val observation = fixture.observation(PreparationCostPath.COARSE)
        val target = PreparationControl()
        observation.started(target, PreparationRole.GUI)
        val total = observation.begin(target, PreparationCostStage.BASE64_TOTAL, 0)!!
        val build = observation.begin(target, PreparationCostStage.BASE64_BUILD, 0)!!
        observation.end(target, build, PreparationCostStatus.COMPLETE, 100, 80, 0)
        val wipe = observation.begin(target, PreparationCostStage.BASE64_CLEANUP, 0)!!
        observation.end(target, wipe, PreparationCostStatus.COMPLETE, 100, 80, 100)
        observation.end(target, total, PreparationCostStatus.COMPLETE, -1, -1, -1)
        observation.bodyCreated(target); observation.workExited(target); observation.workerCleaned(target)
        fixture.thread = 2
        val body = observation.begin(target, PreparationCostStage.BODY_CLEANUP, -1)!!
        observation.end(target, body, PreparationCostStatus.COMPLETE, 80, 80, 80)
        observation.bodyCleared(target)

        assertTrue(observation.valid())
        assertTrue(observation.sameThread)
        assertEquals(4, observation.endpointReads)
        assertEquals(6, observation.stageReads)
        assertEquals("WORKER", observation.records[0].parent)
        assertEquals("BASE64_TOTAL", observation.records[1].parent)
        assertEquals(1, observation.records[1].depth)
        assertEquals("BASE64_TOTAL", observation.records[2].parent)
        assertEquals("OWNED_RESULT", observation.records[3].parent)
        assertNull(observation.records[3].startCpu)
        assertNull(observation.records[3].endCpu)
        val records = observation.jsonRecords()
        for (index in 0 until records.length()) {
            assertEquals(PreparationCostProbeContract.recordFields, records.getJSONObject(index).keys().asSequence().toSet())
        }
        assertEquals("CALLER", records.getJSONObject(3).getString("domain"))
        assertEquals("CALLER_NOT_SAMPLED", records.getJSONObject(3).getString("cpu_availability"))
        assertTrue(records.getJSONObject(3).isNull("cpu_ns"))
        assertEquals(100L, records.getJSONObject(2).getLong("cleared_bytes"))
    }

    @Test fun endpointCannotSilentlyAcceptAStageCallback() {
        val fixture = ClockFixture()
        val observation = fixture.observation(PreparationCostPath.ENDPOINT)
        val target = PreparationControl()
        observation.started(target, PreparationRole.GUI)
        assertNull(observation.begin(target, PreparationCostStage.JSON_SERIALIZE, -1))
        observation.workExited(target); observation.workerCleaned(target)
        assertEquals(4, observation.endpointReads)
        assertEquals(0, observation.stageReads)
        assertEquals(1, observation.errors)
        assertFalse(observation.valid())
    }

    @Test fun crossThreadWorkerAndNonmonotonicCpuAreInvalidEvidence() {
        val fixture = ClockFixture()
        val observation = fixture.observation(PreparationCostPath.ENDPOINT)
        val target = PreparationControl()
        observation.started(target, PreparationRole.GUI)
        fixture.cpu = -100
        observation.workExited(target); observation.workerCleaned(target)
        assertFalse(observation.monotonic)
        assertNull(observation.workerCpu())
        assertFalse(observation.valid())

        val other = fixture.observation(PreparationCostPath.ENDPOINT)
        val second = PreparationControl()
        other.started(second, PreparationRole.GUI)
        fixture.thread = 2
        other.workExited(second); other.workerCleaned(second)
        assertFalse(other.sameThread)
        assertTrue(other.workerDone.isCompleted)
        assertNull(other.workerCpu())
        assertFalse(other.valid())
    }

    @Test fun boundedRecorderRejectsDropsAndOutOfOrderClosure() {
        val fixture = ClockFixture()
        val observation = fixture.observation(PreparationCostPath.COARSE, capacity = 1)
        val target = PreparationControl()
        observation.started(target, PreparationRole.GUI)
        val total = observation.begin(target, PreparationCostStage.BASE64_TOTAL, 0)!!
        assertNull(observation.begin(target, PreparationCostStage.BASE64_BUILD, 0))
        observation.end(target, total, PreparationCostStatus.COMPLETE, -1, -1, -1)
        observation.workExited(target); observation.workerCleaned(target)
        assertEquals(1, observation.dropped)
        assertEquals(1, observation.records.size)
        assertFalse(observation.valid())

        val second = fixture.observation(PreparationCostPath.COARSE)
        val control = PreparationControl()
        second.started(control, PreparationRole.GUI)
        val parent = second.begin(control, PreparationCostStage.BASE64_TOTAL, 0)!!
        val child = second.begin(control, PreparationCostStage.BASE64_BUILD, 0)!!
        second.end(control, parent, PreparationCostStatus.COMPLETE, -1, -1, -1)
        second.end(control, child, PreparationCostStatus.COMPLETE, -1, -1, -1)
        second.workExited(control); second.workerCleaned(control)
        assertTrue(second.errors > 0)
        assertFalse(second.valid())
    }

    @Test fun cpuReadFailureCannotBeSwallowedIntoAnOkMeasurement() {
        var wall = 100L
        val selection = PreparationCostSelection(PreparationProbeProfile.G_PATTERN, PreparationMode.REFERENCE, PreparationCostPath.ENDPOINT)
        val observation = PreparationCostObservation(selection, clock = { wall++ }, cpu = { error("clock unavailable") }, thread = { 1L })
        val target = PreparationControl(lifecycleObserver = observation)
        target.started(PreparationRole.GUI); target.workExited(); target.workerCleaned()
        assertEquals(4, observation.endpointReads)
        assertEquals(4, observation.errors)
        assertTrue(observation.workerDone.isCompleted)
        assertNull(observation.workerCpu())
        assertFalse(observation.valid())
    }

    @Test fun zeroCpuClockIsUnusableButAnIndividualZeroCpuStageIsValid() {
        var wall = 100L
        var ticks = 0L
        val selection = PreparationCostSelection(PreparationProbeProfile.G_PATTERN, PreparationMode.REFERENCE, PreparationCostPath.ENDPOINT)
        val zero = PreparationCostObservation(selection, clock = { wall++ }, cpu = { ticks }, thread = { 1L })
        val first = PreparationControl()
        zero.started(first, PreparationRole.GUI); zero.bodyCreated(first)
        zero.workExited(first); zero.workerCleaned(first); zero.bodyCleared(first)
        assertEquals(0L, zero.workerCpu())
        assertFalse(zero.valid())

        var currentThread = 1L
        val coarse = PreparationCostObservation(selection.copy(path = PreparationCostPath.COARSE),
            clock = { wall++ }, cpu = { ticks }, thread = { currentThread })
        val second = PreparationControl()
        ticks = 10L
        coarse.started(second, PreparationRole.GUI)
        val stage = coarse.begin(second, PreparationCostStage.JSON_SERIALIZE, -1)!!
        coarse.end(second, stage, PreparationCostStatus.COMPLETE, -1, -1, -1)
        coarse.bodyCreated(second); coarse.workExited(second)
        ticks = 20L
        coarse.workerCleaned(second); currentThread = 2L; coarse.bodyCleared(second)
        assertEquals(10L, coarse.workerCpu())
        assertEquals(0L, coarse.jsonRecords().getJSONObject(0).getLong("cpu_ns"))
        assertTrue(coarse.valid())
    }

    @Test fun everyWorkerRecordMustRetainCpuEndpointsCompleteStatusAndWorkerBounds() {
        val fixture = ClockFixture()
        val observation = fixture.observation(PreparationCostPath.COARSE)
        val target = PreparationControl()
        observation.started(target, PreparationRole.GUI)
        val stage = observation.begin(target, PreparationCostStage.JSON_SERIALIZE, -1)!!
        observation.end(target, stage, PreparationCostStatus.COMPLETE, -1, -1, -1)
        observation.bodyCreated(target); observation.workExited(target); observation.workerCleaned(target)
        fixture.thread = 2; observation.bodyCleared(target)
        assertTrue(observation.valid())
        val record = observation.records.single()
        val cpuEnd = record.endCpu
        record.endCpu = null
        assertFalse(observation.valid())
        record.endCpu = -1
        assertFalse(observation.valid())
        record.endCpu = record.startCpu!! - 1
        assertFalse(observation.valid())
        record.endCpu = cpuEnd
        observation.records[0] = record.copy(startCpu = null)
        assertFalse(observation.valid())
        observation.records[0] = record
        record.status = PreparationCostStatus.CANCELLED
        assertFalse(observation.valid())
        record.status = PreparationCostStatus.FAILED
        assertFalse(observation.valid())
        record.status = PreparationCostStatus.COMPLETE
        val end = record.end
        record.end = observation.cleanAt + 1
        assertFalse(observation.valid())
        record.end = end
        assertTrue(observation.valid())
    }

    @Test fun successfulNormalEvidenceRequiresCreatedAndClearedBodyMarkers() {
        val fixture = ClockFixture()
        val missingCreated = fixture.observation(PreparationCostPath.ENDPOINT)
        val first = PreparationControl()
        missingCreated.started(first, PreparationRole.GUI)
        missingCreated.workExited(first); missingCreated.workerCleaned(first)
        fixture.thread = 2; missingCreated.bodyCleared(first)
        assertFalse(missingCreated.valid())

        val missingCleared = fixture.observation(PreparationCostPath.ENDPOINT)
        val second = PreparationControl()
        missingCleared.started(second, PreparationRole.GUI); missingCleared.bodyCreated(second)
        missingCleared.workExited(second); missingCleared.workerCleaned(second)
        assertFalse(missingCleared.valid())
    }

    @Test fun callerCleanupMustBeginAfterWorkerCleanupAndCannotContainCpuSamples() {
        val fixture = ClockFixture()
        val observation = fixture.observation(PreparationCostPath.COARSE)
        val target = PreparationControl()
        observation.started(target, PreparationRole.GUI)
        val stage = observation.begin(target, PreparationCostStage.JSON_SERIALIZE, -1)!!
        observation.end(target, stage, PreparationCostStatus.COMPLETE, -1, -1, -1)
        observation.bodyCreated(target); observation.workExited(target); observation.workerCleaned(target)
        fixture.thread = 2
        val body = observation.begin(target, PreparationCostStage.BODY_CLEANUP, -1)!!
        observation.end(target, body, PreparationCostStatus.COMPLETE, 5, 5, 5); observation.bodyCleared(target)
        assertTrue(observation.valid())
        val cleanup = observation.records.last()
        observation.records[1] = cleanup.copy(start = observation.cleanAt - 1)
        assertFalse(observation.valid())
        observation.records[1] = cleanup.copy(startCpu = 0)
        assertFalse(observation.valid())
        observation.records[1] = cleanup
        assertTrue(observation.valid())
    }

    @Test fun closedSchemaDoesNotAdmitPayloadsOrRuntimeIdentities() {
        val groups = listOf(PreparationCostProbeContract.strings, PreparationCostProbeContract.booleans,
            PreparationCostProbeContract.counts, PreparationCostProbeContract.nullableCounts, PreparationCostProbeContract.arrays)
        assertEquals(groups.sumOf { it.size }, PreparationCostProbeContract.fields.size)
        val forbidden = setOf("body", "request", "response", "api_key", "endpoint", "png", "image_hash", "task", "coordinates",
            "trajectory", "session_id", "thread_id", "tid", "serial", "uuid")
        assertTrue(PreparationCostProbeContract.fields.intersect(forbidden).isEmpty())
        assertTrue(PreparationCostProbeContract.recordFields.intersect(forbidden).isEmpty())
    }

    private class ClockFixture {
        var wall = 100L
        var cpu = 0L
        var thread = 1L
        fun observation(path: PreparationCostPath, planner: Boolean = false, capacity: Int = 64) = PreparationCostObservation(
            PreparationCostSelection(if (planner) PreparationProbeProfile.P1_PATTERN else PreparationProbeProfile.G_PATTERN,
                PreparationMode.REFERENCE, path),
            clock = { wall += 10; wall }, cpu = { cpu += 10; cpu }, thread = { thread }, capacity = capacity,
        )
    }
}
