package org.mobileharness.app

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.core.*
import org.mobileharness.app.measurement.VisualMemoryRssSampler
import org.mobileharness.app.measurement.VisualMemoryStage
import org.mobileharness.app.measurement.VisualMemoryStats
import org.mobileharness.app.model.ModelTransport
import org.mobileharness.app.model.PreparationMode
import org.mobileharness.app.model.PromptBundles
import org.mobileharness.app.model.QwenGateway
import org.mobileharness.app.platform.ForegroundStabilityGate
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PlatformDiagnosticObserver
import org.mobileharness.app.storage.AuthorizedAppsStore
import org.mobileharness.app.verification.DeviceVerification
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** DUMP-only diagnostic. Thirty new screenshots; normal Coordinator ownership; no image history. */
class DebugVisualMemoryCycleActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var controls: CycleControls? = null
    private lateinit var label: TextView
    private var selected = CycleApp.YOUTUBE
    private var sampled = true
    private var stats = VisualMemoryStats()
    private var sampler: VisualMemoryRssSampler? = null
    private var samplerResult = JSONObject()
    private var naturalAfter = JSONObject()
    private var diagnosticGcAfter = JSONObject()
    private val samples = CopyOnWriteArrayList<JSONObject>()
    private val userStopped = AtomicBoolean()
    private val collecting = AtomicBoolean()
    private val guiCalls = AtomicInteger()
    private val guiUsed = AtomicInteger()
    private val plannerCalls = AtomicInteger()
    private val captureAttempts = AtomicInteger()
    private val captures = AtomicInteger()
    private val pngStarted = AtomicInteger()
    private val pngReleased = AtomicInteger()
    private val nativeInputCalls = AtomicInteger()
    private val errors = AtomicInteger()
    private val recoveries = AtomicInteger()
    private val activeBodies = AtomicInteger()
    private val maxActiveBodies = AtomicInteger()
    private val maxPngBytes = AtomicLong()
    private val maxBodyBytes = AtomicLong()
    private var lastError = "NONE"
    private var controlsRestored = false
    private var observerRestored = false
    private var ownersRetired = false
    private var freshFrames = true
    private var startedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32)
            label = TextView(this@DebugVisualMemoryCycleActivity).apply { text = "Visual memory cycle diagnostic"; textSize = 18f }
            addView(label)
            addView(Button(this@DebugVisualMemoryCycleActivity).apply { text = "Stop measurement"; setOnClickListener { stop() } })
        })
        if (intent.getStringExtra("command") == "run") start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        when (intent.getStringExtra("command")) {
            "stop" -> stop()
            "run" -> if (job?.isActive != true) start()
        }
    }

    private fun start() {
        if (job?.isActive == true) return
        selected = CycleApp.entries.firstOrNull { it.name == intent.getStringExtra("app") } ?: return
        sampled = intent.getBooleanExtra("sampling", true)
        listOf(guiCalls, guiUsed, plannerCalls, captureAttempts, captures, pngStarted, pngReleased,
            nativeInputCalls, errors, recoveries, activeBodies, maxActiveBodies).forEach { it.set(0) }
        maxPngBytes.set(0); maxBodyBytes.set(0); lastError = "NONE"
        controlsRestored = false; observerRestored = false; ownersRetired = false; freshFrames = true
        userStopped.set(false); collecting.set(false); samples.clear()
        samplerResult = emptySampler(); naturalAfter = JSONObject(); diagnosticGcAfter = JSONObject()
        stats = VisualMemoryStats(); startedAt = SystemClock.elapsedRealtime()
        write("RUNNING", "STARTING", "PENDING")
        job = scope.launch(Dispatchers.Default) { runCycle(selected) }
    }

    private fun stop() {
        if (job?.isActive != true) return
        userStopped.set(true)
        collecting.set(false) // No further memory/image-derived sampling after user intervention.
        controls?.stop()
        job?.cancel()
    }

    private fun sampledStep(step: Int) = step == 1 || step % 5 == 0 || step == STEPS
    @Synchronized private fun sample(stage: VisualMemoryStage, step: Int, bitmapBytes: Long? = null, endpoint: Boolean = false) {
        if (!collecting.get() || userStopped.get() || (!endpoint && (!sampled || !sampledStep(step)))) return
        val memory = stats.snapshot(stage, bitmapBytes)
        if (collecting.get() && !userStopped.get()) samples.add(JSONObject().put("step", step).put("stage", stage.name).put("memory", memory))
    }

    private val observer = object : PlatformDiagnosticObserver {
        override fun pngEncodingStarted() {
            val step = pngStarted.incrementAndGet()
            sample(VisualMemoryStage.PIXELS_READY, step)
        }
        override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
            if (!collecting.get() || userStopped.get()) return
            maxPngBytes.accumulateAndGet(png.size.toLong(), ::maxOf)
            sample(VisualMemoryStage.PNG_READY, pngStarted.get(), source.allocationByteCount.toLong())
        }
        override fun screenshotResourcesReleased() {
            val step = pngReleased.incrementAndGet()
            sample(VisualMemoryStage.CAPTURE_RELEASED, step)
        }
    }

    private suspend fun runCycle(app: CycleApp) {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            write("BLOCKED", "FINISHED", "VERIFICATION_ALREADY_RUNNING"); return
        }
        var real: HarnessAccessibilityService? = null
        var previous: RuntimeControls? = null
        var previousObserver: PlatformDiagnosticObserver? = null
        var ownerScope: CoroutineScope? = null
        var coordinator: Coordinator? = null
        var gateway: QwenGateway? = null
        var owned: CycleControls? = null
        var acquired = false
        var status = "FAIL"
        var code = "CYCLE_FAILURE"
        val done = CompletableDeferred<Unit>()
        try {
            val application = application as HarnessApplication
            if (app.pkg !in withContext(Dispatchers.IO) { AuthorizedAppsStore(application).load() }) fail("APP_NOT_AUTHORIZED")
            val service = withContext(Dispatchers.Main.immediate) {
                val value = HarnessAccessibilityService.instance?.takeIf { it.connected } ?: fail("SERVICE_UNAVAILABLE")
                if (value.controls !== application.runtime || application.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || value.inputInFlight) fail("SERVICE_NOT_IDLE")
                if (!value.readiness.value.unlocked) fail("DEVICE_LOCKED")
                if (value.competingServiceEnabled) fail("COMPETING_SERVICE")
                if (value.diagnosticObserver != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
                if (!value.overlayStopAvailable && !value.notificationControlAvailable) fail("STOP_ENTRY_UNAVAILABLE")
                value
            }
            real = service
            val launch = app.launch(packageManager) ?: fail("APP_NOT_INSTALLED")
            val transport = object : ModelTransport {
                override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                    if (userStopped.get()) throw CancellationException()
                    maxBodyBytes.accumulateAndGet(body.size.toLong(), ::maxOf)
                    val active = activeBodies.incrementAndGet()
                    maxActiveBodies.accumulateAndGet(active, ::maxOf)
                    try {
                        sample(VisualMemoryStage.UPLOAD, guiCalls.get())
                        // Size inspection only. No outgoing call, body copy or retained body reference.
                        return fixedReply(guiCalls.get()).toByteArray(Charsets.UTF_8)
                    } finally { activeBodies.decrementAndGet() }
                }
                override fun cancelAll() = Unit
            }
            val model = QwenGateway(
                { name -> assets.open(PromptBundles.assetPath("1.1.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
                transport,
                { name -> assets.open(PromptBundles.assetPath("1.2.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
                preparationMode = PreparationMode.PIPELINED,
            )
            gateway = model
            val temporaryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            ownerScope = temporaryScope
            val phone = CyclePhone(service, app, done)
            val countedGateway = object : ModelGateway {
                override suspend fun prepareGui(context: GuiContext) {
                    model.prepareGui(context)
                    sample(VisualMemoryStage.PREPARED, guiCalls.get() + 1)
                }
                override suspend fun gui(context: GuiContext): GuiReply {
                    val step = guiCalls.incrementAndGet()
                    return model.gui(context).also { sample(VisualMemoryStage.RESPONSE, step) }
                }
                override suspend fun preparePlanner(context: PlannerContext) = model.preparePlanner(context)
                override suspend fun planner(context: PlannerContext): PlannerDecision {
                    plannerCalls.incrementAndGet(); fail("CYCLE_FAILURE")
                }
                override fun cancelAll() = model.cancelAll()
            }
            val runtime = Coordinator(temporaryScope, countedGateway, phone, object : AuditSink {
                override fun begin(sessionId: String, options: SessionOptions) = Unit
                override fun event(event: String, data: Map<String, Any?>) {
                    if (event == "error") {
                        errors.incrementAndGet()
                        lastError = (data["code"] as? String)?.takeIf { it in ERROR_CODES } ?: "OTHER"
                    }
                    if (event == "recovery" && data["status"] == "scheduled") recoveries.incrementAndGet()
                }
            })
            coordinator = runtime
            val temporary = CycleControls(service, runtime)
            owned = temporary; phone.owner = temporary
            withContext(Dispatchers.Main.immediate) {
                if (HarnessAccessibilityService.instance !== service || !service.connected || service.controls !== application.runtime || service.inputInFlight ||
                    application.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED)) fail("SERVICE_NOT_IDLE")
                if (service.diagnosticObserver != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
                previous = service.controls; previousObserver = service.diagnosticObserver
                service.controls = temporary; acquired = true; controls = temporary
                service.diagnosticObserver = observer
                service.setCaptureEnabled(false)
                service.showState(runtime.snapshot.value)
                startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            withContext(Dispatchers.Main.immediate) {
                val stability = ForegroundStabilityGate()
                withTimeoutOrNull(10_000) {
                    while (true) {
                        temporary.requireOwner()
                        if (!service.readiness.value.unlocked) fail("DEVICE_LOCKED")
                        if (stability.sample(service.isInitialAppForeground(app.pkg), SystemClock.uptimeMillis())) break
                        delay(100)
                    }
                    true
                } ?: fail("APP_NOT_READY")
            }
            delay(if (app == CycleApp.YOUTUBE) 5_000 else 800)
            collecting.set(true)
            sample(VisualMemoryStage.BASELINE, 0, endpoint = true)
            if (sampled) sampler = VisualMemoryRssSampler(10).also { it.start() }
            sample(VisualMemoryStage.LOOP_BEGIN, 0, endpoint = true)
            write("RUNNING", "RUNNING", "PENDING")
            val fixedProfile = ModelProfile("https://example.invalid/v1", "fixed-diagnostic", "unused", "fixed-diagnostic")
            withContext(Dispatchers.Main.immediate) {
                temporary.requireOwner()
                runtime.start(SessionOptions("Observe the current authorized App only. Wait for refresh; do not interact with content.",
                    app.pkg, setOf(app.pkg), false, STEPS, fixedProfile, fixedProfile))
            }
            if (withTimeoutOrNull(120_000) { done.await(); true } != true) fail("CYCLE_TIMEOUT")
            if (userStopped.get()) throw CancellationException()
            // The final frame can resume Main just before the encoding worker's finally block.
            if (withTimeoutOrNull(5_000) {
                while (pngReleased.get() < pngStarted.get()) delay(10)
                true
            } != true) fail("CLEANUP_UNCONFIRMED")
            sample(VisualMemoryStage.LOOP_END, captures.get(), endpoint = true)
            val pass = guiCalls.get() == STEPS && guiUsed.get() == STEPS && captures.get() == STEPS &&
                captureAttempts.get() == STEPS && pngStarted.get() == STEPS && pngReleased.get() == STEPS &&
                plannerCalls.get() == 0 && nativeInputCalls.get() == 0 && errors.get() == 0 && recoveries.get() == 0 &&
                activeBodies.get() == 0 && freshFrames
            status = if (pass) "PASS" else "FAIL"
            code = if (pass) "OK" else if (errors.get() > 0) "DEVICE_OR_RUNTIME_ERROR" else "COUNTS_MISMATCH"
        } catch (_: CancellationException) {
            status = "CANCELLED"; code = if (userStopped.get()) "USER_STOP" else "CANCELLED"
        } catch (failure: CycleFailure) {
            code = failure.code; status = if (code in BLOCKED_CODES) "BLOCKED" else "FAIL"
        } catch (_: Exception) { status = "FAIL"; code = "CYCLE_FAILURE" }
        finally {
            withContext(NonCancellable) {
                collecting.set(false)
                sampler?.let { samplerResult = it.finish() }; sampler = null
                withContext(Dispatchers.Main.immediate) {
                    if (owned?.owns() == true) real?.setCaptureEnabled(false)
                    coordinator?.stop(); gateway?.cancelAll()
                }
                ownersRetired = withTimeoutOrNull(12_000) {
                    while (real?.inputInFlight == true || coordinator?.snapshot?.value?.state !in setOf(null, RunState.IDLE, RunState.ENDED)) delay(20)
                    ownerScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                    while (pngReleased.get() < pngStarted.get() || activeBodies.get() != 0) delay(20)
                    true
                } == true
                withContext(Dispatchers.Main.immediate) {
                    val service = real
                    if (service == null) { controlsRestored = !acquired; observerRestored = !acquired }
                    else if (!acquired) { controlsRestored = service.controls === previous || previous == null; observerRestored = service.diagnosticObserver === previousObserver }
                    else if (ownersRetired && owned?.owns() == true) {
                        service.setCaptureEnabled(false); service.configureSession(null)
                        if (service.diagnosticObserver === observer) service.diagnosticObserver = previousObserver
                        observerRestored = service.diagnosticObserver === previousObserver
                        service.controls = previous; previous?.let { service.showState(it.snapshot.value) }
                        controlsRestored = service.controls === previous
                    }
                    controls = null
                }
                if (acquired && (!ownersRetired || !controlsRestored || !observerRestored)) {
                    status = "UNCERTAIN"; code = "CLEANUP_UNCONFIRMED"
                }
                // Post-loop scalar endpoints are separate from normal hot-window observations.
                if (ownersRetired && controlsRestored && observerRestored && !userStopped.get()) {
                    delay(2_000)
                    if (!userStopped.get()) {
                        naturalAfter = stats.snapshot(VisualMemoryStage.IDLE_2S)
                        System.gc(); System.runFinalization(); delay(500)
                        if (!userStopped.get()) diagnosticGcAfter = stats.snapshot(VisualMemoryStage.FORCED_GC)
                    }
                }
                if (!acquired || (ownersRetired && controlsRestored && observerRestored)) DeviceVerification.RUNNING.set(false)
                write(status, "FINISHED", code)
            }
        }
    }

    private inner class CyclePhone(
        private val real: HarnessAccessibilityService,
        private val app: CycleApp,
        private val done: CompletableDeferred<Unit>,
    ) : PhonePort {
        lateinit var owner: CycleControls
        private var previousFrameId: String? = null // Metadata only; never another PNG owner.
        override val connected get() = real.connected && HarnessAccessibilityService.instance === real
        override val inputInFlight get() = real.inputInFlight
        override fun configureSession(options: SessionOptions?) {
            owner.requireOwner()
            if (options != null && options.authorizedPackages != setOf(app.pkg)) fail("OWNER_CHANGED")
            real.configureSession(options)
        }
        override fun setCaptureEnabled(enabled: Boolean) {
            if (owner.owns()) real.setCaptureEnabled(enabled && !userStopped.get())
        }
        override suspend fun observe(): ScreenFrame {
            owner.requireOwner()
            if (!real.isInitialAppForeground(app.pkg)) throw RunFailure("DEVICE", "OBSERVATION_UNAVAILABLE")
            val attempt = captureAttempts.incrementAndGet()
            sample(VisualMemoryStage.CAPTURE_BEGIN, attempt)
            return real.observe().also { frame ->
                owner.requireOwner()
                if (frame.id == previousFrameId) freshFrames = false
                previousFrameId = frame.id
                captures.incrementAndGet()
                if (!userStopped.get()) maxPngBytes.accumulateAndGet(frame.png.size.toLong(), ::maxOf)
            }
        }
        override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
            nativeInputCalls.incrementAndGet(); throw RunFailure("DEVICE", "INPUT_FAILED")
        }
        override fun showState(snapshot: RunSnapshot) {
            guiUsed.set(snapshot.guiUsed)
            if (owner.owns()) real.showState(snapshot)
            if (snapshot.state in setOf(RunState.ENDED, RunState.BLOCKED, RunState.UNCERTAIN)) done.complete(Unit)
        }
    }

    private inner class CycleControls(private val real: HarnessAccessibilityService, private val runtime: Coordinator) : RuntimeControls {
        override val snapshot: StateFlow<RunSnapshot> get() = runtime.snapshot
        fun owns() = HarnessAccessibilityService.instance === real && real.connected && real.controls === this
        fun requireOwner() { if (!owns() || userStopped.get()) fail("OWNER_CHANGED") }
        override fun start(options: SessionOptions) = stop()
        override fun takeover() = stop()
        override fun giveBack() = stop()
        override fun retry() = stop()
        override fun recheck() = Unit
        override fun environmentUnavailable(code: String) = stop()
        override fun stop() {
            userStopped.set(true); collecting.set(false)
            if (owns()) real.setCaptureEnabled(false)
            runtime.stop(); job?.cancel()
        }
    }

    @Synchronized private fun write(status: String, stage: String, code: String) {
        val payload = JSONObject().put("version", "0.10.0-VM").put("kind", "CYCLE").put("app", selected.name)
            .put("sampling", sampled).put("status", status).put("stage", stage).put("code", code)
            .put("steps_target", STEPS).put("wait_ms", WAIT_MS).put("gui_calls", guiCalls.get()).put("gui_used", guiUsed.get())
            .put("captures", captures.get()).put("capture_attempts", captureAttempts.get()).put("png_started", pngStarted.get()).put("png_released", pngReleased.get())
            .put("native_input_calls", nativeInputCalls.get()).put("planner_calls", plannerCalls.get()).put("errors", errors.get()).put("recoveries", recoveries.get())
            .put("active_bodies", activeBodies.get()).put("max_active_bodies", maxActiveBodies.get())
            .put("max_png_bytes", maxPngBytes.get()).put("max_body_bytes", maxBodyBytes.get()).put("last_error", lastError)
            .put("samples", JSONArray(samples.toList())).put("sampler", samplerResult)
            .put("natural_after", naturalAfter).put("diagnostic_gc_after", diagnosticGcAfter)
            .put("elapsed_ms", (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0))
            .put("controls_restored", controlsRestored).put("observer_restored", observerRestored).put("recorder_removed", true)
            .put("owners_retired", ownersRetired).put("user_stopped", userStopped.get()).put("fresh_frames", freshFrames)
        val file = AtomicFile(File(noBackupFilesDir, "visual-memory-cycle.json"))
        val stream = file.startWrite()
        try { stream.write(payload.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (_: Exception) { file.failWrite(stream) }
        runOnUiThread { label.text = "Visual memory cycle · ${selected.name}\n$stage · $status" }
    }

    private enum class CycleApp(val pkg: String) {
        YOUTUBE("com.google.android.youtube"), CLOCK("com.google.android.deskclock");
        fun launch(pm: PackageManager): Intent? = when (this) {
            YOUTUBE -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=nature+documentary")).setPackage(pkg)
            CLOCK -> pm.getLaunchIntentForPackage(pkg)
        }?.takeIf { it.resolveActivity(pm) != null }
    }
    private class CycleFailure(val code: String) : Exception()
    private companion object {
        const val STEPS = 30
        const val WAIT_MS = 1000
        val BLOCKED_CODES = setOf("VERIFICATION_ALREADY_RUNNING", "APP_NOT_AUTHORIZED", "APP_NOT_INSTALLED", "APP_NOT_READY",
            "SERVICE_UNAVAILABLE", "SERVICE_NOT_IDLE", "DEVICE_LOCKED", "COMPETING_SERVICE", "DIAGNOSTIC_OBSERVER_BUSY", "STOP_ENTRY_UNAVAILABLE")
        val ERROR_CODES = setOf("TRANSPORT_ERROR", "API_ERROR", "INVALID_OUTPUT", "AUTHORIZATION_UNAVAILABLE", "SCREENSHOT_FAILED",
            "INPUT_FAILED", "INPUT_STATUS_UNKNOWN", "SERVICE_DISCONNECTED", "INVALID_STATE", "PAUSE_UNCONFIRMED", "STOP_ENTRY_UNAVAILABLE", "OBSERVATION_UNAVAILABLE")
        fun fail(code: String): Nothing = throw CycleFailure(code)
        fun emptySampler() = JSONObject().put("observed_peak_kb", JSONObject.NULL).put("samples", 0)
            .put("errors", 0).put("interval_ms", 10).put("terminated", true)
        fun fixedReply(step: Int): String {
            val name = if (step < STEPS) "wait" else "finish"
            val args = if (step < STEPS) "{\"duration_ms\":$WAIT_MS}" else "{\"outcome\":\"unable\",\"message\":\"Diagnostic complete\"}"
            return "{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"fixed-$step\",\"type\":\"function\",\"function\":{\"name\":\"$name\",\"arguments\":${JSONObject.quote(args)}}}]}}]}"
        }
    }
    override fun onDestroy() { stop(); scope.cancel(); super.onDestroy() }
}
