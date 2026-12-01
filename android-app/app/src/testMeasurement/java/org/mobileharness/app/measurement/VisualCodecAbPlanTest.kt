package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.platform.PngEncodingMode

/** Plan/IPC/closed-data contracts only: no image, device, socket or model needed. */
class VisualCodecAbPlanTest {
    @Test fun ordinaryGroupsHaveNinetySixMeasuredEncodesAndIndependentSetupRows() {
        val groups = VisualCodecGroup.entries.filter { it != VisualCodecGroup.CALIBRATION }
        val plans = groups.map(VisualCodecAbPlan::trials)
        assertEquals(96, plans.flatten().count { it.phase == VisualCodecPhase.MEASURED })
        for ((index, plan) in plans.withIndex()) {
            assertEquals(30, plan.size)
            assertEquals((1..30).toList(), plan.map { it.seq })
            assertEquals(plan, VisualCodecAbPlan.trials(groups[index]))
            assertEquals(listOf(PngEncodingMode.SYSTEM_BASELINE, PngEncodingMode.FAST_LOSSLESS), plan.take(2).map { it.mode })
            assertTrue(plan.take(2).all { it.phase == VisualCodecPhase.SMOKE && it.pair == 0 })
            assertEquals(4, plan.count { it.phase == VisualCodecPhase.WARMUP })
            assertTrue(plan.all { it.marker == VisualCodecMarker.CPU })
        }
    }

    @Test fun twelvePairsAreSixBalancedBlocksBeforeAnyImageArrives() {
        val measured = VisualCodecAbPlan.trials(VisualCodecGroup.YOUTUBE).filter { it.phase == VisualCodecPhase.MEASURED }
        assertEquals(12, measured.map { it.pair }.toSet().size)
        assertEquals(6, measured.chunked(2).count { it.first().mode == PngEncodingMode.SYSTEM_BASELINE })
        for ((block, rows) in measured.groupBy { it.block }) {
            assertTrue(block in 1..6); assertEquals(4, rows.size)
            val pairs = rows.chunked(2)
            assertEquals(PngEncodingMode.entries.toSet(), pairs.first().map { it.mode }.toSet())
            assertEquals(PngEncodingMode.entries.toSet(), pairs.last().map { it.mode }.toSet())
            assertNotEquals(pairs.first().first().mode, pairs.last().first().mode)
            assertEquals(1, pairs.first().map { it.pair }.toSet().size)
            assertEquals(1, pairs.last().map { it.pair }.toSet().size)
        }
    }

    @Test fun calibrationIsSeparateAndBalancesEveryRouteAndMarker() {
        val plan = VisualCodecAbPlan.trials(VisualCodecGroup.CALIBRATION)
        assertEquals(24, plan.size)
        assertTrue(plan.all { it.phase == VisualCodecPhase.CALIBRATION })
        for (route in PngEncodingMode.entries) for (marker in VisualCodecMarker.entries) {
            assertEquals(4, plan.count { it.mode == route && it.marker == marker })
        }
        plan.chunked(2).forEach { pair ->
            assertEquals(PngEncodingMode.entries.toSet(), pair.map { it.mode }.toSet())
            assertEquals(1, pair.map { it.marker }.toSet().size)
        }
    }

    @Test fun invalidRawHeadersAreRejectedBeforeAllocation() {
        assertTrue(VisualCodecInputLimits.accepts(1080, 2280, 1, 0, 1080 * 2280 * 4))
        assertTrue(VisualCodecInputLimits.accepts(1, 1, 0, 1, 4))
        for (size in listOf(-1, 0, 4097, Int.MAX_VALUE)) {
            assertFalse(VisualCodecInputLimits.accepts(size, 1, 0, 0, 4))
            assertFalse(VisualCodecInputLimits.accepts(1, size, 0, 0, 4))
        }
        for (code in listOf(-1, 2, Int.MAX_VALUE)) {
            assertFalse(VisualCodecInputLimits.accepts(1, 1, code, 0, 4))
            assertFalse(VisualCodecInputLimits.accepts(1, 1, 0, code, 4))
        }
        for (size in listOf(-1, 0, 3, 5, VisualCodecInputLimits.MAX_RAW_BYTES + 1))
            assertFalse(VisualCodecInputLimits.accepts(1, 1, 0, 0, size))
        assertFalse(VisualCodecInputLimits.accepts(4096, 4096, 1, 0, 4096 * 4096 * 4))
    }

    @Test fun identityPolicyRejectsSelfAndSameSignatureUnrelatedCallers() {
        assertTrue(RealCaptureCallerPolicy.accepts(11001, 11001, 11002, true))
        assertFalse(RealCaptureCallerPolicy.accepts(11003, 11001, 11002, true))
        assertFalse(RealCaptureCallerPolicy.accepts(11002, 11002, 11002, true))
        assertFalse(RealCaptureCallerPolicy.accepts(11001, 11001, 11002, false))
    }

    @Test fun exportedContractHasNoPixelsContentIdentityOrImageHashes() {
        assertEquals(setOf("version", "status", "stage", "group", "code", "rows"), VisualCodecAbContract.topFields)
        assertEquals(27, VisualCodecAbContract.rowFields.size)
        val forbidden = setOf("png", "pixels", "bitmap", "input", "body", "request", "response", "task", "api_key",
            "image_hash", "coordinates", "trajectory", "uid", "thread_id", "serial", "timestamp")
        assertTrue(VisualCodecAbContract.rowFields.intersect(forbidden).isEmpty())
        assertTrue(VisualCodecAbContract.topFields.intersect(forbidden).isEmpty())
        assertTrue(VisualCodecAbContract.rowFields.containsAll(setOf("encode_cpu_ns", "encode_wall_ns", "calibration_cpu_ns",
            "calibration_wall_ns", "process_cpu_ms", "source_raw_equal", "native_load_before", "output_released")))
    }
}
