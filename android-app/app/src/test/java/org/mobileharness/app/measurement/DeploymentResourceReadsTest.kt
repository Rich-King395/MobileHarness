package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test

class DeploymentResourceReadsTest {
    @Test fun disabledAndSealedGatesNeverInvokeResourceReaders() {
        var cpuCalls = 0; var rssCalls = 0
        val gate = DeploymentResourceReads({ true }, { (++cpuCalls).toLong() }, { (++rssCalls).toLong() })
        assertNull(gate.rss()); assertNull(gate.closeCpu())
        assertEquals(0, cpuCalls); assertEquals(0, rssCalls)
        assertEquals(1L, gate.openCpu()); assertEquals(1L, gate.rss())
        assertEquals(2L, gate.closeCpu())
        repeat(5) { assertNull(gate.rss()); assertNull(gate.closeCpu()) }
        assertEquals(2, cpuCalls); assertEquals(1, rssCalls)
    }

    @Test fun handoffOnlyFlowNeedsNoResourceCounterEvenWhenControlEventsContinue() {
        val gate = DeploymentResourceReads({ true }, { error("CPU_FORBIDDEN") }, { error("RSS_FORBIDDEN") })
        repeat(10) { gate.closeWithoutRead(); assertNull(gate.rss()); assertNull(gate.closeCpu()) }
        assertFalse(gate.isOpen)
    }

    @Test fun unownedCallbackCannotStartOrSampleResources() {
        var owner = false; var calls = 0
        val gate = DeploymentResourceReads({ owner }, { calls++; 10L }, { calls++; 20L })
        assertNull(gate.openCpu()); assertFalse(gate.isOpen); assertEquals(0, calls)
        owner = true; gate.openCpu()
        owner = false; assertNull(gate.rss()); assertNull(gate.closeCpu()); assertEquals(1, calls)
        owner = true; gate.closeCpu(); assertEquals(2, calls)
    }

    @Test fun acceptedReturnWouldRequireAnExplicitFreshBaseline() {
        val values = ArrayDeque(listOf(10L, 15L, 500L, 505L))
        val gate = DeploymentResourceReads({ true }, { values.removeFirst() }, { 20L })
        assertEquals(10L, gate.openCpu()); assertEquals(15L, gate.closeCpu())
        // Arbitrary CPU consumed while sealed is never sampled or subtracted across the gap.
        assertNull(gate.closeCpu())
        assertEquals(500L, gate.openCpu()); assertEquals(505L, gate.closeCpu())
        assertTrue(values.isEmpty())
    }

    @Test fun unavailableCountersRemainMissingAndCannotKeepAClosedGateOpen() {
        val gate = DeploymentResourceReads({ true }, { -1L }, { throw IllegalStateException("FIXED") })
        assertNull(gate.openCpu()); assertTrue(gate.isOpen)
        assertNull(gate.rss()); assertNull(gate.closeCpu()); assertFalse(gate.isOpen)
    }
}
