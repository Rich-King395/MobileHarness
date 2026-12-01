package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test

class DeploymentReportCodecTest {
    private fun accept(session: DeploymentSession, point: DeploymentPoint, time: Long,
        role: DeploymentRole = DeploymentRole.NONE, index: Int = 0, control: DeploymentControl = DeploymentControl.NONE,
        source: DeploymentSource = DeploymentSource.INTERNAL, input: Long? = null,
        callStatus: DeploymentCallStatus = DeploymentCallStatus.NONE,
        runtimeReason: DeploymentRuntimeEndReason = DeploymentRuntimeEndReason.NONE,
        actionKind: DeploymentActionKind = DeploymentActionKind.NONE,
        actionResult: DeploymentActionResult = DeploymentActionResult.NONE,
    ) = session.accept(DeploymentSignal(point, role = role, index = index, control = control,
        source = source, inputUptimeMs = input, harness = true, callStatus = callStatus, runtimeEndReason = runtimeReason,
        actionKind = actionKind, actionResult = actionResult), time, time, 100 + time)

    private fun report(handoff: Boolean = false): MutableMap<String, Any?> {
        val session = DeploymentSession("D1", if (handoff) "HANDOFF" else "RESOURCE")
        accept(session, DeploymentPoint.TASK_START, 10)
        if (handoff) {
            accept(session, DeploymentPoint.CONTROL_INPUT, 20, control = DeploymentControl.TAKEOVER,
                source = DeploymentSource.OVERLAY, input = 19)
            accept(session, DeploymentPoint.CONTROL_HANDLER, 21, control = DeploymentControl.TAKEOVER)
            accept(session, DeploymentPoint.DISPATCH_GATE, 22)
            accept(session, DeploymentPoint.MANUAL_GRANTED, 25)
        } else {
            session.sampleRss(1000, 11)
            accept(session, DeploymentPoint.GUI_PRE_BEGIN, 20, role = DeploymentRole.GUI, index = 1)
            accept(session, DeploymentPoint.GUI_PRE_END, 30, role = DeploymentRole.GUI, index = 1)
            accept(session, DeploymentPoint.GUI_CALL_BEGIN, 40, role = DeploymentRole.GUI, index = 1)
            accept(session, DeploymentPoint.RESPONSE_BYTES_READY, 50, role = DeploymentRole.GUI, index = 1)
            accept(session, DeploymentPoint.RESPONSE_LOCAL_END, 60, role = DeploymentRole.GUI, index = 1)
            accept(session, DeploymentPoint.GUI_CALL_END, 70, role = DeploymentRole.GUI, index = 1)
            accept(session, DeploymentPoint.GUI_LOCAL_END, 80, role = DeploymentRole.GUI, index = 1)
            accept(session, DeploymentPoint.CALL_STATUS, 81, role = DeploymentRole.GUI, index = 1,
                callStatus = DeploymentCallStatus.SUCCEEDED)
            accept(session, DeploymentPoint.ACTION_RESULT, 81, role = DeploymentRole.GUI, index = 1,
                actionKind = DeploymentActionKind.TAP, actionResult = DeploymentActionResult.COMPLETED)
            session.sampleRss(1500, 82)
        }
        accept(session, DeploymentPoint.TASK_TERMINAL, 90, runtimeReason = DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE)
        session.finish(100, 200, true, DeploymentEndReason.COMPLETED)
        val counters = DeploymentWorkKind.entries.associate { it.name to if (handoff) 0 else 1 }.toMutableMap()
        return linkedMapOf(
            "schema" to DeploymentReportCodec.SCHEMA,
            "build" to linkedMapOf<String, Any?>("apk_sha256" to "a".repeat(64), "version_code" to 22,
                "version_name" to "0.10.0-deployment", "build_type" to "deployment", "debuggable" to false,
                "preparation" to "PIPELINED", "png" to "SYSTEM_BASELINE", "sdk_int" to 33,
                "rss_interval_ms" to 1000, "rss_source" to "PROC_SELF_STATM", "workload" to "REAL_REMOTE"),
            "measurement" to session.snapshot().toMutableMap(),
            "trial_receipt" to session.trialReceipt(),
            "health" to linkedMapOf<String, Any?>("probe_failures" to 0, "wrong_thread_signals" to 0,
                "rss_errors" to 0, "work_started" to counters.toMutableMap(), "work_ended" to counters.toMutableMap(),
                "resource_tracking" to !handoff, "resource_sampling_active" to false, "formatting_after_seal" to true,
                "model_content_exported" to false, "screenshots_exported" to false, "task_success_evaluated" to false,
                "encoding_routes" to if (handoff) null else linkedMapOf("SYSTEM_BASELINE" to 1, "FAST_LOSSLESS" to 0,
                    "SYSTEM_FALLBACK" to 0, "NOT_ENCODED" to 0)),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun child(report: MutableMap<String, Any?>, key: String) = report[key] as MutableMap<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun step(report: MutableMap<String, Any?>) = (child(report, "measurement")["steps"] as List<MutableMap<String, Any?>>).single()

    @Suppress("UNCHECKED_CAST")
    private fun routes(report: MutableMap<String, Any?>) = child(report, "health")["encoding_routes"] as MutableMap<String, Any?>

    private fun legacy(handoff: Boolean = false) = report(handoff).apply {
        put("schema", DeploymentReportCodec.LEGACY_SCHEMA)
        remove("trial_receipt")
        child(this, "build").remove("workload")
        child(this, "health").remove("encoding_routes")
        child(this, "measurement").apply { put("version", "0.15.0-DEPLOYMENT"); remove("runtime_end_reason") }
        if (!handoff) step(this).apply { remove("response_outcome"); remove("call_status") }
    }

    private fun previous(handoff: Boolean = false) = report(handoff).apply {
        put("schema", DeploymentReportCodec.PREVIOUS_SCHEMA)
        remove("trial_receipt")
        child(this, "measurement")["version"] = "0.16.0-DEPLOYMENT"
    }

    private fun reject(report: Map<String, Any?>) {
        try { DeploymentReportCodec.encode(report); fail("Invalid report must not be exported") }
        catch (failure: IllegalArgumentException) { assertEquals("INVALID_REPORT", failure.message); assertNull(failure.cause) }
    }

    @Test fun resourceAndHandoffReportsRoundTripWithExplicitNulls() {
        for (handoff in listOf(false, true)) {
            val raw = DeploymentReportCodec.encode(report(handoff))
            DeploymentReportCodec.validate(raw)
            assertTrue(raw.contains("\"cpu_ms\":"))
            if (handoff) assertTrue(raw.contains("\"gui_attempts\":null"))
            assertFalse(raw.contains("task_id")); assertFalse(raw.contains("api_key"))
        }
    }

    @Test fun legacyContractIsAcceptedExactlyWithoutInventingNewFields() {
        for (handoff in listOf(false, true)) {
            val raw = DeploymentReportCodec.encode(legacy(handoff))
            DeploymentReportCodec.validate(raw)
            assertFalse(raw.contains("runtime_end_reason")); assertFalse(raw.contains("workload"))
            assertFalse(raw.contains("encoding_routes")); assertFalse(raw.contains("response_outcome"))
        }
        reject(legacy().apply { child(this, "build")["workload"] = "REAL_REMOTE" })
        reject(report().apply { put("schema", DeploymentReportCodec.LEGACY_SCHEMA) })
    }

    @Test fun newVersionRequiresClosedOutcomePolicyAndRouteFields() {
        for ((parent, key) in listOf("build" to "workload", "measurement" to "runtime_end_reason", "health" to "encoding_routes"))
            reject(report().apply { child(this, parent).remove(key) })
        for (key in listOf("response_outcome", "call_status")) reject(report().apply { step(this).remove(key) })
        for (key in listOf("response_outcome", "call_status")) reject(report().apply { step(this)[key] = "PRIVATE_VALUE" })
        reject(report().apply { child(this, "build")["workload"] = "CONTROLLED_LOOPBACK" })
        reject(report().apply { child(this, "measurement")["runtime_end_reason"] = "PRIVATE_REASON" })
    }

    @Test fun previousVersionKeepsItsExactNoReceiptShape() {
        for (handoff in listOf(false, true)) {
            val value = previous(handoff)
            val raw = DeploymentReportCodec.encode(value)
            assertFalse(raw.contains("trial_receipt"))
            value["trial_receipt"] = null
            reject(value)
        }
        reject(report().apply { remove("trial_receipt") })
        reject(report().apply { child(this, "measurement")["version"] = "0.16.0-DEPLOYMENT" })
    }

    @Test fun receiptIsClosedAndBoundToThisReportCallsAndSeal() {
        val value = report()
        assertEquals("COMPLETE", child(value, "trial_receipt")["coverage"])
        reject(report().apply { put("trial_receipt", null) })
        reject(report(true).apply { put("trial_receipt", child(value, "trial_receipt")) })
        reject(report().apply { child(this, "trial_receipt")["schema"] = "PRIVATE_VALUE" })
        reject(report().apply { child(this, "trial_receipt")["private_task"] = "PRIVATE_VALUE" })
        reject(report().apply { child(this, "trial_receipt")["coverage"] = "OTHER" })
        reject(report().apply { child(child(this, "trial_receipt"), "action_counts")["tap"] = 2 })
        reject(report().apply { child(child(this, "trial_receipt"), "action_counts")["tap"] = true })
        reject(report().apply { child(child(this, "trial_receipt"), "action_result_counts")["completed"] = -1 })
        reject(report().apply {
            child(child(this, "trial_receipt"), "action_counts")["tap"] = 0
            child(child(this, "trial_receipt"), "action_result_counts")["completed"] = 0
        })
        child(value, "trial_receipt")["coverage"] = "PARTIAL"
        DeploymentReportCodec.validate(DeploymentReportCodec.encode(value))
    }

    @Test fun noBodyFailureKeepsAccountingAndMustNotFabricateResponseDuration() {
        val value = report().apply {
            child(this, "measurement").apply { put("runtime_end_reason", "RUNTIME_FAILURE"); put("local_known_ns", 20); put("local_ns_per_gui", 20.0) }
            step(this).apply { put("response_outcome", "NO_BUFFER_ERROR"); put("response_ns", null); put("call_status", "TRANSPORT_ERROR") }
            child(child(this, "trial_receipt"), "action_counts")["tap"] = 0
            child(child(this, "trial_receipt"), "action_result_counts")["completed"] = 0
        }
        val raw = DeploymentReportCodec.encode(value)
        assertTrue(raw.contains("\"status\":\"COMPLETE\""))
        assertTrue(raw.contains("\"response_ns\":null"))
        step(value)["response_ns"] = 0
        reject(value)
        step(value)["response_ns"] = null
        step(value)["call_status"] = "SUCCEEDED"
        reject(value)
    }

    @Test fun missingExpectedResponseCannotClaimCompleteKnownCoverage() {
        for (outcome in listOf("UNKNOWN", "BUFFER_RECEIVED")) {
            val value = report()
            step(value).apply { put("response_ns", null); put("response_outcome", outcome) }
            reject(value)
            child(value, "measurement").apply { put("local_availability", "PARTIAL"); put("incomplete_local_spans", 1); put("local_ns_per_gui", null) }
            DeploymentReportCodec.validate(DeploymentReportCodec.encode(value))
        }
    }

    @Test fun actualEncodingRoutesAreBoundedAndCannotBeReplacedWithRequestedMode() {
        val fast = report().apply {
            child(this, "build")["png"] = "FAST_LOSSLESS"
            routes(this).apply { put("SYSTEM_BASELINE", 0); put("SYSTEM_FALLBACK", 1) }
        }
        DeploymentReportCodec.validate(DeploymentReportCodec.encode(fast))
        routes(fast).apply { put("SYSTEM_FALLBACK", 0); put("FAST_LOSSLESS", 1) }
        DeploymentReportCodec.validate(DeploymentReportCodec.encode(fast))
        reject(report().apply { routes(this)["FAST_LOSSLESS"] = 1 })
        reject(report().apply { routes(this)["NOT_ENCODED"] = 1 })
        reject(report().apply { routes(this)["PRIVATE_ROUTE"] = 0 })
        reject(report(true).apply { child(this, "health")["encoding_routes"] = mapOf("SYSTEM_BASELINE" to 0) })
    }

    @Test fun unknownFieldsSecretsAndObjectsFailWithoutEchoingInput() {
        reject(report().apply { put("api_key", "<redacted>") })
        reject(report().apply { child(this, "measurement")["task"] = "private task text" })
        reject(report().apply { child(this, "build")["device_serial"] = "private-device" })
        reject(report().apply { put("unexpected", Any()) })
    }

    @Test fun duplicateRawFieldsOversizedAndNonfiniteNumbersAreRejected() {
        val raw = DeploymentReportCodec.encode(report())
        for (bad in listOf("{\"schema\":\"wrong\"," + raw.drop(1), "x".repeat(DeploymentReportCodec.MAX_BYTES + 1),
                raw.replace("\"cpu_ms\":90", "\"cpu_ms\":NaN"))) {
            try { DeploymentReportCodec.validate(bad); fail("Invalid wire report must fail") }
            catch (failure: IllegalArgumentException) { assertEquals("INVALID_REPORT", failure.message) }
        }
        reject(report().apply { child(this, "measurement")["cpu_ms_per_gui"] = Double.NaN })
    }

    @Test fun wrongSlotTypeConfusionAndForgedDerivedNumbersFail() {
        reject(report().apply { child(this, "measurement")["slot"] = "Pixel4" })
        reject(report().apply { child(this, "measurement")["cpu_ms"] = true })
        reject(report().apply { child(this, "measurement")["gui_attempts"] = "1" })
        reject(report().apply { child(this, "measurement")["cpu_ms_per_gui"] = 0.0 })
        reject(report().apply { child(this, "measurement")["local_ns_per_gui"] = 0.0 })
    }

    @Test fun handoffCannotExportResourceZerosOrMemorySamples() {
        for (field in listOf("gui_attempts", "planner_attempts", "cpu_ms", "local_known_ns", "rss_peak_kb")) {
            reject(report(true).apply { child(this, "measurement")[field] = 0 })
        }
        reject(report(true).apply { child(this, "health")["resource_tracking"] = true })
    }

    @Test fun completeRequiresRetiredOwnersAndHealthyInstrumentation() {
        reject(report().apply { child(this, "measurement")["owners_retired"] = false })
        reject(report().apply { child(this, "health")["probe_failures"] = 1 })
        reject(report().apply { child(this, "health")["wrong_thread_signals"] = 1 })
        reject(report().apply {
            @Suppress("UNCHECKED_CAST")
            val counters = child(this, "health")["work_ended"] as MutableMap<String, Int>
            counters["CAPTURE"] = 0
        })
    }

    @Test fun censoredPartialDataIsPreservedWithoutSuccessfulAverages() {
        val value = report()
        child(value, "measurement").apply {
            put("status", "CENSORED"); put("reason", "OWNER_TIMEOUT"); put("owners_retired", false)
            put("cpu_availability", "CENSORED"); put("cpu_ms_per_gui", null)
            put("local_availability", "PARTIAL"); put("local_ns_per_gui", null)
        }
        @Suppress("UNCHECKED_CAST")
        val counters = child(value, "health")["work_ended"] as MutableMap<String, Int>
        counters["CAPTURE"] = 0
        child(value, "trial_receipt")["coverage"] = "PARTIAL"
        val raw = DeploymentReportCodec.encode(value)
        assertTrue(raw.contains("\"cpu_ms\":90"))
        assertTrue(raw.contains("\"cpu_ms_per_gui\":null"))
    }

    @Test fun memoryFailureDoesNotEraseValidCpuAccounting() {
        val value = report()
        child(value, "health")["rss_errors"] = 2
        child(value, "measurement").apply {
            put("rss_samples", 0); put("rss_baseline_kb", null); put("rss_peak_kb", null); put("rss_last_kb", null)
            put("rss_availability", "UNAVAILABLE")
        }
        DeploymentReportCodec.validate(DeploymentReportCodec.encode(value))
    }

    @Test fun controlDurationsAndMissingTouchEntriesCannotBeFabricated() {
        val value = report(true)
        @Suppress("UNCHECKED_CAST")
        val row = (child(value, "measurement")["controls"] as List<MutableMap<String, Any?>>).single()
        row["entry_to_manual_ms"] = 99L
        reject(value)
        row["entry_time_available"] = false
        reject(value)
    }
}
