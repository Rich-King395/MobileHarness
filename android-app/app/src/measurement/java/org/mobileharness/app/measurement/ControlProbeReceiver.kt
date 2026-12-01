package org.mobileharness.app.measurement

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Debug
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.core.*
import org.mobileharness.app.model.ModelRequestAssembler
import org.mobileharness.app.model.PromptBundles
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Fixed synthetic cases only. Android enforces the manifest DUMP caller permission. */
class ControlProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val case = runCatching { ControlCase.valueOf(intent.getStringExtra("case") ?: "CONTROL_IDLE") }.getOrNull()
        if (case == null) {
            resultCode = 2; resultData = failure("INVALID_ARGUMENT"); return
        }
        if (!busy.compareAndSet(false, true)) {
            resultCode = 3; resultData = failure("BUSY"); return
        }
        val pending = goAsync()
        val app = context.applicationContext
        executor.execute {
            try {
                pending.resultData = ControlProbe(app).run(case).toString()
                pending.resultCode = 0
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                pending.resultCode = 1; pending.resultData = failure("TIMEOUT")
            } catch (_: Exception) {
                pending.resultCode = 1; pending.resultData = failure("SYNTHETIC_FAILED")
            } finally {
                busy.set(false)
                pending.finish()
            }
        }
    }

    private companion object {
        const val ACTION = "org.mobileharness.app.measurement.RUN_CONTROL_PROBE"
        val busy = AtomicBoolean()
        val executor = Executors.newSingleThreadExecutor()
        fun failure(code: String) = "{\"status\":\"FAILED\",\"reason_code\":\"$code\"}"
    }
}

internal enum class ControlCase {
    CONTROL_IDLE, CONTROL_REQUEST_BUSY, CONTROL_PNG_BUSY, CANCEL_PNG, CANCEL_REQUEST;
    val requestLoad: Boolean get() = this == CONTROL_REQUEST_BUSY || this == CANCEL_REQUEST
    val pngLoad: Boolean get() = this == CONTROL_PNG_BUSY || this == CANCEL_PNG
}

/** The busy worker owns all timing fields; volatile times establish cross-thread visibility. */
private class BusyLoad {
    val started = CompletableDeferred<Unit>()
    @Volatile var startNs = 0L
    @Volatile var endNs = 0L
    @Volatile var cpuNs = 0L
    @Volatile var requestBytes = 0L
    @Volatile var pngBytes = 0L

    fun <T> execute(block: () -> T): T {
        val cpuStart = Debug.threadCpuTimeNanos()
        check(cpuStart >= 0)
        startNs = System.nanoTime()
        started.complete(Unit)
        try {
            return block()
        } finally {
            val cpuEnd = Debug.threadCpuTimeNanos()
            endNs = System.nanoTime()
            check(cpuEnd >= cpuStart)
            cpuNs = cpuEnd - cpuStart
        }
    }
}

/** No real screenshot, accessibility API, stored credential, transport or task record is accessed. */
private class ControlProbe(private val context: Context) {
    private val bitmap = Bitmap.createBitmap(1080, 2280, Bitmap.Config.ARGB_8888)
    private val fixturePng: ByteArray

