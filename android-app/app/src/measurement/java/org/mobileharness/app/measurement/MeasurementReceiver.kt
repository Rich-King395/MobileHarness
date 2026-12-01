package org.mobileharness.app.measurement

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Trace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.core.*
import org.mobileharness.app.model.ModelTransport
import org.mobileharness.app.model.PromptBundles
import org.mobileharness.app.model.QwenGateway
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Present only in the isolated measurement APK. DUMP permission is enforced by Android. */
class MeasurementReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val mode = runCatching { Mode.valueOf(intent.getStringExtra("mode") ?: "OFF") }.getOrNull()
        val case = runCatching { Case.valueOf(intent.getStringExtra("case") ?: "MARKER_PAIR") }.getOrNull()
        if (mode == null || case == null || (mode == Mode.BARE && case != Case.MARKER_PAIR)) {
            resultCode = 2; resultData = "{\"status\":\"INVALID_ARGUMENT\"}"; return
        }
        if (!busy.compareAndSet(false, true)) {
            resultCode = 3; resultData = "{\"status\":\"BUSY\"}"; return
        }
        val pending = goAsync()
        val app = context.applicationContext
        executor.execute {
            try {
                pending.resultData = SyntheticMeasurement(app).run(case, mode).toString()
                pending.resultCode = 0
            } catch (_: Exception) {
                // No exception text, stack, URL, task or provider payload is exported.
                pending.resultCode = 1
                pending.resultData = "{\"status\":\"SYNTHETIC_FAILED\"}"
            } finally {
                busy.set(false)
                pending.finish()
            }
        }
    }

    internal enum class Mode { BARE, OFF, RECORD, TRACE }
    internal enum class Case { MARKER_PAIR, REQUEST_ASSEMBLY, CONTROL_HANDOFF }
    private companion object {
        const val ACTION = "org.mobileharness.app.measurement.RUN_SYNTHETIC"
        val busy = AtomicBoolean()
        val executor = Executors.newSingleThreadExecutor()
    }
}

