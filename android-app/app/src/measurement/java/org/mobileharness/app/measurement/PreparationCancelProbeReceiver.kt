package org.mobileharness.app.measurement

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.core.*
import org.mobileharness.app.model.*
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Closed synthetic input only. The shell entry requires DUMP and never opens a device window. */
class PreparationCancelProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val selected = runCatching { PreparationProbeSelection(
            PreparationProbeProfile.valueOf(intent.getStringExtra("profile") ?: "G_PATTERN"),
            PreparationMode.valueOf(intent.getStringExtra("mode") ?: "REFERENCE"),
            PreparationProbeTarget.valueOf(intent.getStringExtra("target") ?: "NONE"),
            intent.getIntExtra("delay_ms", 0), intent.getBooleanExtra("sampling", true),
        ) }.getOrNull()
        if (selected == null) { resultCode = 2; resultData = failure("INVALID_ARGUMENT"); return }
        if (!busy.compareAndSet(false, true)) { resultCode = 3; resultData = failure("BUSY"); return }
        val pending = goAsync()
        executor.execute {
            try {
                pending.resultData = PreparationCancelProbe(context.applicationContext, selected).run().toString()
                pending.resultCode = 0
            } catch (_: OutOfMemoryError) {
                pending.resultData = failure("PROBE_OOM"); pending.resultCode = 1
            } catch (_: TimeoutCancellationException) {
                pending.resultData = failure("TIMEOUT"); pending.resultCode = 1
            } catch (_: Exception) {
                pending.resultData = failure("PROBE_FAILED"); pending.resultCode = 1
            } finally { busy.set(false); pending.finish() }
        }
    }

    private companion object {
        const val ACTION = "org.mobileharness.app.measurement.RUN_PREPARATION_CANCEL_PROBE"
        val executor = Executors.newSingleThreadExecutor()
        val busy = AtomicBoolean()
        fun failure(code: String) = "{\"measurement_version\":\"0.7.0\",\"status\":\"FAILED\",\"reason_code\":\"$code\"}"
    }
}

internal enum class PreparationProbeProfile { G_PATTERN, G_NOISE, P1_PATTERN, P1_MIXED }
internal enum class PreparationProbeTarget { NONE, BASE64, JSON }
internal data class PreparationProbeSelection(
    val profile: PreparationProbeProfile, val mode: PreparationMode,
    val target: PreparationProbeTarget, val delayMs: Int, val sampling: Boolean,
) {
    init {
        // Preserve the frozen 0.7 three-arm contract; fused pipelines need their own probe.
        require(mode in setOf(PreparationMode.REFERENCE, PreparationMode.CHUNKED, PreparationMode.CANCELLABLE))
        require(if (target == PreparationProbeTarget.NONE) delayMs == 0 else
            profile in setOf(PreparationProbeProfile.G_NOISE, PreparationProbeProfile.P1_MIXED) && delayMs in setOf(2, 20))
    }
    val planner get() = profile in setOf(PreparationProbeProfile.P1_PATTERN, PreparationProbeProfile.P1_MIXED)
}

/** A completed endpoint leaves no residual interval; absence is not measured zero work. */
internal object PreparationProbeTail {
    fun remainingWall(end: Long?, gate: Long?): Long? =
        if (end != null && gate != null && end > gate) end - gate else null
}

