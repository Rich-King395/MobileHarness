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
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.core.*
import org.mobileharness.app.model.*
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** D1 is normal synthetic preparation only; this isolated shell entry never opens a device window. */
class PreparationCostProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val selection = runCatching {
            PreparationCostSelection(
                PreparationProbeProfile.valueOf(intent.getStringExtra("profile") ?: "G_PATTERN"),
                PreparationMode.valueOf(intent.getStringExtra("mode") ?: "REFERENCE"),
                PreparationCostPath.valueOf(intent.getStringExtra("measurement_path") ?: "ENDPOINT"),
            )
        }.getOrNull()
        if (selection == null) { resultCode = 2; resultData = failure("INVALID_ARGUMENT"); return }
        if (!busy.compareAndSet(false, true)) { resultCode = 3; resultData = failure("BUSY"); return }
        val pending = goAsync()
        executor.execute {
            try {
                pending.resultData = PreparationCostProbe(context.applicationContext, selection).run().toString()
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
        const val ACTION = "org.mobileharness.app.measurement.RUN_PREPARATION_COST_PROBE"
        val executor = Executors.newSingleThreadExecutor()
        val busy = AtomicBoolean()
        fun failure(code: String) = "{\"measurement_version\":\"0.8.0-D1\",\"status\":\"FAILED\",\"reason_code\":\"$code\"}"
    }
}

internal enum class PreparationCostPath { COARSE, ENDPOINT }
internal data class PreparationCostSelection(
    val profile: PreparationProbeProfile,
    val mode: PreparationMode,
    val path: PreparationCostPath,
) {
    init {
        // D1 parent/child spans describe the original three implementations only.
        require(mode in setOf(PreparationMode.REFERENCE, PreparationMode.CHUNKED, PreparationMode.CANCELLABLE))
    }
    val planner get() = profile in setOf(PreparationProbeProfile.P1_PATTERN, PreparationProbeProfile.P1_MIXED)
}

/** Literal, closed field contract: application content and in-process identities cannot be exported. */
internal object PreparationCostProbeContract {
    val strings = setOf("measurement_version", "prompt_bundle_version", "profile", "mode", "measurement_path", "status",
        "reason_code", "scope", "role", "worker_exit", "verification_status", "cleanup_scope", "cpu_scope", "clock_domain",
        "stage_semantics", "allocated_bytes_availability")
    val booleans = setOf("hot_observer_installed", "cost_observer_installed", "worker_returned", "body_created", "body_cleared",
        "cleanup_complete", "input_unchanged", "worker_thread_match", "clock_monotonic", "guard_skipped", "stale_transport",
        "capture_disabled_at_manual", "manual_reached", "timer_retired", "reference_checked", "normal_bytes_equal", "recording_complete")
    val counts = setOf("input_png_bytes", "output_bytes", "gui_steps_used", "planner_calls_used", "gui_gateway_calls",
        "planner_gateway_calls", "target_transport_calls", "setup_gui_gateway_calls", "observations", "manual_observations",
        "native_dispatch_count", "setup_takeovers", "setup_returns", "endpoint_cpu_reads", "stage_cpu_reads", "record_count",
        "record_dropped", "record_errors", "complete_spans", "cancelled_spans", "failed_spans", "dropped", "incomplete", "errors")
    val nullableCounts = setOf("prepare_wall_ns", "worker_cpu_ns", "work_exit_from_prepare_ns", "worker_clean_from_prepare_ns",
        "owned_clean_from_prepare_ns", "allocated_bytes_delta")
    val arrays = setOf("records")
    val fields = strings + booleans + counts + nullableCounts + arrays
    val recordFields = setOf("stage", "status", "image_index", "domain", "parent_stage", "depth", "start_from_prepare_ns",
        "end_from_prepare_ns", "wall_ns", "cpu_ns", "cpu_availability", "cleanup_accounting", "owned_capacity_bytes", "written_bytes", "cleared_bytes")
}

