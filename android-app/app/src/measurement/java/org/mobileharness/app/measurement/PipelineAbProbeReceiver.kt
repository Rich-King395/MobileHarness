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
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.core.*
import org.mobileharness.app.model.*
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Fixed synthetic preparation only. The measurement manifest must enforce DUMP. */
class PipelineAbProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val selection = runCatching {
            PipelineAbSelection(
                PipelineAbKind.valueOf(intent.getStringExtra("kind") ?: "PREPARATION"),
                PipelineAbProfile.valueOf(intent.getStringExtra("profile") ?: "G_PATTERN"),
                PipelineAbMode.valueOf(intent.getStringExtra("mode") ?: "REFERENCE"),
                PipelineAbScenario.valueOf(intent.getStringExtra("scenario") ?: "NORMAL"),
                PipelineAbPath.valueOf(intent.getStringExtra("measurement_path") ?: "TIMING"),
                PipelineAbPayload.valueOf(intent.getStringExtra("payload") ?: "NONE"),
                intent.getIntExtra("cancel_delay_ms", 0),
            )
        }.getOrNull()
        if (selection == null) { resultCode = 2; resultData = failure("INVALID_ARGUMENT"); return }
        if (!busy.compareAndSet(false, true)) { resultCode = 3; resultData = failure("BUSY"); return }
        val pending = goAsync()
        executor.execute {
            try {
                pending.resultData = runBlocking {
                    withTimeout(15_000) { PipelineAbProbe(context.applicationContext, selection).run() }
                }.toString()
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
        const val ACTION = "org.mobileharness.app.measurement.RUN_PIPELINE_AB_PROBE"
        val executor = Executors.newSingleThreadExecutor()
        val busy = AtomicBoolean()
        fun failure(reason: String) = "{\"measurement_version\":\"0.9.1-AB\",\"status\":\"FAILED\",\"reason_code\":\"$reason\"}"
    }
}

internal enum class PipelineAbKind { CALIBRATION, PREPARATION }
internal enum class PipelineAbProfile { NONE, G_PATTERN, G_NOISE, P1_PATTERN, P1_MIXED }
internal enum class PipelineAbMode { NONE, REFERENCE, PIPELINED }
internal enum class PipelineAbScenario { NONE, NORMAL, CANCEL }
internal enum class PipelineAbPath { TIMING, ALLOCATION }
internal enum class PipelineAbPayload(val bytes: Int) { NONE(0), EMPTY(0), SMALL(256 * 1024), LARGE(4 * 1024 * 1024) }

internal data class PipelineAbSelection(
    val kind: PipelineAbKind,
    val profile: PipelineAbProfile,
    val mode: PipelineAbMode,
    val scenario: PipelineAbScenario,
    val path: PipelineAbPath,
    val payload: PipelineAbPayload,
    val delayMs: Int,
) {
    init {
        if (kind == PipelineAbKind.CALIBRATION) {
            require(profile == PipelineAbProfile.NONE && mode == PipelineAbMode.NONE && scenario == PipelineAbScenario.NONE)
            require(path == PipelineAbPath.ALLOCATION && payload != PipelineAbPayload.NONE && delayMs == 0)
        } else {
            require(profile != PipelineAbProfile.NONE && mode != PipelineAbMode.NONE && payload == PipelineAbPayload.NONE)
            require(scenario == PipelineAbScenario.NORMAL && delayMs == 0 ||
                scenario == PipelineAbScenario.CANCEL && delayMs in setOf(2, 20) &&
                profile in setOf(PipelineAbProfile.G_NOISE, PipelineAbProfile.P1_MIXED))
        }
    }
    val planner get() = profile in setOf(PipelineAbProfile.P1_PATTERN, PipelineAbProfile.P1_MIXED)
}

/** A closed content-free contract shared with the host; not an application log. */
internal object PipelineAbProbeContract {
    val strings = setOf("measurement_version", "kind", "profile", "mode", "scenario", "measurement_path", "payload",
        "status", "reason_code", "worker_exit", "allocation_availability", "verification_status", "gate_position", "scope")
    val booleans = setOf("warmup_completed", "source_unchanged", "cleanup_complete", "body_created", "body_cleared",
        "worker_thread_match", "clock_monotonic", "timer_retired", "hot_observer_installed", "real_transport_used", "memory_guard_skipped")
    val numbers = setOf("cancel_delay_ms", "payload_bytes", "input_png_bytes", "output_bytes", "transport_calls",
        "worker_cpu_reads", "allocation_reads")
    val nullable = setOf("allocation_before_bytes", "allocation_after_bytes", "allocated_bytes_delta", "prepare_wall_ns",
        "worker_cpu_ns", "gate_from_prepare_ns", "gate_to_owned_clean_ns", "owned_clean_from_prepare_ns")
    val fields = strings + booleans + numbers + nullable
}

