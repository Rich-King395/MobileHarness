package org.mobileharness.app.measurement

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.mobileharness.app.model.StrictJson

internal enum class SupplementCalibrationArm { OFF, FULL }
internal object SupplementCalibrationPlan {
    const val LOOPS = 32
    const val SIGNALS_PER_LOOP = 17
    const val RSS_READS = 32
    val orders = List(6) { if (it % 2 == 0) listOf(SupplementCalibrationArm.OFF, SupplementCalibrationArm.FULL)
        else listOf(SupplementCalibrationArm.FULL, SupplementCalibrationArm.OFF) }
}
internal data class SupplementCalibrationRow(
    val block: Int, val position: Int, val arm: SupplementCalibrationArm,
    val loops: Int, val signals: Int, val processCpuMs: Long?, val mainThreadCpuNs: Long?, val wallNs: Long,
    val rssSamples: Int, val rssErrors: Int, val prefixesComplete: Int,
    val sessionErrors: Int, val sessionDropped: Int, val incompleteLocal: Int,
)
internal data class SupplementCalibrationRead(val seq: Int, val available: Boolean, val wallNs: Long, val mainThreadCpuNs: Long?)

internal class DeploymentSupplementCalibrationReport(
    private val status: String, private val reason: String,
    private val rows: List<SupplementCalibrationRow>, private val reads: List<SupplementCalibrationRead>,
    private val probeFailures: Int,
) {
    fun toJson(): String = SupplementCalibrationCodec.encode(linkedMapOf(
        "schema" to SupplementCalibrationCodec.SCHEMA, "scope" to "SUPPLEMENT_OBSERVER_COMPONENT_ONLY",
        "status" to status, "reason" to reason,
        "actual_controller_measured" to false, "full_runtime_perturbation_measured" to false,
        "real_task_run" to false, "model_called" to false, "phone_input_sent" to false,
        "content_exported" to false, "absolute_clocks_exported" to false,
        "observer_constructor_in_envelope" to true, "external_snapshots_and_export_in_envelope" to false,
        "rss_source" to "PROC_SELF_STATM", "rss_scope" to "IDLE_NUMERIC_READ_WITH_GUARDS",
        "plan" to linkedMapOf("blocks" to 6, "arms_per_block" to 2,
            "loops_per_arm" to SupplementCalibrationPlan.LOOPS,
            "signals_per_loop" to SupplementCalibrationPlan.SIGNALS_PER_LOOP,
            "rss_reads" to SupplementCalibrationPlan.RSS_READS),
        "rows" to rows.map { linkedMapOf(
            "block" to it.block, "position" to it.position, "arm" to it.arm.name,
            "loops" to it.loops, "signals" to it.signals, "process_cpu_ms" to it.processCpuMs,
            "main_thread_cpu_ns" to it.mainThreadCpuNs, "wall_ns" to it.wallNs,
            "rss_samples" to it.rssSamples, "rss_errors" to it.rssErrors,
            "prefixes_complete" to it.prefixesComplete, "session_errors" to it.sessionErrors,
            "session_dropped" to it.sessionDropped, "incomplete_local_spans" to it.incompleteLocal) },
        "rss_reads" to reads.map { linkedMapOf("seq" to it.seq, "available" to it.available,
            "wall_ns" to it.wallNs, "main_thread_cpu_ns" to it.mainThreadCpuNs) },
        "probe_failures" to probeFailures,
    ))
}

