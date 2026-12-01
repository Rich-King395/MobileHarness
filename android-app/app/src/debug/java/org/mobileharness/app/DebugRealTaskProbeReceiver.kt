package org.mobileharness.app

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.core.RunSnapshot
import org.mobileharness.app.core.RunState
import org.mobileharness.app.core.SessionOptions
import org.mobileharness.app.core.StartMode
import org.mobileharness.app.measurement.MeasureStage
import org.mobileharness.app.measurement.MeasureStatus
import org.mobileharness.app.measurement.MeasurementRecorder
import org.mobileharness.app.measurement.MeasurementSnapshot
import org.mobileharness.app.measurement.PerformanceMarkers
import org.mobileharness.app.platform.ForegroundStabilityGate
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PlatformDiagnosticObserver
import org.mobileharness.app.storage.AuthorizedAppsStore
import org.mobileharness.app.ui.AppStrings
import java.util.ArrayDeque
import java.util.Locale

/** Debug-only, DUMP-protected bridge into the unmodified ordinary runtime. */
class DebugRealTaskProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG || intent.action != ACTION) return
        val app = context.applicationContext as HarnessApplication
        val command = intent.getStringExtra("command") ?: "status"
        val case = RealTaskProbeCase.entries.firstOrNull { it.name == intent.getStringExtra("case") }
        when (command) {
            "prepare", "start" -> {
                if (case == null) {
                    resultCode = 2; resultData = error("INVALID_ARGUMENT"); return
                }
                resultData = RealTaskProbeRegistry.begin(app, case, intent.getBooleanExtra("harness", true), command == "start").toString()
            }
            "status" -> resultData = RealTaskProbeRegistry.status().toString()
            "stop" -> resultData = RealTaskProbeRegistry.stop().toString()
            "verify" -> resultData = RealTaskProbeRegistry.verify().toString()
            else -> { resultCode = 2; resultData = error("INVALID_ARGUMENT"); return }
        }
        resultCode = 0
    }

    private fun error(code: String) = "{\"measurement_version\":\"0.2.0\",\"status\":\"REJECTED\",\"reason_code\":\"$code\"}"

    private companion object {
        const val ACTION = "org.mobileharness.app.action.DEBUG_REAL_TASK_PROBE"
    }
}

internal enum class RealTaskProbeCase(val target: String, val label: String, val task: String) {
    CALCULATOR_READONLY("com.google.android.calculator", "Calculator",
        "Open the authorized Calculator App. Calculate (23 + 47) * 6. Leave the final result visible and finish. Do not open other Apps."),
    CLOCK_READONLY("com.google.android.deskclock", "Clock",
        "Open the authorized Clock App and show the Stopwatch tab. Do not start, stop, reset, or change any timer, alarm, or clock. Finish once the Stopwatch tab is visible. Do not open other Apps."),
}

/** All state is Main-confined. No raw task, session identity or profile metadata is exported. */
private object RealTaskProbeRegistry {
    private var latest: RealTaskProbeRun? = null

    fun begin(app: HarnessApplication, case: RealTaskProbeCase, harness: Boolean, execute: Boolean): JSONObject {
        if (latest?.busy == true) return latest!!.summary().put("command_result", "BUSY")
        val run = RealTaskProbeRun(app, case, harness)
        latest = run
        run.prepare(execute)
        return run.summary()
    }

    fun status(): JSONObject = latest?.summary() ?: JSONObject().put("measurement_version", "0.2.0")
        .put("mode", "REAL_MODEL_READONLY").put("status", "NO_RUN").put("reason_code", "NONE")

    fun stop(): JSONObject {
        val run = latest ?: return status()
        run.stop()
        return run.summary()
    }

    fun verify(): JSONObject = latest?.verify() ?: realTaskOracle("NONE", "INCONCLUSIVE", "NO_RUN")
}

