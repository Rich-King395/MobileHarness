package org.mobileharness.app.measurement

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import org.mobileharness.app.model.StrictJson

internal enum class ObserverCalibrationArm { OFF, ACCOUNTING, ACCOUNTING_RSS }

/** Fixed balanced component workload; these are synthetic signals, never phone actions. */
internal object ObserverCalibrationPlan {
    const val SLICES = 24
    const val GUI_PER_SLICE = 8
    const val SLICE_DELAY_MS = 50L
    const val RSS_INTERVAL_MS = 1000L
    const val RSS_READS = 32
    const val GUI_STEPS = SLICES * GUI_PER_SLICE
    const val SIGNALS = GUI_STEPS * 9 + 7
    val orders: List<List<ObserverCalibrationArm>> = listOf(
        listOf(ObserverCalibrationArm.OFF, ObserverCalibrationArm.ACCOUNTING, ObserverCalibrationArm.ACCOUNTING_RSS),
        listOf(ObserverCalibrationArm.ACCOUNTING, ObserverCalibrationArm.ACCOUNTING_RSS, ObserverCalibrationArm.OFF),
        listOf(ObserverCalibrationArm.ACCOUNTING_RSS, ObserverCalibrationArm.OFF, ObserverCalibrationArm.ACCOUNTING),
        listOf(ObserverCalibrationArm.ACCOUNTING_RSS, ObserverCalibrationArm.ACCOUNTING, ObserverCalibrationArm.OFF),
        listOf(ObserverCalibrationArm.ACCOUNTING, ObserverCalibrationArm.OFF, ObserverCalibrationArm.ACCOUNTING_RSS),
        listOf(ObserverCalibrationArm.OFF, ObserverCalibrationArm.ACCOUNTING_RSS, ObserverCalibrationArm.ACCOUNTING),
    )
}

internal data class ObserverCalibrationRow(
    val block: Int,
    val position: Int,
    val arm: ObserverCalibrationArm,
    val signals: Int,
    val processCpuMs: Long?,
    val mainThreadCpuNs: Long?,
    val wallNs: Long?,
    val rssSamples: Int,
    val rssErrors: Int,
    val rssReadWallNs: Long,
    val sessionErrors: Int,
    val sessionDropped: Int,
    val incompleteLocal: Int,
)

internal data class ObserverRssRead(val seq: Int, val available: Boolean, val wallNs: Long, val mainThreadCpuNs: Long?)

/** Closed component evidence, deliberately separate from the real-runtime deployment schema. */
internal class DeploymentObserverCalibrationReport internal constructor(
    val status: String,
    private val reason: String,
    private val rows: List<ObserverCalibrationRow>,
    private val reads: List<ObserverRssRead>,
    private val probeFailures: Int,
) {
    fun toJson(): String = ObserverCalibrationCodec.encode(linkedMapOf(
        "schema" to ObserverCalibrationCodec.SCHEMA,
        "scope" to "SYNTHETIC_OBSERVER_COMPONENT_CALIBRATION",
        "status" to status, "reason" to reason,
        "actual_controller_measured" to false, "full_runtime_perturbation_measured" to false,
        "real_task_run" to false, "model_called" to false, "phone_input_sent" to false,
        "content_exported" to false, "absolute_clocks_exported" to false,
        "rss_scope" to "IDLE_EVENT_GATED_READ_PLUS_CLOCKS",
        "rss_source" to "PROC_SELF_STATM", "rss_interval_ms" to ObserverCalibrationPlan.RSS_INTERVAL_MS,
        "plan" to linkedMapOf("blocks" to 6, "arms_per_block" to 3,
            "slices" to ObserverCalibrationPlan.SLICES, "gui_per_slice" to ObserverCalibrationPlan.GUI_PER_SLICE,
            "slice_delay_ms" to ObserverCalibrationPlan.SLICE_DELAY_MS, "rss_reads" to ObserverCalibrationPlan.RSS_READS),
        "rows" to rows.map { row -> linkedMapOf(
            "block" to row.block, "position" to row.position, "arm" to row.arm.name,
            "signals" to row.signals, "process_cpu_ms" to row.processCpuMs,
            "main_thread_cpu_ns" to row.mainThreadCpuNs, "wall_ns" to row.wallNs,
            "rss_samples" to row.rssSamples, "rss_errors" to row.rssErrors, "rss_read_wall_ns" to row.rssReadWallNs,
            "session_errors" to row.sessionErrors, "session_dropped" to row.sessionDropped,
            "incomplete_local_spans" to row.incompleteLocal,
        ) },
        "rss_reads" to reads.map { read -> linkedMapOf("seq" to read.seq, "available" to read.available,
            "wall_ns" to read.wallNs, "main_thread_cpu_ns" to read.mainThreadCpuNs) },
        "probe_failures" to probeFailures,
    ))
}

internal object ObserverCalibrationCodec {
    const val SCHEMA = "0.15.0-OBSERVER-CALIBRATION"
    const val MAX_BYTES = 65536
    private val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()

    fun encode(value: Map<String, Any?>): String = checked {
        val raw = gson.toJson(value)
        validate(raw)
        raw
    }