/** No real screen, accessibility service, stored profile, Key resolver or network transport. */
private class SyntheticMeasurement(private val context: Context) {
    private val bitmap = Bitmap.createBitmap(128, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff4c92cf.toInt()) }
    private val png = ByteArrayOutputStream().use { output ->
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
    }.also { bitmap.recycle() }
    private val options = SessionOptions(
        task = "Synthetic preparation fixture", initialPackage = "synthetic.fixture",
        authorizedPackages = setOf("synthetic.fixture"), harness = true, budget = 4,
        gui = ModelProfile("https://example.invalid/v1", "synthetic", "synthetic-not-a-secret"),
        planner = ModelProfile("https://example.invalid/v1", "synthetic", "synthetic-not-a-secret"),
    )

    fun run(case: MeasurementReceiver.Case, mode: MeasurementReceiver.Mode): JSONObject {
        val iterations = when (case) {
            MeasurementReceiver.Case.MARKER_PAIR -> 256
            MeasurementReceiver.Case.REQUEST_ASSEMBLY -> 4
            MeasurementReceiver.Case.CONTROL_HANDOFF -> 1
        }
        val recorder = if (mode in setOf(MeasurementReceiver.Mode.RECORD, MeasurementReceiver.Mode.TRACE))
            MeasurementRecorder(capacity = 512, trace = if (mode == MeasurementReceiver.Mode.TRACE) AndroidTrace() else null)
        else null
        if (recorder != null) check(PerformanceMarkers.install(recorder))
        val started = System.nanoTime()
        val checksum: Long
        val wallNs: Long
        try {
            checksum = when (case) {
                MeasurementReceiver.Case.MARKER_PAIR -> markerWork(mode, iterations)
                MeasurementReceiver.Case.REQUEST_ASSEMBLY -> requestWork(iterations)
                MeasurementReceiver.Case.CONTROL_HANDOFF -> controlWork()
            }
            wallNs = System.nanoTime() - started
        } finally {
            if (recorder != null) PerformanceMarkers.remove(recorder)
            png.fill(0)
        }
        val snapshot = recorder?.snapshot() ?: MeasurementSnapshot(emptyList(), 0, 0, 0)
        val records = JSONArray()
        snapshot.records.forEach { value -> records.put(JSONObject().apply {
            put("seq", value.seq); put("stage", value.stage.name)
            put("start_offset_ns", value.startOffsetNs); put("end_offset_ns", value.endOffsetNs)
            put("duration_ns", value.durationNs); put("status", value.status.name)
        }) }
        return JSONObject().apply {
            put("measurement_version", "0.1.0"); put("status", "OK")
            put("case_id", case.name); put("mode", mode.name); put("build_type", BuildConfig.BUILD_TYPE)
            put("debuggable", BuildConfig.DEBUG); put("clock_domain", "MONOTONIC_RELATIVE")
            // Nanosecond units do not establish the hardware clock's resolution.
            put("timestamp_resolution_ns", JSONObject.NULL); put("iterations", iterations)
            put("wall_duration_ns", wallNs); put("checksum", checksum)
            put("trace_enabled", Trace.isEnabled()); put("records", records)
            put("dropped", snapshot.dropped); put("incomplete", snapshot.incomplete); put("errors", snapshot.errors)
            put("control_source", "HANDLER"); put("input_queue_availability", "NOT_INSTRUMENTED")
        }
    }

    private fun markerWork(mode: MeasurementReceiver.Mode, iterations: Int): Long {
        var checksum = 17L
        repeat(iterations) { index ->
            val span = if (mode == MeasurementReceiver.Mode.BARE) null else PerformanceMarkers.begin(MeasureStage.SYNTHETIC_WORK)
            checksum = (checksum * 31 + index) xor (checksum ushr 7)
            if (mode != MeasurementReceiver.Mode.BARE) PerformanceMarkers.end(span)
        }
        return checksum
    }

    private fun requestWork(iterations: Int): Long = runBlocking {
        var planner = false
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray =
                (if (planner) PLANNER_RESPONSE else GUI_RESPONSE).toByteArray(Charsets.UTF_8)
            override fun cancelAll() = Unit
        }
        val reader: (String) -> String = { name -> context.assets.open(PromptBundles.assetPath("1.1.0", name))
            .bufferedReader(Charsets.UTF_8).use { it.readText() } }
        val gateway = QwenGateway(reader, transport)
        var checksum = 0L
        repeat(iterations) { index ->
            val frame = ScreenFrame("synthetic-$index", png, 128, 256)
            planner = false
            val gui = GuiContext(options, Phase.ORIGINAL, frame = frame)
            gateway.prepareGui(gui)
            checksum += gateway.gui(gui).action.name.length
            planner = true
            val plan = PlannerContext(options, 1, emptyList(), listOf(frame), frame.id, null)
            gateway.preparePlanner(plan)
            checksum += gateway.planner(plan).decision.length
        }
        gateway.cancelAll()
        checksum
    }

    /** A new, memory-only Coordinator with fake phone/model/audit; no Android input is emitted. */
    private fun controlWork(): Long = runBlocking {
        withTimeout(3_000) {
            withContext(Dispatchers.Main.immediate) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                var capture = false
                var observations = 0
                var guiCalls = 0
                var plannerCalls = 0
                var manualObservations = 0
                val phone = object : PhonePort {
                    override val connected = true
                    override val inputInFlight = false
                    override suspend fun observe(): ScreenFrame {
                        check(capture); observations++
                        return ScreenFrame("synthetic-$observations", png, 128, 256)
                    }
                    override suspend fun perform(action: PhoneAction, frame: ScreenFrame,
                        allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult =
                        error("Synthetic control case must not dispatch native input")
                    override fun setCaptureEnabled(enabled: Boolean) { capture = enabled }
                    override fun showState(snapshot: RunSnapshot) = Unit
                }
                val gateway = object : ModelGateway {
                    override suspend fun gui(context: GuiContext): GuiReply {
                        if (++guiCalls == 1) CompletableDeferred<Unit>().await()
                        return GuiReply("synthetic-finish", PhoneAction("finish", mapOf("outcome" to "completed",
                            "message" to "Synthetic fixture complete")),
                            "{\"outcome\":\"completed\",\"message\":\"Synthetic fixture complete\"}")
                    }
                    override suspend fun planner(context: PlannerContext): PlannerDecision {
                        plannerCalls++
                        return PlannerDecision("INCOMPLETE", "FALLBACK", "Synthetic original objective", emptyList())
                    }
                    override fun cancelAll() = Unit
                }
                val audit = object : AuditSink {
                    override fun begin(sessionId: String, options: SessionOptions) = Unit
                    override fun event(event: String, data: Map<String, Any?>) = Unit
                }
                val coordinator = Coordinator(scope, gateway, phone, audit)
                try {
                    coordinator.start(options)
                    coordinator.snapshot.first { it.guiUsed == 1 }
                    coordinator.takeover()
                    coordinator.snapshot.first { it.state == RunState.MANUAL }
                    val before = observations
                    check(!capture)
                    manualObservations += observations - before
                    coordinator.giveBack()
                    coordinator.snapshot.first { it.state == RunState.ENDED }
                    check(manualObservations == 0 && observations == 2 && plannerCalls == 1 && guiCalls == 2)
                    observations.toLong() * 100 + plannerCalls * 10 + guiCalls
                } finally { scope.cancel() }
            }
        }
    }

    private class AndroidTrace : MeasureTrace {
        override fun begin(stage: MeasureStage, cookie: Int) = Trace.beginAsyncSection("MH1_${stage.name}", cookie)
        override fun end(stage: MeasureStage, cookie: Int) = Trace.endAsyncSection("MH1_${stage.name}", cookie)
    }

    private companion object {
        const val GUI_RESPONSE = "{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"synthetic\",\"type\":\"function\",\"function\":{\"name\":\"wait\",\"arguments\":\"{\\\"duration_ms\\\":100}\"}}]}}]}"
        const val PLANNER_RESPONSE = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"completion_status\\\":\\\"INCOMPLETE\\\",\\\"decision\\\":\\\"FALLBACK\\\",\\\"objective\\\":\\\"Synthetic objective\\\",\\\"completion_conditions\\\":[]}\"}}]}"
    }
}
