package org.mobileharness.app

import org.junit.Assert.*
import org.junit.Test

class VisualLoopbackGeometryTest {
    @Test fun legacyDoesNotDeclareGeometryAndConfiguredInputIsRealOnlyBoundedPair() {
        assertTrue(VisualLoopbackGeometry.accepts(VisualLoopbackSource.SYNTHETIC_ONLY, null, null))
        assertTrue(VisualLoopbackGeometry.accepts(VisualLoopbackSource.REAL_APP_LOCAL_ONLY, null, null))
        assertTrue(VisualLoopbackGeometry.accepts(VisualLoopbackSource.REAL_APP_LOCAL_ONLY, 1440, 3200))
        assertFalse(VisualLoopbackGeometry.accepts(VisualLoopbackSource.SYNTHETIC_ONLY, 1440, 3200))
        for ((width, height) in listOf(null to 3200, 1440 to null, 0 to 3200, 4097 to 1, 4096 to 4096))
            assertFalse(VisualLoopbackGeometry.accepts(VisualLoopbackSource.REAL_APP_LOCAL_ONLY, width, height))
    }

    @Test fun configuredEchoRequiresExactlyOneMatchingCanonicalValueForEachDimension() {
        assertTrue(VisualLoopbackGeometry.echoMatches(1440, 3200, listOf("1440"), listOf("3200")))
        for ((widths, heights) in listOf(emptyList<String>() to listOf("3200"), listOf("1440") to emptyList(),
                listOf("1440", "1440") to listOf("3200"), listOf("1440") to listOf("3200", "3200"),
                listOf("01440") to listOf("3200"), listOf("1440") to listOf("3199")))
            assertFalse(VisualLoopbackGeometry.echoMatches(1440, 3200, widths, heights))
        assertTrue(VisualLoopbackGeometry.echoMatches(null, null, emptyList(), emptyList()))
    }
}
