package org.mobileharness.app

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.core.*
import org.mobileharness.app.measurement.*
import org.mobileharness.app.model.*
import org.mobileharness.app.platform.ForegroundStabilityGate
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PlatformDiagnosticObserver
import org.mobileharness.app.platform.PngEncodingDefaults
import org.mobileharness.app.platform.PngEncodingMode
import org.mobileharness.app.platform.PngEncodingRoute
import org.mobileharness.app.verification.DeviceVerification
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

/**
 * DUMP-only, real screenshot / real TLS / fixed synthetic finish comparison.
 * Only the public fixture scene is observable. No user profile, history, content or Key is read.
 * Diagnostics are published before the batch and after retirement, never in a measured window.
 */
class DebugVisualRoundAbActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private lateinit var label: TextView
    private var scene = "UI"
    private var rate = 1
    private var controls: BatchControls? = null
    private var currentRuntime: Coordinator? = null
    private var currentTransport: DebugVisualLoopbackTransport? = null
    private var retiringLifetime: Job? = null
    @Volatile private var current: Row? = null
    private val stopped = AtomicBoolean()
    private var recorder: MeasurementRecorder? = null
    private var trace: RoundStageTrace? = null
    private var currentOrigin = 0L
    private val rows = ArrayList<Row>(30)
    private var controlsRestored = false
    private var observerRestored = false
    private var modeRestored = false
    private var ownersRetired = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32)
            label = TextView(this@DebugVisualRoundAbActivity).apply { textSize = 18f; text = "Controlled visual round A/B" }
            addView(label)
            addView(Button(this@DebugVisualRoundAbActivity).apply { text = "Stop measurement"; setOnClickListener { stop() } })
        })
        if (intent.getStringExtra("command") == "run") start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        when (intent.getStringExtra("command")) {
            "stop" -> stop()
            "run" -> if (job?.isCompleted != false) start()
        }
    }

    private fun start() {
        if (job?.isCompleted == false) return
        scene = intent.getStringExtra("scene")?.takeIf { it in setOf("UI", "PHOTO") } ?: return
        rate = intent.getIntExtra("rate", 0).takeIf { it in setOf(1, 5, 20) } ?: return
        rows.clear(); current = null; stopped.set(false)
        controlsRestored = false; observerRestored = false; modeRestored = false; ownersRetired = false
        write("RUNNING", "PENDING")
        job = scope.launch { execute() }
    }

    private fun stop() {
        if (job?.isCompleted != false) return
        stopped.set(true)
        closeMarkers()
        controls?.captureOff()
        currentRuntime?.stop()
        currentTransport?.cancelAll()
        job?.cancel()
    }

    private suspend fun execute() {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            write("BLOCKED", "VERIFICATION_ALREADY_RUNNING"); return
        }
        var real: HarnessAccessibilityService? = null
        var oldControls: RuntimeControls? = null
        var oldObserver: PlatformDiagnosticObserver? = null
        var oldMode: PngEncodingMode? = null
        var acquired = false
        var serverLease: Closeable? = null
        var status = "FAIL"
        var code = "ROUND_FAILURE"
        var pairFirst: Row? = null
        try {
            if (PreparationDefaults.productionMode != PreparationMode.PIPELINED ||
                PngEncodingDefaults.productionMode != PngEncodingMode.SYSTEM_BASELINE) fail("DEFAULT_POLICY_CHANGED")
            val application = application as HarnessApplication
            val service = HarnessAccessibilityService.instance?.takeIf { it.connected } ?: fail("SERVICE_UNAVAILABLE")
            real = service
            if (service.controls !== application.runtime ||
                application.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || service.inputInFlight)
                fail("SERVICE_NOT_IDLE")
            if (!service.readiness.value.unlocked) fail("DEVICE_LOCKED")
            if (service.competingServiceEnabled) fail("COMPETING_SERVICE")
            if (service.readiness.value.sensitivePageVisible) fail("SENSITIVE_PAGE_VISIBLE")
            if (service.diagnosticObserver != null || service.diagnosticPngMode != null) fail("DIAGNOSTIC_BUSY")
            if (!service.overlayStopAvailable && !service.notificationControlAvailable) fail("STOP_ENTRY_UNAVAILABLE")
            val launch = Intent().setComponent(ComponentName(FIXTURE, SCENE_ACTIVITY)).putExtra("scene", scene)
            if (packageManager.resolveActivity(launch, 0) == null) fail("FIXTURE_UNAVAILABLE")
            serverLease = DebugVisualLoopbackTransport.holdServer(applicationContext)
            oldControls = service.controls; oldObserver = service.diagnosticObserver; oldMode = service.diagnosticPngMode
            val owned = BatchControls(service)
            controls = owned
            service.controls = owned
            service.diagnosticObserver = observer
            acquired = true
            service.setCaptureEnabled(false)
            service.showState(owned.snapshot.value)
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            val stable = ForegroundStabilityGate()
            withTimeoutOrNull(10_000) {
                while (true) {
                    owned.requireOwner()
                    if (!service.readiness.value.unlocked) fail("DEVICE_LOCKED")
                    if (stable.sample(service.isInitialAppForeground(FIXTURE), SystemClock.uptimeMillis())) break
                    delay(100)
                }
                true
            } ?: fail("FIXTURE_NOT_READY")
            delay(1_000)
            for (trial in VisualRoundAbPlan.trials()) {
                currentCoroutineContext().ensureActive()
                owned.requireOwner()
                delay(500) // Fixed pacing outside every measurement window, never a retry.
                val row = Row(trial)
                rows.add(row); current = row
                one(service, owned, row)
                if (row.status != "OK") fail(row.reason)
                val first = pairFirst
                if (first == null) pairFirst = row
                else {
                    val equal = withContext(Dispatchers.Default) {
                        VisualRoundPairSamples.equal(checkNotNull(first.png), checkNotNull(row.png), first.sourceColor, row.sourceColor)
                    }
                    first.inputsEqual = equal; row.inputsEqual = equal
                    if (!equal) {
                        first.status = "UNMATCHED"; row.status = "UNMATCHED"
                        first.reason = "INPUT_MISMATCH"; row.reason = "INPUT_MISMATCH"
                    }
                    first.clearPng(); row.clearPng(); pairFirst = null
                    // A smoke mismatch prevents an uninformative formal batch. It is never refilled.
                    if (!equal && trial.phase != "MEASURED") fail("INPUT_MISMATCH")
                }
            }
            ownersRetired = true
            if (rows.any { it.status == "UNMATCHED" }) { status = "INCONCLUSIVE"; code = "INPUT_MISMATCH" }
            else { status = "PASS"; code = "OK" }
        } catch (_: CancellationException) {
            status = "CANCELLED"; code = if (stopped.get()) "USER_STOP" else "CANCELLED"
        } catch (failure: Failure) {
            code = failure.code; status = if (code in BLOCKED) "BLOCKED" else "FAIL"
        } catch (_: Exception) { status = "FAIL"; code = "ROUND_FAILURE" }
        finally {
            withContext(NonCancellable) {
                controls?.captureOff()
                currentRuntime?.stop(); currentTransport?.cancelAll()
                closeMarkers()
                if (!acquired) {
                    ownersRetired = true; controlsRestored = true; observerRestored = true; modeRestored = true
                } else {
                    val retired = withTimeoutOrNull(12_000) {
                        retiringLifetime?.cancelAndJoin()
                        while (current?.let { it.observations != it.capturesReleased.get() ||
                                it.workersStarted.get() != it.workersCleaned.get() || it.bodiesCreated.get() != it.bodiesCleared.get() ||
                                it.activeTransport.get() != 0 } == true || real?.inputInFlight == true) delay(20)
                        true
                    } == true
                    ownersRetired = retired
                    val service = real
                    if (retired && service != null && controls?.owns() == true) {
                        service.setCaptureEnabled(false); service.configureSession(null)
                        if (service.diagnosticObserver === observer) service.diagnosticObserver = oldObserver
                        service.diagnosticPngMode = oldMode
                        observerRestored = service.diagnosticObserver === oldObserver
                        modeRestored = service.diagnosticPngMode == oldMode
                        service.controls = oldControls
                        oldControls?.let { service.showState(it.snapshot.value) }
                        controlsRestored = service.controls === oldControls
                    }
                }
                if (ownersRetired) rows.forEach { it.clearPng() }
                runCatching { currentTransport?.close() }; currentTransport = null
                runCatching { serverLease?.close() }
                if (!ownersRetired || !controlsRestored || !observerRestored || !modeRestored) {
                    status = "UNCERTAIN"; code = "CLEANUP_UNCONFIRMED"
                } else DeviceVerification.RUNNING.set(false)
                controls = null; currentRuntime = null; current = null
                write(status, code)
            }
        }
    }

    private suspend fun one(real: HarnessAccessibilityService, owner: BatchControls, row: Row) {
        val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        retiringLifetime = lifetime.coroutineContext[Job]
        val done = CompletableDeferred<Unit>()
        val network = DebugVisualLoopbackTransport(applicationContext, rate)
        currentTransport = network
        var model: QwenGateway? = null
        var runtime: Coordinator? = null
        try {
            network.initialize() // Trust/certificate setup is outside the measured round, for both arms.
            val transport = object : ModelTransport {
                override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                    row.bodyBytes = body.size.toLong(); row.transportCalls++
                    row.httpStart = now(); row.activeTransport.incrementAndGet()
                    try { return network.exchange(endpoint, key, body) }
                    finally { row.httpEnd = now(); row.activeTransport.decrementAndGet() }
                }
                override fun cancelAll() = network.cancelAll()
            }
            val gateway = QwenGateway(
                { name -> assets.open(PromptBundles.assetPath("1.1.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
                transport,
                { name -> assets.open(PromptBundles.assetPath("1.2.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
                preparationMode = PreparationDefaults.productionMode,
                preparationLifecycleObserver = lifecycle,
            )
            model = gateway
            val counted = object : ModelGateway {
                override suspend fun prepareGui(context: GuiContext) {
                    row.prepareStart = now(); gateway.prepareGui(context); row.prepared = now()
                }
                override suspend fun gui(context: GuiContext): GuiReply {
                    row.guiCalls++; row.guiStart = now()
                    return gateway.gui(context).also { row.replyReady = now() }
                }
                override suspend fun preparePlanner(context: PlannerContext) { row.plannerCalls++; fail("UNEXPECTED_PLANNER") }
                override suspend fun planner(context: PlannerContext): PlannerDecision = fail("UNEXPECTED_PLANNER")
                override fun cancelAll() = gateway.cancelAll()
            }
            val phone = object : PhonePort {
                override val connected get() = real.connected && HarnessAccessibilityService.instance === real
                override val inputInFlight get() = real.inputInFlight
                override fun configureSession(options: SessionOptions?) {
                    if (options == null) { if (owner.owns()) real.configureSession(null); return }
                    owner.requireOwner()
                    if (options.authorizedPackages != setOf(FIXTURE)) fail("OWNER_CHANGED")
                    real.configureSession(options)
                }
                override fun setCaptureEnabled(enabled: Boolean) {
                    if (owner.owns()) real.setCaptureEnabled(enabled && !stopped.get())
                }
                override suspend fun observe(): ScreenFrame {
                    owner.requireOwner(); row.observeStart = now()
                    if (row.observations++ != 0) fail("EXTRA_OBSERVATION")
                    return real.observe().also {
                        row.frameReady = now(); row.pngBytes = it.png.size.toLong()
                        row.png = it.png
                    }
                }
                override suspend fun perform(action: PhoneAction, frame: ScreenFrame,
                    allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
                    row.nativeActions++; fail("UNEXPECTED_ACTION")
                }
                override fun showState(snapshot: RunSnapshot) {
                    row.guiUsed = snapshot.guiUsed
                    if (owner.owns()) real.showState(snapshot)
                    if (snapshot.state in setOf(RunState.ENDED, RunState.BLOCKED, RunState.UNCERTAIN)) done.complete(Unit)
                }
            }
            val audit = object : AuditSink {
                override fun begin(sessionId: String, options: SessionOptions) = Unit
                override fun event(event: String, data: Map<String, Any?>) {
                    when (event) {
                        "action" -> {
                            row.actionEnd = now()
                            row.processCpuMs = (Process.getElapsedCpuTime() - row.processCpuStart).takeIf { it >= 0 }
                            row.fixedAction = data["action_type"] == "finish" && data["result"] == "completed" &&
                                data["declared_outcome"] == "completed"
                        }
                        "error" -> row.errorSeen = true
                        "recovery" -> row.recoverySeen = true
                        "session_ended" -> row.expectedEnd = data["reason"] == "model_declared_complete"
                    }
                }
            }
            val coordinator = Coordinator(lifetime, counted, phone, audit)
            runtime = coordinator; currentRuntime = coordinator; owner.runtime = coordinator
            real.diagnosticPngMode = if (row.trial.mode == "A") PngEncodingMode.SYSTEM_BASELINE else PngEncodingMode.FAST_LOSSLESS
            val profile = ModelProfile(DebugVisualLoopbackTransport.ENDPOINT, "fixed-loopback", "unused")
            val options = SessionOptions("Observe the fixed public synthetic screen and finish completed.", FIXTURE,
                setOf(FIXTURE), false, 1, profile, profile, automaticRecovery = false)
            currentOrigin = System.nanoTime()
            val cpuTrace = RoundStageTrace(currentOrigin, cpuClock = { Debug.threadCpuTimeNanos() },
                threadIdentity = { Thread.currentThread().id }, capacity = 256)
            val markers = MeasurementRecorder(capacity = 256, trace = cpuTrace)
            if (!PerformanceMarkers.install(markers)) fail("RECORDER_BUSY")
            trace = cpuTrace; recorder = markers
            row.processCpuStart = Process.getElapsedCpuTime()
            coordinator.start(options)
            withTimeoutOrNull(180_000) { done.await(); true } ?: fail("ROUND_TIMEOUT")
            if (stopped.get()) throw CancellationException()
            row.receiverCpuMs = network.lastReceiverCpuMs
            if (!row.fixedAction || !row.expectedEnd || row.errorSeen || row.recoverySeen || row.guiCalls != 1 ||
                row.guiUsed != 1 || row.plannerCalls != 0 || row.observations != 1 || row.nativeActions != 0 ||
                row.transportCalls != 1 || network.completedExchanges != 1) fail("COUNTS_MISMATCH")
            val expectedRoute = if (row.trial.mode == "A") PngEncodingRoute.SYSTEM_BASELINE else PngEncodingRoute.FAST_LOSSLESS
            if (row.route != expectedRoute.name || row.sourceColor !in setOf("SRGB", "DISPLAY_P3")) fail("ROUTE_MISMATCH")
            row.status = "OK"; row.reason = "NONE"
        } catch (cancelled: CancellationException) {
            row.status = "CANCELLED"; row.reason = "CANCELLED"; throw cancelled
        } catch (failure: Failure) {
            row.status = "FAILED"; row.reason = failure.code; throw failure
        } catch (_: Exception) {
            row.status = "FAILED"; row.reason = "ROUND_FAILURE"; fail("ROUND_FAILURE")
        } finally {
            withContext(NonCancellable) {
                owner.captureOff(); runtime?.stop(); model?.cancelAll(); network.cancelAll()
                val retired = withTimeoutOrNull(12_000) {
                    lifetime.coroutineContext[Job]?.cancelAndJoin()
                    while (row.observations != row.capturesReleased.get() ||
                        row.workersStarted.get() != row.workersCleaned.get() || row.bodiesCreated.get() != row.bodiesCleared.get() ||
                        row.activeTransport.get() != 0 || real.inputInFlight) delay(20)
                    true
                } == true
                closeMarkers()
                recorder?.snapshot()?.let { row.traceDropped += it.dropped; row.traceErrors += it.errors; row.traceIncomplete += it.incomplete }
                trace?.snapshot()?.let { snapshot ->
                    row.traceDropped += snapshot.dropped; row.traceErrors += snapshot.errors; row.traceIncomplete += snapshot.incomplete
                    fun cpu(stage: MeasureStage): Long? {
                        val values = snapshot.records.filter { it.stage == stage }
                        return if (values.isNotEmpty() && values.all { it.cpuValid }) values.sumOf { it.cpuNs!! } else null
                    }
                    row.pixelCopyCpuNs = cpu(MeasureStage.PIXEL_COPY)
                    row.pngCompleteCpuNs = cpu(MeasureStage.PNG_COMPLETE)
                    row.pngCompleteWallNs = snapshot.records.filter { it.stage == MeasureStage.PNG_COMPLETE }.takeIf { it.size == 1 }?.single()?.wallNs
                    row.visualCpuNs = row.pixelCopyCpuNs?.let { a -> row.pngCompleteCpuNs?.let { b -> a + b } }
                    row.prepareCpuNs = cpu(MeasureStage.REQUEST_PREFLIGHT)
                    row.parseCpuNs = cpu(MeasureStage.RESPONSE_PARSE)
                }
                trace = null; recorder = null
                if (retired) retiringLifetime = null
                runCatching { network.close() }; currentTransport = null
                owner.runtime = null; currentRuntime = null
                if (!retired) { row.status = "FAILED"; row.reason = "CLEANUP_UNCONFIRMED" }
                else if (row.status == "OK" && (row.traceDropped != 0 || row.traceErrors != 0 || row.traceIncomplete != 0 ||
                    row.pngCompleteCpuNs == null || row.visualCpuNs == null || !row.validEndpoints())) {
                    row.status = "FAILED"; row.reason = "METRICS_INVALID"
                }
            }
        }
    }

    private fun now(): Long = (System.nanoTime() - currentOrigin).coerceAtLeast(0)
    private fun closeMarkers() {
        trace?.close()
        recorder?.let { PerformanceMarkers.remove(it) }
    }
    private val observer = object : PlatformDiagnosticObserver {
        override fun pngEncodingStarted() { current?.capturesStarted?.incrementAndGet() }
        override fun screenshotResourcesReleased() { current?.capturesReleased?.incrementAndGet() }
        override fun pngEncodingSelected(route: PngEncodingRoute) { current?.route = route.name }
        override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
            current?.sourceColor = when {
                source.colorSpace?.isSrgb == true -> "SRGB"
                source.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> "DISPLAY_P3"
                else -> "OTHER"
            }
        }
    }
    private val lifecycle = object : PreparationLifecycleObserver {
        override fun started(control: PreparationControl, role: PreparationRole) { current?.workersStarted?.incrementAndGet() }
        override fun workerCleaned(control: PreparationControl) { current?.workersCleaned?.incrementAndGet() }
        override fun bodyCreated(control: PreparationControl) { current?.bodiesCreated?.incrementAndGet() }
        override fun bodyCleared(control: PreparationControl) { current?.bodiesCleared?.incrementAndGet() }
    }

    private inner class BatchControls(private val real: HarnessAccessibilityService) : RuntimeControls {
        var runtime: Coordinator? = null
        private val waiting = MutableStateFlow(RunSnapshot(state = RunState.AUTO))
        override val snapshot: StateFlow<RunSnapshot> get() = runtime?.snapshot ?: waiting
        fun owns() = HarnessAccessibilityService.instance === real && real.connected && real.controls === this
        fun requireOwner() { if (!owns() || stopped.get()) fail("OWNER_CHANGED") }
        fun captureOff() { if (owns()) real.setCaptureEnabled(false) }
        override fun start(options: SessionOptions) = stop()
        override fun takeover() = stop()
        override fun giveBack() = stop()
        override fun retry() = stop()
        override fun recheck() = Unit
        override fun stop() { this@DebugVisualRoundAbActivity.stop() }
        override fun environmentUnavailable(code: String) = stop()
    }

    private class Row(val trial: VisualRoundTrial) {
        var status = "FAILED"; var reason = "NOT_COMPLETED"
        @Volatile var sourceColor = "UNKNOWN"
        @Volatile var route = "NONE"
        var inputsEqual: Boolean? = null
        var png: ByteArray? = null
        var pngBytes = 0L; var bodyBytes = 0L
        var observeStart = 0L; var frameReady = 0L; var prepareStart = 0L; var prepared = 0L
        var guiStart = 0L; var replyReady = 0L; var actionEnd = 0L; var httpStart = 0L; var httpEnd = 0L
        var processCpuStart = 0L; var processCpuMs: Long? = null; var receiverCpuMs: Long? = null
        var pixelCopyCpuNs: Long? = null; var pngCompleteCpuNs: Long? = null; var pngCompleteWallNs: Long? = null
        var visualCpuNs: Long? = null; var prepareCpuNs: Long? = null; var parseCpuNs: Long? = null
        var guiCalls = 0; var guiUsed = 0; var plannerCalls = 0; var nativeActions = 0; var transportCalls = 0; var observations = 0
        var fixedAction = false; var expectedEnd = false; var errorSeen = false; var recoverySeen = false
        val capturesStarted = AtomicInteger(); val capturesReleased = AtomicInteger()
        val bodiesCreated = AtomicInteger(); val bodiesCleared = AtomicInteger()
        val workersStarted = AtomicInteger(); val workersCleaned = AtomicInteger(); val activeTransport = AtomicInteger()
        var traceDropped = 0; var traceErrors = 0; var traceIncomplete = 0
        fun clearPng() { png?.fill(0); png = null }
        fun validEndpoints(): Boolean = observeStart > 0 && observeStart <= frameReady && frameReady <= prepareStart &&
            prepareStart <= prepared && prepared <= guiStart && guiStart <= httpStart && httpStart <= httpEnd &&
            httpEnd <= replyReady && replyReady <= actionEnd
        private fun duration(a: Long, b: Long): Any = if (a > 0 && b >= a) b - a else JSONObject.NULL
        fun json() = JSONObject().put("seq", trial.seq).put("phase", trial.phase).put("block", trial.block).put("pair", trial.pair)
            .put("mode", trial.mode).put("status", status).put("reason", reason).put("route", route).put("source_color", sourceColor)
            .put("inputs_equal", inputsEqual ?: JSONObject.NULL).put("png_bytes", pngBytes).put("body_bytes", bodyBytes)
            .put("observe_wall_ns", duration(observeStart, frameReady)).put("observe_to_prepare_gap_ns", duration(frameReady, prepareStart))
            .put("prepare_wall_ns", duration(prepareStart, prepared)).put("prepare_to_gui_gap_ns", duration(prepared, guiStart))
            .put("gui_wall_ns", duration(guiStart, replyReady)).put("reply_to_action_wall_ns", duration(replyReady, actionEnd))
            .put("round_wall_ns", duration(observeStart, actionEnd)).put("http_wall_ns", duration(httpStart, httpEnd))
            .put("gui_other_wall_ns", if (guiStart > 0 && replyReady >= httpEnd && httpEnd >= httpStart && httpStart >= guiStart)
                (replyReady - guiStart) - (httpEnd - httpStart) else JSONObject.NULL)
            .put("png_complete_cpu_ns", pngCompleteCpuNs ?: JSONObject.NULL).put("png_complete_wall_ns", pngCompleteWallNs ?: JSONObject.NULL)
            .put("visual_cpu_ns", visualCpuNs ?: JSONObject.NULL).put("pixel_copy_cpu_ns", pixelCopyCpuNs ?: JSONObject.NULL)
            .put("prepare_cpu_ns", prepareCpuNs ?: JSONObject.NULL).put("parse_cpu_ns", parseCpuNs ?: JSONObject.NULL)
            .put("process_cpu_ms", processCpuMs ?: JSONObject.NULL).put("receiver_cpu_ms", receiverCpuMs ?: JSONObject.NULL)
            .put("gui_calls", guiCalls).put("gui_used", guiUsed).put("planner_calls", plannerCalls).put("native_actions", nativeActions)
            .put("transport_calls", transportCalls).put("captures_started", capturesStarted.get()).put("captures_released", capturesReleased.get())
            .put("bodies_created", bodiesCreated.get()).put("bodies_cleared", bodiesCleared.get())
            .put("workers_started", workersStarted.get()).put("workers_cleaned", workersCleaned.get())
            .put("trace_dropped", traceDropped).put("trace_errors", traceErrors).put("trace_incomplete", traceIncomplete)
    }

    @Synchronized private fun write(status: String, code: String) {
        val payload = JSONObject().put("version", VERSION).put("scene", scene).put("rate_mbps", rate)
            .put("status", status).put("code", code).put("production_png", PngEncodingDefaults.productionMode.name)
            .put("production_preparation", PreparationDefaults.productionMode.name).put("performance_trial", true)
            .put("cloud_model_calls", 0).put("pixels_persisted", false).put("controls_restored", controlsRestored)
            .put("mode_restored", modeRestored).put("observer_restored", observerRestored).put("owners_retired", ownersRetired)
            .put("rows", JSONArray(rows.map { it.json() }))
        val file = AtomicFile(File(noBackupFilesDir, "visual-round-ab.json"))
        val stream = file.startWrite()
        try { stream.write(payload.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (_: Exception) { file.failWrite(stream) }
        label.text = "Controlled visual A/B · $scene / $rate\n$status · $code"
    }

    private class Failure(val code: String) : Exception()
    private companion object {
        const val VERSION = "0.12.2-VISUAL-ROUND"
        const val FIXTURE = "org.mobileharness.fixture"
        const val SCENE_ACTIVITY = "org.mobileharness.fixture.VisualAbSceneActivity"
        val BLOCKED = setOf("DEFAULT_POLICY_CHANGED", "SERVICE_UNAVAILABLE", "SERVICE_NOT_IDLE", "DEVICE_LOCKED",
            "COMPETING_SERVICE", "SENSITIVE_PAGE_VISIBLE", "DIAGNOSTIC_BUSY", "STOP_ENTRY_UNAVAILABLE", "FIXTURE_UNAVAILABLE",
            "FIXTURE_NOT_READY", "RECORDER_BUSY")
        fun fail(code: String): Nothing = throw Failure(code)
    }
    override fun onDestroy() { stop(); scope.cancel(); super.onDestroy() }
}

/** Independent, row-bounded PNG sample comparison after both complete measured rounds. */
internal object VisualRoundPairSamples {
    fun equal(first: ByteArray, second: ByteArray, firstColor: String, secondColor: String): Boolean {
        if (firstColor != secondColor || firstColor !in setOf("SRGB", "DISPLAY_P3")) return false
        Image(first).use { a -> Image(second).use { b ->
            if (a.width != b.width || a.height != b.height) return false
            return a.open().use { left -> b.open().use { right ->
                for (y in 0 until a.height) {
                    currentThreadCheck()
                    if (!a.row(left).contentEquals(b.row(right))) return false
                }
                left.read() == -1 && right.read() == -1
            } }
        } }
    }
    private fun currentThreadCheck() { if (Thread.currentThread().isInterrupted) throw CancellationException() }
    private class Image(png: ByteArray) : Closeable {
        val width: Int; val height: Int
        private val channels: Int
        private val compressed = ClearingOutput()
        private var compressedBytes: ByteArray? = null
        private val previous: ByteArray
        private val filtered: ByteArray
        private val rgba: ByteArray
        init {
            require(png.size >= 45 && png.take(8).toByteArray().contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)))
            require(u32(png, 8) == 13L && text(png, 12) == "IHDR")
            width = u32(png, 16).toInt(); height = u32(png, 20).toInt()
            require(width in 1..4096 && height in 1..4096 && png[24] == 8.toByte())
            channels = when (png[25].toInt()) { 2 -> 3; 6 -> 4; else -> error("PNG_TYPE") }
            require(png[26] == 0.toByte() && png[27] == 0.toByte() && png[28] == 0.toByte())
            previous = ByteArray(width * channels); filtered = ByteArray(previous.size); rgba = ByteArray(width * 4)
            try {
                var at = 8; var ended = false
                while (at <= png.size - 12) {
                    val length = u32(png, at)
                    require(length <= png.size - at - 12L)
                    val n = length.toInt(); val data = at + 8
                    require(CRC32().apply { update(png, at + 4, n + 4) }.value == u32(png, data + n))
                    when (text(png, at + 4)) {
                        "IDAT" -> compressed.write(png, data, n)
                        "IEND" -> { require(n == 0 && data + 4 == png.size); ended = true; break }
                    }
                    at = data + n + 4
                }
                require(ended && compressed.size() > 0)
            } catch (failure: Throwable) { close(); throw failure }
        }
        fun open(): InflaterInputStream = InflaterInputStream(ByteArrayInputStream(compressed.toByteArray().also { compressedBytes = it }))
        fun row(input: InflaterInputStream): ByteArray {
            val type = input.read(); require(type in 0..4)
            var copied = 0
            while (copied < filtered.size) { val n = input.read(filtered, copied, filtered.size - copied); require(n > 0); copied += n }
            for (i in filtered.indices) {
                val left = if (i >= channels) filtered[i - channels].toInt() and 255 else 0
                val above = previous[i].toInt() and 255
                val upper = if (i >= channels) previous[i - channels].toInt() and 255 else 0
                val predict = when (type) { 0 -> 0; 1 -> left; 2 -> above; 3 -> (left + above) / 2; else -> paeth(left, above, upper) }
                filtered[i] = ((filtered[i].toInt() and 255) + predict).toByte()
            }
            for (x in 0 until width) {
                rgba[x * 4] = filtered[x * channels]; rgba[x * 4 + 1] = filtered[x * channels + 1]
                rgba[x * 4 + 2] = filtered[x * channels + 2]; rgba[x * 4 + 3] = if (channels == 4) filtered[x * channels + 3] else 255.toByte()
            }
            filtered.copyInto(previous)
            return rgba
        }
        override fun close() { previous.fill(0); filtered.fill(0); rgba.fill(0); compressedBytes?.fill(0); compressed.close() }
    }
    private class ClearingOutput : ByteArrayOutputStream() {
        override fun close() { buf.fill(0); reset(); super.close() }
    }
    private fun text(b: ByteArray, at: Int) = String(b, at, 4, Charsets.US_ASCII)
    private fun u32(b: ByteArray, at: Int): Long = ((b[at].toLong() and 255) shl 24) or
        ((b[at + 1].toLong() and 255) shl 16) or ((b[at + 2].toLong() and 255) shl 8) or (b[at + 3].toLong() and 255)
    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c; val da = kotlin.math.abs(p - a); val db = kotlin.math.abs(p - b); val dc = kotlin.math.abs(p - c)
        return if (da <= db && da <= dc) a else if (db <= dc) b else c
    }
}

internal data class VisualRoundTrial(val seq: Int, val phase: String, val block: Int, val pair: Int, val mode: String)

/** A frozen balanced schedule. UI/PHOTO and each bandwidth use the exact same comparison plan. */
internal object VisualRoundAbPlan {
    fun trials(): List<VisualRoundTrial> {
        val result = ArrayList<VisualRoundTrial>(30)
        fun pair(phase: String, block: Int, id: Int, first: String) {
            result.add(VisualRoundTrial(result.size + 1, phase, block, id, first))
            result.add(VisualRoundTrial(result.size + 1, phase, block, id, if (first == "A") "B" else "A"))
        }
        pair("SMOKE", 0, 0, "A")
        pair("WARMUP", 0, 0, "B"); pair("WARMUP", 0, 0, "A")
        val random = Random(120120L)
        for (block in 1..6) {
            val first = if (random.nextBoolean()) "A" else "B"
            pair("MEASURED", block, block * 2 - 1, first)
            pair("MEASURED", block, block * 2, if (first == "A") "B" else "A")
        }
        return result
    }
}