/** Literal field contract shared with host tests; values are never application content. */
internal object PreparationProbeContract {
    val strings = setOf("measurement_version", "prompt_bundle_version", "profile", "mode", "target", "status", "reason_code", "scope",
        "control_source", "role", "worker_exit", "target_match", "gate_work_position", "gate_worker_cpu_availability",
        "cancel_observed_stage", "verification_status", "allocated_bytes_availability", "cleanup_scope", "cpu_scope", "clock_domain")
    val booleans = setOf("sampling_enabled", "target_stage_seen", "command_submitted", "gate_observed", "cancel_observed",
        "internal_cancel_observed", "worker_returned", "body_created", "body_cleared", "cleanup_complete", "input_unchanged",
        "checkpoint_thread_match", "checkpoint_monotonic", "guard_skipped", "stale_transport", "post_gate_target_transport",
        "capture_disabled_at_manual", "manual_reached", "timer_retired", "reference_checked", "recording_complete")
    val counts = setOf("requested_delay_ms", "input_png_bytes", "output_bytes", "checkpoint_count", "checkpoint_dropped",
        "gui_steps_used", "planner_calls_used", "gui_gateway_calls", "planner_gateway_calls", "target_transport_calls",
        "setup_gui_gateway_calls", "observations", "manual_observations", "native_dispatch_count", "complete_spans",
        "cancelled_spans", "failed_spans", "dropped", "incomplete", "errors")
    val nullableCounts = setOf("prepare_wall_ns", "worker_cpu_ns", "allocated_bytes_delta", "target_stage_start_from_prepare_ns",
        "target_stage_end_from_prepare_ns", "submit_from_prepare_ns", "handler_from_prepare_ns", "gate_from_prepare_ns",
        "token_invalid_from_prepare_ns", "cancel_observed_from_prepare_ns", "work_exit_from_prepare_ns", "worker_clean_from_prepare_ns",
        "owned_clean_from_prepare_ns", "submitted_to_handler_ns", "handler_to_gate_ns", "gate_to_observed_ns", "gate_to_work_exit_ns",
        "gate_to_worker_clean_ns", "gate_to_owned_clean_ns", "gate_worker_cpu_lower_ns", "gate_worker_cpu_upper_ns",
        "gate_worker_cpu_width_ns", "gate_checkpoint_gap_wall_ns", "max_checkpoint_read_wall_ns", "max_checkpoint_gap_wall_ns")
    val nullableBooleans = setOf("normal_bytes_equal")
    val fields = strings + booleans + counts + nullableCounts + nullableBooleans
}

/** All identity comparisons and raw CPU samples remain inside this isolated process. */
private class PreparationProbeObservation(
    private val selection: PreparationProbeSelection,
    private val onTargetStage: (Long) -> Unit,
) : PreparationObserver {
    val selected = AtomicReference<PreparationControl?>()
    val workerDone = CompletableDeferred<Unit>()
    val samples = PngCpuCheckpoints(32_768)
    val start = AtomicLong()
    val targetStart = AtomicLong()
    val targetEnd = AtomicLong()
    val invalidatedAt = AtomicLong()
    val observedAt = AtomicLong()
    val exitAt = AtomicLong()
    val cleanAt = AtomicLong()
    val bodyClearedAt = AtomicLong()
    val bodyCreated = AtomicBoolean()
    val internalObserved = AtomicBoolean()
    val observedStage = AtomicReference("NONE")
    private val owner = AtomicLong()
    private var checkpointOrdinal = 0L
    val sameThread = AtomicBoolean(true)
    private fun mine(control: PreparationControl) = selected.get() === control
    private fun sample(force: Boolean = false) {
        val thread = Thread.currentThread().id
        if (owner.get() != thread) { sameThread.set(false); return }
        if (!selection.sampling && !force) return
        val before = System.nanoTime(); val cpu = Debug.threadCpuTimeNanos(); val after = System.nanoTime()
        samples.add(before, cpu, after, thread)
    }
    private fun stamp(destination: AtomicLong, endpoint: Boolean = false) {
        sample(endpoint); destination.compareAndSet(0, System.nanoTime()); sample(endpoint)
    }
    override fun started(control: PreparationControl, role: PreparationRole) {
        val required = if (selection.planner) PreparationRole.PLANNER else PreparationRole.GUI
        if (role != required || !selected.compareAndSet(null, control)) return
        owner.set(Thread.currentThread().id); stamp(start, true)
    }
    override fun stage(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, entering: Boolean) {
        if (!mine(control)) return
        sample()
        val target = selection.target.name == stage.name &&
            (stage != PreparationStage.BASE64 || imageOrdinal == 0)
        if (target && entering && targetStart.compareAndSet(0, System.nanoTime())) onTargetStage(targetStart.get())
        if (target && !entering && targetStart.get() > 0) targetEnd.compareAndSet(0, System.nanoTime())
        sample()
    }
    override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
        // Bound observer cost on libraries which emit many small sink writes.
        // Same sampling rule for every arm; OFF retains only the fixed CPU endpoints.
        if (mine(control) && checkpointOrdinal++ % 8L == 0L) sample()
    }
    override fun invalidated(control: PreparationControl) {
        if (mine(control)) invalidatedAt.compareAndSet(0, System.nanoTime())
    }
    override fun cancellationObserved(control: PreparationControl, stage: PreparationStage, internalCheck: Boolean) {
        if (!mine(control)) return
        sample()
        if (observedAt.compareAndSet(0, System.nanoTime())) observedStage.set(stage.name)
        if (internalCheck) internalObserved.set(true)
        sample()
    }
    override fun workExited(control: PreparationControl) { if (mine(control)) stamp(exitAt) }
    override fun workerCleaned(control: PreparationControl) {
        if (!mine(control)) return
        stamp(cleanAt, true); workerDone.complete(Unit)
    }
    override fun bodyCreated(control: PreparationControl) { if (mine(control)) bodyCreated.set(true) }
    override fun bodyCleared(control: PreparationControl) {
        if (mine(control)) bodyClearedAt.set(System.nanoTime())
    }
    fun ownedClean(): Long? = cleanAt.get().takeIf { it > 0 }?.let { clean ->
        if (!bodyCreated.get()) clean else bodyClearedAt.get().takeIf { it > 0 }?.let { maxOf(clean, it) }
    }
}

