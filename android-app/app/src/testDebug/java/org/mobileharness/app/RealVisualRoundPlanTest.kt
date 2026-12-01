package org.mobileharness.app

import org.junit.Assert.*
import org.junit.Test

class RealVisualRoundPlanTest {
    @Test fun sourceReadyKeepsTwelveBalancedFormalPairsAndSeparateWarmup() {
        val rows = RealVisualRoundPlan.trials("SOURCE_READY")
        assertEquals(30, rows.size)
        assertEquals((1..30).toList(), rows.map { it.seq })
        assertEquals(2, rows.count { it.phase == "SMOKE" })
        assertEquals(4, rows.count { it.phase == "WARMUP" })
        val measured = rows.filter { it.phase == "MEASURED" }
        assertEquals(24, measured.size)
        for (block in 1..6) {
            val pairs = measured.filter { it.block == block }.chunked(2)
            assertEquals(2, pairs.size)
            assertEquals(setOf(listOf("A", "B"), listOf("B", "A")), pairs.map { p -> p.map { it.mode } }.toSet())
            assertTrue(pairs.all { it[0].pair == it[1].pair })
        }
        assertEquals((1..12).toSet(), measured.map { it.pair }.toSet())
    }

    @Test fun sourceReadyScheduleIsIndependentOfAppInputAndRepeatable() {
        assertEquals(VisualRoundAbPlan.trials(), RealVisualRoundPlan.trials("SOURCE_READY"))
        assertEquals(RealVisualRoundPlan.trials("SOURCE_READY"), RealVisualRoundPlan.trials("SOURCE_READY"))
    }

    @Test fun liveCaptureIsOnlyTwoDescriptivePairsWithoutInventedWarmup() {
        val rows = RealVisualRoundPlan.trials("LIVE_CAPTURE")
        assertEquals(listOf("A", "B", "B", "A"), rows.map { it.mode })
        assertEquals(listOf(1, 1, 2, 2), rows.map { it.pair })
        assertTrue(rows.all { it.phase == "MEASURED" && it.block == 1 })
        assertEquals((1..4).toList(), rows.map { it.seq })
    }

    @Test fun anUnknownScopeCannotFallBackToAClaimedPerformancePlan() {
        assertThrows(IllegalArgumentException::class.java) { RealVisualRoundPlan.trials("UNKNOWN") }
    }
}
