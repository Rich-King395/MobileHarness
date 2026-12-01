package org.mobileharness.app.measurement

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Debug
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.core.*
import org.mobileharness.app.model.ModelTransport
import org.mobileharness.app.model.PromptBundles
import org.mobileharness.app.model.QwenGateway
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Measurement-only, fixed synthetic inputs. The manifest requires the privileged DUMP permission. */
class EngineeringControlProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val selected = runCatching { EngineeringControlCase.valueOf(intent.getStringExtra("case") ?: "IDLE") }.getOrNull()
        if (selected == null) { resultCode = 2; resultData = failure("INVALID_ARGUMENT"); return }
        if (!busy.compareAndSet(false, true)) { resultCode = 3; resultData = failure("BUSY"); return }
        val pending = goAsync()
        val app = context.applicationContext
        executor.execute {
            try {
                pending.resultData = EngineeringControlProbe(app).run(selected).toString()
                pending.resultCode = 0
            } catch (_: OutOfMemoryError) {
                pending.resultCode = 1; pending.resultData = failure("PROBE_OOM")
            } catch (_: TimeoutCancellationException) {
                pending.resultCode = 1; pending.resultData = failure("TIMEOUT")
            } catch (_: Exception) {
                pending.resultCode = 1; pending.resultData = failure("PROBE_FAILED")
            } finally { busy.set(false); pending.finish() }
        }
    }

    private companion object {
        const val ACTION = "org.mobileharness.app.measurement.RUN_ENGINEERING_CONTROL"
        val executor = Executors.newSingleThreadExecutor()
        val busy = AtomicBoolean()
        fun failure(code: String) = "{\"measurement_version\":\"0.3.0\",\"status\":\"FAILED\",\"reason_code\":\"$code\"}"
    }
}

internal enum class EngineeringControlCase { IDLE, REQUEST_BUSY, PNG_BUSY }

/** One specified library/preflight call, not all jobs, buffers, or physical resources. */
private class EngineeringBusyCall {
    val started = CompletableDeferred<Unit>()
    val returned = CompletableDeferred<Unit>()
    @Volatile var startNs = 0L
    @Volatile var endNs = 0L
    @Volatile var cpuNs: Long? = null
    @Volatile var thread = "NONE"
    private var ownerThread = 0L
    private var cpuStart = 0L

    fun enter() {
        startNs = System.nanoTime()
        ownerThread = Thread.currentThread().id
        cpuStart = Debug.threadCpuTimeNanos()
        thread = if (Looper.myLooper() == Looper.getMainLooper()) "MAIN" else "NON_MAIN"
    }
    fun leave() {
        endNs = System.nanoTime()
        val cpuEnd = Debug.threadCpuTimeNanos()
        cpuNs = (cpuEnd - cpuStart).takeIf { Thread.currentThread().id == ownerThread && cpuStart >= 0 && it >= 0 }
        returned.complete(Unit)
    }
}

/** No screenshot API, accessibility service, real input, credentials, or network are used. */
private class EngineeringControlProbe(private val context: Context) {
    private val bitmap = Bitmap.createBitmap(1080, 2280, Bitmap.Config.ARGB_8888)
    private val fixturePng: ByteArray
    private val returnedPng: ByteArray

    init {
        val pixels = IntArray(1080 * 2280)
        var state = 0x31415926
        for (index in pixels.indices) {
            state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
            pixels[index] = 0xff000000.toInt() or (state and 0x00ffffff)
        }
        bitmap.setPixels(pixels, 0, 1080, 0, 0, 1080, 2280)
        fixturePng = ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
        }
        val small = Bitmap.createBitmap(128, 256, Bitmap.Config.ARGB_8888)
        try {
            small.eraseColor(0xffe8eff7.toInt())
            returnedPng = ByteArrayOutputStream().use { output ->
                check(small.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
            }
        } finally { small.recycle() }
    }