    init {
        val pixels = IntArray(1080 * 2280)
        var state = 0x31415926
        for (i in pixels.indices) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            pixels[i] = 0xff000000.toInt() or (state and 0x00ffffff)
        }
        bitmap.setPixels(pixels, 0, 1080, 0, 0, 1080, 2280)
        fixturePng = ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        }
    }

    fun run(case: ControlCase): JSONObject = runBlocking {
        var origin = 0L
        val recorder = MeasurementRecorder(clock = {
            val now = System.nanoTime()
            if (origin == 0L) origin = now
            now
        }, capacity = 512)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val load = BusyLoad()
        var loadJob: Job? = null
        val firstGuiWaiting = CompletableDeferred<Unit>()
        val pngResult = CompletableDeferred<Unit>()
        val commandSubmitted = AtomicLong()
        val observationWaitCancelled = AtomicBoolean()
        var captureEnabled = false
        var observations = 0
        var manualObservations = 0
        var nativeDispatchCount = 0
        var guiCalls = 0
        var plannerCalls = 0
        var isManual = false
        val returnedControl = AtomicBoolean()
        val options = SessionOptions(
            task = "Synthetic original objective", initialPackage = "synthetic.fixture",
            authorizedPackages = setOf("synthetic.fixture"), harness = true, budget = 4,
            gui = ModelProfile("https://example.invalid/v1", "synthetic", "synthetic"),
            planner = ModelProfile("https://example.invalid/v1", "synthetic", "synthetic"),
        )
        val assembler = ModelRequestAssembler { name ->
            context.assets.open(PromptBundles.assetPath("1.1.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val phone = object : PhonePort {
            override val connected = true
            override val inputInFlight = false
            override suspend fun observe(): ScreenFrame {
                check(captureEnabled)
                observations++
                if (isManual) manualObservations++
                if (observations == 1 && case.pngLoad) {
                    // Like the production screenshot callback, PNG conversion lives on
                    // Default and is not a child of the coordinator's cancelled await.
                    loadJob = workers.launch {
                        try {
                            load.execute {
                                ByteArrayOutputStream().use { output ->
                                    PerformanceMarkers.measure(MeasureStage.PNG_ENCODE) {
                                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                                    }
                                    val bytes = PerformanceMarkers.measure(MeasureStage.PNG_OUTPUT_COPY) { output.toByteArray() }
                                    load.pngBytes = bytes.size.toLong()
                                    bytes.fill(0)
                                }
                            }
                            pngResult.complete(Unit)
                        } catch (failure: Exception) { pngResult.completeExceptionally(failure) }
                    }
                    try { pngResult.await() } catch (cancelled: CancellationException) {
                        observationWaitCancelled.set(true)
                        throw cancelled
                    }
                }
                return ScreenFrame("synthetic-$observations", fixturePng, 1080, 2280)
            }
            override suspend fun perform(action: PhoneAction, frame: ScreenFrame,
                allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
                nativeDispatchCount++
                error("Synthetic control probe forbids native input")
            }
            override fun setCaptureEnabled(enabled: Boolean) { captureEnabled = enabled }
            override fun showState(snapshot: RunSnapshot) { isManual = snapshot.state == RunState.MANUAL }
        }
        val gateway = object : ModelGateway {
            override suspend fun prepareGui(context: GuiContext) {
                if (guiCalls == 0 && case.requestLoad) {
                    load.execute {
                        val bytes = PerformanceMarkers.measure(MeasureStage.REQUEST_PREFLIGHT) { assembler.gui(context) }
                        load.requestBytes = bytes.size.toLong()
                        bytes.fill(0)
                    }
                }
            }
            override suspend fun gui(context: GuiContext): GuiReply {
                guiCalls++
                if (!returnedControl.get()) {
                    firstGuiWaiting.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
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
        var finalSnapshot: RunSnapshot? = null
        try {
            check(PerformanceMarkers.install(recorder))
            withTimeout(6_000) {
                coordinator.start(options)
                if (case == ControlCase.CONTROL_IDLE) firstGuiWaiting.await() else load.started.await()
                commandSubmitted.set(System.nanoTime())
                coordinator.takeover()
                coordinator.snapshot.first { it.state == RunState.MANUAL }
                // Synthetic-only observation of pre-existing work; no content capture
                // or input occurs while the fake controller reports MANUAL.
                loadJob?.join()
                check(!captureEnabled)
                returnedControl.set(true)
                coordinator.giveBack()
                finalSnapshot = coordinator.snapshot.first { it.state == RunState.ENDED }
            }
        } finally {
            withContext(NonCancellable) {
                scope.cancel()
                workers.cancel()
                withTimeoutOrNull(1_000) { loadJob?.join() }
                PerformanceMarkers.remove(recorder)
                fixturePng.fill(0)
                val pending = loadJob
                if (pending == null || pending.isCompleted) bitmap.recycle()
                else pending.invokeOnCompletion { bitmap.recycle() }
            }
        }
        val snapshot = recorder.snapshot()
        // A swallowed callback failure must never look like a successful busy call.
        check(snapshot.records.all { it.status == MeasureStatus.COMPLETE })
        fun after(stage: MeasureStage, minimum: Long): Long? = snapshot.records.firstOrNull {
            it.stage == stage && origin + it.startOffsetNs >= minimum
        }?.let { origin + it.startOffsetNs }
        val submitted = commandSubmitted.get()
        val handler = after(MeasureStage.CONTROL_HANDLER, submitted)
        val gate = handler?.let { after(MeasureStage.DISPATCH_GATE, it) }
        val manual = gate?.let { after(MeasureStage.MANUAL_GRANTED, it) }
        val returned = manual?.let { after(MeasureStage.RETURN_ACCEPTED, it) }
        val frame = returned?.let { after(MeasureStage.RETURN_FRAME_READY, it) }
        val complete = handler != null && gate != null && manual != null && returned != null && frame != null
        val hitBusy = case == ControlCase.CONTROL_IDLE || (submitted >= load.startNs && submitted < load.endNs)
        val outcome = if (!complete) "CONTROL_MARKER_MISSING" else if (!hitBusy) "MISSED_BUSY_WINDOW" else "NONE"
        fun difference(end: Long?, start: Long?): Any = if (end != null && start != null && end >= start) end - start else JSONObject.NULL
        JSONObject().apply {
            put("measurement_version", "0.2.0"); put("status", if (outcome == "NONE") "OK" else "INCONCLUSIVE")
            put("reason_code", outcome); put("case_id", case.name); put("scope", "ISOLATED_SYNTHETIC")
            put("control_source", "WORKER_COMMAND"); put("clock_domain", "MONOTONIC_RELATIVE")
            put("timestamp_resolution_ns", JSONObject.NULL)
            put("load_kind", if (case.requestLoad) "MAIN_GUI_ASSEMBLY" else if (case.pngLoad) "BACKGROUND_PNG" else "NONE")
            put("load_profile", "FULL_NOISE_1080_2280")
            put("load_execution_thread", if (case.requestLoad) "MAIN" else if (case.pngLoad) "DEFAULT" else "NONE")
            put("command_during_load", case != ControlCase.CONTROL_IDLE && hitBusy)
            put("submitted_to_handler_ns", difference(handler, submitted))
            put("handler_to_gate_ns", difference(gate, handler))
            put("handler_to_manual_ns", difference(manual, handler))
            put("submitted_to_manual_ns", difference(manual, submitted))
            put("return_to_frame_ns", difference(frame, returned))
            put("load_wall_ns", if (load.endNs >= load.startNs) load.endNs - load.startNs else 0)
            put("load_cpu_ns", load.cpuNs); put("png_bytes", if (case.pngLoad) load.pngBytes else fixturePng.size.toLong())
            put("request_bytes", load.requestBytes)
            put("gate_to_load_retired_ns", if (case == ControlCase.CONTROL_IDLE || gate == null) JSONObject.NULL
                else (load.endNs - gate).coerceAtLeast(0))
            put("post_gate_cpu_ns", JSONObject.NULL); put("post_gate_cpu_availability", "NOT_INSTRUMENTED")
            put("native_wait_availability", "NOT_APPLICABLE")
            put("gui_steps_used", finalSnapshot?.guiUsed ?: 0); put("planner_calls_used", finalSnapshot?.plannerUsed ?: 0)
            put("observations", observations); put("manual_observations", manualObservations)
            put("native_dispatch_count", nativeDispatchCount)
            put("dropped", snapshot.dropped); put("incomplete", snapshot.incomplete); put("errors", snapshot.errors)
            put("observation_wait_cancelled", observationWaitCancelled.get())
        }
    }
}
