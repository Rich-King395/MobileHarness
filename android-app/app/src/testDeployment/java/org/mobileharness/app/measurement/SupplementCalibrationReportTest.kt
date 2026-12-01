package org.mobileharness.app.measurement

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

/** Pure component plan/report tests; Android/phone/model APIs are not invoked. */
class SupplementCalibrationReportTest {
    @Test fun sixPairsBalanceOrderAndRemainBounded() {
        assertEquals(6, SupplementCalibrationPlan.orders.size)
        assertEquals(3, SupplementCalibrationPlan.orders.count { it.first() == SupplementCalibrationArm.OFF })
        assertEquals(3, SupplementCalibrationPlan.orders.count { it.first() == SupplementCalibrationArm.FULL })
        assertTrue(SupplementCalibrationPlan.orders.all { it.toSet() == SupplementCalibrationArm.entries.toSet() })
        assertEquals(32, SupplementCalibrationPlan.LOOPS)
        assertEquals(17, SupplementCalibrationPlan.SIGNALS_PER_LOOP)
    }

    @Test fun completeReportDeclaresTheLimitedScopeAndNoRealWork() {
        val raw = complete().toJson()
        SupplementCalibrationCodec.validate(raw)
        val root = JsonParser.parseString(raw).asJsonObject
        assertEquals("SUPPLEMENT_OBSERVER_COMPONENT_ONLY", root["scope"].asString)
        for (key in listOf("actual_controller_measured", "full_runtime_perturbation_measured", "real_task_run",
            "model_called", "phone_input_sent", "content_exported", "absolute_clocks_exported")) assertFalse(root[key].asBoolean)
        assertTrue(root["observer_constructor_in_envelope"].asBoolean)
        assertEquals(12, root["rows"].asJsonArray.size())
        assertFalse(root.has("task"))
        assertFalse(root.has("start_ns"))
    }

    @Test fun unsupportedCountersRemainNullAndPartialRowsAreNotInvented() {
        val r = rows().first().copy(processCpuMs = null, mainThreadCpuNs = null)
        val raw = DeploymentSupplementCalibrationReport("INTERRUPTED", "ENVIRONMENT_CHANGED", listOf(r), emptyList(), 0).toJson()
        val value = JsonParser.parseString(raw).asJsonObject["rows"].asJsonArray.single().asJsonObject
        assertTrue(value["process_cpu_ms"].isJsonNull)
        assertTrue(value["main_thread_cpu_ns"].isJsonNull)
    }

    @Test fun changedOrderAndCountsAndFalseRuntimeClaimsAreRejected() {
        val raw = complete().toJson()
        invalid(raw.replaceFirst("\"arm\":\"OFF\"", "\"arm\":\"FULL\""))
        invalid(raw.replaceFirst("\"rss_samples\":0", "\"rss_samples\":1"))
        invalid(raw.replaceFirst("\"signals\":544", "\"signals\":543"))
        invalid(raw.replaceFirst("\"full_runtime_perturbation_measured\":false", "\"full_runtime_perturbation_measured\":true"))
    }

    @Test fun unknownAndDuplicateFieldsAndPrivatePayloadsAreRejected() {
        val raw = complete().toJson()
        invalid(raw.dropLast(1) + ",\"api_key\":\"PRIVATE_SENTINEL\"}")
        invalid(raw.dropLast(1) + ",\"status\":\"COMPLETE\"}")
        invalid(raw.replaceFirst("\"process_cpu_ms\":4", "\"process_cpu_ms\":NaN"))
        invalid(raw.replaceFirst("\"process_cpu_ms\":4", "\"process_cpu_ms\":true"))
        invalid(raw.replaceFirst("\"process_cpu_ms\":4", "\"process_cpu_ms\":-1"))
    }

    @Test fun completeRequiresAllEvidenceAndUnavailableCannotContainRows() {
        invalidReport(DeploymentSupplementCalibrationReport("COMPLETE", "NONE", rows().dropLast(1), reads(), 0))
        invalidReport(DeploymentSupplementCalibrationReport("COMPLETE", "NONE", rows(), reads().dropLast(1), 0))
        invalidReport(DeploymentSupplementCalibrationReport("COMPLETE", "NONE", rows(), reads(), 1))
        invalidReport(DeploymentSupplementCalibrationReport("UNAVAILABLE", "NOT_READY", rows().take(1), emptyList(), 0))
        SupplementCalibrationCodec.validate(DeploymentSupplementCalibrationReport("UNAVAILABLE", "NOT_READY", emptyList(), emptyList(), 0).toJson())
    }

    private fun complete() = DeploymentSupplementCalibrationReport("COMPLETE", "NONE", rows(), reads(), 0)
    private fun rows() = SupplementCalibrationPlan.orders.flatMapIndexed { block, arms ->
        arms.mapIndexed { position, arm -> SupplementCalibrationRow(block + 1, position + 1, arm, 32, 544,
            4, 2_000_000, 4_000_000, if (arm == SupplementCalibrationArm.FULL) 64 else 0, 0,
            if (arm == SupplementCalibrationArm.FULL) 32 else 0, 0, 0, 0) }
    }
    private fun reads() = List(32) { SupplementCalibrationRead(it + 1, true, 100_000, 80_000) }
    private fun invalid(raw: String) {
        try { SupplementCalibrationCodec.validate(raw); fail("Invalid component report accepted") }
        catch (failure: IllegalArgumentException) { assertEquals("INVALID_SUPPLEMENT_CALIBRATION", failure.message) }
    }
    private fun invalidReport(report: DeploymentSupplementCalibrationReport) {
        try { report.toJson(); fail("Invalid component report accepted") }
        catch (failure: IllegalArgumentException) { assertEquals("INVALID_SUPPLEMENT_CALIBRATION", failure.message) }
    }
}
