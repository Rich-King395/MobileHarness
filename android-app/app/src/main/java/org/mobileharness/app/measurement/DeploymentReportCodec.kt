package org.mobileharness.app.measurement

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.mobileharness.app.model.StrictJson
import java.math.BigDecimal

/** Closed numeric export. No Android API, application objects or arbitrary diagnostics are accepted. */
internal object DeploymentReportCodec {
    const val SCHEMA = "0.17.0-DEPLOYMENT-REPORT"
    const val PREVIOUS_SCHEMA = "0.16.0-DEPLOYMENT-REPORT"
    const val LEGACY_SCHEMA = "0.15.0-DEPLOYMENT-REPORT"
    const val MAX_BYTES = 262_144
    private val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()
    private val buildFields = words("apk_sha256 version_code version_name build_type debuggable preparation png sdk_int rss_interval_ms rss_source")
    private val healthFields = words("probe_failures wrong_thread_signals rss_errors work_started work_ended resource_tracking resource_sampling_active formatting_after_seal model_content_exported screenshots_exported task_success_evaluated")
    private val measurementFields = words("version slot mode status reason scope entry harness_enabled started terminal_seen owners_retired gui_attempts planner_attempts cpu_ms cpu_availability cpu_ms_per_gui rss_baseline_kb rss_peak_kb rss_last_kb rss_samples rss_availability local_known_ns local_ns_per_gui local_availability local_scope incomplete_local_spans steps controls errors dropped")
    private val stepFields = words("seq role phase index pre_ns response_ns validation_ns")
    private val controlFields = words("seq control source status entry_time_available pending_input_at_gate native_input_at_gate entry_to_handler_ms handler_to_gate_ms gate_to_manual_ms entry_to_manual_ms handler_to_manual_ms native_to_manual_ms return_to_frame_ms")
    private val workFields = words("CAPTURE PREPARATION BODY TRANSPORT RUNTIME")
    private val routeFields = words("SYSTEM_BASELINE FAST_LOSSLESS SYSTEM_FALLBACK NOT_ENCODED")
    private val runtimeReasons = words("NONE MODEL_DECLARED_COMPLETE MODEL_UNABLE USER_STOP BUDGET_EXHAUSTED INTERRUPTED RUNTIME_FAILURE")
    private val callStatuses = words("NONE SUCCEEDED TRANSPORT_ERROR API_ERROR INVALID_OUTPUT CANCELLED LATE_DISCARDED")
    private val responseOutcomes = words("UNKNOWN BUFFER_RECEIVED NO_BUFFER_ERROR")
    private val reasons = words("COMPLETED USER_FINISH CONTROL_INTERRUPTED STATE_INTERRUPTED STARTUP_FAILED OWNER_TIMEOUT RECORDER_BUSY INVALIDATED")
    private val versionName = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?")

    fun encode(report: Map<String, Any?>): String = checked {
        safeTree(report, 0, Budget())
        val raw = gson.toJson(report)
        validate(raw)
        raw
    }