/** Runtime counters are approximate, process-wide, and may lag individual allocations. */
internal object PipelineAllocationCounter {
    fun read(): Long? = runCatching { Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()?.takeIf { it >= 0 } }.getOrNull()
    fun delta(before: Long?, after: Long?): Long? = if (before != null && after != null && after >= before) after - before else null
    fun availability(enabled: Boolean, before: Long?, after: Long?, nonempty: Boolean): String = when {
        !enabled -> "NOT_INSTRUMENTED"
        before == null || after == null -> "UNAVAILABLE"
        after < before -> "COUNTER_DECREASE"
        after == before && nonempty -> "ZERO_NONEMPTY"
        else -> "AVAILABLE"
    }
}

/** Lifecycle only: there are no per-block observers or CPU samples. Identities stay in memory. */
internal class PipelineAbObservation(
    private val planner: Boolean,
    private val allocation: Boolean,
    private val clock: () -> Long = System::nanoTime,
    private val cpu: () -> Long = Debug::threadCpuTimeNanos,
    private val thread: () -> Long = { Thread.currentThread().id },
    private val counter: () -> Long? = PipelineAllocationCounter::read,
) : PreparationLifecycleObserver {
    @Volatile var armed = false
    @Volatile var start = 0L; private set
    @Volatile var end = 0L; private set
    @Volatile var bodyCreated = false; private set
    @Volatile var bodyClearedAt = 0L; private set
    @Volatile var callerExitAt = 0L
    @Volatile var gateAt = 0L
    @Volatile var gateWorkerRunning = false
    var allocationBefore: Long? = null; private set
    var allocationAfter: Long? = null; private set
    var allocationReads = 0; private set
    var cpuReads = 0; private set
    var sameThread = true; private set
    var monotonic = true; private set
    private var selected: PreparationControl? = null
    private var owner = 0L
    private var firstCpu = -1L
    private var lastCpu = -1L
    val started = CompletableDeferred<Unit>()
    val workerDone = CompletableDeferred<Unit>()

    override fun started(control: PreparationControl, role: PreparationRole) {
        if (!armed || selected != null || role != if (planner) PreparationRole.PLANNER else PreparationRole.GUI) return
        selected = control; owner = thread()
        if (allocation) { allocationReads++; allocationBefore = counter() }
        cpuReads++; firstCpu = cpu(); start = clock()
        if (firstCpu < 0 || start <= 0) monotonic = false
        started.complete(Unit)
    }

    override fun bodyCreated(control: PreparationControl) { if (selected === control) bodyCreated = true }
    override fun bodyCleared(control: PreparationControl) { if (selected === control) bodyClearedAt = clock() }
    override fun workerCleaned(control: PreparationControl) {
        if (selected !== control) return
        if (owner != thread()) sameThread = false
        end = clock(); cpuReads++; lastCpu = cpu()
        if (end < start || lastCpu < firstCpu) monotonic = false
        workerDone.complete(Unit)
    }

    fun finishAllocation() { if (allocation) { allocationReads++; allocationAfter = counter() } }
    fun wall(): Long? = if (start > 0 && end >= start && monotonic) end - start else null
    fun workerCpu(): Long? = if (sameThread && monotonic && firstCpu >= 0 && lastCpu >= firstCpu) lastCpu - firstCpu else null
    fun gatePosition(): String = when {
        gateAt == 0L -> "NOT_REQUESTED"
        gateWorkerRunning && end > gateAt -> "WORKER_RUNNING"
        else -> "WORKER_FINISHED"
    }
    fun ownedClean(): Long? = if (end > 0 && callerExitAt > 0 && (!bodyCreated || bodyClearedAt > 0))
        maxOf(end, callerExitAt, bodyClearedAt) else null
    fun residualWall(): Long? = ownedClean()?.takeIf { gatePosition() == "WORKER_RUNNING" && it > gateAt }?.minus(gateAt)
}