internal data class PreparationCostRecord(
    val stage: PreparationCostStage,
    val imageIndex: Int,
    val worker: Boolean,
    val parent: String,
    val depth: Int,
    val start: Long,
    val startCpu: Long?,
    var end: Long = 0,
    var endCpu: Long? = null,
    var status: PreparationCostStatus? = null,
    var capacityBytes: Long = -1,
    var writtenBytes: Long = -1,
    var clearedBytes: Long = -1,
)

/**
 * Lifecycle and diagnostic stages are separate from PreparationObserver. ENDPOINT installs only
 * lifecycle callbacks and performs exactly four CPU reads. Records contain inclusive spans; a
 * BASE64_TOTAL parent includes its allocation/build/cleanup children and must not be added to them.
 * Thread identities are used only for in-memory validation. CALLER body cleanup never reads CPU.
 */
internal class PreparationCostObservation(
    private val selection: PreparationCostSelection,
    private val clock: () -> Long = System::nanoTime,
    private val cpu: () -> Long = Debug::threadCpuTimeNanos,
    private val thread: () -> Long = { Thread.currentThread().id },
    private val capacity: Int = 64,
) : PreparationLifecycleObserver, PreparationCostObserver {
    private var selected: PreparationControl? = null
    private var owner = 0L
    private var lastWorkerWall = 0L
    private var lastWorkerCpu = -1L
    private var firstCpu: Long? = null
    private var lastCpu: Long? = null
    private val open = ArrayList<PreparationCostRecord>()
    val records = ArrayList<PreparationCostRecord>()
    val workerDone = CompletableDeferred<Unit>()
    var start = 0L; private set
    var exitAt = 0L; private set
    var cleanAt = 0L; private set
    var bodyClearedAt = 0L; private set
    var bodyCreated = false; private set
    var sameThread = true; private set
    var monotonic = true; private set
    var endpointReads = 0; private set
    var stageReads = 0; private set
    var dropped = 0; private set
    var errors = 0; private set

    init { require(capacity > 0) }
    private fun mine(control: PreparationControl) = selected === control
    private fun onWorker(): Boolean = try { thread() == owner } catch (_: Exception) { errors++; false }
    private fun workerThread(): Boolean = onWorker().also { if (!it) sameThread = false }
    private fun time(worker: Boolean): Long = try {
        clock().also { value ->
            if (value <= 0 || worker && value < lastWorkerWall) monotonic = false
            if (worker) lastWorkerWall = value
        }
    } catch (_: Exception) { errors++; 0L }
    private fun readCpu(endpoint: Boolean): Long? {
        if (endpoint) endpointReads++ else stageReads++
        return try {
            cpu().also { value ->
                if (value < 0 || value < lastWorkerCpu) monotonic = false
                lastWorkerCpu = value
            }.takeIf { it >= 0 }
        } catch (_: Exception) { errors++; null }
    }

    override fun started(control: PreparationControl, role: PreparationRole) {
        val required = if (selection.planner) PreparationRole.PLANNER else PreparationRole.GUI
        if (role != required || selected != null) return
        selected = control
        try { owner = thread() } catch (_: Exception) { errors++; sameThread = false }
        firstCpu = readCpu(endpoint = true); start = time(worker = true); readCpu(endpoint = true)
    }
    override fun workExited(control: PreparationControl) {
        if (!mine(control)) return
        if (exitAt != 0L) { errors++; return }
        workerThread(); exitAt = time(worker = true)
    }
    override fun workerCleaned(control: PreparationControl) {
        if (!mine(control)) return
        try {
            if (cleanAt != 0L) { errors++; return }
            if (workerThread()) {
                readCpu(endpoint = true); cleanAt = time(worker = true); lastCpu = readCpu(endpoint = true)
            } else cleanAt = time(worker = false)
            if (open.any { it.worker }) errors++
        } finally { workerDone.complete(Unit) }
    }
    override fun bodyCreated(control: PreparationControl) { if (mine(control)) bodyCreated = true }
    override fun bodyCleared(control: PreparationControl) {
        if (!mine(control)) return
        if (bodyClearedAt != 0L) { errors++; return }
        bodyClearedAt = time(worker = false)
        if (bodyClearedAt < start || cleanAt > 0 && bodyClearedAt < cleanAt) monotonic = false
    }

    override fun begin(control: PreparationControl, stage: PreparationCostStage, imageOrdinal: Int): Any? {
        if (!mine(control)) return null
        if (selection.path != PreparationCostPath.COARSE) { errors++; return null }
        return try {
            val worker = onWorker()
            if (!worker && stage != PreparationCostStage.BODY_CLEANUP) { sameThread = false; errors++ }
            if (imageOrdinal !in -1..1) errors++
            if (records.size >= capacity) { dropped++; return null }
            val parent = open.lastOrNull { it.worker == worker }
            val record = PreparationCostRecord(stage, imageOrdinal, worker,
                parent?.stage?.name ?: if (worker) "WORKER" else "OWNED_RESULT",
                if (parent == null) 0 else parent.depth + 1,
                time(worker), if (worker) readCpu(endpoint = false) else null)
            records += record; open += record
            record
        } catch (_: Exception) { errors++; null }
    }
    override fun end(control: PreparationControl, token: Any, status: PreparationCostStatus,
                     capacityBytes: Long, writtenBytes: Long, clearedBytes: Long) {
        if (!mine(control)) return
        try {
            val record = token as? PreparationCostRecord
            if (record == null || records.none { it === record } || record.end != 0L) { errors++; return }
            val worker = onWorker()
            if (record.worker != worker) { sameThread = false; errors++ }
            if (open.lastOrNull { it.worker == record.worker } !== record) errors++
            record.endCpu = if (record.worker && worker) readCpu(endpoint = false) else null
            record.end = time(worker && record.worker); record.status = status
            if (record.end < record.start) monotonic = false
            if (capacityBytes < -1 || writtenBytes < -1 || clearedBytes < -1) errors++
            record.capacityBytes = capacityBytes; record.writtenBytes = writtenBytes; record.clearedBytes = clearedBytes
            open.remove(record)
        } catch (_: Exception) { errors++ }
    }

    fun duration(): Long? = delta(cleanAt, start)
    fun workerCpu(): Long? = if (sameThread && monotonic) firstCpu?.let { first -> lastCpu?.let { last ->
        if (last >= first) last - first else null
    } } else null
    fun ownedClean(): Long? = cleanAt.takeIf { it > 0 }?.let { clean ->
        if (!bodyCreated) clean else bodyClearedAt.takeIf { it > 0 }?.let { maxOf(clean, it) }
    }
    fun offset(value: Long): Long? = delta(value, start)
    fun valid(): Boolean = sameThread && monotonic && errors == 0 && dropped == 0 && endpointReads == 4 &&
        start > 0 && exitAt >= start && cleanAt >= exitAt && (workerCpu() ?: 0L) > 0 && open.isEmpty() &&
        bodyCreated && bodyClearedAt >= cleanAt &&
        (if (selection.path == PreparationCostPath.ENDPOINT) records.isEmpty() && stageReads == 0
        else records.isNotEmpty() && records.all { record ->
            record.status == PreparationCostStatus.COMPLETE && record.start >= start && record.end >= record.start &&
                if (record.worker) record.end <= cleanAt && record.startCpu != null && record.endCpu != null &&
                    record.startCpu >= 0 && record.endCpu!! >= record.startCpu
                else record.stage == PreparationCostStage.BODY_CLEANUP && record.start >= cleanAt &&
                    record.startCpu == null && record.endCpu == null
        } &&
            stageReads == records.count { it.worker } * 2)

    fun jsonRecords() = JSONArray().apply {
        records.forEach { record -> put(JSONObject().apply {
            put("stage", record.stage.name); put("status", (record.status ?: PreparationCostStatus.FAILED).name)
            put("image_index", record.imageIndex); put("domain", if (record.worker) "WORKER" else "CALLER")
            put("parent_stage", record.parent); put("depth", record.depth)
            value("start_from_prepare_ns", offset(record.start)); value("end_from_prepare_ns", offset(record.end))
            value("wall_ns", delta(record.end, record.start))
            val cpuNs = if (record.worker && sameThread && monotonic) record.startCpu?.let { begin ->
                record.endCpu?.let { end -> (end - begin).takeIf { it >= 0 } }
            } else null
            value("cpu_ns", cpuNs)
            put("cpu_availability", if (!record.worker) "CALLER_NOT_SAMPLED" else if (cpuNs != null) "WORKER_SAME_THREAD" else "INVALID")
            put("cleanup_accounting", if (record.capacityBytes >= 0 && record.writtenBytes >= 0 && record.clearedBytes >= 0)
                "OWNED_MUTABLE_BYTES" else "NOT_INSTRUMENTED")
            value("owned_capacity_bytes", record.capacityBytes.takeIf { it >= 0 })
            value("written_bytes", record.writtenBytes.takeIf { it >= 0 }); value("cleared_bytes", record.clearedBytes.takeIf { it >= 0 })
        }.also { check(it.keys().asSequence().toSet() == PreparationCostProbeContract.recordFields) }) }
    }
    private fun delta(end: Long, begin: Long): Long? = if (begin > 0 && end >= begin) end - begin else null
}