    fun validate(raw: String) = checked {
        require(raw.length <= MAX_BYTES && raw.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val parsed = StrictJson.parse(raw)
        require(parsed.isJsonObject)
        val schema = text(parsed.asJsonObject, "schema")
        val legacy = schema == LEGACY_SCHEMA
        val previous = schema == PREVIOUS_SCHEMA
        val current = schema == SCHEMA
        require(legacy || previous || current)
        val root = objectFields(parsed, words("schema build measurement health") +
            if (current) setOf("trial_receipt") else emptySet())
        val b = objectFields(root["build"], buildFields + if (legacy) emptySet() else setOf("workload"))
        val m = objectFields(root["measurement"], measurementFields + if (legacy) emptySet() else setOf("runtime_end_reason"))
        val h = objectFields(root["health"], healthFields + if (legacy) emptySet() else setOf("encoding_routes"))
        require(Regex("[0-9a-f]{64}").matches(text(b, "apk_sha256")))
        require(long(b, "version_code", Int.MAX_VALUE.toLong()) > 0)
        require(text(b, "version_name").let { it.length <= 64 && versionName.matches(it) })
        exact(b, "build_type", "deployment"); flag(b, "debuggable", false)
        exact(b, "preparation", "PIPELINED")
        if (legacy) exact(b, "png", "SYSTEM_BASELINE") else {
            choice(b, "png", words("SYSTEM_BASELINE FAST_LOSSLESS")); exact(b, "workload", "REAL_REMOTE")
        }
        require(long(b, "sdk_int", 100) >= 30); require(long(b, "rss_interval_ms") == 1000L)
        exact(b, "rss_source", "PROC_SELF_STATM")
        for (key in words("probe_failures wrong_thread_signals rss_errors")) long(h, key, Int.MAX_VALUE.toLong())
        for (key in words("resource_tracking resource_sampling_active formatting_after_seal model_content_exported screenshots_exported task_success_evaluated")) boolean(h, key)
        flag(h, "resource_sampling_active", false); flag(h, "formatting_after_seal", true)
        flag(h, "model_content_exported", false); flag(h, "screenshots_exported", false); flag(h, "task_success_evaluated", false)
        val begins = objectFields(h["work_started"], workFields)
        val ends = objectFields(h["work_ended"], workFields)
        for (key in workFields) require(long(ends, key, Int.MAX_VALUE.toLong()) <= long(begins, key, Int.MAX_VALUE.toLong()))
        exact(m, "version", when { legacy -> "0.15.0-DEPLOYMENT"; previous -> "0.16.0-DEPLOYMENT";
            else -> "0.17.0-DEPLOYMENT" })
        if (!legacy) {
            choice(m, "runtime_end_reason", runtimeReasons)
            if (!boolean(m, "terminal_seen")) exact(m, "runtime_end_reason", "NONE")
        }
        choice(m, "slot", words("D1 D2 D3 D4")); choice(m, "mode", words("RESOURCE HANDOFF"))
        choice(m, "status", words("COMPLETE CENSORED INVALID")); choice(m, "reason", reasons)
        choice(m, "entry", words("NONE CORE TASK_UI"))
        if (!m["harness_enabled"].isJsonNull) boolean(m, "harness_enabled")
        boolean(m, "started"); boolean(m, "terminal_seen")
        for (key in words("errors dropped incomplete_local_spans")) long(m, key, Int.MAX_VALUE.toLong())
        long(m, "rss_samples", 4096)
        choice(m, "cpu_availability", words("NOT_INSTRUMENTED UNAVAILABLE INVALID CENSORED BELOW_RESOLUTION MEASURED"))
        choice(m, "rss_availability", words("NOT_INSTRUMENTED UNAVAILABLE MEASURED"))
        choice(m, "local_availability", words("NOT_INSTRUMENTED INVALID PARTIAL MEASURED_KNOWN_SEGMENTS"))
        exact(m, "local_scope", "KNOWN_INTERVAL_UNION_NOT_ALL_LOCAL_OR_HTTP_WALL")
        for (key in words("cpu_ms rss_baseline_kb rss_peak_kb rss_last_kb local_known_ns")) nullableLong(m, key)
        for (key in words("cpu_ms_per_gui local_ns_per_gui")) if (!m[key].isJsonNull) number(m, key)
        require(m["steps"].isJsonArray && m["steps"].asJsonArray.size() <= 256)
        require(m["controls"].isJsonArray && m["controls"].asJsonArray.size() <= 32)
        val steps = m["steps"].asJsonArray.map { objectFields(it, stepFields + if (legacy) emptySet() else words("response_outcome call_status")) }
        val controls = m["controls"].asJsonArray.map { objectFields(it, controlFields) }
        val identities = HashSet<String>()
        steps.forEachIndexed { index, step ->
            require(long(step, "seq", 256) == index + 1L)
            choice(step, "role", words("GUI PLANNER")); choice(step, "phase", words("ORIGINAL VERIFY CONFIRM RECOVERY"))
            val callIndex = long(step, "index", Int.MAX_VALUE.toLong())
            require(identities.add("${text(step, "role")}/${text(step, "phase")}/$callIndex"))
            for (key in words("pre_ns response_ns validation_ns")) nullableLong(step, key)
            if (!legacy) {
                choice(step, "response_outcome", responseOutcomes); choice(step, "call_status", callStatuses)
                if (text(step, "response_outcome") != "BUFFER_RECEIVED") require(step["response_ns"].isJsonNull)
                if (text(step, "response_outcome") == "NO_BUFFER_ERROR") require(text(step, "call_status") != "SUCCEEDED")
            }
        }
        controls.forEachIndexed { index, row -> validateControl(row, index + 1) }
        require(controls.count { text(it, "status") == "GRANTED" } <= 1 && controls.count { text(it, "status") == "RETURNED" } <= 1)
        val complete = text(m, "status") == "COMPLETE"
        if (complete) {
            require(boolean(m, "started") && boolean(m, "terminal_seen")); exact(m, "reason", "COMPLETED")
            require(long(m, "errors") == 0L && long(m, "dropped") == 0L && long(h, "probe_failures") == 0L && long(h, "wrong_thread_signals") == 0L)
            boolean(m, "harness_enabled"); require(text(m, "entry") != "NONE")
        }
        if (text(m, "mode") == "HANDOFF") {
            if (!legacy) require(h["encoding_routes"].isJsonNull)
            exact(m, "scope", "OWN_CONTROL_EVENTS_ONLY"); flag(h, "resource_tracking", false)
            require(workFields.all { long(begins, it) == 0L && long(ends, it) == 0L })
            for (key in words("owners_retired gui_attempts planner_attempts cpu_ms cpu_ms_per_gui rss_baseline_kb rss_peak_kb rss_last_kb local_known_ns local_ns_per_gui")) require(m[key].isJsonNull)
            require(long(m, "rss_samples") == 0L && long(m, "incomplete_local_spans") == 0L && steps.isEmpty())
            for (key in words("cpu_availability rss_availability local_availability")) exact(m, key, "NOT_INSTRUMENTED")
        } else {
            if (!legacy) {
                val routes = objectFields(h["encoding_routes"], routeFields)
                require(routeFields.sumOf { long(routes, it, Int.MAX_VALUE.toLong()) } <= long(begins, "CAPTURE"))
                if (text(b, "png") == "SYSTEM_BASELINE") require(long(routes, "FAST_LOSSLESS") == 0L && long(routes, "SYSTEM_FALLBACK") == 0L)
                val missing = steps.count { step ->
                    text(step, "response_outcome") == "BUFFER_RECEIVED" && step["response_ns"].isJsonNull ||
                        text(step, "response_outcome") == "UNKNOWN" && text(step, "call_status") != "NONE"
                }
                require(long(m, "incomplete_local_spans") >= missing)
            }
            exact(m, "scope", "OWN_PROCESS_NORMAL_RUNTIME"); flag(h, "resource_tracking", true)
            boolean(m, "owners_retired")
            val gui = long(m, "gui_attempts", Int.MAX_VALUE.toLong())
            val planner = long(m, "planner_attempts", Int.MAX_VALUE.toLong())
            require(controls.isEmpty())
            if (complete) {
                require(boolean(m, "owners_retired") && workFields.all { long(begins, it) == long(ends, it) })
                require(!m["local_known_ns"].isJsonNull)
                require(gui <= steps.count { text(it, "role") == "GUI" } && planner <= steps.count { text(it, "role") == "PLANNER" })
            }
            val cpu = nullableLong(m, "cpu_ms")
            exact(m, "cpu_availability", when {
                text(m, "status") == "INVALID" -> "INVALID"
                cpu == null -> "UNAVAILABLE"
                !complete -> "CENSORED"
                cpu == 0L -> "BELOW_RESOLUTION"
                else -> "MEASURED"
            })
            if (long(m, "rss_samples") == 0L) {
                exact(m, "rss_availability", "UNAVAILABLE")
                for (key in words("rss_baseline_kb rss_peak_kb rss_last_kb")) require(m[key].isJsonNull)
            } else {
                exact(m, "rss_availability", "MEASURED")
                require(long(m, "rss_peak_kb") >= maxOf(long(m, "rss_baseline_kb"), long(m, "rss_last_kb")))
            }
            exact(m, "local_availability", when {
                long(m, "errors") > 0 -> "INVALID"
                long(m, "incomplete_local_spans") > 0 || !complete -> "PARTIAL"
                else -> "MEASURED_KNOWN_SEGMENTS"
            })
            val normal = complete && planner == 0L && gui > 0
            derived(m, "cpu_ms_per_gui", cpu, gui, normal)
            derived(m, "local_ns_per_gui", nullableLong(m, "local_known_ns"), gui,
                normal && text(m, "local_availability") == "MEASURED_KNOWN_SEGMENTS")
        }
        if (current) validateReceipt(root["trial_receipt"], m, steps)
    }

    private fun validateReceipt(value: JsonElement, measurement: JsonObject, steps: List<JsonObject>) {
        if (text(measurement, "mode") == "HANDOFF") { require(value.isJsonNull); return }
        val receipt = objectFields(value, words("schema coverage action_counts action_result_counts"))
        exact(receipt, "schema", "0.17.0-TRIAL-RECEIPT")
        choice(receipt, "coverage", words("COMPLETE PARTIAL"))
        val actions = objectFields(receipt["action_counts"], words("tap long_press swipe input_text press_key launch_app wait finish"))
        val results = objectFields(receipt["action_result_counts"], words("completed rejected unknown device_error"))
        val actionTotal = actions.keySet().sumOf { long(actions, it, Int.MAX_VALUE.toLong()) }
        val resultTotal = results.keySet().sumOf { long(results, it, Int.MAX_VALUE.toLong()) }
        require(actionTotal == resultTotal && actionTotal <= long(measurement, "gui_attempts", Int.MAX_VALUE.toLong()))
        if (text(receipt, "coverage") == "COMPLETE") {
            exact(measurement, "status", "COMPLETE"); flag(measurement, "owners_retired", true)
            require(actionTotal == steps.count { text(it, "role") == "GUI" && text(it, "call_status") == "SUCCEEDED" }.toLong())
        }
    }

    private fun validateControl(row: JsonObject, seq: Int) {
        require(long(row, "seq", 32) == seq.toLong())
        choice(row, "control", words("TAKEOVER RETURN STOP")); choice(row, "source", words("INTERNAL OVERLAY NOTIFICATION"))
        choice(row, "status", words("GRANTED RETURNED SUPERSEDED INVALID CENSORED"))
        val entry = boolean(row, "entry_time_available")
        val pending = boolean(row, "pending_input_at_gate")
        require(!boolean(row, "native_input_at_gate") || pending)
        for (key in controlFields.filter { it.endsWith("_ms") }) nullableLong(row, key)
        if (!entry) require(row["entry_to_handler_ms"].isJsonNull && row["entry_to_manual_ms"].isJsonNull)
        if (text(row, "status") == "GRANTED") {
            exact(row, "control", "TAKEOVER"); require(row["return_to_frame_ms"].isJsonNull)
            require(long(row, "handler_to_manual_ms") == Math.addExact(long(row, "handler_to_gate_ms"), long(row, "gate_to_manual_ms")))
            if (entry) require(long(row, "entry_to_manual_ms") == Math.addExact(long(row, "entry_to_handler_ms"), long(row, "handler_to_manual_ms")))
        }
        if (text(row, "status") == "RETURNED") { exact(row, "control", "RETURN"); long(row, "return_to_frame_ms") }
        if (text(row, "status") != "GRANTED") for (key in words("gate_to_manual_ms entry_to_manual_ms handler_to_manual_ms native_to_manual_ms")) require(row[key].isJsonNull)
        if (text(row, "status") != "RETURNED") require(row["return_to_frame_ms"].isJsonNull)
        if (text(row, "control") != "TAKEOVER") for (key in words("handler_to_gate_ms gate_to_manual_ms entry_to_manual_ms handler_to_manual_ms native_to_manual_ms")) require(row[key].isJsonNull)
        if (text(row, "control") != "RETURN") require(row["return_to_frame_ms"].isJsonNull)
    }

    private fun derived(obj: JsonObject, key: String, total: Long?, denominator: Long, allowed: Boolean) {
        if (!allowed || total == null) require(obj[key].isJsonNull)
        else {
            val actual = number(obj, key)
            require(actual == total.toDouble() / denominator)
            if (total == 0L) require(obj[key].asBigDecimal.compareTo(BigDecimal.ZERO) == 0)
        }
    }

    private fun objectFields(value: JsonElement, names: Set<String>): JsonObject {
        require(value.isJsonObject)
        return value.asJsonObject.also { require(it.keySet() == names) }
    }
    private fun text(obj: JsonObject, key: String): String {
        val value = obj[key]
        require(value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }
    private fun boolean(obj: JsonObject, key: String): Boolean {
        val value = obj[key]
        require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean)
        return value.asBoolean
    }
    private fun flag(obj: JsonObject, key: String, expected: Boolean) { require(boolean(obj, key) == expected) }
    private fun exact(obj: JsonObject, key: String, expected: String) { require(text(obj, key) == expected) }
    private fun choice(obj: JsonObject, key: String, values: Set<String>) { require(text(obj, key) in values) }
    private fun long(obj: JsonObject, key: String, maximum: Long = Long.MAX_VALUE): Long {
        val value = obj[key]
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return value.asBigDecimal.longValueExact().also { require(it in 0..maximum) }
    }
    private fun nullableLong(obj: JsonObject, key: String): Long? = if (obj[key].isJsonNull) null else long(obj, key)
    private fun number(obj: JsonObject, key: String): Double {
        val value = obj[key]
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return value.asDouble.also { require(it.isFinite() && it >= 0) }
    }
    private fun words(value: String) = value.split(' ').toSet()

    private class Budget(var nodes: Int = 8192)
    private fun safeTree(value: Any?, depth: Int, budget: Budget) {
        require(depth <= 12 && budget.nodes-- > 0)
        when (value) {
            null, is Boolean, is Byte, is Short, is Int, is Long -> Unit
            is String -> require(value.length <= 128)
            is Float -> require(value.isFinite())
            is Double -> require(value.isFinite())
            is BigDecimal -> require(value.toString().length <= 128)
            is Map<*, *> -> { require(value.size <= 64); value.forEach { (key, item) -> require(key is String); safeTree(key, depth + 1, budget); safeTree(item, depth + 1, budget) } }
            is List<*> -> { require(value.size <= 4096); value.forEach { safeTree(it, depth + 1, budget) } }
            else -> throw IllegalArgumentException()
        }
    }
    private inline fun <T> checked(block: () -> T): T = try { block() }
        catch (_: Exception) { throw IllegalArgumentException("INVALID_REPORT") }
}