/** A static escaping root is only used by the closed allocation calibration. */
private object PipelineAllocationEscape { @Volatile var held: ByteArray? = null }

private class PipelineAbProbe(private val context: Context, private val selection: PipelineAbSelection) {
    suspend fun run(): JSONObject = if (selection.kind == PipelineAbKind.CALIBRATION) calibrate() else prepare()

    private fun base(): JSONObject = JSONObject().apply {
        put("measurement_version", "0.9.1-AB"); put("scope", "ISOLATED_GATEWAY_PREPARATION")
        put("kind", selection.kind.name); put("profile", selection.profile.name); put("mode", selection.mode.name)
        put("scenario", selection.scenario.name); put("measurement_path", selection.path.name); put("payload", selection.payload.name)
        put("status", "OK"); put("reason_code", "NONE"); put("worker_exit", "NOT_RUN")
        put("allocation_availability", "NOT_INSTRUMENTED"); put("verification_status", "NOT_PERFORMED"); put("gate_position", "NOT_REQUESTED")
        PipelineAbProbeContract.booleans.forEach { put(it, false) }
        PipelineAbProbeContract.numbers.forEach { put(it, 0) }
        PipelineAbProbeContract.nullable.forEach { put(it, JSONObject.NULL) }
        put("cancel_delay_ms", selection.delayMs); put("payload_bytes", selection.payload.bytes)
    }

    private fun checked(value: JSONObject) = value.also { check(it.keys().asSequence().toSet() == PipelineAbProbeContract.fields) }

    private fun calibrate(): JSONObject {
        PipelineAllocationEscape.held = null // Initialize the escaping root before the first counter read.
        var bytes: ByteArray? = null
        var after: Long? = null
        val before = PipelineAllocationCounter.read()
        try {
            if (selection.payload != PipelineAbPayload.EMPTY) {
                bytes = ByteArray(selection.payload.bytes)
                PipelineAllocationEscape.held = bytes
                // Touch both ends; the array is retained and externally reachable through counterEnd.
                bytes[0] = 1; bytes[bytes.lastIndex] = 1
            }
            after = PipelineAllocationCounter.read()
            check(PipelineAllocationEscape.held === bytes)
        } finally { bytes?.fill(0); PipelineAllocationEscape.held = null }
        return checked(base().apply {
            put("warmup_completed", true); put("source_unchanged", true); put("cleanup_complete", true)
            put("worker_thread_match", true); put("clock_monotonic", true); put("timer_retired", true)
            put("allocation_reads", 2)
            value("allocation_before_bytes", before); value("allocation_after_bytes", after)
            value("allocated_bytes_delta", PipelineAllocationCounter.delta(before, after))
            put("allocation_availability", PipelineAllocationCounter.availability(true, before, after, selection.payload.bytes > 0))
        })
    }

