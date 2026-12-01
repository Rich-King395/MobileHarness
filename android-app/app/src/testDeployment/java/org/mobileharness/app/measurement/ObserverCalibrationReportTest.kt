package org.mobileharness.app.measurement

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

/** Pure experimental-plan and privacy-contract tests; no Android calls or device access. */
class ObserverCalibrationReportTest {
    @Test fun everyArmAppearsTwiceInEveryPositionAcrossAllSixPermutations() {
        val orders = ObserverCalibrationPlan.orders
        assertEquals(6, orders.distinct().size)
        assertTrue(orders.all { it.toSet() == ObserverCalibrationArm.entries.toSet() })
        for (position in 0..2) for (arm in ObserverCalibrationArm.entries)
            assertEquals(2, orders.count { it[position] == arm })
        assertTrue(ObserverCalibrationPlan.GUI_STEPS <= DeploymentSession.MAX_STEPS)
        assertTrue(ObserverCalibrationPlan.GUI_STEPS * 3 < DeploymentSession.MAX_INTERVALS)
    }

    @Test fun completeOutputDeclaresComponentScopeAndContainsNoTaskOrRawClockFields() {
        val raw = complete().toJson()
        ObserverCalibrationCodec.validate(raw)
        val root = JsonParser.parseString(raw).asJsonObject
        assertEquals("SYNTHETIC_OBSERVER_COMPONENT_CALIBRATION", root["scope"].asString)
        for (key in listOf("actual_controller_measured", "full_runtime_perturbation_measured", "real_task_run",
            "model_called", "phone_input_sent", "content_exported", "absolute_clocks_exported"))
            assertFalse(root[key].asBoolean)
        assertFalse(root.has("task"))
        assertFalse(root.has("start_ns"))
        assertEquals(18, root["rows"].asJsonArray.size())
    }

    @Test fun unsupportedCpuCountersRemainNullRatherThanAClaimOfZeroCost() {
        val row = rows().first().copy(processCpuMs = null, mainThreadCpuNs = null)
        val raw = DeploymentObserverCalibrationReport("INTERRUPTED", "ENVIRONMENT_CHANGED", listOf(row), emptyList(), 0).toJson()
        val exported = JsonParser.parseString(raw).asJsonObject["rows"].asJsonArray.single().asJsonObject
        assertTrue(exported["process_cpu_ms"].isJsonNull)
        assertTrue(exported["main_thread_cpu_ns"].isJsonNull)
    }

    @Test fun partialRunKeepsOnlyCompletedPrefixAndDoesNotInventRowsOrReads() {
        val raw = DeploymentObserverCalibrationReport("INTERRUPTED", "ENVIRONMENT_CHANGED", rows().take(4), reads().take(2), 0).toJson()
        val root = JsonParser.parseString(raw).asJsonObject
        assertEquals(4, root["rows"].asJsonArray.size())
        assertEquals(2, root["rss_reads"].asJsonArray.size())
        assertEquals("INTERRUPTED", root["status"].asString)
        invalid(raw.replace("\"status\":\"INTERRUPTED\"", "\"status\":\"COMPLETE\"")
            .replace("\"reason\":\"ENVIRONMENT_CHANGED\"", "\"reason\":\"NONE\""))
    }

    @Test fun balancedOrderAndDisabledRssCannotBeForged() {
        val raw = complete().toJson()
        invalid(raw.replaceFirst("\"arm\":\"OFF\"", "\"arm\":\"ACCOUNTING\""))
        invalid(raw.replaceFirst("\"rss_samples\":0", "\"rss_samples\":1"))
    }

    @Test fun unknownAndDuplicateFieldsAndPrivatePayloadsAreRejected() {
        val raw = complete().toJson()
        invalid(raw.dropLast(1) + ",\"task\":\"PRIVATE_SENTINEL\"}")
        invalid(raw.dropLast(1) + ",\"api_key\":\"PRIVATE_SENTINEL\"}")
        invalid(raw.replaceFirst("\"status\":\"COMPLETE\"", "\"status\":\"COMPLETE\",\"status\":\"COMPLETE\""))
        invalid(raw.replaceFirst("\"content_exported\":false", "\"content_exported\":true"))
    }

    @Test fun malformedNumericValuesCannotEscapeClosedReport() {
        val raw = complete().toJson()
        invalid(raw.replaceFirst("\"process_cpu_ms\":4", "\"process_cpu_ms\":-1"))
        invalid(raw.replaceFirst("\"process_cpu_ms\":4", "\"process_cpu_ms\":0.5"))
        invalid(raw.replaceFirst("\"process_cpu_ms\":4", "\"process_cpu_ms\":9223372036854775808"))
        invalid(raw.replaceFirst("\"process_cpu_ms\":4", "\"process_cpu_ms\":NaN"))
        invalid(raw.replaceFirst("\"process_cpu_ms\":4", "\"process_cpu_ms\":\"4\""))
    }

    @Test fun completeNeedsAllReadsAndHealthyProbeAndUnavailableHasNoEvidence() {
        invalidReport(DeploymentObserverCalibrationReport("COMPLETE", "NONE", rows(), reads().dropLast(1), 0))
        invalidReport(DeploymentObserverCalibrationReport("COMPLETE", "NONE", rows(), reads(), 1))
        invalidReport(DeploymentObserverCalibrationReport("UNAVAILABLE", "NOT_READY", rows().take(1), emptyList(), 0))
        val unavailable = DeploymentObserverCalibrationReport("UNAVAILABLE", "NOT_READY", emptyList(), emptyList(), 0).toJson()
        ObserverCalibrationCodec.validate(unavailable)
        invalid(unavailable.replace("\"reason\":\"NOT_READY\"", "\"reason\":\"ENVIRONMENT_CHANGED\""))
    }

    private fun complete() = DeploymentObserverCalibrationReport("COMPLETE", "NONE", rows(), reads(), 0)
    private fun rows(): List<ObserverCalibrationRow> = ObserverCalibrationPlan.orders.flatMapIndexed { block, arms ->
        arms.mapIndexed { position, arm -> ObserverCalibrationRow(block + 1, position + 1, arm,
            ObserverCalibrationPlan.SIGNALS, 4, 2_000_000, 1_250_000_000,
            if (arm == ObserverCalibrationArm.ACCOUNTING_RSS) 2 else 0, 0,
            if (arm == ObserverCalibrationArm.ACCOUNTING_RSS) 120_000 else 0, 0, 0, 0) }
    }
    private fun reads(): List<ObserverRssRead> = List(ObserverCalibrationPlan.RSS_READS) {
        ObserverRssRead(it + 1, true, 60_000, 50_000)
    }
    private fun invalid(raw: String) {
        try { ObserverCalibrationCodec.validate(raw); fail("Invalid calibration accepted") }
        catch (failure: IllegalArgumentException) { assertEquals("INVALID_OBSERVER_CALIBRATION_REPORT", failure.message) }
    }
    private fun invalidReport(report: DeploymentObserverCalibrationReport) {
        try { report.toJson(); fail("Invalid calibration accepted") }
        catch (failure: IllegalArgumentException) { assertEquals("INVALID_OBSERVER_CALIBRATION_REPORT", failure.message) }
    }
}