/** Real Coordinator/Gateway, fake phone and transport. Only the target worker enters the measurement window. */
private class PreparationCostProbe(private val context: Context, private val selection: PreparationCostSelection) {
    private val pngs = buildFixtures(selection.profile)
    private val inputBytes = pngs.sumOf { it.size }
    private val inputChecks = pngs.map(::digest)

    fun run(): JSONObject = try { runBlocking { collect() } } finally {
        pngs.forEach { it.fill(0) }; inputChecks.forEach { it.fill(0) }
    }

    private suspend fun collect(): JSONObject = coroutineScope {
        val controlScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val manual = AtomicBoolean()
        val capture = AtomicBoolean()
        val manualDisabled = AtomicBoolean()
        val manualSeen = AtomicBoolean()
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
        val takeovers = AtomicInteger()
        val returns = AtomicInteger()
        val outputBytes = AtomicInteger()
        val staleTransport = AtomicBoolean()
        val exchangeRole = AtomicReference(PreparationRole.GUI)
        val exit = AtomicReference("NOT_STARTED")
        val normalCopy = AtomicReference<ByteArray?>()
        var targetGui: GuiContext? = null
        var targetPlanner: PlannerContext? = null
        var inputUnchanged = false
        var bytesEqual = false
        var referenceChecked = false
        var finalState = RunSnapshot()
        var guardSkipped = false
        var ordinaryFailure = false
        var installed = false
        val observation = PreparationCostObservation(selection)
        val recorder = MeasurementRecorder(clock = System::nanoTime, capacity = 1024)
        val audit = object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) = Unit
            override fun event(event: String, data: Map<String, Any?>) = Unit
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
                val isTarget = exchangeRole.get() == if (selection.planner) PreparationRole.PLANNER else PreparationRole.GUI
                if (isTarget) {
                    targetCalls.incrementAndGet(); outputBytes.set(body.size)
                    if (manual.get()) staleTransport.set(true)
                    // This copy is on the caller, after workerCleaned; byte comparison happens after teardown.
                    normalCopy.set(body.copyOf()); targetTransport.complete(Unit)
                } else { setupCalls.incrementAndGet(); setupTransport.complete(Unit) }
                return CompletableDeferred<ByteArray>().await()
            }
            override fun cancelAll() = Unit
        }
        fun assets(bundle: String): (String) -> String = { name ->
            context.assets.open(PromptBundles.assetPath(bundle, name)).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val delegate = QwenGateway(assets("1.1.0"), transport, assets("1.2.0"), prepareDispatcher = dispatcher,
            preparationMode = selection.mode, preparationObserver = null,
            preparationLifecycleObserver = observation,
            preparationCostObserver = observation.takeIf { selection.path == PreparationCostPath.COARSE })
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
        val coordinator = Coordinator(controlScope, gateway, phone, audit)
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
                            setupTransport.await(); takeovers.incrementAndGet(); coordinator.takeover()
                            coordinator.snapshot.first { it.state == RunState.MANUAL }
                            returns.incrementAndGet(); coordinator.giveBack()
                        }
                        targetTransport.await(); observation.workerDone.await(); targetCallDone.await()
                        coordinator.stop()
                        finalState = coordinator.snapshot.first { it.state == RunState.ENDED }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    withContext(Dispatchers.Main.immediate) { coordinator.stop() }
                    controlScope.cancel(); controlScope.coroutineContext.job.join()
                    dispatcher.close(); executor.shutdown()
                    while (!executor.isTerminated) delay(1)
                    if (installed) PerformanceMarkers.remove(recorder)
                }
            }
        } catch (failure: Throwable) {
            normalCopy.getAndSet(null)?.fill(0)
            throw failure
        }
        if (!guardSkipped && normalCopy.get() != null) {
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
            } catch (_: Exception) { referenceChecked = true; bytesEqual = false }
            finally { try { reference?.cancelAll() } finally { actual.fill(0); normalCopy.set(null) } }
        }
        inputUnchanged = pngs.indices.all { index -> digest(pngs[index]).let { value ->
            try { value.contentEquals(inputChecks[index]) } finally { value.fill(0) }
        } }
        val recording = recorder.snapshot()
        val cleanup = guardSkipped || observation.workerDone.isCompleted && observation.ownedClean() != null
        val budgetValid = guardSkipped || if (selection.planner) {
            finalState.guiUsed == 1 && finalState.plannerUsed == 1 && guiCalls.get() == 1 && plannerCalls.get() == 1 &&
                setupCalls.get() == 1 && takeovers.get() == 1 && returns.get() == 1 && observations.get() == 2 &&
                manualSeen.get() && manualDisabled.get()
        } else finalState.guiUsed == 1 && finalState.plannerUsed == 0 && guiCalls.get() == 1 && plannerCalls.get() == 0 &&
            setupCalls.get() == 0 && takeovers.get() == 0 && returns.get() == 0 && observations.get() == 1 && !manualSeen.get()
        val recordingComplete = recording.dropped == 0 && recording.incomplete == 0 && recording.errors == 0
        val reason = when {
            guardSkipped -> "MEMORY_GUARD"
            !cleanup -> "CLEANUP_NOT_CONFIRMED"
            !inputUnchanged -> "INPUT_CHANGED"
            ordinaryFailure || exit.get() != "SUCCESS" -> "PREPARATION_FAILED"
            staleTransport.get() || targetCalls.get() != 1 -> "STALE_TRANSPORT"
            !budgetValid || nativeInputs.get() != 0 || manualObservations.get() != 0 -> "BUDGET_MISMATCH"
            !referenceChecked || !bytesEqual -> "CONTENT_MISMATCH"
            !observation.valid() -> "CLOCK_OR_RECORD_INVALID"
            !recordingComplete -> "RECORDING_INCOMPLETE"
            else -> "NONE"
        }
        return@coroutineScope JSONObject().apply {
            put("measurement_version", "0.8.0-D1"); put("prompt_bundle_version", "1.2.0")
            put("profile", selection.profile.name); put("mode", selection.mode.name); put("measurement_path", selection.path.name)
            put("status", if (reason == "NONE") "OK" else if (guardSkipped) "SKIPPED" else "FAILED"); put("reason_code", reason)
            put("scope", "ISOLATED_SYNTHETIC"); put("role", if (selection.planner) "PLANNER" else "GUI"); put("worker_exit", exit.get())
            put("verification_status", if (referenceChecked) if (bytesEqual) "PASS" else "FAIL" else "NOT_PERFORMED")
            put("cleanup_scope", "TRACKED_MUTABLE_OWNERS_ONLY"); put("cpu_scope", "PREPARATION_WORKER_NOT_PROCESS_OR_ENERGY")
            put("clock_domain", "MONOTONIC_RELATIVE"); put("stage_semantics", "INCLUSIVE_NESTED_DO_NOT_SUM")
            put("allocated_bytes_availability", "NOT_INSTRUMENTED")
            put("hot_observer_installed", false); put("cost_observer_installed", selection.path == PreparationCostPath.COARSE)
            put("worker_returned", observation.workerDone.isCompleted); put("body_created", observation.bodyCreated)
            put("body_cleared", observation.bodyClearedAt > 0); put("cleanup_complete", cleanup); put("input_unchanged", inputUnchanged)
            put("worker_thread_match", observation.sameThread); put("clock_monotonic", observation.monotonic)
            put("guard_skipped", guardSkipped); put("stale_transport", staleTransport.get())
            put("capture_disabled_at_manual", manualDisabled.get()); put("manual_reached", manualSeen.get())
            // D1 has no delayed control job; the setup transition is awaited before the target starts.
            put("timer_retired", true); put("reference_checked", referenceChecked); put("normal_bytes_equal", bytesEqual)
            put("recording_complete", recordingComplete)
            put("input_png_bytes", inputBytes); put("output_bytes", outputBytes.get())
            put("gui_steps_used", finalState.guiUsed); put("planner_calls_used", finalState.plannerUsed)
            put("gui_gateway_calls", guiCalls.get()); put("planner_gateway_calls", plannerCalls.get())
            put("target_transport_calls", targetCalls.get()); put("setup_gui_gateway_calls", setupCalls.get())
            put("observations", observations.get()); put("manual_observations", manualObservations.get()); put("native_dispatch_count", nativeInputs.get())
            put("setup_takeovers", takeovers.get()); put("setup_returns", returns.get())
            put("endpoint_cpu_reads", observation.endpointReads); put("stage_cpu_reads", observation.stageReads)
            put("record_count", observation.records.size); put("record_dropped", observation.dropped); put("record_errors", observation.errors)
            put("complete_spans", recording.records.count { it.status == MeasureStatus.COMPLETE })
            put("cancelled_spans", recording.records.count { it.status == MeasureStatus.CANCELLED })
            put("failed_spans", recording.records.count { it.status == MeasureStatus.FAILED })
            put("dropped", recording.dropped); put("incomplete", recording.incomplete); put("errors", recording.errors)
            value("prepare_wall_ns", observation.duration()); value("worker_cpu_ns", observation.workerCpu())
            value("work_exit_from_prepare_ns", observation.offset(observation.exitAt))
            value("worker_clean_from_prepare_ns", observation.offset(observation.cleanAt))
            value("owned_clean_from_prepare_ns", observation.ownedClean()?.let(observation::offset)); value("allocated_bytes_delta", null)
            put("records", observation.jsonRecords())
        }.also { check(it.keys().asSequence().toSet() == PreparationCostProbeContract.fields) }
    }

    private fun options() = SessionOptions("Synthetic preparation cost", "synthetic.home", setOf("synthetic.fixture"),
        true, 8, ModelProfile("https://example.invalid/v1", "synthetic-gui", "test"), ModelProfile("https://example.invalid/v1", "synthetic-planner", "test"),
        StartMode.HOME_AUTO, "synthetic.home", mapOf("synthetic.fixture" to "Synthetic fixture"))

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

private fun JSONObject.value(key: String, value: Any?) { put(key, value ?: JSONObject.NULL) }
