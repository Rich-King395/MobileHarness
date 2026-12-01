package org.mobileharness.app.measurement

import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONObject
import org.mobileharness.app.core.*
import org.mobileharness.app.model.*
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors

internal enum class RealCaptureApp { YOUTUBE, WIKIPEDIA, CLOCK, CALCULATOR }
internal enum class RealAbRole { GUI, PLANNER }
internal enum class RealAbPath { TIMING, ALLOCATION }
internal enum class RealAbScenario { NORMAL, CANCEL }
internal enum class RealAbMode { REFERENCE, PIPELINED }
internal enum class RealAbPhase { SMOKE, WARMUP, MEASURED }

internal data class RealAbTrial(val seq: Int, val phase: RealAbPhase, val role: RealAbRole,
    val path: RealAbPath, val scenario: RealAbScenario, val pair: Int, val mode: RealAbMode)

/** A deterministic balanced plan, chosen before receiving any image or measuring any arm. */
internal object RealCaptureAbPlan {
    fun trials(app: RealCaptureApp): List<RealAbTrial> {
        val rows = mutableListOf<RealAbTrial>()
        fun add(phase: RealAbPhase, role: RealAbRole, path: RealAbPath, scenario: RealAbScenario, pair: Int, mode: RealAbMode) {
            rows.add(RealAbTrial(rows.size + 1, phase, role, path, scenario, pair, mode))
        }
        for (mode in RealAbMode.entries) add(RealAbPhase.SMOKE, RealAbRole.GUI, RealAbPath.TIMING, RealAbScenario.NORMAL, 0, mode)
        fun cell(role: RealAbRole, path: RealAbPath, scenario: RealAbScenario) {
            repeat(2) { for (mode in RealAbMode.entries) add(RealAbPhase.WARMUP, role, path, scenario, 0, mode) }
            for (pair in 1..12) {
                val firstR = (pair + app.ordinal + role.ordinal + path.ordinal + scenario.ordinal) % 2 == 0
                val modes = if (firstR) RealAbMode.entries else RealAbMode.entries.reversed()
                for (mode in modes) add(RealAbPhase.MEASURED, role, path, scenario, pair, mode)
            }
        }
        for (role in RealAbRole.entries) for (path in RealAbPath.entries) cell(role, path, RealAbScenario.NORMAL)
        if (app in setOf(RealCaptureApp.YOUTUBE, RealCaptureApp.WIKIPEDIA)) {
            for (path in RealAbPath.entries) cell(RealAbRole.GUI, path, RealAbScenario.CANCEL)
        }
        return rows
    }
}

internal object RealCaptureInputLimits {
    const val MAX_IMAGE = 16 * 1024 * 1024
    const val MAX_TOTAL = 32 * 1024 * 1024
    fun accepts(width: Int, height: Int, bytes: Int, previousBytes: Long): Boolean =
        width in 1..4096 && height in 1..4096 && bytes in 8..MAX_IMAGE && previousBytes >= 0 &&
            previousBytes + bytes <= MAX_TOTAL
}

internal object RealCaptureAbContract {
    val topFields = setOf("version", "status", "stage", "app", "code", "rows")
    val rowFields = setOf("seq", "phase", "role", "path", "scenario", "pair", "mode", "status", "reason",
        "input_png_bytes", "output_bytes", "worker_cpu_ns", "prepare_wall_ns", "allocation_before_bytes",
        "allocation_after_bytes", "allocated_bytes_delta", "allocation_availability", "gate_position",
        "gate_from_prepare_ns", "gate_to_owned_clean_ns", "source_unchanged", "bytes_equal", "owners_retired",
        "body_cleared", "transport_calls", "cpu_reads", "allocation_reads", "timer_retired")
    val codes = setOf("NONE", "INVALID_ARGUMENT", "BUSY", "NOT_PREPARED", "UNAUTHORIZED_PEER", "INPUT_REJECTED",
        "INPUT_TIMEOUT", "SOCKET_EOF", "SOCKET_IO", "MEMORY_GUARD", "PREPARATION_FAILED", "VERIFICATION_FAILED",
        "TIMEOUT", "STOPPED", "OWNER_RETIREMENT_UNCONFIRMED", "INTERNAL_ERROR")
}

internal data class RealCapturedInput(val width: Int, val height: Int, val png: ByteArray)
internal data class RealAbOutcome(val rows: List<JSONObject>, val code: String = "NONE")

