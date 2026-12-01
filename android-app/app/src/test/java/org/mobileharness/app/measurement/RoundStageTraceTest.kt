package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test

class RoundStageTraceTest {
    private class Endpoints {
        var wall = 1_000L
        var cpu: Long? = 100L
        var thread = 7L
        var cpuReads = 0
        var identityReads = 0
        fun trace(capacity: Int = 32) = RoundStageTrace(1_000L, { wall },
            { cpuReads++; cpu }, { identityReads++; thread }, capacity)
    }

    @Test fun sameThreadCpuAndRelativeWallHaveIndependentUnits() {
        val values = Endpoints(); val trace = values.trace()
        values.wall = 1_010; trace.begin(MeasureStage.PNG_ENCODE, 1)
        values.wall = 1_090; values.cpu = 130; trace.end(MeasureStage.PNG_ENCODE, 1)
        val row = trace.snapshot().records.single()
        assertEquals(10L, row.startOffsetNs)
        assertEquals(90L, row.endOffsetNs)
        assertEquals(80L, row.wallNs)
        assertEquals(30L, row.cpuNs)
        assertTrue(row.cpuValid)
        assertEquals(2, values.cpuReads)
        assertEquals(2, values.identityReads)
    }

    @Test fun asynchronousCaptureNeverReadsOrInventsThreadCpu() {
        val values = Endpoints(); val trace = values.trace()
        trace.begin(MeasureStage.CAPTURE_REQUEST, 19)
        values.wall += 50; values.thread = 8
        trace.end(MeasureStage.CAPTURE_REQUEST, 19)
        val row = trace.snapshot().records.single()
        assertEquals(50L, row.wallNs)
        assertNull(row.cpuNs)
        assertFalse(row.cpuValid)
        assertEquals(0, values.cpuReads)
        assertEquals(0, values.identityReads)
    }

    @Test fun crossThreadNullNegativeAndReversedCpuRemainMissingRatherThanZero() {
        fun scenario(start: Long?, end: Long?, crossThread: Boolean = false): RoundStageRecord {
            val values = Endpoints(); values.cpu = start
            val trace = values.trace(); trace.begin(MeasureStage.PIXEL_COPY, 11)
            values.wall += 50; values.cpu = end
            if (crossThread) values.thread++
            trace.end(MeasureStage.PIXEL_COPY, 11)
            return trace.snapshot().records.single()
        }
        for (row in listOf(scenario(100, 150, true), scenario(null, 150), scenario(100, null),
            scenario(-1, 150), scenario(100, -1), scenario(150, 100))) {
            assertNull(row.cpuNs)
            assertFalse(row.cpuValid)
            assertEquals(50L, row.wallNs)
        }
        val unchanged = scenario(100, 100)
        assertEquals(0L, unchanged.cpuNs)
        assertTrue(unchanged.cpuValid) // An actual equal counter differs from an unavailable reading.
    }

    @Test fun nestedSpansKeepTheirOwnCpuWithoutSummingChildrenIntoParents() {
        val values = Endpoints(); val trace = values.trace()
        trace.begin(MeasureStage.REQUEST_PREFLIGHT, 1)
        values.wall += 10; values.cpu = 105; trace.begin(MeasureStage.JSON_ENCODE, 2)
        values.wall += 20; values.cpu = 115; trace.end(MeasureStage.JSON_ENCODE, 2)
        values.wall += 10; values.cpu = 120; trace.end(MeasureStage.REQUEST_PREFLIGHT, 1)
        val rows = trace.snapshot().records
        assertEquals(listOf(1, 2), rows.map { it.seq })
        assertEquals(listOf(40L, 20L), rows.map { it.wallNs })
        assertEquals(listOf(20L, 10L), rows.map { it.cpuNs })
    }

    @Test fun boundedCapacityDropsWithoutCreatingLateRecordsOrReadingCounters() {
        val values = Endpoints(); val trace = values.trace(2)
        trace.begin(MeasureStage.PNG_ENCODE, 101)
        trace.begin(MeasureStage.PNG_ENCODE, 201)
        val reads = values.cpuReads
        repeat(4) { trace.begin(MeasureStage.PNG_ENCODE, 301 + it) }
        assertEquals(reads, values.cpuReads)
        trace.end(MeasureStage.PNG_ENCODE, 101)
        trace.end(MeasureStage.PNG_ENCODE, 201)
        repeat(4) { trace.end(MeasureStage.PNG_ENCODE, 301 + it) }
        val result = trace.snapshot()
        assertEquals(2, result.records.size)
        assertEquals(4, result.dropped)
        assertEquals(0, result.incomplete)
        assertEquals(0, result.errors)
    }

