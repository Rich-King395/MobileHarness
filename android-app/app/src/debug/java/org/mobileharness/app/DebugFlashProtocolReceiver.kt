package org.mobileharness.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.core.*
import org.mobileharness.app.model.QwenGateway
import org.mobileharness.app.model.ProtocolDiagnostic
import java.io.ByteArrayOutputStream

/** Fixed, nonexecuting protocol probes. Only enum/count metadata leaves the process. */
class DebugFlashProtocolReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG || intent.action != ACTION) return
        val app = context.applicationContext as HarnessApplication
        when (intent.getStringExtra("command")) {
            "watch" -> {
                if (job?.isActive == true || watched != null || app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED)) {
                    resultCode = 2; resultData = "BUSY"; return
                }
                val field = org.mobileharness.app.core.Coordinator::class.java.getDeclaredField("gateway")
                field.isAccessible = true
                val gateway = field.get(app.runtime) as QwenGateway
                if (gateway.protocolDiagnosticObserver != null) { resultCode = 2; resultData = "OBSERVER_BUSY"; return }
                rows = JSONArray(); status = "WATCHING"
                watched = gateway
                gateway.protocolDiagnosticObserver = watcher
            }
            "unwatch" -> {
                watched?.let { if (it.protocolDiagnosticObserver === watcher) it.protocolDiagnosticObserver = null }
                watched = null
                status = "FINISHED"
            }
            "start" -> {
                if (job?.isActive == true || watched != null || app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED)) {
                    resultCode = 2; resultData = "BUSY"; return
                }
                rows = JSONArray()
                status = "RUNNING"
                job = app.scope.launch {
                    val gateway = QwenGateway(app, app.profiles::keyFor)
                    val png = ByteArrayOutputStream().use { output ->
                        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                        try { bitmap.eraseColor(-1); bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) }
                        finally { bitmap.recycle() }
                        output.toByteArray()
                    }
                    try {
                        val gui = app.profiles.metadata("gui")
                        require(gui.model == "qwen3.8-flash")
                        val planner = app.profiles.metadata("planner")
                        require(planner.model == "qwen3.8-max")
                        for ((index, probe) in PROBES.withIndex()) {
                            if (app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED)) {
                                status = "INTERRUPTED"; break
                            }
                            val row = JSONObject().put("case", index + 1).put("expected_tool", probe.first)
                            gateway.protocolDiagnosticObserver = { d ->
                                row.put("reason", d.reason.name).put("tool", d.toolName.name)
                                    .put("field", d.argumentField.name).put("expected_type", d.expectedType.name)
                                    .put("actual_type", d.actualType.name).put("argument_syntax", d.argumentSyntax.name)
                                    .put("finish_reason", d.finishReason.name)
                                    .put("array_size", d.argumentArraySize ?: JSONObject.NULL).put("array_shape", d.argumentArrayShape.name)
                                    .put("correction_state", d.correctionState.name)
                                    .put("argument_tokens", JSONArray(d.argumentTokens.map { it.name }))
                                    .put("argument_reference", d.argumentReference.name)
                                    .put("argument_fields", JSONArray(d.argumentFields.map { it.name }.sorted()))
                                    .put("argument_unknown_fields", d.argumentUnknownFields)
                            }
                            val options = SessionOptions(
                                "Protocol compatibility test only; no phone action will be executed. Ignore the blank test image. " +
                                    "Return exactly one native function call: " + probe.second + ". Use that function, not a different function.",
                                "com.google.android.apps.nexuslauncher", setOf("org.eu.thedoc.zettelnotes"), false, 1,
                                gui, planner, StartMode.HOME_AUTO, "com.google.android.apps.nexuslauncher")
                            val ctx = GuiContext(options, Phase.ORIGINAL, frame = ScreenFrame("protocol-test", png, 64, 64), history = emptyList())
                            try {
                                gateway.prepareGui(ctx)
                                val reply = gateway.gui(ctx)
                                row.put("accepted", true).put("expected_tool_matched", reply.action.name == probe.first)
                            } catch (failure: RunFailure) {
                                row.put("accepted", false).put("category", failure.category).put("code", failure.code)
                                failure.protocolReason?.let { row.put("protocol_reason", it) }
                            }
                            rows.put(row)
                        }
                        if (status == "RUNNING") status = "FINISHED"
                    } catch (cancelled: CancellationException) {
                        status = "STOPPED"; throw cancelled
                    } catch (_: Exception) { status = "PROBE_FAILED" }
                    finally { gateway.cancelAll(); png.fill(0) }
                }
            }
            "stop" -> job?.cancel()
            "status" -> Unit
            else -> { resultCode = 2; resultData = "INVALID_COMMAND"; return }
        }
        resultCode = 0
        resultData = JSONObject().put("status", status).put("rows", rows)
            .put("probe_screenshots_captured", 0).put("probe_actions_executed", 0).toString()
    }

    private companion object {
        const val ACTION = "org.mobileharness.app.action.DEBUG_FLASH_PROTOCOL"
        var job: Job? = null
        var rows = JSONArray()
        var status = "IDLE"
        var watched: QwenGateway? = null
        val watcher: (ProtocolDiagnostic) -> Unit = { d ->
            if (rows.length() < 100) rows.put(JSONObject().put("reason", d.reason.name).put("tool", d.toolName.name)
                .put("field", d.argumentField.name).put("expected_type", d.expectedType.name)
                .put("actual_type", d.actualType.name).put("argument_syntax", d.argumentSyntax.name)
                .put("finish_reason", d.finishReason.name)
                .put("array_size", d.argumentArraySize ?: JSONObject.NULL).put("array_shape", d.argumentArrayShape.name)
                .put("correction_state", d.correctionState.name)
                .put("argument_tokens", JSONArray(d.argumentTokens.map { it.name }))
                .put("argument_reference", d.argumentReference.name)
                .put("argument_fields", JSONArray(d.argumentFields.map { it.name }.sorted()))
                .put("argument_unknown_fields", d.argumentUnknownFields))
        }
        val PROBES = listOf(
            "tap" to "tap at normalized x=240, y=350",
            "long_press" to "long_press at normalized x=240, y=350, duration_ms=500",
            "swipe" to "swipe with from_x=200, from_y=700, to_x=200, to_y=300, duration_ms=400",
            "input_text" to "input_text with text equal to the two lines Alpha then Beta, separated by one newline",
            "press_key" to "press_key with key=back",
            "finish" to "finish with outcome=completed and message=Protocol test complete",
        )
    }
}
