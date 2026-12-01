package org.mobileharness.app.measurement

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.mobileharness.app.model.StrictJson
import java.math.BigDecimal

/** Independent numeric-only contract. A prefix completion is never task retirement. */
internal object DeploymentSupplementReportCodec {
    const val SCHEMA = "0.19.0-SUPPLEMENT-REPORT"
    const val MAX_BYTES = 262_144
    private val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()
    private val buildFields = words("apk_sha256 version_code version_name build_type debuggable preparation png workload sdk_int rss_interval_ms rss_source")
    private val healthFields = words("probe_failures wrong_thread_signals rss_errors work_started work_ended outstanding_at_window_start resource_sampling_active formatting_after_seal model_content_exported screenshots_exported task_success_evaluated manual_resource_reads prefix_is_task_retirement")
    private val measurementFields = words("version slot mode status reason scope started harness_enabled runtime_end_reason duration_ns idle_target_ns cpu_ms cpu_availability cpu_ms_per_second rss_baseline_kb rss_peak_kb rss_last_kb rss_sum_kb rss_mean_kb rss_samples rss_availability local_known_ns local_availability incomplete_local_spans gui_attempts planner_attempts check_used execution_phase execution_request_ready direct_finish confirmation_finish old_work_in_flight_at_start controls errors dropped")
    private val controlFields = words("seq control source status entry_time_available pending_input_at_gate native_input_at_gate entry_to_handler_ms handler_to_gate_ms gate_to_manual_ms entry_to_manual_ms handler_to_manual_ms native_to_manual_ms return_to_frame_ms")
    private val workFields = words("CAPTURE PREPARATION BODY TRANSPORT RUNTIME")
    private val reasons = words("NONE IDLE_TIMER EXECUTION_REQUEST_READY DIRECT_FINISH CONFIRMATION_FINISH TASK_TERMINAL_OTHER INTERRUPTED USER_FINISH INVALIDATED ENVIRONMENT_UNAVAILABLE STARTUP_FAILED OWNER_TIMEOUT")
    private val runtimeReasons = words("NONE MODEL_DECLARED_COMPLETE MODEL_UNABLE USER_STOP BUDGET_EXHAUSTED INTERRUPTED RUNTIME_FAILURE")
    private val finalStates = words("COMPLETE CENSORED INVALID")
    private val versionName = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?")

    fun encode(report: Map<String, Any?>): String = checked {
        safeTree(report, 0, Budget())
        gson.toJson(report).also(::validate)
    }

