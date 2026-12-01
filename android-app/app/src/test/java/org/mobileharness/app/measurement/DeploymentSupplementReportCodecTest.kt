package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

class DeploymentSupplementReportCodecTest {
    private fun idle(): DeploymentSupplementSession = DeploymentSupplementSession("D1", "IDLE").also {
        it.startIdle(10, 100)
        it.sampleRss(1000, 10)
        it.sampleRss(1400, 20)
        it.close(30_000_000_010, 110, "IDLE_TIMER")
    }

    private fun recovery(direct: Boolean = false, confirmation: Boolean = false): DeploymentSupplementSession = DeploymentSupplementSession("D1", "RECOVERY_PREFIX").also {
        fun signal(point: DeploymentPoint, time: Long, role: DeploymentRole = DeploymentRole.NONE,
                   index: Int = 0, state: RunState? = null,
                   end: DeploymentRuntimeEndReason = DeploymentRuntimeEndReason.NONE,
                   phase: Phase = Phase.RECOVERY) {
            it.onSignal(DeploymentSignal(point, role = role, phase = phase, index = index,
                state = state, harness = true, runtimeEndReason = end), time, time, 100 + time)
        }
        signal(DeploymentPoint.TASK_START, 1)
        signal(DeploymentPoint.MANUAL_GRANTED, 10)
        signal(DeploymentPoint.RETURN_ACCEPTED, 11)
        signal(DeploymentPoint.STATE, 12, state = RunState.PREPARING)
        signal(DeploymentPoint.RETURN_RESOURCE_BEGIN, 20, index = 2)
        it.sampleRss(1500, 20)
        signal(DeploymentPoint.RETURN_FRAME_READY, 30)
        if (direct) {
            signal(DeploymentPoint.PLANNER_FINISH, 40, index = 2)
            signal(DeploymentPoint.TASK_TERMINAL, 50, end = DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE)
        } else if (confirmation) {
            signal(DeploymentPoint.GUI_PRE_BEGIN, 35, role = DeploymentRole.GUI, index = 3, phase = Phase.CONFIRM)
            signal(DeploymentPoint.GUI_PRE_END, 40, role = DeploymentRole.GUI, index = 3, phase = Phase.CONFIRM)
            signal(DeploymentPoint.GUI_CALL_BEGIN, 41, role = DeploymentRole.GUI, index = 3, phase = Phase.CONFIRM)
            signal(DeploymentPoint.RESPONSE_BYTES_READY, 42, role = DeploymentRole.GUI, index = 3, phase = Phase.CONFIRM)
            signal(DeploymentPoint.RESPONSE_LOCAL_END, 43, role = DeploymentRole.GUI, index = 3, phase = Phase.CONFIRM)
            signal(DeploymentPoint.GUI_CALL_END, 44, role = DeploymentRole.GUI, index = 3, phase = Phase.CONFIRM)
            signal(DeploymentPoint.GUI_LOCAL_END, 45, role = DeploymentRole.GUI, index = 3, phase = Phase.CONFIRM)
            signal(DeploymentPoint.TASK_TERMINAL, 50, end = DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE)
        } else {
            signal(DeploymentPoint.GUI_PRE_BEGIN, 35, role = DeploymentRole.GUI, index = 3)
            signal(DeploymentPoint.GUI_PRE_END, 45, role = DeploymentRole.GUI, index = 3)
            signal(DeploymentPoint.GUI_REQUEST_READY, 46, role = DeploymentRole.GUI, index = 3)
        }
    }

    private fun report(session: DeploymentSupplementSession = idle()): MutableMap<String, Any?> = linkedMapOf(
        "schema" to DeploymentSupplementReportCodec.SCHEMA,
        "build" to linkedMapOf<String, Any?>("apk_sha256" to "a".repeat(64), "version_code" to 22,
            "version_name" to "0.10.0-deployment", "build_type" to "deployment", "debuggable" to false,
            "preparation" to "PIPELINED", "png" to "FAST_LOSSLESS", "workload" to "REAL_REMOTE",
            "sdk_int" to 33, "rss_interval_ms" to 1000, "rss_source" to "PROC_SELF_STATM"),
        "measurement" to session.snapshot().toMutableMap(),
        "health" to linkedMapOf<String, Any?>("probe_failures" to 0, "wrong_thread_signals" to 0,
            "rss_errors" to 0, "work_started" to DeploymentWorkKind.entries.associate { it.name to 0 },
            "work_ended" to DeploymentWorkKind.entries.associate { it.name to 0 },
            "outstanding_at_window_start" to 0, "resource_sampling_active" to false,
            "formatting_after_seal" to true, "model_content_exported" to false,
            "screenshots_exported" to false, "task_success_evaluated" to false,
            "manual_resource_reads" to 0, "prefix_is_task_retirement" to false),
    )

    @Suppress("UNCHECKED_CAST")
    private fun child(value: MutableMap<String, Any?>, key: String) = value[key] as MutableMap<String, Any?>

    private fun reject(value: Map<String, Any?>) {
        try { DeploymentSupplementReportCodec.encode(value); fail("Must reject invalid numerical export") }
        catch (failure: IllegalArgumentException) {
            assertEquals("INVALID_SUPPLEMENT_REPORT", failure.message)
            assertNull(failure.cause)
        }
    }