/** Strict independent component contract; no payload strings or absolute timestamps. */
internal object SupplementCalibrationCodec {
    const val SCHEMA = "0.19.0-SUPPLEMENT-CALIBRATION"
    const val MAX_BYTES = 65536
    private val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()
    fun encode(value: Map<String, Any?>): String = checked {
        gson.toJson(value).also(::validate)
    }
    fun validate(raw: String) = checked {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val root = fields(StrictJson.parse(raw), "schema scope status reason actual_controller_measured full_runtime_perturbation_measured real_task_run model_called phone_input_sent content_exported absolute_clocks_exported observer_constructor_in_envelope external_snapshots_and_export_in_envelope rss_source rss_scope plan rows rss_reads probe_failures")
        exact(root, "schema", SCHEMA); exact(root, "scope", "SUPPLEMENT_OBSERVER_COMPONENT_ONLY")
        val status = text(root, "status"); val reason = text(root, "reason")
        require(status in setOf("COMPLETE", "INTERRUPTED", "UNAVAILABLE"))
        require(reason in setOf("NONE", "NOT_READY", "ENVIRONMENT_CHANGED", "PROBE_INTERFERENCE", "PROBE_FAILURE", "CALIBRATION_ERROR"))
        require((status == "COMPLETE") == (reason == "NONE"))
        require((status == "UNAVAILABLE") == (reason == "NOT_READY"))
        for (key in "actual_controller_measured full_runtime_perturbation_measured real_task_run model_called phone_input_sent content_exported absolute_clocks_exported external_snapshots_and_export_in_envelope".split(' ')) flag(root, key, false)
        flag(root, "observer_constructor_in_envelope", true)
        exact(root, "rss_source", "PROC_SELF_STATM"); exact(root, "rss_scope", "IDLE_NUMERIC_READ_WITH_GUARDS")
        val plan = fields(root["plan"], "blocks arms_per_block loops_per_arm signals_per_loop rss_reads")
        mapOf("blocks" to 6L, "arms_per_block" to 2L, "loops_per_arm" to 32L,
            "signals_per_loop" to 17L, "rss_reads" to 32L).forEach { (k, v) -> require(number(plan, k) == v) }
        require(root["rows"].isJsonArray && root["rows"].asJsonArray.size() <= 12)
        root["rows"].asJsonArray.forEachIndexed { index, item ->
            val row = fields(item, "block position arm loops signals process_cpu_ms main_thread_cpu_ns wall_ns rss_samples rss_errors prefixes_complete session_errors session_dropped incomplete_local_spans")
            val block = index / 2; val position = index % 2
            require(number(row, "block") == block + 1L && number(row, "position") == position + 1L)
            val arm = SupplementCalibrationPlan.orders[block][position]
            exact(row, "arm", arm.name)
            require(number(row, "loops") == 32L && number(row, "signals") == 32L * 17L)
            nullableNumber(row, "process_cpu_ms"); nullableNumber(row, "main_thread_cpu_ns"); number(row, "wall_ns")
            for (key in "rss_errors session_errors session_dropped incomplete_local_spans".split(' ')) require(number(row, key) == 0L)
            require(number(row, "rss_samples") == if (arm == SupplementCalibrationArm.FULL) 64L else 0L)
            require(number(row, "prefixes_complete") == if (arm == SupplementCalibrationArm.FULL) 32L else 0L)
        }
        require(root["rss_reads"].isJsonArray && root["rss_reads"].asJsonArray.size() <= 32)
        root["rss_reads"].asJsonArray.forEachIndexed { index, item ->
            val read = fields(item, "seq available wall_ns main_thread_cpu_ns")
            require(number(read, "seq") == index + 1L); boolean(read, "available")
            number(read, "wall_ns"); nullableNumber(read, "main_thread_cpu_ns")
        }
        number(root, "probe_failures")
        if (status == "COMPLETE") require(root["rows"].asJsonArray.size() == 12 &&
            root["rss_reads"].asJsonArray.size() == 32 && number(root, "probe_failures") == 0L)
        if (status == "UNAVAILABLE") require(root["rows"].asJsonArray.size() == 0 && root["rss_reads"].asJsonArray.size() == 0)
    }
    private fun fields(element: JsonElement, names: String): JsonObject {
        require(element.isJsonObject)
        return element.asJsonObject.also { require(it.keySet() == names.split(' ').toSet()) }
    }
    private fun text(obj: JsonObject, key: String): String {
        val v = obj[key]; require(v.isJsonPrimitive && v.asJsonPrimitive.isString); return v.asString
    }
    private fun boolean(obj: JsonObject, key: String): Boolean {
        val v = obj[key]; require(v.isJsonPrimitive && v.asJsonPrimitive.isBoolean); return v.asBoolean
    }
    private fun flag(obj: JsonObject, key: String, value: Boolean) { require(boolean(obj, key) == value) }
    private fun exact(obj: JsonObject, key: String, value: String) { require(text(obj, key) == value) }
    private fun number(obj: JsonObject, key: String): Long {
        val v = obj[key]; require(v.isJsonPrimitive && v.asJsonPrimitive.isNumber)
        return v.asBigDecimal.longValueExact().also { require(it >= 0) }
    }
    private fun nullableNumber(obj: JsonObject, key: String) { if (!obj[key].isJsonNull) number(obj, key) }
    private inline fun <T> checked(block: () -> T): T = try { block() }
        catch (_: Throwable) { throw IllegalArgumentException("INVALID_SUPPLEMENT_CALIBRATION") }
}
