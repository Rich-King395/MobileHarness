package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test

class PngTailCpuBoundsTest {
    private fun checkpoints() = PngCpuCheckpoints().apply {
        add(10, 100, 12, 7)
        add(20, 108, 22, 7)
        add(30, 116, 32, 7)
        add(40, 124, 42, 7)
        add(50, 130, 52, 7)
    }

    @Test fun twoEndpointsAreBoundedInsteadOfUsingFinalReadAsExactReturnCpu() {
        val result = checkpoints().remaining(25, 15, 45, true)
        assertEquals("BOUNDED", result.availability)
        assertEquals(8L, result.lowerNs) // L(return)=124 minus U(control)=116.
        assertEquals(22L, result.upperNs) // U(return)=130 minus L(control)=108.
        assertEquals(14L, result.widthNs)
        assertEquals(8L, result.gapWallNs)
    }

    @Test fun readsWhoseWallIntervalContainsBoundaryAreSkipped() {
        val samples = checkpoints()
        val result = samples.bracket(21)!!
        assertEquals(100L, result.lowerCpu)
        assertEquals(116L, result.upperCpu)
        assertEquals(18L, result.gapWallNs)
    }

    @Test fun exactSampleBoundaryAndEqualCpuAreAllowed() {
        val samples = PngCpuCheckpoints().apply {
            add(10, 100, 12, 1); add(20, 100, 22, 1)
            add(30, 105, 32, 1); add(40, 105, 42, 1)
        }
        val result = samples.remaining(22, 15, 35, true)
        assertEquals("BOUNDED", result.availability)
        assertEquals(0L, result.lowerNs)
        assertEquals(5L, result.upperNs)
    }

    @Test fun offAndOutOfCallNeverProduceInventedZeroTail() {
        for (result in listOf(checkpoints().remaining(25, 15, 45, false),
            checkpoints().remaining(14, 15, 45, true), checkpoints().remaining(45, 15, 45, true))) {
            assertNull(result.lowerNs); assertNull(result.upperNs); assertNull(result.widthNs)
        }
        assertEquals("DISABLED", checkpoints().remaining(25, 15, 45, false).availability)
        assertEquals("BOUNDARY_OUTSIDE_ENCODING", checkpoints().remaining(null, 15, 45, true).availability)
    }

    @Test fun missingReturnBracketIsUnknownRatherThanEndpointGuess() {
        val samples = PngCpuCheckpoints().apply { add(10, 100, 12, 1); add(20, 108, 22, 1) }
        assertEquals("BRACKET_MISSING", samples.remaining(15, 13, 30, true).availability)
    }

    @Test fun overflowThreadChangeAndReversedCountersAreClosedFailures() {
        val overflow = PngCpuCheckpoints(2).apply {
            add(10, 100, 12, 1); add(20, 108, 22, 1); add(30, 116, 32, 1)
        }
        assertEquals("SAMPLE_OVERFLOW", overflow.remaining(15, 13, 25, true).availability)
        assertEquals(1, overflow.dropped)
        val foreign = checkpoints().apply { add(60, 140, 62, 8) }
        assertEquals("CROSS_THREAD", foreign.remaining(25, 15, 45, true).availability)
        val reversed = checkpoints().apply { add(60, 129, 62, 7) }
        assertEquals("CLOCK_INVALID", reversed.remaining(25, 15, 45, true).availability)
        val unsupported = PngCpuCheckpoints().apply { add(10, -1, 12, 1) }
        assertFalse(unsupported.monotonic)
        assertNull(unsupported.firstCpu())
    }

    @Test fun sampleBookkeepingReportsActualReadAndGapWindows() {
        val samples = checkpoints()
        assertEquals(5, samples.size)
        assertEquals(100L, samples.firstCpu())
        assertEquals(130L, samples.lastCpu())
        assertEquals(2L, samples.maxReadWallNs)
        assertEquals(8L, samples.maxGapWallNs)
        assertTrue(samples.threadMatch)
        assertTrue(samples.monotonic)
    }

    @Test fun wholeWindowNonAdvancingCounterIsUnavailableNotZeroCpu() {
        val samples = PngCpuCheckpoints().apply {
            add(10, 100, 12, 1); add(20, 100, 22, 1)
            add(30, 100, 32, 1); add(40, 100, 42, 1)
        }
        assertTrue(samples.monotonic)
        val result = samples.remaining(25, 15, 35, true)
        assertEquals("CLOCK_INVALID", result.availability)
        assertNull(result.lowerNs)
        assertNull(result.upperNs)
    }
}