/** Real Coordinator/Gateway preparation, fake screen/model ports, no device input or network. */
private class PreparationCancelProbe(private val context: Context, private val selection: PreparationProbeSelection) {
    private val pngs = buildFixtures(selection.profile)
    private val inputBytes = pngs.sumOf { it.size }
    private val inputChecks = pngs.map(::digest)

    fun run(): JSONObject = try { runBlocking { collect() } } finally {
        pngs.forEach { it.fill(0) }; inputChecks.forEach { it.fill(0) }
    }

    private suspend fun collect(): JSONObject = coroutineScope {
        val controlScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val manual = AtomicBoolean()
        val capture = AtomicBoolean()
        val manualDisabled = AtomicBoolean()
        val manualSeen = AtomicBoolean()
        val gate = AtomicLong()
        val handler = AtomicLong()
        val submitted = AtomicLong()
        val gateArmed = AtomicBoolean()
        val timer = AtomicReference<Job?>()
        val targetTransport = CompletableDeferred<Unit>()
        val setupTransport = CompletableDeferred<Unit>()
        val targetCallDone = CompletableDeferred<Unit>()
        val observations = AtomicInteger()
        val manualObservations = AtomicInteger()
        val nativeInputs = AtomicInteger()
        val guiCalls = AtomicInteger()
        val plannerCalls = AtomicInteger()
        val targetCalls = AtomicInteger()
        val setupCalls = AtomicInteger()
        val outputBytes = AtomicInteger()
        val postGateTransport = AtomicBoolean()
        val staleTransport = AtomicBoolean()
        val exchangeRole = AtomicReference(PreparationRole.GUI)
        val exit = AtomicReference("NOT_STARTED")
        val normalCopy = AtomicReference<ByteArray?>()
        var targetGui: GuiContext? = null
        var targetPlanner: PlannerContext? = null
        var inputUnchanged = false
        var bytesEqual: Boolean? = null
        var referenceChecked = false
        var timerRetired = false
        var finalState = RunSnapshot()
        var guardSkipped = false
        var ordinaryFailure = false
        var installed = false
        var recorderOrigin = 0L
        lateinit var coordinator: Coordinator
        val observation = PreparationProbeObservation(selection) { stageStart ->
            if (selection.target != PreparationProbeTarget.NONE) {
                check(timer.get() == null)
                timer.set(timerScope.launch {
                    val wait = stageStart + selection.delayMs * 1_000_000L - System.nanoTime()
                    if (wait > 0) delay((wait + 999_999L) / 1_000_000L)
                    submitted.set(System.nanoTime()); gateArmed.set(true)
                    if (selection.planner) coordinator.stop() else coordinator.takeover()
                })
            }
        }
        val trace = object : MeasureTrace {
            override fun begin(stage: MeasureStage, cookie: Int) {
                if (!gateArmed.get()) return
                if (stage == MeasureStage.CONTROL_HANDLER) handler.compareAndSet(0, System.nanoTime())
                if (stage == MeasureStage.DISPATCH_GATE) gate.compareAndSet(0, System.nanoTime())
            }
            override fun end(stage: MeasureStage, cookie: Int) = Unit
        }
        val recorder = MeasurementRecorder(clock = { System.nanoTime().also { if (recorderOrigin == 0L) recorderOrigin = it } },
            capacity = 1024, trace = trace)
        val audit = object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) = Unit
            override fun event(event: String, data: Map<String, Any?>) {
                if (gateArmed.get() && event == "control" && data["transition"] == "stop_requested")
                    handler.compareAndSet(0, System.nanoTime())
            }
        }
        val phone = object : PhonePort {
            override val connected = true
            override val inputInFlight = false
            override suspend fun observe(): ScreenFrame {
                check(capture.get()); if (manual.get()) manualObservations.incrementAndGet()
                val count = observations.incrementAndGet()
                check(count <= if (selection.planner) 2 else 1)
                val index = if (selection.planner && count == 2) 1 else 0
                return ScreenFrame(if (count == 1) "synthetic-pre" else "synthetic-returned", pngs[index], 1080, 2280)
            }
            override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
                nativeInputs.incrementAndGet(); error("SYNTHETIC_INPUT_FORBIDDEN")
            }
            override fun setCaptureEnabled(enabled: Boolean) { capture.set(enabled) }
            override fun showState(snapshot: RunSnapshot) {
                manual.set(snapshot.state == RunState.MANUAL)
                if (snapshot.state == RunState.MANUAL) { manualSeen.set(true); manualDisabled.set(!capture.get()) }
            }
        }
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                val role = exchangeRole.get()
                val isTarget = role == if (selection.planner) PreparationRole.PLANNER else PreparationRole.GUI
                if (isTarget) {
                    targetCalls.incrementAndGet(); outputBytes.set(body.size)
                    if (gate.get() > 0) postGateTransport.set(true)
                    if (manual.get()) staleTransport.set(true)
                    if (selection.target == PreparationProbeTarget.NONE) normalCopy.set(body.copyOf())
                    targetTransport.complete(Unit)
                } else { setupCalls.incrementAndGet(); setupTransport.complete(Unit) }
                // Identical model-wait substitute after preparation. Never blocks the measured worker.
                return CompletableDeferred<ByteArray>().await()
            }
            override fun cancelAll() = Unit
        }
        fun assets(bundle: String): (String) -> String = { name ->
            context.assets.open(PromptBundles.assetPath(bundle, name)).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val delegate = QwenGateway(assets("1.1.0"), transport, assets("1.2.0"), prepareDispatcher = dispatcher,
            preparationMode = selection.mode, preparationObserver = observation)
        val gateway = object : ModelGateway {
            override suspend fun prepareGui(context: GuiContext) {
                val measured = !selection.planner
                if (measured) targetGui = context
                try { delegate.prepareGui(context); if (measured) exit.set("SUCCESS") }
                catch (cancelled: CancellationException) { if (measured) exit.set("CANCELLED"); throw cancelled }
                catch (failure: Exception) { if (measured) { exit.set("FAILED"); ordinaryFailure = true }; throw failure }
                finally { if (measured) targetCallDone.complete(Unit) }
            }
            override suspend fun preparePlanner(context: PlannerContext) {
                targetPlanner = context
                try { delegate.preparePlanner(context); exit.set("SUCCESS") }
                catch (cancelled: CancellationException) { exit.set("CANCELLED"); throw cancelled }
                catch (failure: Exception) { exit.set("FAILED"); ordinaryFailure = true; throw failure }
                finally { targetCallDone.complete(Unit) }
            }
            override suspend fun gui(context: GuiContext): GuiReply {
                guiCalls.incrementAndGet(); exchangeRole.set(PreparationRole.GUI); return delegate.gui(context)
            }
            override suspend fun planner(context: PlannerContext): PlannerDecision {
                plannerCalls.incrementAndGet(); exchangeRole.set(PreparationRole.PLANNER); return delegate.planner(context)
            }
            override fun cancelAll() = delegate.cancelAll()
        }
        coordinator = Coordinator(controlScope, gateway, phone, audit)
        val required = inputBytes.toLong() * 12L + 24L * 1024L * 1024L
        val runtime = Runtime.getRuntime()
        guardSkipped = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory()) < required
        try {
          try {
            if (!guardSkipped) {
                check(PerformanceMarkers.install(recorder)); installed = true
                withTimeout(12_000) {
                    coordinator.start(options())
                    if (selection.planner) {
                        setupTransport.await(); coordinator.takeover()
                        coordinator.snapshot.first { it.state == RunState.MANUAL }
                        coordinator.giveBack()
                    }
                    if (selection.target == PreparationProbeTarget.NONE) {
                        targetTransport.await()
                    } else {
                        while (submitted.get() == 0L) delay(1)
                        if (selection.planner) coordinator.snapshot.first { it.state == RunState.ENDED }
                        else coordinator.snapshot.first { it.state == RunState.MANUAL }
                    }
                    observation.workerDone.await(); targetCallDone.await()
                    timer.get()?.join()
                    timerRetired = timer.get()?.isCompleted != false
                    gateArmed.set(false)
                    coordinator.stop()
                    finalState = coordinator.snapshot.first { it.state == RunState.ENDED }
                }
            }
          } finally {
            withContext(NonCancellable) {
                gateArmed.set(false); timer.get()?.cancelAndJoin(); timerRetired = timer.get()?.isCompleted != false
                // Run the stop command on its own serial dispatcher before cancelling the scope.
                withContext(Dispatchers.Main.immediate) { coordinator.stop() }
                controlScope.cancel(); timerScope.cancel()
                controlScope.coroutineContext.job.join(); timerScope.coroutineContext.job.join()
                dispatcher.close(); executor.shutdown()
                while (!executor.isTerminated) delay(1)
                if (installed) PerformanceMarkers.remove(recorder)
            }
          }
        } catch (failure: Throwable) {
            normalCopy.getAndSet(null)?.fill(0)
            throw failure
        }
        if (!guardSkipped && selection.target == PreparationProbeTarget.NONE && normalCopy.get() != null) {
            val actual = checkNotNull(normalCopy.get())
            val referenceTransport = object : ModelTransport {
                override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                    referenceChecked = true; bytesEqual = actual.contentEquals(body)
                    return if (selection.planner) PLANNER_REPLY.toByteArray() else GUI_REPLY.toByteArray()
                }
                override fun cancelAll() = Unit
            }
            var reference: QwenGateway? = null
            try {
                val gateway = QwenGateway(assets("1.1.0"), referenceTransport, assets("1.2.0"), preparationMode = PreparationMode.REFERENCE)
                reference = gateway
                if (selection.planner) { gateway.preparePlanner(checkNotNull(targetPlanner)); gateway.planner(checkNotNull(targetPlanner)) }
                else { gateway.prepareGui(checkNotNull(targetGui)); gateway.gui(checkNotNull(targetGui)) }
            } catch (_: Exception) {
                referenceChecked = true; bytesEqual = false
            } finally {
                try { reference?.cancelAll() } finally { actual.fill(0); normalCopy.set(null) }
            }
        }
        inputUnchanged = pngs.indices.all { index -> digest(pngs[index]).let { value ->
            try { value.contentEquals(inputChecks[index]) } finally { value.fill(0) }
        } }
        val recording = recorder.snapshot()
        val start = observation.start.get(); val workExit = observation.exitAt.get(); val clean = observation.cleanAt.get()
        val owned = observation.ownedClean(); val controlled = selection.target != PreparationProbeTarget.NONE
        val gateNs = gate.get().takeIf { it > 0 }
        val targetStart = observation.targetStart.get(); val targetEnd = observation.targetEnd.get()
        val duringWork = gateNs != null && workExit > gateNs
        val duringCleanup = gateNs != null && workExit > 0 && workExit <= gateNs && clean > gateNs
        val targetMatch = when {
            !controlled -> "NOT_APPLICABLE"
            gateNs == null -> "NO_GATE"
            clean > 0 && gateNs >= clean -> "AFTER_WORKER_CLEANUP"
            duringCleanup -> "CONTROL_DURING_CLEANUP"
            targetStart > 0 && gateNs >= targetStart && targetEnd > gateNs -> "HIT_TARGET"
            else -> "MISSED_TARGET_STAGE"
        }
        val position = when {
            !controlled -> "NO_CONTROL"
            gateNs == null -> "NO_GATE"
            duringWork -> "DURING_WORK"
            duringCleanup -> "DURING_CLEANUP"
            else -> "AFTER_WORKER_CLEANUP"
        }
        val cpu = when {
            !controlled || gateNs == null -> PngCpuRemaining("NO_BOUNDARY")
            !selection.sampling -> PngCpuRemaining("DISABLED")
            clean > 0 && gateNs >= clean -> PngCpuRemaining("EMPTY_WORK_ALREADY_RETURNED")
            else -> observation.samples.remaining(gateNs, start, clean, true)
        }
        val totalCpu = observation.samples.lastCpu()?.let { last ->
            observation.samples.firstCpu()?.let { first -> last - first }.takeIf { it != null && it > 0 }
        }
        val cleanup = guardSkipped || clean > 0 && owned != null && timerRetired
        val normalPass = !controlled && referenceChecked && bytesEqual == true
        val cancelledBeforePublish = controlled && duringWork && observation.observedAt.get() > 0
        val budgetValid = guardSkipped || if (selection.planner) {
            finalState.guiUsed == 1 && finalState.plannerUsed == targetCalls.get() && targetCalls.get() in 0..1
        } else finalState.guiUsed == targetCalls.get() && finalState.plannerUsed == 0 && targetCalls.get() in 0..1
        val reason = when {
            guardSkipped -> "MEMORY_GUARD"
            !timerRetired -> "TIMER_NOT_RETIRED"
            !cleanup -> "CLEANUP_NOT_CONFIRMED"
            !inputUnchanged -> "INPUT_CHANGED"
            ordinaryFailure || exit.get() == "FAILED" -> "PREPARATION_FAILED"
            staleTransport.get() || postGateTransport.get() || cancelledBeforePublish && targetCalls.get() != 0 -> "STALE_TRANSPORT"
            !budgetValid || nativeInputs.get() != 0 || manualObservations.get() != 0 -> "BUDGET_MISMATCH"
            !controlled && !normalPass -> "CONTENT_MISMATCH"
            controlled && (gateNs == null || handler.get() == 0L) -> "CONTROL_MARKER_MISSING"
            controlled && targetMatch == "AFTER_WORKER_CLEANUP" -> "EMPTY_WORK_ALREADY_RETURNED"
            duringCleanup -> "CONTROL_DURING_CLEANUP"
            controlled && targetMatch != "HIT_TARGET" -> "MISSED_TARGET_STAGE"
            controlled && selection.mode == PreparationMode.CANCELLABLE && !observation.internalObserved.get() -> "CANCEL_NOT_OBSERVED"
            totalCpu == null || !observation.sameThread.get() || !observation.samples.threadMatch ||
                !observation.samples.monotonic || observation.samples.dropped != 0 ||
                selection.sampling && controlled && cpu.availability != "BOUNDED" -> "CHECKPOINT_UNAVAILABLE"
            else -> "NONE"
        }
        val status = when (reason) {
            "NONE" -> "OK"
            "MEMORY_GUARD" -> "SKIPPED"
            "MISSED_TARGET_STAGE", "EMPTY_WORK_ALREADY_RETURNED", "CONTROL_DURING_CLEANUP", "CANCEL_NOT_OBSERVED", "CHECKPOINT_UNAVAILABLE", "CONTROL_MARKER_MISSING" -> "INCONCLUSIVE"
            else -> "FAILED"
        }
        fun difference(end: Long?, begin: Long?): Long? = if (end != null && begin != null && end >= begin) end - begin else null
        fun offset(value: Long) = difference(value.takeIf { it > 0 }, start.takeIf { it > 0 })
        return@coroutineScope JSONObject().apply {
            put("measurement_version", "0.7.0"); put("prompt_bundle_version", "1.2.0"); put("profile", selection.profile.name); put("mode", selection.mode.name)
            put("target", selection.target.name); put("status", status); put("reason_code", reason)
            put("scope", "ISOLATED_SYNTHETIC"); put("control_source", if (!controlled) "NONE" else if (selection.planner) "COORDINATOR_STOP" else "COORDINATOR_TAKEOVER")
            put("role", if (selection.planner) "PLANNER" else "GUI"); put("worker_exit", exit.get()); put("target_match", targetMatch)
            put("gate_work_position", position); put("gate_worker_cpu_availability", cpu.availability)
            put("cancel_observed_stage", observation.observedStage.get()); put("verification_status", if (referenceChecked) if (bytesEqual == true) "PASS" else "FAIL" else "NOT_PERFORMED")
            put("allocated_bytes_availability", "NOT_INSTRUMENTED"); put("cleanup_scope", "TRACKED_MUTABLE_OWNERS_ONLY")
            put("cpu_scope", "PREPARATION_WORKER_NOT_PROCESS_OR_ENERGY"); put("clock_domain", "MONOTONIC_RELATIVE")
            put("sampling_enabled", selection.sampling); put("target_stage_seen", targetStart > 0)
            put("command_submitted", submitted.get() > 0); put("gate_observed", gateNs != null)
            put("cancel_observed", observation.observedAt.get() > 0); put("internal_cancel_observed", observation.internalObserved.get())
            put("worker_returned", observation.workerDone.isCompleted); put("body_created", observation.bodyCreated.get())
            put("body_cleared", observation.bodyClearedAt.get() > 0); put("cleanup_complete", cleanup); put("input_unchanged", inputUnchanged)
            put("checkpoint_thread_match", observation.sameThread.get() && observation.samples.threadMatch); put("checkpoint_monotonic", observation.samples.monotonic)
            put("guard_skipped", guardSkipped); put("stale_transport", staleTransport.get()); put("post_gate_target_transport", postGateTransport.get())
            put("capture_disabled_at_manual", manualDisabled.get()); put("manual_reached", manualSeen.get())
            put("timer_retired", timerRetired); put("reference_checked", referenceChecked)
            put("recording_complete", recording.dropped == 0 && recording.incomplete == 0 && recording.errors == 0)
            value("normal_bytes_equal", bytesEqual)
            put("requested_delay_ms", selection.delayMs); put("input_png_bytes", inputBytes); put("output_bytes", outputBytes.get())
            put("checkpoint_count", observation.samples.size); put("checkpoint_dropped", observation.samples.dropped)
            put("gui_steps_used", finalState.guiUsed); put("planner_calls_used", finalState.plannerUsed)
            put("gui_gateway_calls", guiCalls.get()); put("planner_gateway_calls", plannerCalls.get()); put("target_transport_calls", targetCalls.get())
            put("setup_gui_gateway_calls", setupCalls.get()); put("observations", observations.get()); put("manual_observations", manualObservations.get()); put("native_dispatch_count", nativeInputs.get())
            put("complete_spans", recording.records.count { it.status == MeasureStatus.COMPLETE }); put("cancelled_spans", recording.records.count { it.status == MeasureStatus.CANCELLED })
            put("failed_spans", recording.records.count { it.status == MeasureStatus.FAILED }); put("dropped", recording.dropped); put("incomplete", recording.incomplete); put("errors", recording.errors)
            value("prepare_wall_ns", difference(clean.takeIf { it > 0 }, start.takeIf { it > 0 })); value("worker_cpu_ns", totalCpu); value("allocated_bytes_delta", null)
            value("target_stage_start_from_prepare_ns", offset(targetStart)); value("target_stage_end_from_prepare_ns", offset(targetEnd))
            value("submit_from_prepare_ns", offset(submitted.get())); value("handler_from_prepare_ns", offset(handler.get())); value("gate_from_prepare_ns", offset(gate.get()))
            value("token_invalid_from_prepare_ns", offset(observation.invalidatedAt.get())); value("cancel_observed_from_prepare_ns", offset(observation.observedAt.get()))
            value("work_exit_from_prepare_ns", offset(workExit)); value("worker_clean_from_prepare_ns", offset(clean)); value("owned_clean_from_prepare_ns", owned?.let(::offset))
            value("submitted_to_handler_ns", difference(handler.get().takeIf { it > 0 }, submitted.get().takeIf { it > 0 }))
            value("handler_to_gate_ns", difference(gateNs, handler.get().takeIf { it > 0 }))
            value("gate_to_observed_ns", difference(observation.observedAt.get().takeIf { it > 0 }, gateNs))
            value("gate_to_work_exit_ns", PreparationProbeTail.remainingWall(workExit.takeIf { it > 0 }, gateNs))
            value("gate_to_worker_clean_ns", PreparationProbeTail.remainingWall(clean.takeIf { it > 0 }, gateNs))
            value("gate_to_owned_clean_ns", PreparationProbeTail.remainingWall(owned, gateNs)); value("gate_worker_cpu_lower_ns", cpu.lowerNs); value("gate_worker_cpu_upper_ns", cpu.upperNs)
            value("gate_worker_cpu_width_ns", cpu.widthNs); value("gate_checkpoint_gap_wall_ns", cpu.gapWallNs)
            value("max_checkpoint_read_wall_ns", observation.samples.maxReadWallNs)
            value("max_checkpoint_gap_wall_ns", observation.samples.maxGapWallNs)
        }.also { check(it.keys().asSequence().toSet() == PreparationProbeContract.fields) }
    }

    private fun options() = SessionOptions("Synthetic preparation cancellation", "synthetic.home", setOf("synthetic.fixture"),
        true, 8, ModelProfile("https://example.invalid/v1", "synthetic-gui", "test"), ModelProfile("https://example.invalid/v1", "synthetic-planner", "test"),
        StartMode.HOME_AUTO, "synthetic.home", mapOf("synthetic.fixture" to "Synthetic fixture"))

    private fun JSONObject.value(key: String, value: Any?) { put(key, value ?: JSONObject.NULL) }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun buildFixtures(profile: PreparationProbeProfile): List<ByteArray> = when (profile) {
        PreparationProbeProfile.G_PATTERN -> listOf(png(false))
        PreparationProbeProfile.G_NOISE -> listOf(png(true))
        PreparationProbeProfile.P1_PATTERN -> listOf(png(false), png(false))
        PreparationProbeProfile.P1_MIXED -> listOf(png(true), png(false))
    }
    private fun png(noise: Boolean): ByteArray {
        val bitmap = Bitmap.createBitmap(1080, 2280, Bitmap.Config.ARGB_8888)
        val output = object : ByteArrayOutputStream() { fun clear() { buf.fill(0); reset() } }
        try {
            if (noise) {
                var state = 0x1234567; val row = IntArray(1080)
                try {
                    repeat(2280) { y ->
                        repeat(1080) { x ->
                            state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
                            row[x] = 0xff000000.toInt() or (state and 0x00ffffff)
                        }; bitmap.setPixels(row, 0, 1080, 0, y, 1080, 1)
                    }
                } finally { row.fill(0) }
            } else {
                bitmap.eraseColor(Color.rgb(232, 239, 247)); val canvas = Canvas(bitmap); val paint = Paint().apply { isAntiAlias = true }
                repeat(18) { row ->
                    paint.color = if (row % 2 == 0) Color.WHITE else Color.rgb(218, 232, 246)
                    val y = 210f + row * 110f; canvas.drawRect(28f, y, 1052f, y + 90f, paint)
                    paint.color = Color.rgb(25, 38, 58); paint.textSize = 31f; canvas.drawText("Synthetic fixture $row", 48f, y + 55f, paint)
                }
            }
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); return output.toByteArray()
        } finally { bitmap.recycle(); output.clear() }
    }

    private companion object {
        const val GUI_REPLY = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"synthetic","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"completed\",\"message\":\"Synthetic complete\"}"}}]}}]}"""
        const val PLANNER_REPLY = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\"completion_status\":\"INCOMPLETE\",\"decision\":\"FALLBACK\",\"objective\":\"Synthetic original task\",\"completion_conditions\":[]}"}}]}"""
    }
}