    fun validate(raw: String) = checked {
        require(raw.length <= MAX_BYTES && raw.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val root = objectFields(StrictJson.parse(raw), words("schema build measurement health"))
        exact(root, "schema", SCHEMA)
        val b = objectFields(root["build"], buildFields)
        val m = objectFields(root["measurement"], measurementFields)
        val h = objectFields(root["health"], healthFields)
        require(Regex("[0-9a-f]{64}").matches(text(b, "apk_sha256")))
        require(long(b, "version_code", Int.MAX_VALUE.toLong()) > 0)
        require(text(b, "version_name").let { it.length <= 64 && versionName.matches(it) })
        exact(b, "build_type", "deployment"); flag(b, "debuggable", false)
        exact(b, "preparation", "PIPELINED"); exact(b, "workload", "REAL_REMOTE")
        choice(b, "png", words("SYSTEM_BASELINE FAST_LOSSLESS"))
        require(long(b, "sdk_int", 100) >= 30)
        require(long(b, "rss_interval_ms") == 1000L); exact(b, "rss_source", "PROC_SELF_STATM")
        for (key in words("probe_failures wrong_thread_signals rss_errors outstanding_at_window_start"))
            long(h, key, Int.MAX_VALUE.toLong())
        val began = objectFields(h["work_started"], workFields)
        val ended = objectFields(h["work_ended"], workFields)
        for (key in workFields) require(long(ended, key, Int.MAX_VALUE.toLong()) <= long(began, key, Int.MAX_VALUE.toLong()))
        for (key in words("resource_sampling_active model_content_exported screenshots_exported task_success_evaluated prefix_is_task_retirement")) flag(h, key, false)
        flag(h, "formatting_after_seal", true)
        require(long(h, "manual_resource_reads") == 0L)

        exact(m, "version", "0.19.0-SUPPLEMENT")
        choice(m, "slot", words("D1 D2 D3 D4")); choice(m, "mode", words("IDLE RECOVERY_PREFIX"))
        choice(m, "status", finalStates); choice(m, "reason", reasons); require(text(m, "reason") != "NONE")
        choice(m, "runtime_end_reason", runtimeReasons)
        for (key in words("started check_used execution_request_ready direct_finish confirmation_finish old_work_in_flight_at_start")) boolean(m, key)
        for (key in words("errors dropped incomplete_local_spans")) long(m, key, Int.MAX_VALUE.toLong())
        val started = boolean(m, "started")
        val complete = text(m, "status") == "COMPLETE"
        val invalid = text(m, "status") == "INVALID"
        val idle = text(m, "mode") == "IDLE"
        val duration = nullableLong(m, "duration_ns")
        val cpu = nullableLong(m, "cpu_ms")
        if (!started) require(duration == null && cpu == null)
        if (started && !invalid) require(duration != null)
        exact(m, "cpu_availability", when {
            invalid -> "INVALID"; cpu == null -> "UNAVAILABLE"; !complete -> "CENSORED"
            cpu == 0L -> "BELOW_RESOLUTION"; else -> "MEASURED"
        })
        if (complete) {
            require(started && duration != null)
            require(long(m, "errors") == 0L && long(m, "dropped") == 0L)
            require(long(h, "probe_failures") == 0L && long(h, "wrong_thread_signals") == 0L)
        }
        validateRss(m)
        if (!started) require(long(m, "rss_samples") == 0L)
        require(m["controls"].isJsonArray && m["controls"].asJsonArray.size() <= 32)
        val controls = m["controls"].asJsonArray.map { objectFields(it, controlFields) }
        controls.forEachIndexed { index, control -> validateControl(control, index + 1) }
        require(controls.count { text(it, "status") == "GRANTED" } <= 1)
        require(controls.count { text(it, "status") == "RETURNED" } <= 1)
        if (idle) {
            exact(m, "scope", "OWN_PROCESS_IDLE_WINDOW")
            val target = long(m, "idle_target_ns")
            require(target > 0)
            for (key in words("harness_enabled local_known_ns gui_attempts planner_attempts execution_phase")) require(m[key].isJsonNull)
            exact(m, "local_availability", "NOT_APPLICABLE")
            exact(m, "runtime_end_reason", "NONE")
            require(long(m, "incomplete_local_spans") == 0L && controls.isEmpty())
            for (key in words("check_used execution_request_ready direct_finish confirmation_finish old_work_in_flight_at_start")) flag(m, key, false)
            require(long(h, "outstanding_at_window_start") == 0L)
            if (complete) { exact(m, "reason", "IDLE_TIMER"); require(duration!! >= target) }
            if (cpu != null && duration != null && duration > 0)
                require(number(m, "cpu_ms_per_second") == cpu.toDouble() * 1_000_000_000.0 / duration)
            else require(m["cpu_ms_per_second"].isJsonNull)
        } else {
            exact(m, "scope", "OWN_PROCESS_RETURN_PREPARATION_PREFIX")
            require(m["idle_target_ns"].isJsonNull && m["cpu_ms_per_second"].isJsonNull)
            if (!m["harness_enabled"].isJsonNull) boolean(m, "harness_enabled")
            for (key in words("gui_attempts planner_attempts")) nullableLong(m, key, Int.MAX_VALUE.toLong())
            val local = nullableLong(m, "local_known_ns")
            if (started) {
                boolean(m, "harness_enabled"); long(m, "gui_attempts", Int.MAX_VALUE.toLong()); long(m, "planner_attempts", Int.MAX_VALUE.toLong())
                require(local != null)
                if (!invalid) require(local <= duration!!)
                require(boolean(m, "old_work_in_flight_at_start") == (long(h, "outstanding_at_window_start") > 0))
            } else require(local == null)
            exact(m, "local_availability", when {
                invalid -> "INVALID"
                complete && started && long(m, "incomplete_local_spans") == 0L -> "MEASURED_KNOWN_SEGMENTS"
                else -> "PARTIAL"
            })
            if (!m["execution_phase"].isJsonNull) choice(m, "execution_phase", words("ORIGINAL RECOVERY"))
            val ready = boolean(m, "execution_request_ready")
            val direct = boolean(m, "direct_finish")
            val confirmation = boolean(m, "confirmation_finish")
            val endpoints = listOf(ready, direct, confirmation).count { it }
            require(endpoints <= 1)
            if (!ready) require(m["execution_phase"].isJsonNull)
            if (ready) { require(started); boolean(m, "harness_enabled"); choice(m, "execution_phase", words("ORIGINAL RECOVERY")) }
            if (direct) {
                require(started); flag(m, "harness_enabled", true)
                exact(m, "runtime_end_reason", "MODEL_DECLARED_COMPLETE")
            }
            if (confirmation) {
                require(started); flag(m, "harness_enabled", true); flag(m, "check_used", true)
                exact(m, "runtime_end_reason", "MODEL_DECLARED_COMPLETE")
            }
            if (complete) {
                require(endpoints == 1)
                exact(m, "reason", when { ready -> "EXECUTION_REQUEST_READY"; direct -> "DIRECT_FINISH"; else -> "CONFIRMATION_FINISH" })
            }
        }
    }

    private fun validateRss(m: JsonObject) {
        val samples = long(m, "rss_samples", 4096)
        if (samples == 0L) {
            for (key in words("rss_baseline_kb rss_peak_kb rss_last_kb rss_sum_kb rss_mean_kb")) require(m[key].isJsonNull)
            exact(m, "rss_availability", "UNAVAILABLE")
        } else {
            val start = long(m, "rss_baseline_kb")
            val last = long(m, "rss_last_kb")
            val peak = long(m, "rss_peak_kb")
            val sum = long(m, "rss_sum_kb")
            require(peak >= maxOf(start, last) && sum >= peak)
            val mean = number(m, "rss_mean_kb")
            require(mean == sum.toDouble() / samples && mean <= peak.toDouble())
            if (samples == 1L) require(start == last && last == peak && peak == sum)
            exact(m, "rss_availability", "MEASURED")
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

    private fun objectFields(value: JsonElement, names: Set<String>): JsonObject {
        require(value.isJsonObject)
        return value.asJsonObject.also { require(it.keySet() == names) }
    }
    private fun text(obj: JsonObject, key: String): String {
        val value = obj[key]; require(value.isJsonPrimitive && value.asJsonPrimitive.isString); return value.asString
    }
    private fun boolean(obj: JsonObject, key: String): Boolean {
        val value = obj[key]; require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean); return value.asBoolean
    }
    private fun exact(obj: JsonObject, key: String, value: String) { require(text(obj, key) == value) }
    private fun flag(obj: JsonObject, key: String, value: Boolean) { require(boolean(obj, key) == value) }
    private fun choice(obj: JsonObject, key: String, values: Set<String>) { require(text(obj, key) in values) }
    private fun long(obj: JsonObject, key: String, maximum: Long = Long.MAX_VALUE): Long {
        val value = obj[key]; require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return value.asBigDecimal.longValueExact().also { require(it in 0..maximum) }
    }
    private fun nullableLong(obj: JsonObject, key: String, maximum: Long = Long.MAX_VALUE): Long? = if (obj[key].isJsonNull) null else long(obj, key, maximum)
    private fun number(obj: JsonObject, key: String): Double {
        val value = obj[key]; require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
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
        catch (_: Exception) { throw IllegalArgumentException("INVALID_SUPPLEMENT_REPORT") }
}