    @Test fun cookiesAreMatchedDespiteHashCollisionsAndOutOfOrderTerminals() {
        val values = Endpoints(); val trace = values.trace(4)
        // All of these collide modulo the fixed eight-entry index.
        for (cookie in listOf(1, 9, 17, 25)) trace.begin(MeasureStage.PNG_OUTPUT_COPY, cookie)
        for (cookie in listOf(17, 1, 25, 9)) {
            values.wall++; values.cpu = values.cpu!! + 1
            trace.end(MeasureStage.PNG_OUTPUT_COPY, cookie)
        }
        assertEquals(listOf(2L, 4L, 1L, 3L), trace.snapshot().records.map { it.wallNs })
        assertEquals(0, trace.snapshot().errors)
    }

    @Test fun duplicateAndForeignTerminalsCannotChangeCompletedMeasurements() {
        val values = Endpoints(); val trace = values.trace()
        trace.begin(MeasureStage.PNG_ENCODE, 77)
        values.wall += 5; values.cpu = 103; trace.end(MeasureStage.PNG_ENCODE, 77)
        val before = trace.snapshot()
        values.wall += 100; values.cpu = 199
        trace.end(MeasureStage.PNG_ENCODE, 77)
        trace.end(MeasureStage.PNG_ENCODE, 88)
        assertEquals(before, trace.snapshot())
    }

    @Test fun closeLeavesPendingIncompleteAndRejectsAllLateCounterReads() {
        val values = Endpoints(); val trace = values.trace()
        trace.begin(MeasureStage.PNG_ENCODE, 1)
        trace.close()
        val reads = values.cpuReads
        trace.end(MeasureStage.PNG_ENCODE, 1)
        trace.begin(MeasureStage.PNG_ENCODE, 2)
        val result = trace.snapshot()
        assertTrue(result.records.isEmpty())
        assertEquals(1, result.incomplete)
        assertEquals(reads, values.cpuReads)
    }

    @Test fun regressingWallAndThrowingReadersDoNotPublishFabricatedZeroMeasurements() {
        val values = Endpoints(); val trace = values.trace()
        values.wall += 20; trace.begin(MeasureStage.PNG_ENCODE, 1)
        values.wall -= 10; trace.end(MeasureStage.PNG_ENCODE, 1)
        assertTrue(trace.snapshot().records.isEmpty())
        assertEquals(1, trace.snapshot().incomplete)
        assertEquals(1, trace.snapshot().errors)
        val failing = RoundStageTrace(0, { 5L }, { throw IllegalStateException() }, { 7L })
        failing.begin(MeasureStage.PNG_ENCODE, 9); failing.end(MeasureStage.PNG_ENCODE, 9)
        assertNull(failing.snapshot().records.single().cpuNs)
        assertEquals(2, failing.snapshot().errors)
    }

    @Test fun onlyApprovedSynchronousStagesReadCpuCounters() {
        val expected = setOf(MeasureStage.PIXEL_COPY, MeasureStage.PNG_ENCODE, MeasureStage.PNG_OUTPUT_COPY, MeasureStage.PNG_COMPLETE,
            MeasureStage.REQUEST_PREFLIGHT, MeasureStage.KEY_RESOLVE, MeasureStage.BASE64_ENCODE,
            MeasureStage.JSON_ENCODE, MeasureStage.HTTP_UPLOAD, MeasureStage.HTTP_RESPONSE_READ,
            MeasureStage.RESPONSE_PARSE, MeasureStage.AUDIT_APPEND)
        assertEquals(expected, MeasureStage.entries.filter { RoundStageTrace.measuresCpu(it) }.toSet())
    }

    @Test fun markerTraceMeasuresWorkWithoutChangingResultOrRecorderStatus() {
        val values = Endpoints(); val trace = values.trace()
        val recorder = MeasurementRecorder(clock = { values.wall }, trace = trace)
        assertTrue(PerformanceMarkers.install(recorder))
        try {
            val result = PerformanceMarkers.measure(MeasureStage.PNG_ENCODE) {
                values.wall += 30; values.cpu = 117
                42
            }
            assertEquals(42, result)
        } finally { PerformanceMarkers.remove(recorder); trace.close() }
        assertEquals(MeasureStatus.COMPLETE, recorder.snapshot().records.single().status)
        assertEquals(30L, trace.snapshot().records.single().wallNs)
        assertEquals(17L, trace.snapshot().records.single().cpuNs)
        assertEquals(0, trace.snapshot().incomplete)
    }
}
