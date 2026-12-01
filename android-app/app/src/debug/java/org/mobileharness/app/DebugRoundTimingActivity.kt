package org.mobileharness.app

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import org.mobileharness.app.platform.ForegroundStabilityGate
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PlatformDiagnosticObserver
import org.mobileharness.app.platform.PngEncodingMode
import org.mobileharness.app.platform.PngEncodingRoute
import org.mobileharness.app.storage.AuthorizedAppsStore
import org.mobileharness.app.verification.DeviceVerification
import org.mobileharness.app.verification.RoundTimingCalibration
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** DUMP-only endpoint diagnosis. The diagnostic retains no frame, request, reply or input arguments. */
class DebugRoundTimingActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private lateinit var label: TextView
    private var kind = Kind.CALIBRATION
    private var selected = ProbeApp.NONE
    private var deviceConfig: MeasurementDeviceConfig? = null
    private val targetPackage: String get() = deviceConfig?.targetPackage ?: selected.pkg
    @Volatile private var profileSourcesSeen = 0
    @Volatile private var profileSourceInvalid = false
    private var mode = Mode.NONE
    private var singleTurn = false
    private var pngMode = PngEncodingMode.SYSTEM_BASELINE
    private var wrongPngRoute = false
    private var controls: ProbeControls? = null
    private val collecting = AtomicBoolean()
    private val userStopped = AtomicBoolean()
    private val pngStarted = AtomicInteger()
    private val pngReleased = AtomicInteger()
    private val bodyCreated = AtomicInteger()
    private val bodyCleared = AtomicInteger()
    private val workersStarted = AtomicInteger()
    private val workersCleaned = AtomicInteger()
    private val transportActive = AtomicInteger()
    private var guiCalls = 0
    private var guiUsed = 0
    private var plannerCalls = 0
    private var captures = 0
    private var captureAttempts = 0
    private var errors = 0
    private var recoveries = 0
    private var lastError = "NONE"
    private var lastTransport = "NONE"
    private var lastHttp: Int? = null
    private var terminalReason = "NONE"
    private var controlsRestored = false
    private var cleanupUncertain = false
    private var observerRestored = false
    private var ownersRetired = false
    private var recorderRemoved = true
    private var origin = 0L
    private var elapsedNs = 0L
    private var processCpuStart: Long? = null
    private var processCpuMs: Long? = null
    private var recorder: MeasurementRecorder? = null
    private var trace: RoundStageTrace? = null
    private var markerSnapshot: MeasurementSnapshot? = null
    private var cpuSnapshot: RoundStageSnapshot? = null
    private var calibration: JSONObject? = null
    private val rounds = ArrayList<RoundRow>(64)
    private var current: RoundRow? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32)
            label = TextView(this@DebugRoundTimingActivity).apply { text = "Round timing diagnostic"; textSize = 18f }
            addView(label)
            addView(Button(this@DebugRoundTimingActivity).apply { text = "Stop diagnostic"; setOnClickListener { stop() } })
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
        if (job?.isCompleted == false || cleanupUncertain) return
        kind = Kind.entries.firstOrNull { it.name == intent.getStringExtra("kind") } ?: return
        selected = ProbeApp.entries.firstOrNull { it.name == intent.getStringExtra("app") } ?: return
        mode = Mode.entries.firstOrNull { it.name == intent.getStringExtra("mode") } ?: return
        singleTurn = intent.getBooleanExtra("single_turn", false)
        pngMode = intent.getStringExtra("png")?.let { value ->
            PngEncodingMode.entries.firstOrNull { it.name == value } ?: return
        } ?: PngEncodingMode.SYSTEM_BASELINE
        wrongPngRoute = false
        listOf(pngStarted, pngReleased, bodyCreated, bodyCleared, workersStarted, workersCleaned, transportActive).forEach { it.set(0) }
        guiCalls = 0; guiUsed = 0; plannerCalls = 0; captures = 0; captureAttempts = 0; errors = 0; recoveries = 0
        lastError = "NONE"; lastTransport = "NONE"; lastHttp = null; terminalReason = "NONE"
        controlsRestored = false; observerRestored = false; ownersRetired = false; recorderRemoved = true
        origin = 0L; elapsedNs = 0; processCpuStart = null; processCpuMs = null
        recorder = null; trace = null; markerSnapshot = null; cpuSnapshot = null; calibration = null
        collecting.set(false); userStopped.set(false); rounds.clear(); current = null
        deviceConfig = null; profileSourcesSeen = 0; profileSourceInvalid = false
        try {
            deviceConfig = MeasurementDeviceConfig.from(intent)
            if (deviceConfig != null && kind != Kind.REAL) throw IllegalArgumentException()
        } catch (_: Exception) { deviceConfig = null; write("FAIL", "FINISHED", "INVALID_ARGUMENT"); return }
        write("RUNNING", "STARTING", "PENDING")
        job = scope.launch { execute() }
    }

    private fun stop() {
        if (job?.isCompleted != false) return
        userStopped.set(true)
        closeMetrics() // The stop boundary wins before any subsequent client work or human activity.
        controls?.stop()
        job?.cancel()
    }

    private fun now(): Long = (System.nanoTime() - origin).coerceAtLeast(0)
    private fun beginMetrics() {
        origin = System.nanoTime()
        if (mode == Mode.CPU) trace = RoundStageTrace(origin, cpuClock = { Debug.threadCpuTimeNanos() },
            threadIdentity = { Thread.currentThread().id })
        if (mode != Mode.NONE) {
            val value = MeasurementRecorder(capacity = 4096, trace = trace)
            if (!PerformanceMarkers.install(value)) fail("RECORDER_BUSY")
            recorder = value; recorderRemoved = false
        }
        processCpuStart = runCatching { Process.getElapsedCpuTime() }.getOrNull()
        collecting.set(true)
    }

    private fun closeMetrics() {
        if (collecting.getAndSet(false)) {
            elapsedNs = now()
            val end = runCatching { Process.getElapsedCpuTime() }.getOrNull()
            processCpuMs = processCpuStart?.let { start -> end?.takeIf { it >= start }?.minus(start) }
        }
        trace?.close()
        recorder?.let { PerformanceMarkers.remove(it) }
        recorderRemoved = true
    }

    private val observer = object : PlatformDiagnosticObserver {
        override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
            deviceConfig?.let { config ->
                val color = when {
                    source.colorSpace?.isSrgb == true -> "SRGB"
                    source.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> "DISPLAY_P3"
                    else -> "OTHER"
                }
                profileSourcesSeen++
                if (!config.acceptsSource(source.width, source.height, color)) profileSourceInvalid = true
            }
        }
        override fun pngEncodingStarted() { pngStarted.incrementAndGet() }
        override fun screenshotResourcesReleased() { pngReleased.incrementAndGet() }
        override fun pngEncodingSelected(route: PngEncodingRoute) {
            if (kind == Kind.REAL && route != if (pngMode == PngEncodingMode.SYSTEM_BASELINE)
                    PngEncodingRoute.SYSTEM_BASELINE else PngEncodingRoute.FAST_LOSSLESS) wrongPngRoute = true
        }
    }

    private val lifecycle = object : PreparationLifecycleObserver {
        override fun started(control: PreparationControl, role: PreparationRole) { workersStarted.incrementAndGet() }
        override fun workerCleaned(control: PreparationControl) { workersCleaned.incrementAndGet() }
        override fun bodyCreated(control: PreparationControl) { bodyCreated.incrementAndGet() }
        override fun bodyCleared(control: PreparationControl) { bodyCleared.incrementAndGet() }
    }

    private suspend fun execute() {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            write("BLOCKED", "FINISHED", "VERIFICATION_ALREADY_RUNNING"); return
        }
        var real: HarnessAccessibilityService? = null
        var previous: RuntimeControls? = null
        var previousObserver: PlatformDiagnosticObserver? = null
        var previousPngMode: PngEncodingMode? = null
        var ownerScope: CoroutineScope? = null
        var coordinator: Coordinator? = null
        var gateway: QwenGateway? = null
        var owned: ProbeControls? = null
        var acquired = false
        var status = "FAIL"
        var code = "CYCLE_FAILURE"
        val done = CompletableDeferred<Unit>()
        try {
            val application = application as HarnessApplication
            if (PreparationDefaults.productionMode != PreparationMode.PIPELINED || (singleTurn && kind != Kind.REAL) ||
                (kind == Kind.CALIBRATION && (selected != ProbeApp.NONE || mode != Mode.NONE)) ||
                (kind == Kind.SYNTHETIC && selected !in setOf(ProbeApp.YOUTUBE, ProbeApp.CLOCK)) ||
                (kind == Kind.REAL && selected !in setOf(ProbeApp.CLOCK, ProbeApp.CALCULATOR))) fail("INVALID_ARGUMENT")
            val service = HarnessAccessibilityService.instance?.takeIf { it.connected } ?: fail("SERVICE_UNAVAILABLE")
            real = service
            if (service.controls !== application.runtime || application.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || service.inputInFlight) fail("SERVICE_NOT_IDLE")
            if (!service.readiness.value.unlocked) fail("DEVICE_LOCKED")
            if (service.competingServiceEnabled) fail("COMPETING_SERVICE")
            if (service.diagnosticObserver != null || service.diagnosticPngMode != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
            if (!service.overlayStopAvailable && !service.notificationControlAvailable) fail("STOP_ENTRY_UNAVAILABLE")
            val allowed = withContext(Dispatchers.IO) { AuthorizedAppsStore(application).load() }
            if (kind != Kind.CALIBRATION && targetPackage !in allowed) fail("APP_NOT_AUTHORIZED")
            if (kind != Kind.CALIBRATION && packageManager.getLaunchIntentForPackage(targetPackage) == null) fail("APP_NOT_INSTALLED")
            val profiles = if (kind == Kind.REAL) withContext(Dispatchers.IO) {
                if (!application.profiles.hasKey("gui")) fail("GUI_NOT_CONFIGURED")
                if (!application.profiles.hasKey("planner")) fail("PLANNER_NOT_CONFIGURED")
                application.profiles.metadata("gui") to application.profiles.metadata("planner")
            } else ModelProfile("https://example.invalid/v1", "fixed-diagnostic", "unused", "fixed-diagnostic").let { it to it }
            if (kind == Kind.REAL && !networkAvailable()) fail("NETWORK_UNAVAILABLE")

            val temporaryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            ownerScope = temporaryScope
            val phone = ProbePhone(service, done)
            // Ordinary execution reuses its client. Preserve that behavior across planned real runs.
            val network = if (kind == Kind.REAL) sharedNetwork else null
            val transport = object : ModelTransport {
                override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                    currentCoroutineContext().ensureActive()
                    val row = current
                    if (collecting.get()) { row?.httpStart = now(); row?.bodyBytes = body.size.toLong() }
                    transportActive.incrementAndGet()
                    try {
                        return if (network != null) network.exchange(endpoint, key, body)
                            else fixedReply(guiCalls).toByteArray(Charsets.UTF_8)
                    } finally {
                        if (collecting.get()) row?.httpEnd = now()
                        transportActive.decrementAndGet()
                    }
                }
                override fun cancelAll() { network?.cancelAll() }
            }
            val model = QwenGateway(
                { name -> assets.open(PromptBundles.assetPath("1.1.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
                transport,
                { name -> assets.open(PromptBundles.assetPath("1.2.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
                preparationMode = PreparationDefaults.productionMode, preparationLifecycleObserver = lifecycle,
                keyResolver = if (kind == Kind.REAL) application.profiles::keyFor else { profile -> profile.apiKey },
            )
            gateway = model
            val countedGateway = object : ModelGateway {
                override suspend fun prepareGui(context: GuiContext) {
                    val row = current
                    if (collecting.get()) row?.prepareStart = now()
                    model.prepareGui(context)
                    if (collecting.get()) row?.prepared = now()
                }
                override suspend fun gui(context: GuiContext): GuiReply {
                    guiCalls++
                    val row = current
                    if (collecting.get()) row?.guiStart = now()
                    return model.gui(context).also { if (collecting.get()) row?.replyReady = now() }
                }
                override suspend fun preparePlanner(context: PlannerContext) = model.preparePlanner(context)
                override suspend fun planner(context: PlannerContext): PlannerDecision {
                    plannerCalls++
                    return model.planner(context)
                }
                override fun cancelAll() = model.cancelAll()
            }
            val delegate: AuditSink = if (kind == Kind.REAL && !singleTurn) application.audit else NO_AUDIT
            val audit = object : AuditSink {
                override fun begin(sessionId: String, options: SessionOptions) = delegate.begin(sessionId, options)
                override fun event(event: String, data: Map<String, Any?>) {
                    delegate.event(event, data)
                    if (!collecting.get()) return
                    when (event) {
                        "action" -> current?.let { row ->
                            row.action = (data["action_type"] as? String)?.takeIf { it in ACTION_TYPES } ?: "NONE"
                            row.result = (data["result"] as? String)?.takeIf { it in RESULTS } ?: "NONE"
                            row.outcome = (data["declared_outcome"] as? String)?.takeIf { it in setOf("completed", "unable") } ?: "NONE"
                            row.actionEnd = now()
                        }
                        "error" -> {
                            errors++
                            lastError = (data["code"] as? String)?.takeIf { it in ERROR_CODES } ?: "OTHER"
                            lastTransport = (data["transport_reason"] as? String)?.takeIf { it in TRANSPORT_CODES } ?: "NONE"
                            lastHttp = (data["http_status"] as? Int)?.takeIf { it in 100..599 }
                        }
                        "recovery" -> if (data["status"] == "scheduled") recoveries++
                        "session_ended" -> terminalReason = (data["reason"] as? String)?.takeIf { it in TERMINAL_REASONS } ?: "NONE"
                    }
                }
            }
            val runtime = Coordinator(temporaryScope, countedGateway, phone, audit)
            coordinator = runtime
            val temporary = ProbeControls(service, if (kind == Kind.CALIBRATION) null else runtime)
            owned = temporary; phone.owner = temporary
            if (HarnessAccessibilityService.instance !== service || !service.connected || service.controls !== application.runtime ||
                application.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || service.inputInFlight) fail("SERVICE_NOT_IDLE")
            previous = service.controls; previousObserver = service.diagnosticObserver; previousPngMode = service.diagnosticPngMode
            service.controls = temporary; controls = temporary; acquired = true
            service.diagnosticObserver = observer
            if (kind == Kind.REAL) service.diagnosticPngMode = pngMode
            service.setCaptureEnabled(false); service.showState(temporary.snapshot.value)

            if (kind == Kind.CALIBRATION) {
                write("RUNNING", "RUNNING", "PENDING")
                beginMetrics()
                calibration = RoundTimingCalibration.run()
                status = if (calibration?.optString("status") == "PASS") "PASS" else "FAIL"
                code = if (status == "PASS") "OK" else "CYCLE_FAILURE"
            } else {
                val initial: String
                val home: String
                if (kind == Kind.REAL && !singleTurn) {
                    val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    val target = packageManager.resolveActivity(launch, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: fail("HOME_UNAVAILABLE")
                    val candidates = packageManager.queryIntentActivities(launch, PackageManager.MATCH_DEFAULT_ONLY)
                    if (!target.enabled || !target.exported || !target.applicationInfo.enabled ||
                        candidates.none { it.activityInfo.packageName == target.packageName && it.activityInfo.name == target.name }) fail("HOME_UNAVAILABLE")
                    launch.component = ComponentName(target.packageName, target.name); launch.selector = null
                    startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    initial = target.packageName; home = target.packageName
                } else {
                    val launch = selected.launch(packageManager, targetPackage) ?: fail("APP_NOT_INSTALLED")
                    startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    initial = targetPackage; home = ""
                }
                val stable = ForegroundStabilityGate()
                if (withTimeoutOrNull(10_000) {
                    while (true) {
                        temporary.requireOwner()
                        if (!service.readiness.value.unlocked) fail("DEVICE_LOCKED")
                        if (stable.sample(service.isInitialAppForeground(initial), SystemClock.uptimeMillis())) break
                        delay(100)
                    }
                    true
                } != true) fail(if (kind == Kind.REAL) "HOME_NOT_READY" else "APP_NOT_READY")
                if (kind == Kind.SYNTHETIC || singleTurn) delay(if (selected == ProbeApp.YOUTUBE) 5_000 else 800)
                write("RUNNING", "RUNNING", "PENDING")
                beginMetrics()
                val task = if (singleTurn) {
                    "Observe the current authorized ${selected.label} screen only. Do not tap, type, navigate, wait, or change content. " +
                        "Finish completed if the authorized App is visible; otherwise finish unable."
                } else if (kind == Kind.REAL) {
                    if (selected == ProbeApp.CLOCK) RealTaskProbeCase.CLOCK_READONLY.task else RealTaskProbeCase.CALCULATOR_READONLY.task
                } else "Observe the current authorized App only. Wait for refresh; do not interact with content."
                runtime.start(SessionOptions(task, initial, setOf(targetPackage), !singleTurn, budget(), profiles.first, profiles.second,
                    if (kind == Kind.REAL && !singleTurn) StartMode.HOME_AUTO else StartMode.SELECTED_APP, home,
                    if (kind == Kind.REAL) mapOf(targetPackage to selected.label) else emptyMap(), automaticRecovery = !singleTurn))
                if (withTimeoutOrNull(240_000) { done.await(); true } != true) fail("CYCLE_TIMEOUT")
                if (userStopped.get()) throw CancellationException()
                val countsMatch = if (kind == Kind.SYNTHETIC)
                    guiCalls == SYNTHETIC_STEPS && guiUsed == SYNTHETIC_STEPS && captures == SYNTHETIC_STEPS &&
                        captureAttempts == SYNTHETIC_STEPS && errors == 0 && recoveries == 0
                    else guiCalls > 0 && captures > 0 && terminalReason != "NONE"
                status = if (countsMatch) "PASS" else "FAIL"
                code = if (countsMatch) "OK" else if (errors > 0) "DEVICE_OR_RUNTIME_ERROR" else "COUNTS_MISMATCH"
            }
        } catch (_: CancellationException) {
            status = "CANCELLED"; code = if (userStopped.get()) "USER_STOP" else "CANCELLED"
        } catch (failure: ProbeFailure) {
            code = failure.code; status = if (code in BLOCKED_CODES) "BLOCKED" else "FAIL"
        } catch (_: Exception) { status = "FAIL"; code = "CYCLE_FAILURE" }
        finally {
            withContext(NonCancellable) {
                if (owned?.owns() == true) real?.setCaptureEnabled(false)
                coordinator?.stop(); gateway?.cancelAll()
                ownersRetired = if (!acquired) {
                    ownerScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                    pngReleased.get() >= pngStarted.get() && bodyCreated.get() == bodyCleared.get() &&
                        workersStarted.get() == workersCleaned.get() && transportActive.get() == 0
                } else withTimeoutOrNull(12_000) {
                    while (real?.inputInFlight == true || coordinator?.snapshot?.value?.state !in setOf(null, RunState.IDLE, RunState.ENDED)) delay(20)
                    ownerScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                    while (pngReleased.get() < pngStarted.get() || bodyCreated.get() != bodyCleared.get() ||
                        workersStarted.get() != workersCleaned.get() || transportActive.get() != 0) delay(20)
                    true
                } == true
                closeMetrics()
                markerSnapshot = recorder?.snapshot()
                cpuSnapshot = trace?.snapshot()
                if (status == "PASS" && (markerSnapshot?.let { it.dropped + it.incomplete + it.errors > 0 } == true ||
                        cpuSnapshot?.let { it.dropped + it.incomplete + it.errors > 0 } == true || plannerCalls != 0 ||
                        pngStarted.get() != pngReleased.get() || wrongPngRoute)) {
                    status = "FAIL"; code = "COUNTS_MISMATCH"
                }
                val service = real
                if (!acquired) { controlsRestored = true; observerRestored = true }
                else if (service != null && ownersRetired && owned?.owns() == true) {
                    service.setCaptureEnabled(false); service.configureSession(null)
                    if (service.diagnosticObserver === observer) service.diagnosticObserver = previousObserver
                    service.diagnosticPngMode = previousPngMode
                    observerRestored = service.diagnosticObserver === previousObserver && service.diagnosticPngMode == previousPngMode
                    service.controls = previous; previous?.let { service.showState(it.snapshot.value) }
                    controlsRestored = service.controls === previous
                }
                controls = null
                if (acquired && (!ownersRetired || !controlsRestored || !observerRestored)) {
                    cleanupUncertain = true; status = "UNCERTAIN"; code = "CLEANUP_UNCONFIRMED"
                }
                if (!acquired || (ownersRetired && controlsRestored && observerRestored)) DeviceVerification.RUNNING.set(false)
                write(status, "FINISHED", code)
            }
        }
    }

    private inner class ProbePhone(private val real: HarnessAccessibilityService, private val done: CompletableDeferred<Unit>) : PhonePort {
        lateinit var owner: ProbeControls
        private var previousFrameId: String? = null
        override val connected get() = real.connected && HarnessAccessibilityService.instance === real
        override val inputInFlight get() = real.inputInFlight
        override fun configureSession(options: SessionOptions?) {
            if (options == null) { if (owner.owns()) real.configureSession(null); return }
            owner.requireOwner()
            if (options.authorizedPackages != setOf(targetPackage)) fail("OWNER_CHANGED")
            real.configureSession(options)
        }
        override fun setCaptureEnabled(enabled: Boolean) { if (owner.owns()) real.setCaptureEnabled(enabled && !userStopped.get()) }
        override suspend fun observe(): ScreenFrame {
            owner.requireOwner()
            if (rounds.size >= 512) fail("COUNTS_MISMATCH")
            val row = RoundRow(rounds.size + 1, now())
            rounds.add(row); current = row; captureAttempts++
            return real.observe().also { frame ->
                if (deviceConfig != null && (profileSourceInvalid || profileSourcesSeen != captureAttempts ||
                        !checkNotNull(deviceConfig).acceptsGeometry(frame.width, frame.height))) {
                    frame.png.fill(0); fail("COUNTS_MISMATCH")
                }
                owner.requireOwner()
                if (frame.id == previousFrameId) throw RunFailure("DEVICE", "SCREENSHOT_FAILED")
                previousFrameId = frame.id
                captures++
                if (collecting.get()) { row.frameReady = now(); row.pngBytes = frame.png.size.toLong() }
            }
        }
        override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
            if (kind != Kind.REAL || singleTurn) fail("UNEXPECTED_NATIVE_INPUT")
            owner.requireOwner()
            val row = current
            if (collecting.get()) row?.nativeStart = now()
            return try { real.perform(action, frame, allowedPackages, canDispatch) }
            finally { if (collecting.get()) row?.nativeEnd = now() }
        }
        override fun showState(snapshot: RunSnapshot) {
            guiUsed = snapshot.guiUsed
            if (owner.owns()) real.showState(snapshot)
            if (snapshot.state in setOf(RunState.ENDED, RunState.BLOCKED, RunState.UNCERTAIN)) done.complete(Unit)
        }
    }

    private inner class ProbeControls(private val real: HarnessAccessibilityService, private val runtime: Coordinator?) : RuntimeControls {
        private val calibrationState = MutableStateFlow(RunSnapshot(state = RunState.AUTO))
        override val snapshot: StateFlow<RunSnapshot> get() = runtime?.snapshot ?: calibrationState
        fun owns() = HarnessAccessibilityService.instance === real && real.connected && real.controls === this
        fun requireOwner() { if (!owns() || userStopped.get()) fail("OWNER_CHANGED") }
        override fun start(options: SessionOptions) = stop()
        override fun takeover() = stop()
        override fun giveBack() = stop()
        override fun retry() = stop()
        override fun recheck() = Unit
        override fun environmentUnavailable(code: String) = stop()
        override fun stop() {
            userStopped.set(true); closeMetrics()
            if (owns()) real.setCaptureEnabled(false)
            runtime?.stop(); job?.cancel()
        }
    }

    /** Main-confined scalars only. Missing endpoints remain null and preserve partial attempts. */
    private class RoundRow(val seq: Int, val observeStart: Long) {
        var frameReady: Long? = null; var prepareStart: Long? = null; var prepared: Long? = null
        var guiStart: Long? = null; var httpStart: Long? = null; var httpEnd: Long? = null
        var replyReady: Long? = null; var actionEnd: Long? = null
        var nativeStart: Long? = null; var nativeEnd: Long? = null
        var pngBytes: Long? = null; var bodyBytes: Long? = null
        var action = "NONE"; var result = "NONE"; var outcome = "NONE"
        fun json() = JSONObject().put("seq", seq).put("observe_start_ns", observeStart)
            .put("frame_ready_ns", frameReady ?: JSONObject.NULL).put("prepare_start_ns", prepareStart ?: JSONObject.NULL)
            .put("prepared_ns", prepared ?: JSONObject.NULL).put("gui_start_ns", guiStart ?: JSONObject.NULL)
            .put("http_start_ns", httpStart ?: JSONObject.NULL).put("http_end_ns", httpEnd ?: JSONObject.NULL)
            .put("reply_ready_ns", replyReady ?: JSONObject.NULL).put("action_end_ns", actionEnd ?: JSONObject.NULL)
            .put("native_start_ns", nativeStart ?: JSONObject.NULL).put("native_end_ns", nativeEnd ?: JSONObject.NULL)
            .put("png_bytes", pngBytes ?: JSONObject.NULL).put("body_bytes", bodyBytes ?: JSONObject.NULL)
            .put("action", action).put("result", result).put("outcome", outcome)
            .put("complete", listOf(frameReady, prepareStart, prepared, guiStart, httpStart, httpEnd, replyReady, actionEnd).all { it != null } && action != "NONE" && result != "NONE")
    }

    private fun write(status: String, stage: String, code: String) {
        val rowJson = JSONArray()
        val traceJson = JSONArray()
        // No snapshot/formatting during the measured window; only terminal data is expanded.
        if (stage == "FINISHED") {
            rounds.forEach { rowJson.put(it.json()) }
            cpuSnapshot?.records?.forEach { row -> traceJson.put(JSONObject().put("seq", row.seq).put("stage", row.stage.name)
                .put("start_ns", row.startOffsetNs).put("end_ns", row.endOffsetNs).put("wall_ns", row.wallNs)
                .put("cpu_ns", row.cpuNs ?: JSONObject.NULL).put("cpu_valid", row.cpuValid)) }
        }
        fun health(dropped: Int, incomplete: Int, errors: Int) = JSONObject().put("dropped", dropped).put("incomplete", incomplete).put("errors", errors)
        val marker = markerSnapshot
        val cpu = cpuSnapshot
        val payload = JSONObject().put("version", VERSION).put("kind", kind.name).put("app", selected.name).put("mode", mode.name)
            .put("status", status).put("stage", stage).put("code", code).put("production_mode", PreparationDefaults.productionMode.name)
            .put("rounds", rowJson).put("trace", traceJson)
            .put("marker_health", health(marker?.dropped ?: 0, marker?.incomplete ?: 0, marker?.errors ?: 0))
            .put("cpu_health", health(cpu?.dropped ?: 0, cpu?.incomplete ?: 0, cpu?.errors ?: 0))
            .put("calibration", calibration ?: JSONObject.NULL)
            .put("gui_calls", guiCalls).put("gui_used", guiUsed).put("planner_calls", plannerCalls)
            .put("captures", captures).put("capture_attempts", captureAttempts).put("png_started", pngStarted.get()).put("png_released", pngReleased.get())
            .put("body_created", bodyCreated.get()).put("body_cleared", bodyCleared.get()).put("workers_started", workersStarted.get()).put("workers_cleaned", workersCleaned.get())
            .put("errors", errors).put("recoveries", recoveries).put("last_error", lastError).put("last_transport_reason", lastTransport)
            .put("last_http_status", lastHttp ?: JSONObject.NULL).put("terminal_reason", terminalReason)
            .put("process_cpu_ms", processCpuMs ?: JSONObject.NULL).put("elapsed_ns", elapsedNs)
            .put("controls_restored", controlsRestored).put("observer_restored", observerRestored).put("recorder_removed", recorderRemoved)
            .put("owners_retired", ownersRetired).put("user_stopped", userStopped.get())
        deviceConfig?.appendTo(payload)
        val file = AtomicFile(File(noBackupFilesDir, "round-timing.json"))
        val stream = file.startWrite()
        try { stream.write(payload.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (_: Exception) { file.failWrite(stream) }
        label.text = "Round timing · ${kind.name}\n$stage · $status"
    }

    private fun budget() = if (singleTurn) 1 else if (kind == Kind.SYNTHETIC) SYNTHETIC_STEPS else if (selected == ProbeApp.CLOCK) 8 else 12
    private fun networkAvailable(): Boolean {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val active = connectivity.activeNetwork ?: return false
        return connectivity.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
    private enum class Kind { CALIBRATION, SYNTHETIC, REAL }
    private enum class Mode { NONE, WALL, CPU }
    private enum class ProbeApp(val pkg: String, val label: String) {
        NONE("", ""), YOUTUBE("com.google.android.youtube", "YouTube"), CLOCK("com.google.android.deskclock", "Clock"), CALCULATOR("com.google.android.calculator", "Calculator");
        fun launch(pm: PackageManager, target: String = pkg): Intent? = when (this) {
            YOUTUBE -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=nature+documentary")).setPackage(target)
            NONE -> null
            else -> pm.getLaunchIntentForPackage(target)
        }?.takeIf { it.resolveActivity(pm) != null }
    }
    private class ProbeFailure(val code: String) : Exception()
    private companion object {
        const val VERSION = "0.11.0-ROUND"
        const val SYNTHETIC_STEPS = 12
        val sharedNetwork by lazy { OkHttpModelTransport() }
        val NO_AUDIT = object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) = Unit
            override fun event(event: String, data: Map<String, Any?>) = Unit
        }
        val ACTION_TYPES = setOf("tap", "long_press", "swipe", "input_text", "press_key", "launch_app", "wait", "finish")
        val RESULTS = setOf("completed", "device_error", "unknown", "cancelled", "rejected")
        val TERMINAL_REASONS = setOf("model_declared_complete", "model_unable", "budget_exhausted", "runtime_failure", "user_stop", "interrupted")
        val ERROR_CODES = setOf("TRANSPORT_ERROR", "API_ERROR", "INVALID_OUTPUT", "AUTHORIZATION_UNAVAILABLE", "SCREENSHOT_FAILED",
            "INPUT_FAILED", "INPUT_STATUS_UNKNOWN", "SERVICE_DISCONNECTED", "INVALID_STATE", "PAUSE_UNCONFIRMED", "STOP_ENTRY_UNAVAILABLE", "OBSERVATION_UNAVAILABLE")
        val TRANSPORT_CODES = setOf("DNS_FAILURE", "TLS_HANDSHAKE_FAILED", "TLS_PEER_UNVERIFIED", "TIMEOUT", "CONNECT_FAILED", "REQUEST_REPLAY_BLOCKED", "NETWORK_IO")
        val BLOCKED_CODES = setOf("VERIFICATION_ALREADY_RUNNING", "APP_NOT_AUTHORIZED", "APP_NOT_INSTALLED", "APP_NOT_READY",
            "SERVICE_UNAVAILABLE", "SERVICE_NOT_IDLE", "DEVICE_LOCKED", "COMPETING_SERVICE", "DIAGNOSTIC_OBSERVER_BUSY", "STOP_ENTRY_UNAVAILABLE",
            "NETWORK_UNAVAILABLE", "GUI_NOT_CONFIGURED", "PLANNER_NOT_CONFIGURED", "HOME_UNAVAILABLE", "HOME_NOT_READY", "RECORDER_BUSY", "INVALID_ARGUMENT")
        fun fail(code: String): Nothing = throw ProbeFailure(code)
        fun fixedReply(step: Int): String {
            val name = if (step < SYNTHETIC_STEPS) "wait" else "finish"
            val args = if (step < SYNTHETIC_STEPS) "{\"duration_ms\":1000}" else "{\"outcome\":\"unable\",\"message\":\"Diagnostic complete\"}"
            return "{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"fixed-$step\",\"type\":\"function\",\"function\":{\"name\":\"$name\",\"arguments\":${JSONObject.quote(args)}}}]}}]}"
        }
    }
    override fun onDestroy() { stop(); scope.cancel(); super.onDestroy() }
}
