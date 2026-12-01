package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test

class VisualMemoryPlanTest {
    @Test fun fourCasesCoverNaturalAndSlowWaitWithoutSelection() {
        assertEquals(listOf(VisualMemoryCase(1, 0, 1), VisualMemoryCase(2, 0, 2),
            VisualMemoryCase(3, 5000, 1), VisualMemoryCase(4, 5000, 2)), VisualMemoryPlan.cases())
        assertEquals(1, VisualMemoryRole.GUI.frames)
        assertEquals(2, VisualMemoryRole.PLANNER.frames)
        assertEquals(listOf("YOUTUBE", "CLOCK"), VisualMemoryApp.entries.map { it.name })
    }

    @Test fun boundedInputRejectsOverflowAndOutOfContractSizes() {
        assertTrue(VisualMemoryContract.accepts(1080, 2280, 1_000_000, 0))
        assertTrue(VisualMemoryContract.accepts(4096, 4096, 16 * 1024 * 1024, 16L * 1024 * 1024))
        assertFalse(VisualMemoryContract.accepts(0, 2280, 1_000_000, 0))
        assertFalse(VisualMemoryContract.accepts(1080, 2280, 7, 0))
        assertFalse(VisualMemoryContract.accepts(1080, 2280, 16 * 1024 * 1024 + 1, 0))
        assertFalse(VisualMemoryContract.accepts(1080, 2280, 8, Long.MAX_VALUE))
        assertFalse(VisualMemoryContract.accepts(1080, 2280, 8, -1))
    }

    @Test fun rssParserUsesResidentPageFieldAndNoTextPayload() {
        val text = "12345 200 100 2 0 300 0\n".toByteArray()
        assertEquals(800L, VisualMemoryRssSampler.parseRss(text.size, text, 4))
        assertNull(VisualMemoryRssSampler.parseRss(0, text, 4))
        assertNull(VisualMemoryRssSampler.parseRss(text.size, text, 0))
        assertNull(VisualMemoryRssSampler.parseRss(4, "bad!".toByteArray(), 4))
        val overflow = "1 9223372036854775807 ".toByteArray()
        assertNull(VisualMemoryRssSampler.parseRss(overflow.size, overflow, 4))
    }

    @Test fun exportedContractsContainOnlyClosedMemoryMetadata() {
        assertEquals(16, VisualMemoryStats.FIELDS.size)
        assertEquals(5, VisualMemoryRssSampler.FIELDS.size)
        assertEquals(11, VisualMemoryContract.topFields.size)
        assertEquals(12, VisualMemoryContract.caseFields.size)
        assertEquals(8, VisualMemoryContract.loopFields.size)
        val fields = VisualMemoryStats.FIELDS + VisualMemoryRssSampler.FIELDS + VisualMemoryContract.topFields +
            VisualMemoryContract.caseFields + VisualMemoryContract.loopFields
        assertFalse(fields.any { it in setOf("png", "body", "key", "task", "text", "uri", "pid", "uid", "tid", "hash") })
        assertEquals("0.10.0-VM", VisualMemoryContract.VERSION)
    }
}
