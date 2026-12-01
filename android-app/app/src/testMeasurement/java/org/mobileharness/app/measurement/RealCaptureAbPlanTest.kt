package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test

/** Pure pre-capture plan and boundary tests; no screenshots, socket, model or device access. */
class RealCaptureAbPlanTest {
    @Test fun ingressCallerNeedsActualDebugUidAndMatchingSignature() {
        assertTrue(RealCaptureCallerPolicy.accepts(10123, 10123, 10456, true))
        assertFalse(RealCaptureCallerPolicy.accepts(10123, 10123, 10456, false))
        assertFalse(RealCaptureCallerPolicy.accepts(10124, 10123, 10456, true))
        assertFalse(RealCaptureCallerPolicy.accepts(10456, 10123, 10456, true))
        assertFalse(RealCaptureCallerPolicy.accepts(10456, 10456, 10456, true))
        assertFalse(RealCaptureCallerPolicy.accepts(-1, -1, 10456, true))
    }
    @Test fun fixedPlanHas568TrialsAndNoPosthocRefills() {
        val plans = RealCaptureApp.entries.associateWith(RealCaptureAbPlan::trials)
        assertEquals(568, plans.values.sumOf { it.size })
        assertEquals(170, plans.getValue(RealCaptureApp.YOUTUBE).size)
        assertEquals(170, plans.getValue(RealCaptureApp.WIKIPEDIA).size)
        assertEquals(114, plans.getValue(RealCaptureApp.CLOCK).size)
        assertEquals(114, plans.getValue(RealCaptureApp.CALCULATOR).size)
        assertEquals(8, plans.values.flatten().count { it.phase == RealAbPhase.SMOKE })
        assertEquals(448, plans.values.flatten().count { it.phase != RealAbPhase.SMOKE && it.scenario == RealAbScenario.NORMAL })
        assertEquals(112, plans.values.flatten().count { it.scenario == RealAbScenario.CANCEL })
        for ((app, plan) in plans) {
            assertEquals((1..plan.size).toList(), plan.map { it.seq })
            assertEquals(plan, RealCaptureAbPlan.trials(app))
            assertEquals(listOf(RealAbMode.REFERENCE, RealAbMode.PIPELINED), plan.take(2).map { it.mode })
        }
    }

    @Test fun everyCellHasTwoWarmupsPerArmAndTwelveBalancedPairs() {
        for (app in RealCaptureApp.entries) {
            val cells = RealCaptureAbPlan.trials(app).filter { it.phase != RealAbPhase.SMOKE }
                .groupBy { Triple(it.role, it.path, it.scenario) }
            assertEquals(if (app.ordinal < 2) 6 else 4, cells.size)
            for ((key, cell) in cells) {
                assertEquals(28, cell.size)
                val warm = cell.take(4)
                assertTrue(warm.all { it.phase == RealAbPhase.WARMUP && it.pair == 0 })
                assertEquals(listOf(RealAbMode.REFERENCE, RealAbMode.PIPELINED, RealAbMode.REFERENCE, RealAbMode.PIPELINED), warm.map { it.mode })
                val pairs = cell.drop(4).chunked(2)
                assertEquals(12, pairs.size)
                assertEquals(6, pairs.count { it.first().mode == RealAbMode.REFERENCE })
                for ((index, pair) in pairs.withIndex()) {
                    assertEquals(2, pair.size)
                    assertEquals(setOf(RealAbMode.REFERENCE, RealAbMode.PIPELINED), pair.map { it.mode }.toSet())
                    assertTrue(pair.all { it.phase == RealAbPhase.MEASURED && it.pair == index + 1 })
                    val firstR = (index + 1 + app.ordinal + key.first.ordinal + key.second.ordinal + key.third.ordinal) % 2 == 0
                    assertEquals(if (firstR) RealAbMode.REFERENCE else RealAbMode.PIPELINED, pair.first().mode)
                }
                if (key.third == RealAbScenario.CANCEL) assertEquals(RealAbRole.GUI, key.first)
            }
        }
    }

    @Test fun inputBoundsRejectOversizedOrInvalidHeadersBeforeAllocation() {
        assertTrue(RealCaptureInputLimits.accepts(1080, 2280, 300_000, 0))
        assertTrue(RealCaptureInputLimits.accepts(4096, 4096, RealCaptureInputLimits.MAX_IMAGE, RealCaptureInputLimits.MAX_IMAGE.toLong()))
        for (width in listOf(-1, 0, 4097, Int.MAX_VALUE)) assertFalse(RealCaptureInputLimits.accepts(width, 1, 8, 0))
        for (height in listOf(-1, 0, 4097, Int.MAX_VALUE)) assertFalse(RealCaptureInputLimits.accepts(1, height, 8, 0))
        for (bytes in listOf(-1, 0, 7, RealCaptureInputLimits.MAX_IMAGE + 1, Int.MAX_VALUE))
            assertFalse(RealCaptureInputLimits.accepts(1, 1, bytes, 0))
        assertFalse(RealCaptureInputLimits.accepts(1, 1, 8, -1))
        assertFalse(RealCaptureInputLimits.accepts(1, 1, 8, RealCaptureInputLimits.MAX_TOTAL.toLong()))
    }

    @Test fun exportedFieldsAreClosedAndExcludePixelsContentAndIdentities() {
        assertEquals(setOf("version", "status", "stage", "app", "code", "rows"), RealCaptureAbContract.topFields)
        assertEquals(28, RealCaptureAbContract.rowFields.size)
        assertTrue(RealCaptureAbContract.rowFields.containsAll(setOf("worker_cpu_ns", "allocated_bytes_delta", "prepare_wall_ns",
            "gate_to_owned_clean_ns", "owners_retired", "source_unchanged", "bytes_equal")))
        val forbidden = setOf("png", "pixels", "body", "request", "response", "task", "api_key", "endpoint", "image_hash",
            "session_id", "frame_id", "coordinates", "trajectory", "uid", "thread_id", "serial")
        assertTrue(RealCaptureAbContract.rowFields.intersect(forbidden).isEmpty())
        assertTrue(RealCaptureAbContract.topFields.intersect(forbidden).isEmpty())
        assertTrue(RealCaptureAbContract.codes.containsAll(setOf("INPUT_REJECTED", "UNAUTHORIZED_PEER", "OWNER_RETIREMENT_UNCONFIRMED")))
    }
}