    private suspend fun prepare(): JSONObject = coroutineScope {
        val pngs = fixtures(selection.profile)
        val checks = pngs.map(::digest)
        val inputBytes = pngs.sumOf { it.size.toLong() }
        val runtime = Runtime.getRuntime()
        val needed = inputBytes * 12L + 24L * 1024L * 1024L
        if (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory()) < needed) {
            pngs.forEach { it.fill(0) }; checks.forEach { it.fill(0) }
            return@coroutineScope checked(base().apply {
                put("status", "SKIPPED"); put("reason_code", "MEMORY_GUARD"); put("memory_guard_skipped", true)
                put("input_png_bytes", inputBytes); put("cleanup_complete", true); put("timer_retired", true)
            })
        }
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val observation = PipelineAbObservation(selection.planner, selection.path == PipelineAbPath.ALLOCATION)
        var calls = 0
        var outputBytes = 0
        var copy: ByteArray? = null
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                calls++; outputBytes = body.size; check(copy == null); copy = body.copyOf()
                return (if (selection.planner) PLANNER_REPLY else GUI_REPLY).toByteArray(Charsets.UTF_8)
            }
            override fun cancelAll() = Unit
        }
        val gateway = QwenGateway(assets("1.1.0"), transport, assets("1.2.0"), prepareDispatcher = dispatcher,
            preparationMode = PreparationMode.valueOf(selection.mode.name), preparationObserver = null,
            preparationLifecycleObserver = observation, preparationCostObserver = null)
        val options = options()
        val frames = pngs.mapIndexed { index, bytes -> ScreenFrame("synthetic-$index", bytes, 1080, 2280) }
        val gui = if (!selection.planner) GuiContext(options, Phase.ORIGINAL, frame = frames.single()) else null
        val planner = if (selection.planner) PlannerContext(options, 1, emptyList(), frames, frames.last().id, frames.first().id) else null
        var exit = "NOT_RUN"
        var callerDone = false
        var warm = false
        var timerDone = selection.scenario != PipelineAbScenario.CANCEL
        var verified = false
        var bytesEqual = false
        var unchanged = false
        var target: Job? = null
        var timer: Job? = null
        try {
            // Pre-initialize the actual role and automatic lazy assembler outside every measured window.
            val tiny = Base64.getDecoder().decode(TINY_PNG)
            try {
                val warmFrames = frames.mapIndexed { index, _ -> ScreenFrame("warm-$index", tiny, 1, 1) }
                if (selection.planner) gateway.preparePlanner(PlannerContext(options, 1, emptyList(), warmFrames,
                    warmFrames.last().id, warmFrames.first().id))
                else gateway.prepareGui(GuiContext(options, Phase.ORIGINAL, frame = warmFrames.single()))
                gateway.cancelAll()
                warm = true
            } finally { tiny.fill(0) }
            observation.armed = true
            target = launch(start = CoroutineStart.LAZY) {
                try {
                    if (selection.planner) gateway.preparePlanner(checkNotNull(planner)) else gateway.prepareGui(checkNotNull(gui))
                    exit = "SUCCESS"
                } catch (cancelled: CancellationException) { exit = "CANCELLED"; throw cancelled }
                catch (_: Exception) { exit = "FAILED" }
                finally { observation.callerExitAt = System.nanoTime(); callerDone = true }
            }
            val preparation = checkNotNull(target)
            if (selection.scenario == PipelineAbScenario.CANCEL) {
                timer = launch(Dispatchers.Default) {
                    try {
                        observation.started.await()
                        val due = observation.start + selection.delayMs * 1_000_000L
                        val remaining = due - System.nanoTime()
                        if (remaining > 0) delay((remaining + 999_999L) / 1_000_000L)
                        // This is the external request timestamp, not the later atomic invalidation instant.
                        observation.gateAt = System.nanoTime()
                        observation.gateWorkerRunning = !observation.workerDone.isCompleted
                        gateway.cancelAll()
                        preparation.cancel()
                    } finally { timerDone = true }
                }
            }
            preparation.start()
            preparation.join(); timer?.join(); observation.workerDone.await()
            // Includes caller handoff cleanup and timer retirement, excludes all fake exchange/oracle work.
            observation.finishAllocation()
            if (selection.scenario == PipelineAbScenario.NORMAL && exit == "SUCCESS") {
                if (selection.planner) gateway.planner(checkNotNull(planner)) else gateway.gui(checkNotNull(gui))
                val actual = checkNotNull(copy)
                val oracleTransport = object : ModelTransport {
                    override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                        verified = true; bytesEqual = actual.contentEquals(body)
                        return (if (selection.planner) PLANNER_REPLY else GUI_REPLY).toByteArray(Charsets.UTF_8)
                    }
                    override fun cancelAll() = Unit
                }
                val oracle = QwenGateway(assets("1.1.0"), oracleTransport, assets("1.2.0"), prepareDispatcher = dispatcher,
                    preparationMode = PreparationMode.REFERENCE)
                try {
                    if (selection.planner) { oracle.preparePlanner(checkNotNull(planner)); oracle.planner(planner) }
                    else { oracle.prepareGui(checkNotNull(gui)); oracle.gui(gui) }
                } finally { oracle.cancelAll() }
            }
            unchanged = pngs.indices.all { index -> digest(pngs[index]).let { value ->
                try { value.contentEquals(checks[index]) } finally { value.fill(0) }
            } }
            val cleanup = observation.workerDone.isCompleted && callerDone && (!observation.bodyCreated || observation.bodyClearedAt > 0)
            val clockValid = observation.sameThread && observation.monotonic && observation.wall() != null && observation.workerCpu() != null
            val reason = when {
                exit == "FAILED" || exit == "NOT_RUN" -> "PREPARATION_FAILED"
                !cleanup -> "CLEANUP_NOT_CONFIRMED"
                !unchanged -> "INPUT_CHANGED"
                selection.scenario == PipelineAbScenario.NORMAL && (exit != "SUCCESS" || !verified || !bytesEqual || calls != 1) -> "CONTENT_MISMATCH"
                selection.scenario == PipelineAbScenario.CANCEL && calls != 0 -> "CONTENT_MISMATCH"
                !clockValid -> "CLOCK_INVALID"
                else -> "NONE"
            }
            checked(base().apply {
                put("status", if (reason == "NONE") "OK" else "FAILED"); put("reason_code", reason); put("worker_exit", exit)
                put("verification_status", if (verified) if (bytesEqual) "PASS" else "FAIL" else "NOT_PERFORMED")
                put("gate_position", observation.gatePosition())
                put("warmup_completed", warm); put("source_unchanged", unchanged); put("cleanup_complete", cleanup)
                put("body_created", observation.bodyCreated); put("body_cleared", observation.bodyClearedAt > 0)
                put("worker_thread_match", observation.sameThread); put("clock_monotonic", observation.monotonic)
                put("timer_retired", timerDone && (timer == null || timer!!.isCompleted))
                put("input_png_bytes", inputBytes); put("output_bytes", outputBytes); put("transport_calls", calls)
                put("worker_cpu_reads", observation.cpuReads); put("allocation_reads", observation.allocationReads)
                value("prepare_wall_ns", observation.wall()); value("worker_cpu_ns", observation.workerCpu())
                value("gate_from_prepare_ns", observation.gateAt.takeIf { it >= observation.start && it > 0 }?.minus(observation.start))
                value("gate_to_owned_clean_ns", observation.residualWall())
                value("owned_clean_from_prepare_ns", observation.ownedClean()?.takeIf { selection.scenario == PipelineAbScenario.CANCEL }?.minus(observation.start))
                value("allocation_before_bytes", observation.allocationBefore); value("allocation_after_bytes", observation.allocationAfter)
                value("allocated_bytes_delta", PipelineAllocationCounter.delta(observation.allocationBefore, observation.allocationAfter))
                put("allocation_availability", PipelineAllocationCounter.availability(selection.path == PipelineAbPath.ALLOCATION,
                    observation.allocationBefore, observation.allocationAfter, true))
            })
        } finally {
            withContext(NonCancellable) {
                gateway.cancelAll(); target?.cancel(); timer?.cancel()
                target?.join(); timer?.join()
                if (observation.start > 0) observation.workerDone.await()
                dispatcher.close(); executor.shutdown()
                while (!executor.isTerminated) delay(1)
                copy?.fill(0); copy = null
                pngs.forEach { it.fill(0) }; checks.forEach { it.fill(0) }
            }
        }
    }

    private fun assets(bundle: String): (String) -> String = { name ->
        context.assets.open(PromptBundles.assetPath(bundle, name)).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    private fun options() = SessionOptions("Synthetic pipeline fixture", "synthetic.home", setOf("synthetic.fixture"), true, 30,
        ModelProfile("https://example.invalid/v1", "synthetic-gui", "test"), ModelProfile("https://example.invalid/v1", "synthetic-planner", "test"),
        StartMode.HOME_AUTO, "synthetic.home", mapOf("synthetic.fixture" to "Synthetic fixture"))

    private fun fixtures(profile: PipelineAbProfile): List<ByteArray> = when (profile) {
        PipelineAbProfile.G_PATTERN -> listOf(png(false))
        PipelineAbProfile.G_NOISE -> listOf(png(true))
        PipelineAbProfile.P1_PATTERN -> listOf(png(false), png(false))
        PipelineAbProfile.P1_MIXED -> listOf(png(true), png(false))
        PipelineAbProfile.NONE -> error("INVALID_PROFILE")
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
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
        const val TINY_PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII="
        const val GUI_REPLY = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"synthetic","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"completed\",\"message\":\"Synthetic complete\"}"}}]}}]}"""
        const val PLANNER_REPLY = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\"completion_status\":\"INCOMPLETE\",\"decision\":\"FALLBACK\",\"objective\":\"Synthetic original task\",\"completion_conditions\":[]}"}}]}"""
    }
}

private fun JSONObject.value(key: String, value: Any?) { put(key, value ?: JSONObject.NULL) }
