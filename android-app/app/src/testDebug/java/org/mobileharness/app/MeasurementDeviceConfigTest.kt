package org.mobileharness.app

import org.junit.Assert.*
import org.junit.Test

class MeasurementDeviceConfigTest {
    private fun valid() = linkedMapOf<String, Any?>("measure_profile" to MeasurementDeviceConfig.VERSION,
        "measure_slot" to "D2", "measure_width" to 1440, "measure_height" to 3200,
        "measure_colors" to "SRGB,DISPLAY_P3", "measure_digest" to "a".repeat(64), "measure_package" to "com.vendor.clock")

    @Test fun absencePreservesLegacyMode() { assertNull(MeasurementDeviceConfig.parse(emptyMap())) }

    @Test fun acceptsBoundedDifferentDeviceAndProjectsOnlyClosedMetadata() {
        val config = checkNotNull(MeasurementDeviceConfig.parse(valid()))
        assertEquals("com.vendor.clock", config.targetPackage)
        assertTrue(config.acceptsSource(1440, 3200, "SRGB"))
        assertTrue(config.acceptsSource(1440, 3200, "DISPLAY_P3"))
        assertFalse(config.acceptsSource(1080, 2280, "SRGB"))
        assertFalse(config.acceptsSource(1440, 3200, "OTHER"))
        assertEquals(setOf("version", "slot", "width", "height", "colors", "profile_sha256"), config.projection().keys)
        assertFalse(config.projection().values.contains(config.targetPackage))
    }

    @Test fun rejectsEveryPartialConfigAndUnknownControl() {
        for (key in valid().keys) reject(valid().apply { remove(key) })
        reject(valid().apply { put("measure_url", "https://example.invalid") })
    }

    @Test fun rejectsTypeConfusionUnboundedGeometryAndUnsafePackageValues() {
        for (value in listOf<Any?>(null, "1440", 1440L, true, 0, -1, 4097)) reject(valid().apply { put("measure_width", value) })
        reject(valid().apply { put("measure_width", 4096); put("measure_height", 4096) })
        for (value in listOf("", "com", "com.clock;am", "com.clock/Activity", "com..clock", "com.clock\n", "a".repeat(256),
                "org.mobileharness.app", "org.mobileharness.app.measurement", "org.mobileharness.fixture"))
            reject(valid().apply { put("measure_package", value) })
    }

    @Test fun rejectsUnversionedSlotsDigestAndNoncanonicalColors() {
        for (value in listOf("D0", "D5", "d1", "Pixel4")) reject(valid().apply { put("measure_slot", value) })
        for (value in listOf("A".repeat(64), "a".repeat(63), "g".repeat(64))) reject(valid().apply { put("measure_digest", value) })
        for (value in listOf("P3", "DISPLAY_P3,SRGB", "SRGB, SRGB", "SRGB,SRGB", "OTHER")) reject(valid().apply { put("measure_colors", value) })
        reject(valid().apply { put("measure_profile", "0.12.4") })
    }

    private fun reject(values: Map<String, Any?>) {
        try { MeasurementDeviceConfig.parse(values); fail("Invalid diagnostic configuration must fail closed") }
        catch (_: IllegalArgumentException) { }
    }
}