    @Test fun realLedgerIdleAndBothRecoveryOutcomesEncodeWithExplicitNulls() {
        for (session in listOf(idle(), recovery(), recovery(true), recovery(confirmation = true))) {
            val raw = DeploymentSupplementReportCodec.encode(report(session))
            DeploymentSupplementReportCodec.validate(raw)
            assertTrue(raw.contains("\"schema\":\"0.19.0-SUPPLEMENT-REPORT\""))
            assertFalse(raw.contains("cpu_ms_per_gui"))
            assertFalse(raw.contains("task_id"))
        }
    }

    @Test fun idleMeanAndCpuRateMustRecomputeFromExportedNumerators() {
        reject(report().apply { child(this, "measurement")["rss_mean_kb"] = 1199.0 })
        reject(report().apply { child(this, "measurement")["rss_sum_kb"] = 2399L })
        reject(report().apply { child(this, "measurement")["cpu_ms_per_second"] = 0.9 })
        reject(report().apply { child(this, "measurement")["duration_ns"] = 29_000_000_000L })
    }

    @Test fun recoveryNeverExportsIdleRateOrPretendsThatPrefixIsTaskRetirement() {
        reject(report(recovery()).apply { child(this, "measurement")["cpu_ms_per_second"] = 1.0 })
        reject(report(recovery()).apply { child(this, "health")["prefix_is_task_retirement"] = true })
        reject(report(recovery()).apply { child(this, "measurement")["execution_phase"] = "VERIFY" })
    }

    @Test fun oldWorkOverlapMustRemainVisibleAtTheStart() {
        val value = report(recovery())
        child(value, "health")["outstanding_at_window_start"] = 1
        reject(value)
        child(value, "measurement")["old_work_in_flight_at_start"] = true
        DeploymentSupplementReportCodec.validate(DeploymentSupplementReportCodec.encode(value))
    }

    @Test fun directFinishDoesNotAcquireAnExecutionRequest() {
        reject(report(recovery(true)).apply { child(this, "measurement")["execution_request_ready"] = true })
        reject(report(recovery(true)).apply { child(this, "measurement")["harness_enabled"] = false })
        reject(report(recovery(true)).apply { child(this, "measurement")["reason"] = "EXECUTION_REQUEST_READY" })
    }

    @Test fun successfulConfirmationCanFinishWithoutASecondPlannerOrExecutionRequest() {
        val value = report(recovery(confirmation = true))
        assertEquals(true, child(value, "measurement")["confirmation_finish"])
        assertEquals(false, child(value, "measurement")["execution_request_ready"])
        assertEquals("CONFIRMATION_FINISH", child(value, "measurement")["reason"])
        reject(report(recovery(confirmation = true)).apply { child(this, "measurement")["direct_finish"] = true })
        reject(report(recovery(confirmation = true)).apply { child(this, "measurement")["check_used"] = false })
        reject(report(recovery(confirmation = true)).apply { child(this, "measurement")["runtime_end_reason"] = "BUDGET_EXHAUSTED" })
    }

    @Test fun unstartedAndCensoredWindowsKeepNullResourceValues() {
        val neverStarted = DeploymentSupplementSession("D2", "RECOVERY_PREFIX")
        neverStarted.close(50, null, "USER_FINISH")
        val raw = DeploymentSupplementReportCodec.encode(report(neverStarted))
        assertTrue(raw.contains("\"cpu_ms\":null"))
        reject(report(neverStarted).apply { child(this, "measurement")["cpu_ms"] = 0 })
    }

    @Test fun noManualReadsOrPayloadFieldsCanBeDeclaredAsAValidReport() {
        reject(report().apply { child(this, "health")["manual_resource_reads"] = 1 })
        for (field in listOf("api_key", "task", "screenshot", "endpoint", "trajectory", "model_response"))
            reject(report().apply { child(this, "measurement")[field] = "PRIVATE_VALUE" })
        reject(report().apply { put("trial_receipt", null) })
    }

    @Test fun strictJsonRejectsDuplicatesNonfiniteAndOldSchema() {
        val raw = DeploymentSupplementReportCodec.encode(report())
        for (bad in listOf(raw.replaceFirst("\"cpu_ms\":10", "\"cpu_ms\":10,\"cpu_ms\":10"),
            raw.replaceFirst("\"cpu_ms\":10", "\"cpu_ms\":NaN"),
            raw.replace("0.19.0-SUPPLEMENT-REPORT", "0.17.0-DEPLOYMENT-REPORT"))) {
            try { DeploymentSupplementReportCodec.validate(bad); fail("Invalid JSON must be rejected") }
            catch (failure: IllegalArgumentException) { assertEquals("INVALID_SUPPLEMENT_REPORT", failure.message) }
        }
    }

    @Test fun finiteExactNumericsAndClosedApplicationTypesAreRequired() {
        reject(report().apply { child(this, "measurement")["cpu_ms"] = true })
        reject(report().apply { child(this, "measurement")["rss_mean_kb"] = Double.POSITIVE_INFINITY })
        reject(report().apply { child(this, "measurement")["cpu_ms"] = -1 })
        reject(report().apply { put("application", Any()) })
    }
}