/** Actual gateway preparation with images borrowed from the authenticated, memory-only socket. */
internal class RealCaptureAbEngine(private val context: Context) {
    val completedRows = mutableListOf<JSONObject>()
    suspend fun run(app: RealCaptureApp, inputs: List<RealCapturedInput>): RealAbOutcome {
        require(inputs.size == 2)
        val rows = completedRows
        rows.clear()
        val checks = inputs.map { digest(it.png) }
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            for (trial in RealCaptureAbPlan.trials(app)) {
                currentCoroutineContext().ensureActive()
                // No progress UI or JSON publication can run while the process-wide allocation window is open.
                delay(100)
                val selected = if (trial.role == RealAbRole.GUI) inputs.takeLast(1) else inputs
                val sourceChecks = if (trial.role == RealAbRole.GUI) checks.takeLast(1) else checks
                val row = one(trial, selected, sourceChecks, dispatcher)
                rows.add(row)
                if (row.getString("status") != "OK") return RealAbOutcome(rows, row.getString("reason"))
            }
            return RealAbOutcome(rows)
        } finally {
            // one() joins its worker and timer before returning or propagating cancellation.
            dispatcher.close()
            checks.forEach { it.fill(0) }
        }
    }

    private suspend fun one(t: RealAbTrial, input: List<RealCapturedInput>, checks: List<ByteArray>,
        dispatcher: CoroutineDispatcher): JSONObject = coroutineScope {
        val inputBytes = input.sumOf { it.png.size.toLong() }
        val value = base(t, inputBytes)
        val rt = Runtime.getRuntime()
        val needed = inputBytes * 12L + 24L * 1024L * 1024L
        if (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory()) < needed) {
            return@coroutineScope value.apply {
                put("status", "SKIPPED"); put("reason", "MEMORY_GUARD")
                put("source_unchanged", true); put("owners_retired", true); put("body_cleared", true); put("timer_retired", true)
            }
        }
        val plannerRole = t.role == RealAbRole.PLANNER
        val observation = PipelineAbObservation(plannerRole, t.path == RealAbPath.ALLOCATION)
        var calls = 0
        var outputBytes = 0
        var copy: ByteArray? = null
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                calls++; outputBytes = body.size; check(copy == null); copy = body.copyOf()
                return reply(plannerRole)
            }
            override fun cancelAll() = Unit
        }
        val gateway = QwenGateway(assets("1.1.0"), transport, assets("1.2.0"), prepareDispatcher = dispatcher,
            preparationMode = PreparationMode.valueOf(t.mode.name), preparationLifecycleObserver = observation)
        val options = options()
        val frames = input.mapIndexed { index, item -> ScreenFrame("real-input-$index", item.png, item.width, item.height) }
        val gui = if (!plannerRole) GuiContext(options, Phase.ORIGINAL, frame = frames.single()) else null
        val plan = if (plannerRole) PlannerContext(options, 1, emptyList(), frames, frames.last().id, frames.first().id) else null
        var exit = "NOT_RUN"
        var target: Job? = null
        var timer: Job? = null
        var timerRetired = t.scenario == RealAbScenario.NORMAL
        var bytesEqual: Boolean? = null
        var ownerRetired = false
        try {
            val tiny = Base64.getDecoder().decode(TINY_PNG)
            try {
                val warm = frames.mapIndexed { i, _ -> ScreenFrame("setup-$i", tiny, 1, 1) }
                if (plannerRole) gateway.preparePlanner(PlannerContext(options, 1, emptyList(), warm, warm.last().id, warm.first().id))
                else gateway.prepareGui(GuiContext(options, Phase.ORIGINAL, frame = warm.single()))
                gateway.cancelAll()
            } finally { tiny.fill(0) }
            observation.armed = true
            target = launch(start = CoroutineStart.LAZY) {
                try {
                    if (plannerRole) gateway.preparePlanner(checkNotNull(plan)) else gateway.prepareGui(checkNotNull(gui))
                    exit = "SUCCESS"
                } catch (cancelled: CancellationException) { exit = "CANCELLED"; throw cancelled }
                catch (_: Exception) { exit = "FAILED" }
                finally { observation.callerExitAt = System.nanoTime() }
            }
            val work = checkNotNull(target)
            if (t.scenario == RealAbScenario.CANCEL) timer = launch(Dispatchers.Default) {
                try {
                    observation.started.await()
                    val remaining = observation.start + 2_000_000L - System.nanoTime()
                    if (remaining > 0) delay((remaining + 999_999L) / 1_000_000L)
                    observation.gateAt = System.nanoTime()
                    observation.gateWorkerRunning = !observation.workerDone.isCompleted
                    gateway.cancelAll()
                    work.cancel()
                } finally { timerRetired = true }
            }
            work.start(); work.join()
            if (observation.start == 0L) { timer?.cancelAndJoin(); timerRetired = true } else timer?.join()
            if (observation.start > 0) observation.workerDone.await()
            observation.finishAllocation()
            if (t.scenario == RealAbScenario.NORMAL && exit == "SUCCESS") {
                if (plannerRole) gateway.planner(checkNotNull(plan)) else gateway.gui(checkNotNull(gui))
                val actual = checkNotNull(copy)
                val oracleTransport = object : ModelTransport {
                    override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                        bytesEqual = actual.contentEquals(body)
                        return reply(plannerRole)
                    }
                    override fun cancelAll() = Unit
                }
                val oracle = QwenGateway(assets("1.1.0"), oracleTransport, assets("1.2.0"), prepareDispatcher = dispatcher,
                    preparationMode = PreparationMode.REFERENCE)
                try {
                    if (plannerRole) { oracle.preparePlanner(checkNotNull(plan)); oracle.planner(plan) }
                    else { oracle.prepareGui(checkNotNull(gui)); oracle.gui(gui) }
                } finally { oracle.cancelAll() }
            }
            gateway.cancelAll()
            ownerRetired = work.isCompleted && (observation.start == 0L || observation.workerDone.isCompleted) && timerRetired
            val unchanged = input.indices.all { i -> digest(input[i].png).let { check ->
                try { check.contentEquals(checks[i]) } finally { check.fill(0) }
            } }
            val cleaned = !observation.bodyCreated || observation.bodyClearedAt > 0
            val functionOkay = unchanged && ownerRetired && cleaned && observation.sameThread && observation.monotonic &&
                observation.start > 0 && observation.cpuReads == 2 && observation.wall() != null && observation.workerCpu() != null &&
                if (t.scenario == RealAbScenario.NORMAL) exit == "SUCCESS" && calls == 1 && bytesEqual == true
                else calls == 0 && exit in setOf("SUCCESS", "CANCELLED")
            value.apply {
                put("status", if (functionOkay) "OK" else "FAILED")
                put("reason", if (functionOkay) "NONE" else if (exit == "FAILED") "PREPARATION_FAILED" else "VERIFICATION_FAILED")
                put("output_bytes", outputBytes); put("transport_calls", calls)
                putNullable("worker_cpu_ns", observation.workerCpu()); putNullable("prepare_wall_ns", observation.wall())
                putNullable("allocation_before_bytes", observation.allocationBefore); putNullable("allocation_after_bytes", observation.allocationAfter)
                putNullable("allocated_bytes_delta", PipelineAllocationCounter.delta(observation.allocationBefore, observation.allocationAfter))
                put("allocation_availability", PipelineAllocationCounter.availability(t.path == RealAbPath.ALLOCATION,
                    observation.allocationBefore, observation.allocationAfter, true))
                put("gate_position", observation.gatePosition())
                putNullable("gate_from_prepare_ns", observation.gateAt.takeIf { it > 0 && observation.start > 0 }?.minus(observation.start))
                putNullable("gate_to_owned_clean_ns", observation.residualWall())
                put("source_unchanged", unchanged); putNullable("bytes_equal", bytesEqual)
                put("owners_retired", ownerRetired); put("body_cleared", cleaned)
                put("cpu_reads", observation.cpuReads); put("allocation_reads", observation.allocationReads); put("timer_retired", timerRetired)
            }
        } finally {
            withContext(NonCancellable) {
                gateway.cancelAll()
                target?.cancelAndJoin(); timer?.cancelAndJoin()
                if (observation.start > 0) observation.workerDone.await()
                copy?.fill(0); copy = null
            }
        }
        check(value.keys().asSequence().toSet() == RealCaptureAbContract.rowFields)
        value
    }

    private fun base(t: RealAbTrial, bytes: Long) = JSONObject().apply {
        put("seq", t.seq); put("phase", t.phase.name); put("role", t.role.name); put("path", t.path.name)
        put("scenario", t.scenario.name); put("pair", t.pair); put("mode", t.mode.name)
        put("status", "FAILED"); put("reason", "PREPARATION_FAILED"); put("input_png_bytes", bytes)
        listOf("output_bytes", "transport_calls", "cpu_reads", "allocation_reads").forEach { put(it, 0) }
        listOf("worker_cpu_ns", "prepare_wall_ns", "allocation_before_bytes", "allocation_after_bytes", "allocated_bytes_delta",
            "gate_from_prepare_ns", "gate_to_owned_clean_ns", "bytes_equal").forEach { put(it, JSONObject.NULL) }
        put("allocation_availability", "NOT_INSTRUMENTED"); put("gate_position", "NOT_REQUESTED")
        listOf("source_unchanged", "owners_retired", "body_cleared", "timer_retired").forEach { put(it, false) }
    }

    private fun assets(bundle: String): (String) -> String = { name ->
        context.assets.open(PromptBundles.assetPath(bundle, name)).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    private fun options() = SessionOptions("Observe the current authorized public App page", "real.fixture.home",
        setOf("real.fixture.app"), true, 30, ModelProfile("https://example.invalid/v1", "fixed-gui", "test"),
        ModelProfile("https://example.invalid/v1", "fixed-planner", "test"), StartMode.HOME_AUTO,
        "real.fixture.home", mapOf("real.fixture.app" to "Authorized App"))

    private companion object {
        const val TINY_PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII="
        const val GUI_REPLY = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"fixed","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"completed\",\"message\":\"Fixed preparation verification\"}"}}]}}]}"""
        const val PLANNER_REPLY = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\"completion_status\":\"INCOMPLETE\",\"decision\":\"FALLBACK\",\"objective\":\"Fixed preparation objective\",\"completion_conditions\":[]}"}}]}"""
        fun reply(planner: Boolean) = (if (planner) PLANNER_REPLY else GUI_REPLY).toByteArray(Charsets.UTF_8)
        fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

private fun JSONObject.putNullable(key: String, value: Any?) { put(key, value ?: JSONObject.NULL) }
