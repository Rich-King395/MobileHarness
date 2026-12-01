package org.mobileharness.app.measurement

import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.storage.MinimalAudit

/** Inactive deployment diagnostics only. Never reads task attachments or exposes session/profile IDs. */
internal object DeploymentAuditHealth {
    private const val PAGE_SIZE = 64
    private const val MAX_PAGE_OFFSET = 1_000_000
    private val pageOffsetPattern = Regex("0|[1-9][0-9]{0,6}")
    private val actions = setOf("tap", "long_press", "swipe", "input_text", "press_key", "launch_app", "wait", "finish")
    private val results = setOf("completed", "rejected", "unknown", "device_error")
    private val reasons = setOf("model_declared_complete", "model_unable", "user_stop", "budget_exhausted", "interrupted", "runtime_failure", "unknown")
    private val codes = setOf("TRANSPORT_ERROR", "API_ERROR", "INVALID_OUTPUT", "AUTHORIZATION_UNAVAILABLE",
        "SCREENSHOT_FAILED", "INPUT_FAILED", "INPUT_STATUS_UNKNOWN", "SERVICE_DISCONNECTED", "INVALID_STATE",
        "PAUSE_UNCONFIRMED", "STOP_ENTRY_UNAVAILABLE", "OBSERVATION_UNAVAILABLE")
    private val transport = setOf("DNS_FAILURE", "TLS_HANDSHAKE_FAILED", "TLS_PEER_UNVERIFIED", "TIMEOUT",
        "CONNECT_FAILED", "REQUEST_REPLAY_BLOCKED", "NETWORK_IO")

    data class Page(val total: Int, val json: String)

    fun pageOffset(value: String?): Int? = value?.takeIf(pageOffsetPattern::matches)
        ?.toIntOrNull()?.takeIf { it <= MAX_PAGE_OFFSET }

    /** Each page retains the existing closed row contract. IDs remain within the App. */
    fun encodePage(rows: List<MinimalAudit.SessionSummary>, offset: Int,
                   metadata: ((String) -> String)? = null): Page {
        require(offset in 0..MAX_PAGE_OFFSET) { "INVALID_PAGE_OFFSET" }
        val start = offset.coerceAtMost(rows.size)
        val end = (start + PAGE_SIZE).coerceAtMost(rows.size)
        return Page(rows.size, encode(rows.subList(start, end), metadata))
    }

    fun encode(rows: List<MinimalAudit.SessionSummary>, metadata: ((String) -> String)? = null): String {
        val output = JSONArray()
        rows.take(PAGE_SIZE).forEachIndexed { index, row ->
            val analysis = row.analysis
            fun number(value: Int?) = value?.coerceAtLeast(0) ?: JSONObject.NULL
            val errors = JSONArray()
            val actionCounts = actions.associateWith { 0 }.toMutableMap()
            val resultCounts = results.associateWith { 0 }.toMutableMap()
            if (row.ended && metadata != null) {
                // This existing metadata export contains no task attachments, images or API keys.
                runCatching { metadata(row.id) }.getOrDefault("").lineSequence().filter { it.isNotBlank() }.forEach { line ->
                    val record = runCatching { JSONObject(line) }.getOrNull()
                    if (record?.optString("event") == "action") {
                        val data = record.optJSONObject("data")
                        val action = data?.optString("action_type")
                        val result = data?.optString("result")
                        if (action in actions) actionCounts[action!!] = actionCounts.getValue(action) + 1
                        if (result in results) resultCounts[result!!] = resultCounts.getValue(result) + 1
                    }
                }
            }
            analysis?.errors?.take(8)?.forEach { error ->
                if (error.category in setOf("MODEL", "DEVICE", "COORDINATOR") && error.code in codes) {
                    val detail = error.detail?.takeIf { it in transport || Regex("HTTP_[1-5][0-9]{2}").matches(it) }
                    errors.put(JSONObject().put("category", error.category).put("code", error.code)
                        .put("detail", detail ?: JSONObject.NULL).put("count", error.count.coerceAtLeast(0)))
                }
            }
            output.put(JSONObject().put("ordinal", index + 1).put("ended", row.ended)
                .put("reason", row.reason.takeIf { it in reasons } ?: "unknown")
                .put("gui_started", number(analysis?.guiCalls?.started))
                .put("gui_valid", number(analysis?.guiCalls?.validResponses))
                .put("gui_failed", number(analysis?.guiCalls?.failed))
                .put("gui_cancelled", number(analysis?.guiCalls?.cancelled))
                .put("planner_started", number(analysis?.plannerCalls?.started))
                .put("planner_valid", number(analysis?.plannerCalls?.validResponses))
                .put("planner_failed", number(analysis?.plannerCalls?.failed))
                .put("action_counts", JSONObject(actionCounts as Map<*, *>))
                .put("action_result_counts", JSONObject(resultCounts as Map<*, *>)).put("errors", errors))
        }
        return JSONObject().put("schema", "0.16.0-DEPLOYMENT-AUDIT-HEALTH")
            .put("scope", "OWN_CONTENT_FREE_RECORD_HEALTH").put("rows", output).toString()
    }
}