    fun run(selected: EngineeringControlCase): JSONObject = runBlocking {
        val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val load = EngineeringBusyCall()
        val firstGuiWaiting = CompletableDeferred<Unit>()
        val firstPreparationReturned = CompletableDeferred<Unit>()
        val pngResult = CompletableDeferred<Unit>()
        val requestArmed = AtomicBoolean()
        val firstPrepare = AtomicBoolean(true)
        val returnedControl = AtomicBoolean()
        val observationWaitCancelled = AtomicBoolean()
        val manual = AtomicBoolean()
        val submitted = AtomicLong()
        val handlerSeen = AtomicBoolean()
        val cancelCount = AtomicInteger()
        val cancelWall = AtomicLong()
        val cancelOnMain = AtomicBoolean()
        val exchangesWhileManual = AtomicInteger()
        val guiCalls = AtomicInteger()
        val plannerCalls = AtomicInteger()
        val transportRole = AtomicBoolean(false) // true only for the fixed Planner response.
        var activeRequestCookie = 0
        var origin = 0L
        val trace = object : MeasureTrace {
            override fun begin(stage: MeasureStage, cookie: Int) {
                if (stage == MeasureStage.CONTROL_HANDLER) handlerSeen.set(true)
                if (requestArmed.get() && stage == MeasureStage.REQUEST_PREFLIGHT && activeRequestCookie == 0) {
                    activeRequestCookie = cookie
                    load.enter()
                }
                // This callback runs under the recorder lock: signal only, never wait or sleep.
                if (activeRequestCookie != 0 && stage == MeasureStage.BASE64_ENCODE) load.started.complete(Unit)
            }
            override fun end(stage: MeasureStage, cookie: Int) {
                if (stage == MeasureStage.REQUEST_PREFLIGHT && cookie == activeRequestCookie) {
                    load.leave()
                    requestArmed.set(false)
                    activeRequestCookie = 0
                }
            }
        }
        val recorder = MeasurementRecorder(clock = {
            System.nanoTime().also { if (origin == 0L) origin = it }
        }, capacity = 512, trace = trace)
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                if (manual.get()) exchangesWhileManual.incrementAndGet()
                if (transportRole.get()) return PLANNER_RESPONSE.toByteArray(Charsets.UTF_8)
                if (!returnedControl.get()) {
                    firstGuiWaiting.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
                return GUI_RESPONSE.toByteArray(Charsets.UTF_8)
            }
            override fun cancelAll() = Unit
        }
        val delegate = QwenGateway({ name -> context.assets.open(PromptBundles.assetPath("1.1.0", name))
            .bufferedReader(Charsets.UTF_8).use { it.readText() } }, transport)
        val gateway = object : ModelGateway {
            override suspend fun prepareGui(context: GuiContext) {
                val initial = firstPrepare.compareAndSet(true, false)
                if (initial && selected == EngineeringControlCase.REQUEST_BUSY) requestArmed.set(true)
                try { delegate.prepareGui(context) }
                finally { if (initial) firstPreparationReturned.complete(Unit) }
            }
            override suspend fun preparePlanner(context: PlannerContext) = delegate.preparePlanner(context)
            override suspend fun gui(context: GuiContext): GuiReply {
                guiCalls.incrementAndGet(); transportRole.set(false)
                return delegate.gui(context)
            }
            override suspend fun planner(context: PlannerContext): PlannerDecision {
                plannerCalls.incrementAndGet(); transportRole.set(true)
                return delegate.planner(context)
            }
            override fun cancelAll() {
                val targeted = handlerSeen.get() && !manual.get() && !returnedControl.get()
                val start = if (targeted) System.nanoTime() else 0L
                try { delegate.cancelAll() }
                finally {
                    if (targeted) {
                        cancelCount.incrementAndGet(); cancelWall.addAndGet(System.nanoTime() - start)
                        cancelOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                    }
                }
            }
        }
        var captureEnabled = false
        var observations = 0
        var manualObservations = 0
        var nativeDispatches = 0
        val phone = object : PhonePort {
            override val connected = true
            override val inputInFlight = false
            override suspend fun observe(): ScreenFrame {
                check(captureEnabled)
                observations++
                if (manual.get()) manualObservations++
                if (observations == 1 && selected == EngineeringControlCase.PNG_BUSY) {
                    workers.launch {
                        try {
                            load.enter(); load.started.complete(Unit)
                            try {
                                ByteArrayOutputStream().use { output ->
                                    PerformanceMarkers.measure(MeasureStage.PNG_ENCODE) {
                                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                                    }
                                    PerformanceMarkers.measure(MeasureStage.PNG_OUTPUT_COPY) { output.toByteArray() }.fill(0)
                                }
                            } finally { load.leave() }
                            pngResult.complete(Unit)
                        } catch (failure: Exception) { pngResult.completeExceptionally(failure) }
                    }
                    try { pngResult.await() } catch (cancelled: CancellationException) {
                        observationWaitCancelled.set(true); throw cancelled
                    }
                }
                // The small fresh return frame keeps recovery work bounded. Both builds
                // receive the same two fixed frames, with no native input or real content.
                return if (observations == 1) ScreenFrame("synthetic-before", fixturePng, 1080, 2280)
                    else ScreenFrame("synthetic-after", returnedPng, 128, 256)
            }
            override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>,
                canDispatch: () -> Boolean): ActionResult {
                nativeDispatches++; error("Fixed control probe forbids native input")
            }
            override fun setCaptureEnabled(enabled: Boolean) { captureEnabled = enabled }
            override fun showState(snapshot: RunSnapshot) { manual.set(snapshot.state == RunState.MANUAL) }
        }
        val audit = object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) = Unit
            override fun event(event: String, data: Map<String, Any?>) = Unit
        }
        val options = SessionOptions("Synthetic original objective", "synthetic.fixture", setOf("synthetic.fixture"), true, 4,
            ModelProfile("https://example.invalid/v1", "synthetic", "synthetic-not-a-secret"),
            ModelProfile("https://example.invalid/v1", "synthetic", "synthetic-not-a-secret"))
        val coordinator = Coordinator(mainScope, gateway, phone, audit)
        var finalSnapshot: RunSnapshot? = null
        try {
            check(PerformanceMarkers.install(recorder))
            withTimeout(10_000) {
                coordinator.start(options)
                if (selected == EngineeringControlCase.IDLE) firstGuiWaiting.await() else load.started.await()
                submitted.set(System.nanoTime())
                coordinator.takeover()
                coordinator.snapshot.first { it.state == RunState.MANUAL }
                check(!captureEnabled)
                if (selected != EngineeringControlCase.IDLE) load.returned.await()
                if (selected == EngineeringControlCase.REQUEST_BUSY) firstPreparationReturned.await()
                returnedControl.set(true)
                coordinator.giveBack()
                finalSnapshot = coordinator.snapshot.first { it.state == RunState.ENDED }
            }
        } finally {
            withContext(NonCancellable) {
                mainScope.cancel(); workers.cancel()
                // Structured completion precedes all fixture wiping, including cancelled prepare.
                mainScope.coroutineContext.job.join(); workers.coroutineContext.job.join()
                delegate.cancelAll()
                PerformanceMarkers.remove(recorder)
                fixturePng.fill(0); returnedPng.fill(0); bitmap.recycle()
            }
        }
        val snapshot = recorder.snapshot()
        fun after(stage: MeasureStage, minimum: Long): Long? = snapshot.records.firstOrNull {
            it.stage == stage && origin + it.startOffsetNs >= minimum
        }?.let { origin + it.startOffsetNs }
        val start = submitted.get()
        val handler = after(MeasureStage.CONTROL_HANDLER, start)
        val gate = handler?.let { after(MeasureStage.DISPATCH_GATE, it) }
        val granted = gate?.let { after(MeasureStage.MANUAL_GRANTED, it) }
        val returned = granted?.let { after(MeasureStage.RETURN_ACCEPTED, it) }
        val frame = returned?.let { after(MeasureStage.RETURN_FRAME_READY, it) }
        val markersComplete = listOf(handler, gate, granted, returned, frame).all { it != null }
        val busyHit = selected == EngineeringControlCase.IDLE || start in load.startNs until load.endNs
        val reason = if (!markersComplete) "CONTROL_MARKER_MISSING" else if (!busyHit) "MISSED_BUSY_WINDOW" else "NONE"
        fun difference(end: Long?, begin: Long?): Any =
            if (end != null && begin != null && end >= begin) end - begin else JSONObject.NULL
        return@runBlocking JSONObject().apply {
            put("measurement_version", "0.3.0"); put("case_id", selected.name)
            put("status", if (reason == "NONE") "OK" else "INCONCLUSIVE"); put("reason_code", reason)
            put("scope", "ISOLATED_SYNTHETIC"); put("gateway_path", "REAL_QWEN_FAKE_TRANSPORT")
            put("control_source", "WORKER_COMMAND"); put("clock_domain", "MONOTONIC_RELATIVE")
            put("load_profile", "FULL_NOISE_1080_2280"); put("return_profile", "SMALL_FLAT_128_256")
            put("load_kind", when (selected) { EngineeringControlCase.IDLE -> "NONE"
                EngineeringControlCase.REQUEST_BUSY -> "GATEWAY_PREPARATION"; else -> "BACKGROUND_PNG" })
            put("load_execution_thread", load.thread); put("command_during_load", selected != EngineeringControlCase.IDLE && busyHit)
            put("submitted_to_handler_ns", difference(handler, start)); put("handler_to_gate_ns", difference(gate, handler))
            put("handler_to_manual_ns", difference(granted, handler)); put("submitted_to_manual_ns", difference(granted, start))
            put("return_to_frame_ns", difference(frame, returned))
            put("load_wall_ns", if (load.endNs >= load.startNs) load.endNs - load.startNs else 0)
            put("load_cpu_ns", load.cpuNs ?: JSONObject.NULL)
            put("gate_to_busy_call_return_ns", if (selected == EngineeringControlCase.IDLE || gate == null) JSONObject.NULL
                else (load.endNs - gate).coerceAtLeast(0))
            put("busy_call_returned", selected == EngineeringControlCase.IDLE || load.returned.isCompleted)
            put("preparation_returned_before_cleanup", selected != EngineeringControlCase.REQUEST_BUSY || firstPreparationReturned.isCompleted)
            put("takeover_cancel_all_ns", if (cancelCount.get() > 0) cancelWall.get() else JSONObject.NULL)
            put("takeover_cancel_all_count", cancelCount.get()); put("takeover_cancel_on_main", cancelOnMain.get())
            put("post_gate_cpu_availability", "NOT_INSTRUMENTED"); put("full_retirement_availability", "NOT_INSTRUMENTED")
            put("native_wait_availability", "NOT_APPLICABLE")
            put("gui_steps_used", finalSnapshot?.guiUsed ?: 0); put("planner_calls_used", finalSnapshot?.plannerUsed ?: 0)
            put("gui_gateway_calls", guiCalls.get()); put("planner_gateway_calls", plannerCalls.get())
            put("observations", observations); put("manual_observations", manualObservations)
            put("native_dispatch_count", nativeDispatches); put("transport_exchanges_while_manual", exchangesWhileManual.get())
            put("observation_wait_cancelled", observationWaitCancelled.get())
            put("complete_spans", snapshot.records.count { it.status == MeasureStatus.COMPLETE })
            put("cancelled_spans", snapshot.records.count { it.status == MeasureStatus.CANCELLED })
            put("failed_spans", snapshot.records.count { it.status == MeasureStatus.FAILED })
            put("dropped", snapshot.dropped); put("incomplete", snapshot.incomplete); put("errors", snapshot.errors)
        }
    }

    private companion object {
        const val GUI_RESPONSE = "{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"synthetic-finish\",\"type\":\"function\",\"function\":{\"name\":\"finish\",\"arguments\":\"{\\\"outcome\\\":\\\"completed\\\",\\\"message\\\":\\\"Synthetic fixture complete\\\"}\"}}]}}]}"
        const val PLANNER_RESPONSE = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"completion_status\\\":\\\"INCOMPLETE\\\",\\\"decision\\\":\\\"FALLBACK\\\",\\\"objective\\\":\\\"Synthetic original objective\\\",\\\"completion_conditions\\\":[]}\"}}]}"
    }
}