private class RealTaskProbeRun(
    private val app: HarnessApplication,
    private val case: RealTaskProbeCase,
    private val harness: Boolean,
) {
    private var phase = "PREPARING"
    private var reason = "NONE"
    private var terminalReason = "NONE"
    private var errorCode = "NONE"
    private var errorCategory = "NONE"
    private var startup: Job? = null
    private var monitor: Job? = null
    private var recorder: MeasurementRecorder? = null
    private var frozenRecords: MeasurementSnapshot? = null
    private var ownedSession = ""
    private var state = RunSnapshot()
    private var startedNs = 0L
    private var finishedNs = 0L
    private var cpuStartMs: Long? = null
    private var cpuEndMs: Long? = null
    private var pssStartKb: Long? = null
    private var pssEndKb: Long? = null
    private var interruptedByHuman = false
    private var prepared = false
    private var stopRequested = false
    private val imageSizes = RealTaskImageSizes()
    private var observedService: HarnessAccessibilityService? = null

    val busy: Boolean get() = startup?.isActive == true || monitor?.isActive == true ||
        phase in setOf("RUNNING", "STOPPING", "FINALIZING")

    fun prepare(execute: Boolean) {
        startup = app.scope.launch {
            try {
                val service = requireService()
                val profiles = withContext(Dispatchers.IO) {
                    val allowed = AuthorizedAppsStore(app).load()
                    if (case.target !in allowed) throw ProbeBlocked("APP_NOT_AUTHORIZED")
                    if (!app.profiles.hasKey("gui")) throw ProbeBlocked("GUI_NOT_CONFIGURED")
                    if (harness && !app.profiles.hasKey("planner")) throw ProbeBlocked("PLANNER_NOT_CONFIGURED")
                    app.profiles.metadata("gui") to app.profiles.metadata("planner")
                }
                if (app.packageManager.getLaunchIntentForPackage(case.target) == null) throw ProbeBlocked("APP_NOT_INSTALLED")
                prepared = true
                if (!execute) {
                    phase = "READY"
                    return@launch
                }
                phase = "STARTING"
                val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val home = app.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
                    ?: throw ProbeBlocked("HOME_UNAVAILABLE")
                val homes = app.packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                if (!home.enabled || !home.exported || !home.applicationInfo.enabled ||
                    homes.none { it.activityInfo.packageName == home.packageName && it.activityInfo.name == home.name }) {
                    throw ProbeBlocked("HOME_UNAVAILABLE")
                }
                app.startActivity(homeIntent.apply {
                    component = ComponentName(home.packageName, home.name)
                    selector = null
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                val stable = ForegroundStabilityGate()
                val homeReady = withTimeoutOrNull(8_000) {
                    while (true) {
                        requireService()
                        if (stable.sample(service.isInitialAppForeground(home.packageName), SystemClock.uptimeMillis())) return@withTimeoutOrNull true
                        delay(100)
                    }
                } == true
                if (!homeReady) throw ProbeBlocked("HOME_NOT_READY")
                requireService()
                pssStartKb = withContext(Dispatchers.IO) { samplePss() }
                requireService()
                val activeRecorder = MeasurementRecorder(capacity = 4096)
                if (!PerformanceMarkers.install(activeRecorder)) throw ProbeBlocked("MEASUREMENT_BUSY")
                recorder = activeRecorder
                if (service.diagnosticObserver != null) throw ProbeBlocked("DIAGNOSTIC_OBSERVER_BUSY")
                observedService = service
                service.diagnosticObserver = imageSizes
                cpuStartMs = Process.getElapsedCpuTime()
                startedNs = System.nanoTime()
                val previousSession = app.runtime.snapshot.value.sessionId
                app.runtime.start(SessionOptions(case.task, home.packageName, setOf(case.target), harness, 15,
                    profiles.first, profiles.second, StartMode.HOME_AUTO, home.packageName, mapOf(case.target to case.label)))
                val initial = withTimeoutOrNull(3_000) {
                    app.runtime.snapshot.first { it.sessionId.isNotBlank() && it.sessionId != previousSession }
                } ?: throw ProbeBlocked("RUNTIME_START_UNCONFIRMED")
                ownedSession = initial.sessionId
                phase = "RUNNING"
                monitor = app.scope.launch {
                    app.runtime.snapshot.collect { snapshot ->
                        if (snapshot.sessionId != ownedSession) {
                            if (ownedSession.isNotBlank()) { interrupt("SESSION_CHANGED"); monitor?.cancel() }
                            return@collect
                        }
                        if (!interruptedByHuman) state = snapshot
                        when (snapshot.state) {
                            RunState.MANUAL, RunState.PAUSING -> interrupt("HUMAN_CONTROL")
                            RunState.ENDED -> if (interruptedByHuman) {
                                phase = "INTERRUPTED_ENDED"
                                monitor?.cancel()
                            } else finish()
                            else -> Unit
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                if (phase in setOf("PREPARING", "STARTING")) { phase = "STOPPED"; reason = "PREPARATION_CANCELLED" }
                detachRecorder()
                throw cancelled
            } catch (blocked: ProbeBlocked) {
                detachRecorder()
                phase = "BLOCKED"; reason = blocked.code
            } catch (_: Exception) {
                detachRecorder()
                phase = "BLOCKED"; reason = "PREPARATION_FAILED"
            }
        }
    }

    private fun requireService(): HarnessAccessibilityService {
        val service = HarnessAccessibilityService.instance ?: throw ProbeBlocked("SERVICE_UNAVAILABLE")
        if (!service.connected || service.controls !== app.runtime) throw ProbeBlocked("SERVICE_UNAVAILABLE")
        if (service.competingServiceEnabled) throw ProbeBlocked("COMPETING_SERVICE")
        if (!service.readiness.value.unlocked) throw ProbeBlocked("DEVICE_LOCKED")
        if (service.diagnosticObserver != null) throw ProbeBlocked("DIAGNOSTIC_OBSERVER_BUSY")
        if (service.inputInFlight || app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED)) {
            throw ProbeBlocked("RUNTIME_BUSY")
        }
        return service
    }

    fun stop() {
        stopRequested = true
        if (ownedSession.isNotBlank() && app.runtime.snapshot.value.sessionId == ownedSession &&
            app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED)) {
            phase = "STOPPING"
            app.runtime.stop() // Ordinary native-input barrier remains authoritative.
        } else {
            startup?.cancel()
        }
    }

    private fun interrupt(code: String) {
        if (interruptedByHuman) return
        // Stop collection at the first PAUSING/MANUAL publication. No later CPU
        // or PSS sample is used to infer work performed during human ownership.
        interruptedByHuman = true
        detachRecorder()
        finishedNs = System.nanoTime()
        phase = "INTERRUPTED"
        reason = code
        terminalReason = "INTERRUPTED"
    }

    private suspend fun finish() {
        if (phase == "FINALIZING" || phase == "ENDED" || interruptedByHuman) return
        phase = "FINALIZING"
        detachRecorder()
        finishedNs = System.nanoTime()
        cpuEndMs = Process.getElapsedCpuTime()
        terminalReason = debugRealTaskTerminalReason(state.message)
        AppStrings.runtimeFailureCode(state.message)?.let { code ->
            errorCode = code
            errorCategory = when (code) {
                "TRANSPORT_ERROR", "API_ERROR", "INVALID_OUTPUT" -> "MODEL"
                "AUTHORIZATION_UNAVAILABLE", "SCREENSHOT_FAILED", "INPUT_FAILED", "INPUT_STATUS_UNKNOWN", "SERVICE_DISCONNECTED" -> "DEVICE"
                else -> "COORDINATOR"
            }
        }
        pssEndKb = withContext(Dispatchers.IO) { samplePss() }
        phase = "ENDED"
        monitor?.cancel()
    }

    private fun detachRecorder() {
        imageSizes.disable()
        observedService?.let { service -> if (service.diagnosticObserver === imageSizes) service.diagnosticObserver = null }
        observedService = null
        recorder?.let { owner -> PerformanceMarkers.remove(owner); frozenRecords = owner.snapshot() }
        recorder = null
    }

    fun verify(): JSONObject {
        fun outcome(status: String, reason: String) = realTaskOracle(case.name, status, reason)
        if (interruptedByHuman) return outcome("INCONCLUSIVE", "HUMAN_CONTROL")
        if (phase != "ENDED" || ownedSession.isBlank()) return outcome("INCONCLUSIVE", "RUN_NOT_ENDED")
        val current = app.runtime.snapshot.value
        if (current.sessionId != ownedSession || current.state != RunState.ENDED) return outcome("INCONCLUSIVE", "SESSION_CHANGED")
        val service = HarnessAccessibilityService.instance ?: return outcome("INCONCLUSIVE", "SERVICE_UNAVAILABLE")
        if (!service.connected || service.controls !== app.runtime) return outcome("INCONCLUSIVE", "SERVICE_UNAVAILABLE")
        if (service.inputInFlight) return outcome("INCONCLUSIVE", "INPUT_PENDING")
        if (!service.readiness.value.unlocked) return outcome("INCONCLUSIVE", "DEVICE_LOCKED")
        var root: AccessibilityNodeInfo? = null
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        var previousFlags: Int? = null
        try {
            val info = service.serviceInfo
            previousFlags = info.flags
            if (info.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS == 0) {
                service.serviceInfo = info.apply { flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
            }
            val activeRoot = service.rootInActiveWindow ?: return outcome("INCONCLUSIVE", "TARGET_UNAVAILABLE")
            root = activeRoot
            if (!activeRoot.refresh()) return outcome("INCONCLUSIVE", "UI_CHANGED")
            if (activeRoot.packageName?.toString() != case.target) return outcome("INCONCLUSIVE", "TARGET_NOT_FOREGROUND")
            pending.add(activeRoot)
            var visited = 0
            var calculatorResults = 0
            var calculatorMatches = 0
            var stopwatchLabels = 0
            var stopwatchSelected = false
            while (pending.isNotEmpty()) {
                val node = pending.removeLast()
                try {
                    if (++visited > 2048) return outcome("INCONCLUSIVE", "TREE_LIMIT")
                    if (node !== root && !node.refresh()) return outcome("INCONCLUSIVE", "UI_CHANGED")
                    if (node.packageName?.toString() == case.target && node.isVisibleToUser) {
                        if (case == RealTaskProbeCase.CALCULATOR_READONLY &&
                            node.viewIdResourceName == "${case.target}:id/result_final") {
                            calculatorResults++
                            if (debugRealTaskFinal420(node.text?.toString())) calculatorMatches++
                        } else if (case == RealTaskProbeCase.CLOCK_READONLY && debugRealTaskStopwatchLabel(node.text?.toString())) {
                            stopwatchLabels++
                            if (selectedWithinParents(node)) stopwatchSelected = true
                        }
                    }
                    for (index in 0 until node.childCount) node.getChild(index)?.let { pending.add(it) }
                } finally { if (node !== root) node.recycle() }
            }
            return if (case == RealTaskProbeCase.CALCULATOR_READONLY) when {
                calculatorResults == 0 -> outcome("INCONCLUSIVE", "FINAL_RESULT_UNAVAILABLE")
                calculatorResults != 1 -> outcome("INCONCLUSIVE", "MULTIPLE_FINAL_RESULTS")
                calculatorMatches == 1 -> outcome("PASS", "FINAL_RESULT_MATCHES")
                else -> outcome("FAIL", "FINAL_RESULT_MISMATCH")
            } else when {
                stopwatchSelected -> outcome("PASS", "STOPWATCH_TAB_SELECTED")
                stopwatchLabels == 0 -> outcome("INCONCLUSIVE", "STOPWATCH_LABEL_UNAVAILABLE")
                else -> outcome("INCONCLUSIVE", "STOPWATCH_SELECTION_NOT_CONFIRMED")
            }
        } catch (_: Exception) {
            return outcome("INCONCLUSIVE", "UI_CHECK_FAILED")
        } finally {
            while (pending.isNotEmpty()) pending.removeLast().let { if (it !== root) it.recycle() }
            root?.recycle()
            previousFlags?.let { saved ->
                try {
                    service.serviceInfo = service.serviceInfo.apply { flags = saved }
                } catch (_: Exception) {
                    return outcome("INCONCLUSIVE", "FLAGS_RESTORE_FAILED")
                }
            }
        }
    }

    private fun selectedWithinParents(node: AccessibilityNodeInfo): Boolean {
        if (node.isSelected) return true
        var parent = node.parent
        try {
            repeat(3) { index ->
                val value = parent ?: return false
                if (value.isVisibleToUser && value.isSelected) return true
                if (index == 2) return false
                val next = value.parent
                value.recycle()
                parent = next
            }
            return false
        } finally { parent?.recycle() }
    }

    fun summary(): JSONObject {
        val rows = frozenRecords ?: recorder?.snapshot() ?: MeasurementSnapshot(emptyList(), 0, 0, 0)
        val aggregates = JSONArray()
        MeasureStage.entries.forEach { stage ->
            val values = rows.records.filter { it.stage == stage }
            if (values.isNotEmpty()) aggregates.put(JSONObject().apply {
                put("stage", stage.name); put("count", values.size)
                put("complete_count", values.count { it.status == MeasureStatus.COMPLETE })
                put("failed_count", values.count { it.status == MeasureStatus.FAILED })
                put("cancelled_count", values.count { it.status == MeasureStatus.CANCELLED })
                put("wall_total_ns", values.sumOf { it.durationNs })
                put("wall_max_ns", values.maxOf { it.durationNs })
            })
        }
        val recording = recorder != null && phase == "RUNNING" && !interruptedByHuman
        val cpu = if (interruptedByHuman || cpuStartMs == null) null else
            (cpuEndMs ?: if (recording) Process.getElapsedCpuTime() else null)?.let { (it - cpuStartMs!!).takeIf { value -> value >= 0 } }
        val elapsed = if (startedNs == 0L) null else ((finishedNs.takeIf { it != 0L } ?: System.nanoTime()) - startedNs).takeIf { it >= 0 }
        return JSONObject().apply {
            put("measurement_version", "0.2.0"); put("mode", "REAL_MODEL_READONLY")
            put("case_id", case.name); put("status", phase); put("reason_code", reason)
            put("runtime_state", state.state.name); put("harness_enabled", harness); put("gui_budget", 15)
            put("prepared", prepared); put("recording_enabled", recording); put("human_boundary_interrupted", interruptedByHuman)
            put("gui_steps_used", state.guiUsed); put("planner_calls_used", state.plannerUsed)
            put("terminal_reason", terminalReason); put("terminal_error_category", errorCategory); put("terminal_error_code", errorCode)
            put("intermediate_error_count_availability", "NOT_INSTRUMENTED")
            put("independent_task_verification", "NOT_PERFORMED")
            put("wall_duration_ns", elapsed ?: JSONObject.NULL); put("process_cpu_ms", cpu ?: JSONObject.NULL)
            put("pss_start_kb", pssStartKb ?: JSONObject.NULL); put("pss_end_kb", pssEndKb ?: JSONObject.NULL)
            put("pss_sampling", "ENDPOINTS_ONLY"); put("resource_scope", "HARNESS_PROCESS_ONLY")
            put("capture_callback_count", rows.records.count { it.stage == MeasureStage.CAPTURE_CALLBACK })
            put("encoded_frame_count", rows.records.count { it.stage == MeasureStage.PNG_ENCODE && it.status == MeasureStatus.COMPLETE })
            put("image_processing_wall_ns", rows.records.filter { it.stage in setOf(MeasureStage.PIXEL_COPY, MeasureStage.PNG_ENCODE, MeasureStage.PNG_OUTPUT_COPY) }.sumOf { it.durationNs })
            put("stage_summaries", aggregates)
            put("image_size_summary", imageSizes.summary())
            put("dropped", rows.dropped); put("incomplete", rows.incomplete); put("errors", rows.errors)
            put("stop_requested", stopRequested)
        }
    }

    private fun samplePss(): Long? = runCatching { Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss.toLong() }.getOrNull()
    private class ProbeBlocked(val code: String) : Exception()
}

/** Reads only scalar getters in the existing callback; never copies or retains the payload. */
private class RealTaskImageSizes : PlatformDiagnosticObserver {
    private var enabled = true
    private var count = 0L
    private var totalBytes = 0L
    private var minBytes = Long.MAX_VALUE
    private var maxBytes = 0L
    private var minWidth = Int.MAX_VALUE
    private var maxWidth = 0
    private var minHeight = Int.MAX_VALUE
    private var maxHeight = 0

    @Synchronized override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
        if (!enabled) return
        val size = png.size.toLong()
        val width = source.width
        val height = source.height
        count++
        totalBytes += size
        minBytes = minOf(minBytes, size); maxBytes = maxOf(maxBytes, size)
        minWidth = minOf(minWidth, width); maxWidth = maxOf(maxWidth, width)
        minHeight = minOf(minHeight, height); maxHeight = maxOf(maxHeight, height)
    }

    @Synchronized fun disable() { enabled = false }

    @Synchronized fun summary() = JSONObject().apply {
        put("count", count); put("png_bytes_total", totalBytes)
        put("png_bytes_min", if (count > 0) minBytes else JSONObject.NULL)
        put("png_bytes_max", if (count > 0) maxBytes else JSONObject.NULL)
        put("width_min", if (count > 0) minWidth else JSONObject.NULL)
        put("width_max", if (count > 0) maxWidth else JSONObject.NULL)
        put("height_min", if (count > 0) minHeight else JSONObject.NULL)
        put("height_max", if (count > 0) maxHeight else JSONObject.NULL)
    }
}

/** Closed terminal labels: a model completion claim never becomes task success. */
internal fun debugRealTaskTerminalReason(message: String): String = when (message) {
    "模型判断结束；结果待独立确认" -> "MODEL_DECLARED_COMPLETE"
    "模型无法继续" -> "MODEL_UNABLE"
    "已用完 GUI 额度" -> "BUDGET"
    "已停止，可继续手动操作" -> "STOPPED"
    "任务已中断" -> "INTERRUPTED"
    else -> if (AppStrings.runtimeFailureCode(message) != null) "DEVICE_OR_MODEL_ERROR" else "UNKNOWN"
}

private fun realTaskOracle(caseId: String, status: String, reason: String) = JSONObject()
    .put("measurement_version", "0.2.0").put("mode", "REAL_MODEL_READONLY")
    .put("case_id", caseId).put("oracle_status", status).put("oracle_reason", reason)

/** Only whitespace and directional formatting are removed, not digits or operators. */
internal fun debugRealTaskFinal420(text: String?): Boolean = text?.filterNot {
    it.isWhitespace() || it in "\u00a0\u202f\u200e\u200f\u2066\u2067\u2068\u2069"
} == "420"

internal fun debugRealTaskStopwatchLabel(text: String?): Boolean = text?.trim()?.lowercase(Locale.ROOT) in setOf("stopwatch", "秒表")