    fun validate(raw: String) = checked {
        require(raw.length <= MAX_BYTES && raw.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val root = fields(StrictJson.parse(raw).asJsonObject,
            "schema scope status reason actual_controller_measured full_runtime_perturbation_measured real_task_run model_called phone_input_sent content_exported absolute_clocks_exported rss_scope rss_source rss_interval_ms plan rows rss_reads probe_failures")
        exact(root, "schema", SCHEMA); exact(root, "scope", "SYNTHETIC_OBSERVER_COMPONENT_CALIBRATION")
        val status = text(root, "status"); val reason = text(root, "reason")
        require(status in setOf("COMPLETE", "INTERRUPTED", "UNAVAILABLE"))
        require(reason in setOf("NONE", "NOT_READY", "ENVIRONMENT_CHANGED", "PROBE_INTERFERENCE", "PROBE_FAILURE", "CALIBRATION_ERROR"))
        require((status == "COMPLETE") == (reason == "NONE"))
        require((status == "UNAVAILABLE") == (reason == "NOT_READY"))
        for (key in "actual_controller_measured full_runtime_perturbation_measured real_task_run model_called phone_input_sent content_exported absolute_clocks_exported".split(' ')) {
            require(root[key].isJsonPrimitive && root[key].asJsonPrimitive.isBoolean && !root[key].asBoolean)
        }
        exact(root, "rss_scope", "IDLE_EVENT_GATED_READ_PLUS_CLOCKS"); exact(root, "rss_source", "PROC_SELF_STATM")
        require(number(root, "rss_interval_ms") == ObserverCalibrationPlan.RSS_INTERVAL_MS)
        val plan = fields(root["plan"].asJsonObject, "blocks arms_per_block slices gui_per_slice slice_delay_ms rss_reads")
        val expected = mapOf("blocks" to 6L, "arms_per_block" to 3L, "slices" to ObserverCalibrationPlan.SLICES.toLong(),
            "gui_per_slice" to ObserverCalibrationPlan.GUI_PER_SLICE.toLong(), "slice_delay_ms" to ObserverCalibrationPlan.SLICE_DELAY_MS,
            "rss_reads" to ObserverCalibrationPlan.RSS_READS.toLong())
        expected.forEach { (key, value) -> require(number(plan, key) == value) }
        require(root["rows"].isJsonArray && root["rows"].asJsonArray.size() <= 18)
        root["rows"].asJsonArray.forEachIndexed { index, element ->
            val row = fields(element.asJsonObject,
                "block position arm signals process_cpu_ms main_thread_cpu_ns wall_ns rss_samples rss_errors rss_read_wall_ns session_errors session_dropped incomplete_local_spans")
            val block = index / 3; val position = index % 3
            require(number(row, "block") == block + 1L && number(row, "position") == position + 1L)
            exact(row, "arm", ObserverCalibrationPlan.orders[block][position].name)
            require(number(row, "signals") == ObserverCalibrationPlan.SIGNALS.toLong())
            for (key in "process_cpu_ms main_thread_cpu_ns wall_ns".split(' ')) nullableNumber(row, key)
            for (key in "rss_samples rss_errors rss_read_wall_ns session_errors session_dropped incomplete_local_spans".split(' ')) number(row, key)
            if (text(row, "arm") != ObserverCalibrationArm.ACCOUNTING_RSS.name) {
                require(number(row, "rss_samples") == 0L && number(row, "rss_errors") == 0L && number(row, "rss_read_wall_ns") == 0L)
            } else {
                require(number(row, "rss_samples") + number(row, "rss_errors") in 2..ObserverCalibrationPlan.SIGNALS.toLong())
            }
            require(number(row, "session_errors") == 0L && number(row, "session_dropped") == 0L && number(row, "incomplete_local_spans") == 0L)
            require(!row["wall_ns"].isJsonNull)
            require(number(row, "rss_read_wall_ns") <= number(row, "wall_ns"))
        }
        require(root["rss_reads"].isJsonArray && root["rss_reads"].asJsonArray.size() <= ObserverCalibrationPlan.RSS_READS)
        root["rss_reads"].asJsonArray.forEachIndexed { index, element ->
            val read = fields(element.asJsonObject, "seq available wall_ns main_thread_cpu_ns")
            require(number(read, "seq") == index + 1L)
            require(read["available"].isJsonPrimitive && read["available"].asJsonPrimitive.isBoolean)
            number(read, "wall_ns"); nullableNumber(read, "main_thread_cpu_ns")
        }
        number(root, "probe_failures")
        if (status == "COMPLETE") require(root["rows"].asJsonArray.size() == 18 &&
            root["rss_reads"].asJsonArray.size() == ObserverCalibrationPlan.RSS_READS && number(root, "probe_failures") == 0L)
        if (status == "UNAVAILABLE") require(root["rows"].asJsonArray.size() == 0 && root["rss_reads"].asJsonArray.size() == 0)
    }

    private fun fields(value: JsonObject, names: String): JsonObject {
        require(value.keySet() == names.split(' ').toSet()); return value
    }
    private fun text(value: JsonObject, key: String): String {
        require(value[key].isJsonPrimitive && value[key].asJsonPrimitive.isString); return value[key].asString
    }
    private fun exact(value: JsonObject, key: String, expected: String) { require(text(value, key) == expected) }
    private fun number(value: JsonObject, key: String): Long {
        val element = value[key]
        require(element.isJsonPrimitive && element.asJsonPrimitive.isNumber)
        return element.asBigDecimal.longValueExact().also { require(it >= 0) }
    }
    private fun nullableNumber(value: JsonObject, key: String) { if (!value[key].isJsonNull) number(value, key) }
    private inline fun <T> checked(block: () -> T): T = try { block() }
        catch (_: Throwable) { throw IllegalArgumentException("INVALID_OBSERVER_CALIBRATION_REPORT") }
}
