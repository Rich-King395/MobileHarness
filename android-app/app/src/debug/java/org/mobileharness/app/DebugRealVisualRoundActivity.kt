package org.mobileharness.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.net.Uri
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
import org.mobileharness.app.platform.*
import org.mobileharness.app.storage.AuthorizedAppsStore
import org.mobileharness.app.verification.DeviceVerification
import org.mobileharness.app.verification.PngColorContract
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * DUMP-only real-App observations and authenticated, phone-local HTTPS. No device action, Key,
 * ordinary audit or image history. SOURCE_READY reuses one actual observation and never claims
 * another fresh screenshot; LIVE_CAPTURE measures the actual observe/Coordinator path separately.
 */
class DebugRealVisualRoundActivity : Activity() {
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private lateinit var label: TextView
    private var group = Group.CLOCK
    private var deviceConfig: MeasurementDeviceConfig? = null
    private val targetPackage: String get() = deviceConfig?.targetPackage ?: group.pkg
    private var kind = "SOURCE_READY"
    private var rate = 1
    private val stopped = AtomicBoolean()
    private val rows = ArrayList<Row>(30)
    @Volatile private var current: Row? = null
    private var owner: Controls? = null
    private var runtime: Coordinator? = null
    private var model: QwenGateway? = null
    private var network: DebugVisualLoopbackTransport? = null
    private var runtimeLifetime: Job? = null
    private var recorder: MeasurementRecorder? = null
    private var trace: RoundStageTrace? = null
    private var origin = 0L
    @Volatile private var source: Bitmap? = null
    @Volatile private var sourceRaw: ByteArray? = null
    private var sourceFrameId = ""
    private var sourceColorSpace: ColorSpace? = null
    private var sourceHasAlpha = false
    private var sourcePremultiplied = false
    @Volatile private var capturingSource = false
    @Volatile private var sourceCopyFailed = false
    private val sourceCalls = AtomicInteger()
    private val sourceReleased = AtomicInteger()
    private var content = "NOT_CHECKED"
    private var controlsRestored = false
    private var modeRestored = false
    private var observerRestored = false
    private var ownersRetired = false
    private var sourceCleared = false
    private var cleanupUncertain = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32)
            label = TextView(this@DebugRealVisualRoundActivity).apply { textSize = 18f; text = "Real visual round verification" }
            addView(label)
            addView(Button(this@DebugRealVisualRoundActivity).apply { text = "Stop measurement"; setOnClickListener { stop() } })
        })
        if (intent.getStringExtra("command") == "run") start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        when (intent.getStringExtra("command")) { "stop" -> stop(); "run" -> if (job?.isCompleted != false) start(); "static" -> Unit }
    }

    private fun start() {
        if (job?.isCompleted == false || cleanupUncertain) return
        group = Group.entries.firstOrNull { it.name == intent.getStringExtra("group") } ?: return
        kind = intent.getStringExtra("scope")?.takeIf { it in setOf("SOURCE_READY", "LIVE_CAPTURE") } ?: return
        rate = intent.getIntExtra("rate", 0).takeIf { it in setOf(1, 20) && (kind == "SOURCE_READY" || it == 20) } ?: return
        rows.clear(); current = null; stopped.set(false)
        controlsRestored = false; modeRestored = false; observerRestored = false; ownersRetired = false; sourceCleared = false
        sourceCalls.set(0); sourceReleased.set(0); capturingSource = false; sourceCopyFailed = false; content = "NOT_CHECKED"
        deviceConfig = null
        try { deviceConfig = MeasurementDeviceConfig.from(intent) }
        catch (_: Exception) { write("FAIL", "ROUND_FAILURE"); return }
        write("RUNNING", "PENDING")
        job = lifetime.launch { execute() }
    }

    private fun stop() {
        if (job?.isCompleted != false) return
        stopped.set(true); closeMarkers()
        owner?.captureOff(); runtime?.stop(); model?.cancelAll(); network?.cancelAll(); job?.cancel()
    }

    private suspend fun execute() {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) { write("BLOCKED", "VERIFICATION_ALREADY_RUNNING"); return }
        var real: HarnessAccessibilityService? = null
        var oldControls: RuntimeControls? = null
        var oldMode: PngEncodingMode? = null
        var oldObserver: PlatformDiagnosticObserver? = null
        var acquired = false
        var lease: Closeable? = null
        var serverAttempted = false
        var status = "FAIL"; var code = "ROUND_FAILURE"
        var first: Row? = null
        try {
            if (PngEncodingDefaults.productionMode != PngEncodingMode.SYSTEM_BASELINE ||
                PreparationDefaults.productionMode != PreparationMode.PIPELINED) fail("DEFAULT_POLICY_CHANGED")
            val app = application as HarnessApplication
            if (targetPackage !in withContext(Dispatchers.IO) { AuthorizedAppsStore(app).load() }) fail("APP_NOT_AUTHORIZED")
            val service = HarnessAccessibilityService.instance?.takeIf { it.connected } ?: fail("SERVICE_UNAVAILABLE")
            real = service
            checkIdle(service, app)
            serverAttempted = true
            lease = DebugVisualLoopbackTransport.holdServer(applicationContext)
            // Revalidate after the suspending bind; no normal task may be displaced.
            checkIdle(service, app)
            oldControls = service.controls; oldMode = service.diagnosticPngMode; oldObserver = service.diagnosticObserver
            val controls = Controls(service); owner = controls
            service.controls = controls; service.diagnosticObserver = observer; acquired = true
            controls.captureOff(); service.showState(controls.snapshot.value)
            service.configureSession(options())
            val launch = group.launch(packageManager, targetPackage) ?: fail("APP_NOT_INSTALLED")
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val stable = ForegroundStabilityGate()
            withTimeoutOrNull(12_000) {
                while (true) {
                    controls.requireOwner()
                    if (!service.readiness.value.unlocked) fail("DEVICE_LOCKED")
                    if (stable.sample(service.isInitialAppForeground(targetPackage), SystemClock.uptimeMillis())) break
                    delay(100)
                }
                true
            } ?: fail("APP_NOT_READY")
            delay(if (group == Group.YOUTUBE) 5_000 else 800)
            content = contentState(service)
            if (content == "BLOCKED_PAGE") fail("APP_CONTENT_BLOCKED")
            if (content != "APP_CONTENT") fail("APP_NOT_READY")
            if (kind == "SOURCE_READY") captureSource(service, controls)
            for (trial in RealVisualRoundPlan.trials(kind)) {
                currentCoroutineContext().ensureActive(); controls.requireOwner(); delay(500)
                val row = Row(trial); rows.add(row); current = row
                one(service, controls, row)
                if (row.status != "OK") fail(row.reason)
                val previous = first
                if (previous == null) first = row
                else {
                    val equal = withContext(Dispatchers.Default) {
                        controls.requireOwner()
                        val pairEqual = VisualRoundPairSamples.equal(checkNotNull(previous.png), checkNotNull(row.png), previous.color, row.color)
                        val bitmap = source
                        pairEqual && (kind != "SOURCE_READY" || bitmap != null && sourceUnchanged(bitmap) &&
                            PngColorContract.sourceRawPixelsEqual(checkNotNull(previous.png), bitmap) &&
                            PngColorContract.sourceRawPixelsEqual(checkNotNull(row.png), bitmap))
                    }
                    previous.equal = equal; row.equal = equal
                    previous.clearPng(); row.clearPng(); first = null
                    if (!equal) {
                        previous.status = "UNMATCHED"; row.status = "UNMATCHED"
                        previous.reason = "INPUT_MISMATCH"; row.reason = "INPUT_MISMATCH"
                        // Source-ready mismatches violate the function contract. Live inputs may vary.
                        if (kind == "SOURCE_READY") fail("INPUT_MISMATCH")
                    }
                }
            }
            status = if (rows.any { it.status == "UNMATCHED" }) "INCONCLUSIVE" else "PASS"
            code = if (status == "PASS") "OK" else "INPUT_MISMATCH"
        } catch (_: CancellationException) { status = "CANCELLED"; code = if (stopped.get()) "USER_STOP" else "CANCELLED" }
        catch (failure: Failure) { code = failure.code; status = if (code in BLOCKED) "BLOCKED" else "FAIL" }
        catch (_: OutOfMemoryError) { status = "FAIL"; code = "MEMORY_GUARD" }
        catch (_: Exception) { status = "FAIL"; code = "ROUND_FAILURE" }
        finally {
            withContext(NonCancellable) {
                owner?.captureOff(); runtime?.stop(); model?.cancelAll(); network?.cancelAll()
                val clientRetired = withTimeoutOrNull(15_000) {
                    runtimeLifetime?.cancelAndJoin()
                    while (sourceCalls.get() != sourceReleased.get() || current?.retired() == false || real?.inputInFlight == true) delay(20)
                    true
                } == true
                closeMarkers()
                runCatching { network?.close() }; network = null
                runCatching { lease?.close() }
                val serverRetired = if (serverAttempted) DebugVisualLoopbackTransport.stopReceiverAndAwait(applicationContext) else true
                ownersRetired = clientRetired && serverRetired
                if (ownersRetired) {
                    rows.forEach { it.clearPng() }
                    sourceRaw?.fill(0); sourceRaw = null
                    source?.recycle(); source = null; sourceFrameId = ""; sourceColorSpace = null; sourceCleared = true
                    val service = real
                    if (acquired && service != null && owner?.owns() == true) {
                        service.setCaptureEnabled(false); service.configureSession(null)
                        if (service.diagnosticObserver === observer) service.diagnosticObserver = oldObserver
                        service.diagnosticPngMode = oldMode
                        observerRestored = service.diagnosticObserver === oldObserver
                        modeRestored = service.diagnosticPngMode == oldMode
                        service.controls = oldControls; oldControls?.let { service.showState(it.snapshot.value) }
                        controlsRestored = service.controls === oldControls
                    } else if (!acquired) { controlsRestored = true; observerRestored = true; modeRestored = true }
                }
                if (!ownersRetired || !sourceCleared || !controlsRestored || !observerRestored || !modeRestored) {
                    cleanupUncertain = true
                    status = "UNCERTAIN"; code = "CLEANUP_UNCONFIRMED"
                } else DeviceVerification.RUNNING.set(false)
                current = null; runtime = null; model = null; owner = null; capturingSource = false
                write(status, code)
            }
        }
    }

    private fun checkIdle(real: HarnessAccessibilityService, app: HarnessApplication) {
        if (HarnessAccessibilityService.instance !== real || !real.connected || real.controls !== app.runtime ||
            app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || real.inputInFlight) fail("SERVICE_NOT_IDLE")
        if (!real.readiness.value.unlocked) fail("DEVICE_LOCKED")
        if (real.competingServiceEnabled) fail("COMPETING_SERVICE")
        if (real.readiness.value.sensitivePageVisible) fail("SENSITIVE_PAGE_VISIBLE")
        if (real.diagnosticObserver != null || real.diagnosticPngMode != null) fail("DIAGNOSTIC_BUSY")
        if (!real.overlayStopAvailable && !real.notificationControlAvailable) fail("STOP_ENTRY_UNAVAILABLE")
    }

    private suspend fun captureSource(real: HarnessAccessibilityService, controls: Controls) {
        capturingSource = true
        real.diagnosticPngMode = PngEncodingMode.SYSTEM_BASELINE
        controls.requireOwner(); real.setCaptureEnabled(true)
        try {
            // Count the attempted observation before PixelCopy/PNG start: a zero/zero PNG
            // counter must not falsely retire an earlier asynchronous screenshot owner.
            sourceCalls.incrementAndGet()
            val frame = real.observe()
            try { sourceFrameId = frame.id } finally { frame.png.fill(0) }
        } finally { controls.captureOff() }
        withTimeoutOrNull(15_000) { while (sourceCalls.get() != 1 || sourceReleased.get() != 1) delay(20); true }
            ?: fail("SOURCE_CAPTURE_FAILED")
        capturingSource = false
        val bitmap = source ?: fail(if (sourceCopyFailed) "SOURCE_COPY_FAILED" else "SOURCE_CAPTURE_FAILED")
        if (!sourceGeometryMatches(bitmap.width, bitmap.height)) fail("SOURCE_GEOMETRY_INVALID")
        sourceColorSpace = bitmap.colorSpace; sourceHasAlpha = bitmap.hasAlpha(); sourcePremultiplied = bitmap.isPremultiplied
        withContext(Dispatchers.Default) { sourceRaw = PngColorContract.rawPixels(bitmap) }
        controls.requireOwner()
        // No additional observation is claimed. Keeping the holding Activity visible makes its
        // keep-screen-on flag effective during long uploads and avoids an animated App redraw.
        startActivity(Intent(this, DebugRealVisualRoundActivity::class.java).putExtra("command", "static")
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    private fun sourceUnchanged(bitmap: Bitmap): Boolean {
        val initial = sourceRaw ?: return false
        if (!sourceGeometryMatches(bitmap.width, bitmap.height) || bitmap.config != Bitmap.Config.ARGB_8888 ||
            bitmap.colorSpace != sourceColorSpace || bitmap.hasAlpha() != sourceHasAlpha || bitmap.isPremultiplied != sourcePremultiplied) return false
        val actual = PngColorContract.rawPixels(bitmap)
        return try { actual.contentEquals(initial) } finally { actual.fill(0) }
    }

    private fun options(): SessionOptions {
        val profile = ModelProfile(DebugVisualLoopbackTransport.ENDPOINT, "fixed-loopback-real-image", "unused")
        return SessionOptions("Observe the authorized App screen and finish completed without any device action.", targetPackage,
            setOf(targetPackage), false, 1, profile, profile, automaticRecovery = false)
    }

    private suspend fun one(real: HarnessAccessibilityService, controls: Controls, row: Row) {
        val transport = DebugVisualLoopbackTransport(applicationContext, rate, VisualLoopbackSource.REAL_APP_LOCAL_ONLY,
            deviceConfig?.width, deviceConfig?.height)
        network = transport
        var localLifetime: CoroutineScope? = null
        try {
            transport.initialize()
            val wrapped = object : ModelTransport {
                override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                    row.bodyBytes = body.size.toLong(); row.transportCalls++; row.httpStart = now(); row.activeTransport.incrementAndGet()
                    return try { transport.exchange(endpoint, key, body) }
                    finally { row.httpEnd = now(); row.activeTransport.decrementAndGet() }
                }
                override fun cancelAll() = transport.cancelAll()
            }
            val gateway = QwenGateway(
                { name -> assets.open(PromptBundles.assetPath("1.1.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } }, wrapped,
                { name -> assets.open(PromptBundles.assetPath("1.2.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
                preparationMode = PreparationDefaults.productionMode, preparationLifecycleObserver = lifecycleObserver)
            model = gateway
            origin = System.nanoTime()
            val records = RoundStageTrace(origin, cpuClock = { Debug.threadCpuTimeNanos() }, threadIdentity = { Thread.currentThread().id }, capacity = 256)
            val markers = MeasurementRecorder(capacity = 256, trace = records)
            if (!PerformanceMarkers.install(markers)) fail("RECORDER_BUSY")
            trace = records; recorder = markers
            row.processStart = Process.getElapsedCpuTime()
            if (kind == "SOURCE_READY") {
                val bitmap = source ?: fail("SOURCE_NOT_READY")
                row.color = color(bitmap); row.hasAlpha = bitmap.hasAlpha(); row.width = bitmap.width; row.height = bitmap.height
                row.start = now(); row.frontStart = row.start
                withContext(Dispatchers.Default) {
                    // Publish ownership before crossing a cancellable dispatcher boundary.
                    row.png = PerformanceMarkers.measure(MeasureStage.PNG_COMPLETE) {
                        WipingOutput().use { output ->
                            val stream = CapturePngOutputStream(output) { stopped.get() || !controls.owns() }
                            val result = CapturePngEncoder.encode(bitmap, stream, { stopped.get() || !controls.owns() }, row.mode())
                            row.route = result.route.name
                            if (result.status != PngEncodingStatus.ENCODED) {
                                if (stopped.get()) throw CancellationException()
                                fail("ENCODE_FAILED")
                            }
                            output.toByteArray()
                        }
                    }
                }
                row.frontEnd = now()
                row.imageInfo()
                val context = GuiContext(options(), Phase.ORIGINAL,
                    frame = ScreenFrame(sourceFrameId, checkNotNull(row.png), row.width, row.height))
                row.prepareStart = now(); gateway.prepareGui(context); row.prepared = now()
                row.guiCalls++; row.guiStart = now()
                val reply = gateway.gui(context); row.replyReady = now()
                row.finishValid = reply.action.name == "finish" && reply.action.arguments["outcome"] == "completed"
                if (!row.finishValid) fail("UNEXPECTED_REPLY")
                row.end = now()
            } else {
                val local = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                localLifetime = local; runtimeLifetime = local.coroutineContext[Job]
                val done = CompletableDeferred<Unit>()
                val counted = object : ModelGateway {
                    override suspend fun prepareGui(context: GuiContext) { row.prepareStart = now(); gateway.prepareGui(context); row.prepared = now() }
                    override suspend fun gui(context: GuiContext): GuiReply {
                        row.guiCalls++; row.guiStart = now(); return gateway.gui(context).also { row.replyReady = now() }
                    }
                    override suspend fun preparePlanner(context: PlannerContext) { row.plannerCalls++; fail("UNEXPECTED_PLANNER") }
                    override suspend fun planner(context: PlannerContext): PlannerDecision = fail("UNEXPECTED_PLANNER")
                    override fun cancelAll() = gateway.cancelAll()
                }
                val phone = object : PhonePort {
                    override val connected get() = real.connected && HarnessAccessibilityService.instance === real
                    override val inputInFlight get() = real.inputInFlight
                    override fun configureSession(options: SessionOptions?) {
                        if (options == null) { if (controls.owns()) real.configureSession(null); return }
                        controls.requireOwner(); if (options.authorizedPackages != setOf(targetPackage)) fail("OWNER_CHANGED")
                        real.configureSession(options)
                    }
                    override fun setCaptureEnabled(enabled: Boolean) { if (controls.owns()) real.setCaptureEnabled(enabled && !stopped.get()) }
                    override suspend fun observe(): ScreenFrame {
                        controls.requireOwner(); row.start = now(); row.frontStart = row.start
                        if (row.observations++ != 0) fail("EXTRA_OBSERVATION")
                        return real.observe().also {
                            row.frontEnd = now(); row.png = it.png; row.width = it.width; row.height = it.height; row.imageInfo()
                            if (deviceConfig?.acceptsSource(it.width, it.height, row.color) == false) fail("SOURCE_GEOMETRY_INVALID")
                        }
                    }
                    override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
                        row.nativeActions++; fail("UNEXPECTED_ACTION")
                    }
                    override fun showState(snapshot: RunSnapshot) {
                        row.guiUsed = snapshot.guiUsed
                        if (controls.owns()) real.showState(snapshot)
                        if (snapshot.state in setOf(RunState.ENDED, RunState.BLOCKED, RunState.UNCERTAIN)) done.complete(Unit)
                    }
                }
                val audit = object : AuditSink {
                    override fun begin(sessionId: String, options: SessionOptions) = Unit
                    override fun event(event: String, data: Map<String, Any?>) {
                        when (event) {
                            "action" -> { row.end = now(); row.finishValid = data["action_type"] == "finish" && data["result"] == "completed" && data["declared_outcome"] == "completed" }
                            "error", "recovery" -> row.errorSeen = true
                            "session_ended" -> row.expectedEnd = data["reason"] == "model_declared_complete"
                        }
                    }
                }
                val coordinator = Coordinator(local, counted, phone, audit)
                runtime = coordinator; controls.runtime = coordinator
                real.diagnosticPngMode = row.mode()
                coordinator.start(options())
                withTimeoutOrNull(180_000) { done.await(); true } ?: fail("ROUND_TIMEOUT")
                if (!row.expectedEnd || row.errorSeen || row.guiUsed != 1 || row.observations != 1) fail("COUNTS_MISMATCH")
            }
            if (stopped.get()) throw CancellationException()
            row.processCpu = (Process.getElapsedCpuTime() - row.processStart).takeIf { it >= 0 }
            row.receiverCpu = transport.lastReceiverCpuMs; row.bodyReadNs = transport.lastReceiverBodyReadNs
            val expected = if (row.trial.mode == "A") "SYSTEM_BASELINE" else "FAST_LOSSLESS"
            if (row.route != expected || row.color !in setOf("SRGB", "DISPLAY_P3") || row.pngType !in setOf(2, 6) ||
                row.trial.mode == "B" && row.pngType != 2) fail("ROUTE_MISMATCH")
            if (!row.finishValid || row.guiCalls != 1 || row.plannerCalls != 0 || row.nativeActions != 0 ||
                row.transportCalls != 1 || transport.completedExchanges != 1) fail("COUNTS_MISMATCH")
            row.status = "OK"; row.reason = "NONE"
        } catch (cancelled: CancellationException) { row.status = "CANCELLED"; row.reason = "CANCELLED"; throw cancelled }
        catch (failure: Failure) { row.status = "FAILED"; row.reason = failure.code; throw failure }
        catch (_: Exception) { row.status = "FAILED"; row.reason = "ROUND_FAILURE"; fail("ROUND_FAILURE") }
        finally {
            withContext(NonCancellable) {
                controls.captureOff(); runtime?.stop(); model?.cancelAll(); transport.cancelAll()
                val retired = withTimeoutOrNull(15_000) {
                    localLifetime?.coroutineContext?.get(Job)?.cancelAndJoin()
                    while (!row.retired() || real.inputInFlight) delay(20)
                    true
                } == true
                closeMarkers()
                recorder?.snapshot()?.let { row.traceDropped += it.dropped; row.traceErrors += it.errors; row.traceIncomplete += it.incomplete }
                trace?.snapshot()?.let { values ->
                    row.traceDropped += values.dropped; row.traceErrors += values.errors; row.traceIncomplete += values.incomplete
                    fun cpu(stage: MeasureStage): Long? = values.records.filter { it.stage == stage }
                        .takeIf { it.isNotEmpty() && it.all { r -> r.cpuValid } }?.sumOf { it.cpuNs!! }
                    fun wall(stage: MeasureStage): Long? = values.records.filter { it.stage == stage }.takeIf { it.isNotEmpty() }?.sumOf { it.wallNs }
                    row.encodeCpu = cpu(MeasureStage.PNG_COMPLETE); row.prepareCpu = cpu(MeasureStage.REQUEST_PREFLIGHT)
                    row.parseCpu = cpu(MeasureStage.RESPONSE_PARSE); row.encodeWall = wall(MeasureStage.PNG_COMPLETE)
                    row.parseWall = wall(MeasureStage.RESPONSE_PARSE)
                }
                recorder = null; trace = null
                runCatching { transport.close() }; network = null
                controls.runtime = null; runtime = null; model = null
                if (retired) runtimeLifetime = null
                if (!retired) { row.status = "FAILED"; row.reason = "CLEANUP_UNCONFIRMED" }
                else if (row.status == "OK" && (!row.validEndpoints() ||
                            kind == "LIVE_CAPTURE" && (row.capturesStarted.get() != 1 || row.capturesReleased.get() != 1) ||
                            row.traceDropped != 0 || row.traceErrors != 0 ||
                            row.traceIncomplete != 0 || row.encodeCpu == null || row.encodeWall == null || row.parseWall == null ||
                            row.bodyReadNs == null)) { row.status = "FAILED"; row.reason = "METRICS_INVALID" }
            }
        }
    }

    private fun now() = (System.nanoTime() - origin).coerceAtLeast(0)
    private fun closeMarkers() { trace?.close(); recorder?.let { PerformanceMarkers.remove(it) } }
    private val observer = object : PlatformDiagnosticObserver {
        override fun pngEncodingStarted() { if (!capturingSource) current?.capturesStarted?.incrementAndGet() }
        override fun screenshotResourcesReleased() { if (capturingSource) sourceReleased.incrementAndGet() else current?.capturesReleased?.incrementAndGet() }
        override fun pngEncodingSelected(route: PngEncodingRoute) { if (!capturingSource) current?.route = route.name }
        override fun imageEncoded(bitmap: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
            if (capturingSource) {
                if (deviceConfig?.acceptsSource(bitmap.width, bitmap.height, color(bitmap)) == false) { sourceCopyFailed = true; return }
                if (source != null || bitmap.config != Bitmap.Config.ARGB_8888 || color(bitmap) !in setOf("SRGB", "DISPLAY_P3")) { sourceCopyFailed = true; return }
                val copy = try { bitmap.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
                if (copy == null) { sourceCopyFailed = true; return }
                if (copy.colorSpace != bitmap.colorSpace || copy.hasAlpha() != bitmap.hasAlpha() || copy.isPremultiplied != bitmap.isPremultiplied) {
                    copy.recycle(); sourceCopyFailed = true; return
                }
                source = copy
            } else current?.let { row -> row.color = color(bitmap); row.hasAlpha = bitmap.hasAlpha(); row.width = bitmap.width; row.height = bitmap.height }
        }
    }
    private val lifecycleObserver = object : PreparationLifecycleObserver {
        override fun started(control: PreparationControl, role: PreparationRole) { current?.workersStarted?.incrementAndGet() }
        override fun workerCleaned(control: PreparationControl) { current?.workersCleaned?.incrementAndGet() }
        override fun bodyCreated(control: PreparationControl) { current?.bodiesCreated?.incrementAndGet() }
        override fun bodyCleared(control: PreparationControl) { current?.bodiesCleared?.incrementAndGet() }
    }

    private inner class Controls(private val real: HarnessAccessibilityService) : RuntimeControls {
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
        override fun stop() = this@DebugRealVisualRoundActivity.stop()
        override fun environmentUnavailable(code: String) = stop()
    }

    private class Row(val trial: VisualRoundTrial) {
        var status = "FAILED"; var reason = "NOT_COMPLETED"; var route = "NONE"; var color = "UNKNOWN"
        var hasAlpha = false; var width = 0; var height = 0; var pngType = 0; var equal: Boolean? = null
        @Volatile var png: ByteArray? = null
        var pngBytes = 0L; var bodyBytes = 0L
        var start = 0L; var frontStart = 0L; var frontEnd = 0L; var prepareStart = 0L; var prepared = 0L
        var guiStart = 0L; var replyReady = 0L; var httpStart = 0L; var httpEnd = 0L; var end = 0L
        var encodeWall: Long? = null; var parseWall: Long? = null; var encodeCpu: Long? = null
        var prepareCpu: Long? = null; var parseCpu: Long? = null; var bodyReadNs: Long? = null
        var processStart = 0L; var processCpu: Long? = null; var receiverCpu: Long? = null
        var guiCalls = 0; var guiUsed = 0; var plannerCalls = 0; var nativeActions = 0; var transportCalls = 0; var observations = 0
        var finishValid = false; var expectedEnd = false; var errorSeen = false
        val capturesStarted = AtomicInteger(); val capturesReleased = AtomicInteger(); val bodiesCreated = AtomicInteger()
        val bodiesCleared = AtomicInteger(); val workersStarted = AtomicInteger(); val workersCleaned = AtomicInteger(); val activeTransport = AtomicInteger()
        var traceDropped = 0; var traceErrors = 0; var traceIncomplete = 0
        fun mode() = if (trial.mode == "A") PngEncodingMode.SYSTEM_BASELINE else PngEncodingMode.FAST_LOSSLESS
        fun imageInfo() { val bytes = checkNotNull(png); pngBytes = bytes.size.toLong(); pngType = PngColorContract.colorType(bytes) ?: 0 }
        fun clearPng() { png?.fill(0); png = null }
        fun retired() = observations == capturesReleased.get() && workersStarted.get() == workersCleaned.get() &&
            bodiesCreated.get() == bodiesCleared.get() && activeTransport.get() == 0
        fun validEndpoints() = start > 0 && frontStart == start && start <= frontEnd && frontEnd <= prepareStart &&
            prepareStart <= prepared && prepared <= guiStart && guiStart <= httpStart && httpStart <= httpEnd &&
            httpEnd <= replyReady && replyReady <= end && end > start
        private fun duration(a: Long, b: Long): Any = if (a > 0 && b >= a) b - a else JSONObject.NULL
        fun json(): JSONObject {
            val other = if (validEndpoints()) (end - start) - (frontEnd - frontStart) - (prepared - prepareStart) - (replyReady - guiStart) else null
            return JSONObject().put("seq", trial.seq).put("phase", trial.phase).put("block", trial.block).put("pair", trial.pair).put("mode", trial.mode)
                .put("status", status).put("reason", reason).put("route", route).put("source_color", color).put("source_has_alpha", hasAlpha)
                .put("width", width).put("height", height).put("png_type", pngType).put("inputs_equal", equal ?: JSONObject.NULL)
                .put("png_bytes", pngBytes).put("body_bytes", bodyBytes).put("front_wall_ns", duration(frontStart, frontEnd))
                .put("encode_wall_ns", encodeWall ?: JSONObject.NULL).put("prepare_wall_ns", duration(prepareStart, prepared))
                .put("gui_wall_ns", duration(guiStart, replyReady)).put("http_wall_ns", duration(httpStart, httpEnd))
                .put("receiver_body_read_ns", bodyReadNs ?: JSONObject.NULL).put("parse_wall_ns", parseWall ?: JSONObject.NULL)
                .put("other_wall_ns", other ?: JSONObject.NULL).put("total_wall_ns", duration(start, end))
                .put("encode_cpu_ns", encodeCpu ?: JSONObject.NULL).put("prepare_cpu_ns", prepareCpu ?: JSONObject.NULL)
                .put("parse_cpu_ns", parseCpu ?: JSONObject.NULL).put("process_cpu_ms", processCpu ?: JSONObject.NULL).put("receiver_cpu_ms", receiverCpu ?: JSONObject.NULL)
                .put("gui_calls", guiCalls).put("gui_used", guiUsed).put("planner_calls", plannerCalls).put("native_actions", nativeActions)
                .put("transport_calls", transportCalls).put("captures_started", capturesStarted.get()).put("captures_released", capturesReleased.get())
                .put("bodies_created", bodiesCreated.get()).put("bodies_cleared", bodiesCleared.get()).put("workers_started", workersStarted.get())
                .put("workers_cleaned", workersCleaned.get()).put("trace_dropped", traceDropped).put("trace_errors", traceErrors)
                .put("trace_incomplete", traceIncomplete).put("finish_valid", finishValid)
        }
    }

    @Synchronized private fun write(status: String, code: String) {
        val value = JSONObject().put("version", RealVisualRoundPlan.VERSION).put("group", group.name).put("scope", kind).put("rate_mbps", rate)
            .put("status", status).put("code", code).put("production_png", PngEncodingDefaults.productionMode.name)
            .put("production_preparation", PreparationDefaults.productionMode.name).put("performance_trial", true).put("cloud_model_calls", 0)
            .put("pixels_persisted", false).put("controls_restored", controlsRestored).put("mode_restored", modeRestored)
            .put("observer_restored", observerRestored).put("owners_retired", ownersRetired).put("source_cleared", sourceCleared)
            .put("source_capture_calls", sourceCalls.get()).put("source_captures_released", sourceReleased.get()).put("content_readiness", content)
            .put("rows", JSONArray(rows.map { it.json() }))
        deviceConfig?.appendTo(value)
        val file = AtomicFile(File(noBackupFilesDir, "real-visual-round.json")); val output = file.startWrite()
        try { output.write(value.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(output) }
        catch (_: Exception) { file.failWrite(output) }
        label.text = "Real visual round · ${group.name} / $kind / $rate\n$status · $code"
    }

    private fun color(bitmap: Bitmap) = when {
        bitmap.colorSpace?.isSrgb == true -> "SRGB"
        bitmap.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> "DISPLAY_P3"
        else -> "OTHER"
    }

    private fun sourceGeometryMatches(width: Int, height: Int) =
        deviceConfig?.acceptsGeometry(width, height) ?: (width == 1080 && height == 2280)

    private fun contentState(real: HarnessAccessibilityService): String {
        val root = real.rootInActiveWindow ?: return "UNCONFIRMED"
        val pending = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>(); var visible = 0; var blocked = false
        try {
            if (root.packageName?.toString() != targetPackage) return "UNCONFIRMED"
            pending.add(root)
            while (pending.isNotEmpty() && visible < 2048) {
                val node = pending.removeLast()
                try {
                    if (!node.isVisibleToUser) continue
                    val words = listOf(node.text, node.contentDescription).map { it?.toString()?.lowercase().orEmpty() }
                    if (words.any { t -> listOf("you're offline", "no internet", "connect to the internet", "无法连接", "检查网络").any(t::contains) }) blocked = true
                    visible++
                    for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
                } finally { if (node !== root) node.recycle() }
            }
            return if (blocked) "BLOCKED_PAGE" else if (visible >= 8) "APP_CONTENT" else "UNCONFIRMED"
        } finally { pending.forEach { if (it !== root) it.recycle() }; root.recycle() }
    }

    private enum class Group(val pkg: String) {
        YOUTUBE("com.google.android.youtube"), CLOCK("com.google.android.deskclock"), CALCULATOR("com.google.android.calculator");
        fun launch(pm: android.content.pm.PackageManager, target: String = pkg): Intent? = if (this == YOUTUBE) Intent(Intent.ACTION_VIEW,
            Uri.parse("https://www.youtube.com/results?search_query=nature+documentary")).setPackage(target)
            else pm.getLaunchIntentForPackage(target)
    }
    private class WipingOutput : ByteArrayOutputStream() { override fun close() { buf.fill(0); reset(); super.close() } }
    private class Failure(val code: String) : Exception()
    private companion object {
        val BLOCKED = setOf("DEFAULT_POLICY_CHANGED", "APP_NOT_AUTHORIZED", "SERVICE_UNAVAILABLE", "SERVICE_NOT_IDLE", "DEVICE_LOCKED",
            "COMPETING_SERVICE", "SENSITIVE_PAGE_VISIBLE", "DIAGNOSTIC_BUSY", "STOP_ENTRY_UNAVAILABLE", "APP_NOT_INSTALLED", "APP_NOT_READY",
            "APP_CONTENT_BLOCKED", "RECORDER_BUSY")
        fun fail(code: String): Nothing = throw Failure(code)
    }
    override fun onDestroy() { stop(); lifetime.cancel(); super.onDestroy() }
}

internal object RealVisualRoundPlan {
    const val VERSION = "0.12.4-REAL-VISUAL-ROUND"
    fun trials(scope: String): List<VisualRoundTrial> = when (scope) {
        "SOURCE_READY" -> VisualRoundAbPlan.trials()
        "LIVE_CAPTURE" -> listOf(VisualRoundTrial(1, "MEASURED", 1, 1, "A"), VisualRoundTrial(2, "MEASURED", 1, 1, "B"),
            VisualRoundTrial(3, "MEASURED", 1, 2, "B"), VisualRoundTrial(4, "MEASURED", 1, 2, "A"))
        else -> throw IllegalArgumentException("INVALID_SCOPE")
    }
}
