package org.mobileharness.app.measurement

import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

internal enum class DeploymentEndReason {
    COMPLETED, USER_FINISH, CONTROL_INTERRUPTED, STATE_INTERRUPTED, STARTUP_FAILED,
    OWNER_TIMEOUT, RECORDER_BUSY, INVALIDATED,
}

/**
 * Pure bounded accounting for one explicitly armed task. Platform clocks, resource readers,
 * activation, physical retirement and export live outside this class. Only durations leave it.
 */
internal class DeploymentSession(val slot: String, val mode: String) {
    init { require(slot in setOf("D1", "D2", "D3", "D4") && mode in setOf("RESOURCE", "HANDOFF")) }

    private var beginNs: Long? = null
    private var beginCpu: Long? = null
    private var endNs: Long? = null
    private var endCpu: Long? = null
    private var entry = "NONE"
    private var harness: Boolean? = null
    private var status = "ARMED"
    private var reason = "NONE"
    private var runtimeEndReason = DeploymentRuntimeEndReason.NONE
    private var ownersRetired = false
    private var errors = 0
    private var dropped = 0
    private var abandonedLocal = 0
    private var guiAttempts = 0
    private var plannerAttempts = 0
    private var rssBaseline: Long? = null
    private var rssPeak: Long? = null
    private var rssLast: Long? = null
    private var rssSamples = 0
    private var rssLastNs: Long? = null
    private var lastWallNs: Long? = null
    private var lastUptimeMs: Long? = null
    private var lastNativeMs: Long? = null
    private var manual = false
    private var actionCoverageComplete = true
    private val actionCounts = IntArray(DeploymentActionKind.entries.size)
    private val actionResultCounts = IntArray(DeploymentActionResult.entries.size)
    private val localStarts = HashMap<LocalKey, Long>(8)
    private val activeCalls = HashMap<DeploymentRole, LocalKey>(2)
    private val intervals = ArrayList<Pair<Long, Long>>(MAX_INTERVALS)
    private val steps = ArrayList<Step>(MAX_STEPS)
    private val controls = ArrayList<Control>(MAX_CONTROLS)
    private var activeControl: Control? = null

    var started: Boolean = false
        private set
    var terminalSeen: Boolean = false
        private set
    val isFinal: Boolean get() = status in FINAL
    val isManual: Boolean get() = manual
    val resourceOpen: Boolean get() = mode == "RESOURCE" && beginNs != null && !isFinal && !manual
    val maySampleResources: Boolean get() = resourceOpen && !terminalSeen

    /** Check before platform clock/counter reads. HANDOFF never timestamps ordinary work. */
    fun acceptsSignal(signal: DeploymentSignal): Boolean {
        if (isFinal || (mode == "HANDOFF" && signal.point !in HANDOFF_POINTS)) return false
        if (manual && signal.point !in MANUAL_ALLOWED) return false
        if (manual && signal.point in setOf(DeploymentPoint.CONTROL_INPUT, DeploymentPoint.CONTROL_HANDLER) &&
            signal.control !in setOf(DeploymentControl.RETURN, DeploymentControl.STOP)) return false
        return true
    }

    fun accept(signal: DeploymentSignal, wallNs: Long, uptimeMs: Long, cpuMs: Long?) {
        if (!acceptsSignal(signal)) return
        if (wallNs < 0 || uptimeMs < 0 || (lastWallNs != null && wallNs < lastWallNs!!) ||
            (lastUptimeMs != null && uptimeMs < lastUptimeMs!!)) {
            error(); return
        }
        lastWallNs = wallNs
        lastUptimeMs = uptimeMs
        when (signal.point) {
            DeploymentPoint.SUBMIT -> {
                if (beginNs != null || started) { invalidate(wallNs, cpuMs); return }
                entry = "TASK_UI"; harness = signal.harness
                open(wallNs, cpuMs)
            }
            DeploymentPoint.TASK_START -> {
                if (started) { invalidate(wallNs, cpuMs); return }
                started = true; harness = signal.harness
                if (beginNs == null) { entry = "CORE"; open(wallNs, cpuMs) }
                else if (mode == "RESOURCE") addLocalInterval(checkNotNull(beginNs), wallNs)
                status = "RUNNING"
            }
            DeploymentPoint.STARTUP_END -> if (!started) finish(wallNs, cpuMs, true, DeploymentEndReason.STARTUP_FAILED)
            DeploymentPoint.TASK_TERMINAL -> {
                terminalSeen = true; status = "WAITING_OWNERS"
                runtimeEndReason = signal.runtimeEndReason
            }
            DeploymentPoint.ENVIRONMENT_UNAVAILABLE -> finish(wallNs, cpuMs, false, DeploymentEndReason.STATE_INTERRUPTED)
            DeploymentPoint.STATE -> when (signal.state) {
                RunState.PAUSING, RunState.MANUAL, RunState.UNCERTAIN, RunState.BLOCKED -> {
                    if (mode == "RESOURCE" && beginNs != null) finish(wallNs, cpuMs, false, DeploymentEndReason.STATE_INTERRUPTED)
                    if (signal.state == RunState.MANUAL) manual = true
                }
                else -> Unit
            }
            DeploymentPoint.CONTROL_INPUT -> {
                if (mode == "RESOURCE") {
                    if (beginNs != null) finish(wallNs, cpuMs, false, DeploymentEndReason.CONTROL_INTERRUPTED)
                } else controlInput(signal, uptimeMs)
            }
            DeploymentPoint.CONTROL_HANDLER -> {
                if (mode == "RESOURCE") {
                    if (beginNs != null) finish(wallNs, cpuMs, false, DeploymentEndReason.CONTROL_INTERRUPTED)
                } else controlHandler(signal, uptimeMs)
            }
            DeploymentPoint.DISPATCH_GATE -> if (mode == "HANDOFF") {
                activeControl?.takeIf { it.control == DeploymentControl.TAKEOVER && it.handler != null && it.gate == null }
                    ?.let { it.gate = uptimeMs; it.pending = signal.pendingInput; it.native = signal.nativeInput }
            }
            DeploymentPoint.MANUAL_GRANTED -> if (mode == "HANDOFF") {
                activeControl?.takeIf { it.control == DeploymentControl.TAKEOVER && it.handler != null && it.manual == null }
                    ?.let { it.manual = uptimeMs; it.status = "GRANTED"; if (it.pending && !it.native) it.nativeTerminal = lastNativeMs }
                manual = true
            }
            DeploymentPoint.RETURN_ACCEPTED -> if (mode == "HANDOFF") {
                manual = false
                val row = activeControl?.takeIf { it.control == DeploymentControl.RETURN } ?: newControl(
                    DeploymentControl.RETURN, DeploymentSource.INTERNAL)?.also { it.handler = uptimeMs }
                row?.let { it.returnAccepted = uptimeMs; it.status = "RETURNING"; activeControl = it }
            }
            DeploymentPoint.RETURN_FRAME_READY -> if (mode == "HANDOFF") {
                activeControl?.takeIf { it.control == DeploymentControl.RETURN && it.returnAccepted != null }
                    ?.let { it.frameReady = uptimeMs; it.status = "RETURNED" }
            }
            DeploymentPoint.INPUT_BEGIN -> if (mode == "HANDOFF" && !manual) {
                // A submitted perform may await layout before platform nativeInput becomes true.
                // Prior action terminals cannot stand in for this new outstanding operation.
                lastNativeMs = null
            }
            DeploymentPoint.NATIVE_TERMINAL -> if (mode == "HANDOFF" && !manual) {
                lastNativeMs = uptimeMs
                activeControl?.takeIf { it.control == DeploymentControl.TAKEOVER && it.handler != null && it.manual == null }
                    ?.let { it.nativeTerminal = uptimeMs }
            }
            DeploymentPoint.GUI_CALL_BEGIN -> if (resourceOpen) { guiAttempts++; callBegin(signal, DeploymentRole.GUI) }
            DeploymentPoint.PLANNER_CALL_BEGIN -> if (resourceOpen) { plannerAttempts++; callBegin(signal, DeploymentRole.PLANNER) }
            DeploymentPoint.GUI_PRE_BEGIN -> startLocal(DeploymentRole.GUI, "PRE", signal, wallNs)
            DeploymentPoint.PLANNER_PRE_BEGIN -> startLocal(DeploymentRole.PLANNER, "PRE", signal, wallNs)
            DeploymentPoint.GUI_PRE_END -> endLocal(DeploymentRole.GUI, "PRE", signal, wallNs)
            DeploymentPoint.PLANNER_PRE_END -> endLocal(DeploymentRole.PLANNER, "PRE", signal, wallNs)
            DeploymentPoint.RESPONSE_BYTES_READY -> startResponse(signal, wallNs)
            DeploymentPoint.RESPONSE_LOCAL_END -> endResponse(signal, wallNs)
            DeploymentPoint.RESPONSE_UNAVAILABLE -> responseUnavailable(signal)
            DeploymentPoint.CALL_STATUS -> callStatus(signal)
            DeploymentPoint.ACTION_RESULT -> acceptAction(signal)
            DeploymentPoint.GUI_CALL_END -> startLocal(DeploymentRole.GUI, "VALIDATION", signal, wallNs)
            DeploymentPoint.PLANNER_CALL_END -> startLocal(DeploymentRole.PLANNER, "VALIDATION", signal, wallNs)
            DeploymentPoint.GUI_LOCAL_END -> endLocal(DeploymentRole.GUI, "VALIDATION", signal, wallNs)
            DeploymentPoint.PLANNER_LOCAL_END -> endLocal(DeploymentRole.PLANNER, "VALIDATION", signal, wallNs)
            // Supplement-only markers do not alter frozen RESOURCE/HANDOFF accounting.
            DeploymentPoint.RETURN_RESOURCE_BEGIN, DeploymentPoint.GUI_REQUEST_READY, DeploymentPoint.PLANNER_FINISH -> Unit
        }
    }

    fun sampleRss(rssKb: Long, wallNs: Long) {
        if (!maySampleResources) return
        if (rssKb < 0 || wallNs < (beginNs ?: 0) || (rssLastNs != null && wallNs < rssLastNs!!)) { error(); return }
        if (rssSamples == MAX_SAMPLES) { drop(); return }
        if (rssBaseline == null) rssBaseline = rssKb
        rssPeak = maxOf(rssPeak ?: rssKb, rssKb); rssLast = rssKb; rssSamples++; rssLastNs = wallNs
    }

    /** Known wall spans may overlap; they are unioned, never added as independent costs. */
    fun addLocalInterval(startNs: Long, finishNs: Long) {
        if (!resourceOpen) return
        if (startNs < (beginNs ?: 0) || finishNs < startNs) { error(); return }
        if (intervals.size == MAX_INTERVALS) { drop(); return }
        intervals.add(startNs to finishNs)
    }

    fun finish(wallNs: Long, cpuMs: Long?, ownersRetired: Boolean, reason: DeploymentEndReason) {
        if (isFinal) return
        if (wallNs < 0 || (beginNs != null && wallNs < beginNs!!)) { error(); return }
        this.ownersRetired = ownersRetired
        endNs = wallNs
        endCpu = if (mode == "RESOURCE") cpuMs?.takeIf { it >= 0 } else null
        if (beginCpu != null && endCpu != null && endCpu!! < beginCpu!!) error()
        if (intervals.any { it.second > wallNs }) error()
        this.reason = reason.name
        val complete = reason == DeploymentEndReason.COMPLETED && started && terminalSeen &&
            (mode == "HANDOFF" || ownersRetired)
        status = if (errors > 0 || dropped > 0 || reason == DeploymentEndReason.INVALIDATED ||
            reason == DeploymentEndReason.RECORDER_BUSY) "INVALID" else if (complete) "COMPLETE" else "CENSORED"
        controls.filter { it.status in setOf("PENDING", "HANDLING", "RETURNING") }.forEach { it.status = "CENSORED" }
    }

    fun snapshot(): Map<String, Any?> {
        val cpu = if (mode == "RESOURCE" && beginCpu != null && endCpu != null && endCpu!! >= beginCpu!!) endCpu!! - beginCpu!! else null
        val local = if (mode == "RESOURCE" && beginNs != null) unionDuration(intervals) else null
        val normal = plannerAttempts == 0 && guiAttempts > 0 && status == "COMPLETE"
        val incompleteLocal = (localStarts.size.toLong() + abandonedLocal + missingResponseCoverage()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val cpuAvailability = when {
            mode != "RESOURCE" -> "NOT_INSTRUMENTED"
            status == "INVALID" -> "INVALID"
            cpu == null -> "UNAVAILABLE"
            status != "COMPLETE" -> "CENSORED"
            cpu == 0L -> "BELOW_RESOLUTION"
            else -> "MEASURED"
        }
        return linkedMapOf(
            "version" to VERSION, "slot" to slot, "mode" to mode, "status" to status, "reason" to reason,
            "runtime_end_reason" to runtimeEndReason.name,
            "scope" to if (mode == "RESOURCE") "OWN_PROCESS_NORMAL_RUNTIME" else "OWN_CONTROL_EVENTS_ONLY",
            "entry" to entry, "harness_enabled" to harness,
            "started" to started, "terminal_seen" to terminalSeen,
            "owners_retired" to if (mode == "RESOURCE") ownersRetired else null,
            "gui_attempts" to if (mode == "RESOURCE") guiAttempts else null,
            "planner_attempts" to if (mode == "RESOURCE") plannerAttempts else null,
            "cpu_ms" to cpu, "cpu_availability" to cpuAvailability,
            "cpu_ms_per_gui" to if (normal && cpu != null) cpu.toDouble() / guiAttempts else null,
            "rss_baseline_kb" to rssBaseline, "rss_peak_kb" to rssPeak, "rss_last_kb" to rssLast,
            "rss_samples" to rssSamples, "rss_availability" to when {
                mode != "RESOURCE" -> "NOT_INSTRUMENTED"; rssSamples > 0 -> "MEASURED"; else -> "UNAVAILABLE" },
            "local_known_ns" to local,
            "local_ns_per_gui" to if (normal && local != null && incompleteLocal == 0) local.toDouble() / guiAttempts else null,
            "local_availability" to when { mode != "RESOURCE" -> "NOT_INSTRUMENTED"; errors > 0 -> "INVALID";
                incompleteLocal > 0 || !isFinal || status != "COMPLETE" -> "PARTIAL"; else -> "MEASURED_KNOWN_SEGMENTS" },
            "local_scope" to "KNOWN_INTERVAL_UNION_NOT_ALL_LOCAL_OR_HTTP_WALL",
            "incomplete_local_spans" to incompleteLocal, "steps" to steps.map { it.json() },
            "controls" to controls.map { it.json() }, "errors" to errors, "dropped" to dropped,
        )
    }

    /** A sealed report owns its own detached receipt; no audit history or application IDs are read. */
    fun trialReceipt(): Map<String, Any?>? {
        if (mode != "RESOURCE" || !isFinal) return null
        val represented = actionCounts.sumOf { it.toLong() }
        val expected = steps.count { it.role == DeploymentRole.GUI && it.called &&
            it.callStatus == DeploymentCallStatus.SUCCEEDED }.toLong()
        return linkedMapOf(
            "schema" to "0.17.0-TRIAL-RECEIPT",
            "coverage" to if (status == "COMPLETE" && ownersRetired && actionCoverageComplete &&
                represented == expected) "COMPLETE" else "PARTIAL",
            "action_counts" to DeploymentActionKind.entries.filter { it != DeploymentActionKind.NONE }
                .associate { it.field to actionCounts[it.ordinal] },
            "action_result_counts" to DeploymentActionResult.entries.filter { it != DeploymentActionResult.NONE }
                .associate { it.field to actionResultCounts[it.ordinal] },
        )
    }

    /** Action totals need no clock or resource endpoint. HANDOFF and sealed owners reject them. */
    fun acceptAction(signal: DeploymentSignal) {
        if (signal.point != DeploymentPoint.ACTION_RESULT || !acceptsSignal(signal)) return
        recordAction(signal)
    }

    private fun open(wallNs: Long, cpuMs: Long?) {
        beginNs = wallNs; beginCpu = if (mode == "RESOURCE") cpuMs?.takeIf { it >= 0 } else null
        status = "RUNNING"
    }

    private fun invalidate(wallNs: Long, cpuMs: Long?) {
        error(); finish(wallNs, cpuMs, false, DeploymentEndReason.INVALIDATED)
    }

    private fun step(signal: DeploymentSignal, role: DeploymentRole): Step? {
        steps.lastOrNull { it.role == role && it.phase == signal.phase && it.index == signal.index }?.let { return it }
        if (steps.size == MAX_STEPS) { drop(); return null }
        if (signal.index < 0) { error(); return null }
        return Step(steps.size + 1, role, signal.phase, signal.index).also { steps.add(it) }
    }

    private fun callBegin(signal: DeploymentSignal, role: DeploymentRole) {
        val row = step(signal, role) ?: return
        if (row.called) error()
        row.called = true
        activeCalls[role] = LocalKey(role, signal.phase, signal.index, "CALL")
    }

    private fun startLocal(role: DeploymentRole, part: String, signal: DeploymentSignal, wallNs: Long) {
        if (!resourceOpen) return
        if (role == DeploymentRole.NONE || signal.index < 0) { error(); return }
        val row = step(signal, role)
        val key = LocalKey(role, signal.phase, signal.index, part)
        if (key !in localStarts && localStarts.size == MAX_OPEN_SPANS) { drop(); return }
        if (localStarts.putIfAbsent(key, wallNs) != null) {
            if (part == "PRE" && row?.called == false) {
                // A failed prepare consumes no GUI attempt; its retry can reuse the budget index.
                // Keep the old interval explicitly incomplete instead of timing through backoff.
                if (abandonedLocal < Int.MAX_VALUE) abandonedLocal++
                localStarts[key] = wallNs
            } else error()
        }
    }

    private fun responseSignal(signal: DeploymentSignal): DeploymentSignal? {
        val current = activeCalls[signal.role] ?: run { error(); return null }
        // Gateway's GUI context has no step index, and Planner context has no execution phase.
        // A live exchange is bound by its role's actual CALL_BEGIN, not a guessed context field.
        if (signal.role == DeploymentRole.PLANNER && signal.index != 0 && signal.index != current.index) {
            error(); return null
        }
        if (signal.role == DeploymentRole.GUI && signal.index != 0 && signal.index != current.index) {
            error(); return null
        }
        return signal.copy(phase = current.phase, index = current.index)
    }

    private fun startResponse(signal: DeploymentSignal, wallNs: Long) {
        if (!resourceOpen) return
        val resolved = responseSignal(signal) ?: return
        val row = steps.lastOrNull { it.role == resolved.role && it.phase == resolved.phase && it.index == resolved.index }
            ?: run { error(); return }
        if (row.responseOutcome != DeploymentResponseOutcome.UNKNOWN) { error(); return }
        row.responseOutcome = DeploymentResponseOutcome.BUFFER_RECEIVED
        startLocal(resolved.role, "RESPONSE", resolved, wallNs)
    }

    private fun responseUnavailable(signal: DeploymentSignal) {
        if (!resourceOpen) return
        val resolved = responseSignal(signal) ?: return
        val row = steps.lastOrNull { it.role == resolved.role && it.phase == resolved.phase && it.index == resolved.index }
            ?: run { error(); return }
        if (row.responseOutcome != DeploymentResponseOutcome.UNKNOWN) { error(); return }
        row.responseOutcome = DeploymentResponseOutcome.NO_BUFFER_ERROR
    }

    private fun callStatus(signal: DeploymentSignal) {
        if (!resourceOpen) return
        val row = steps.lastOrNull { it.role == signal.role && it.phase == signal.phase && it.index == signal.index && it.called }
            ?: run { error(); return }
        if (row.callStatus != DeploymentCallStatus.NONE || signal.callStatus == DeploymentCallStatus.NONE) { error(); return }
        row.callStatus = signal.callStatus
    }

    private fun recordAction(signal: DeploymentSignal) {
        if (!resourceOpen || terminalSeen) return
        val row = steps.lastOrNull { it.role == DeploymentRole.GUI && it.phase == signal.phase &&
            it.index == signal.index && it.called }
        if (signal.role != DeploymentRole.GUI || row == null || row.actionRecorded ||
            signal.actionKind == DeploymentActionKind.NONE || signal.actionResult == DeploymentActionResult.NONE) {
            actionCoverageComplete = false
            return
        }
        row.actionRecorded = true
        val kind = signal.actionKind.ordinal
        val result = signal.actionResult.ordinal
        if (actionCounts[kind] == Int.MAX_VALUE || actionResultCounts[result] == Int.MAX_VALUE) {
            actionCoverageComplete = false
            return
        }
        actionCounts[kind]++; actionResultCounts[result]++
    }

    private fun missingResponseCoverage(): Int = if (mode != "RESOURCE") 0 else steps.count { row ->
        row.called && (row.responseOutcome == DeploymentResponseOutcome.UNKNOWN ||
            row.responseOutcome == DeploymentResponseOutcome.BUFFER_RECEIVED && row.response == null &&
            LocalKey(row.role, row.phase, row.index, "RESPONSE") !in localStarts)
    }

    private fun endResponse(signal: DeploymentSignal, wallNs: Long) {
        if (!resourceOpen) return
        val resolved = responseSignal(signal) ?: return
        endLocal(resolved.role, "RESPONSE", resolved, wallNs)
    }

    private fun endLocal(role: DeploymentRole, part: String, signal: DeploymentSignal, wallNs: Long) {
        if (!resourceOpen) return
        val key = LocalKey(role, signal.phase, signal.index, part)
        val begin = localStarts.remove(key) ?: run { error(); return }
        addLocalInterval(begin, wallNs)
        val duration = (wallNs - begin).takeIf { it >= 0 }
        steps.lastOrNull { it.role == role && it.phase == signal.phase && it.index == signal.index }?.let {
            when (part) {
                // Failed preparation can finish before a call is charged and
                // retry the same index. Preserve both measured work intervals.
                "PRE" -> it.pre = duration?.let { elapsed -> Math.addExact(it.pre ?: 0L, elapsed) }
                "RESPONSE" -> it.response = duration
                "VALIDATION" -> it.validation = duration
            }
        }
    }

    private fun controlInput(signal: DeploymentSignal, now: Long) {
        if (signal.control == DeploymentControl.NONE) { error(); return }
        activeControl?.takeIf { it.handler == null && it.status == "PENDING" }?.status = "SUPERSEDED"
        val row = newControl(signal.control, signal.source) ?: return
        row.input = signal.inputUptimeMs?.takeIf { signal.source != DeploymentSource.INTERNAL && it >= 0 && it <= now }
        if (signal.inputUptimeMs != null && row.input == null) row.status = "INVALID"
        activeControl = row
    }

    private fun controlHandler(signal: DeploymentSignal, now: Long) {
        if (signal.control == DeploymentControl.NONE) { error(); return }
        val row = activeControl?.takeIf { it.control == signal.control && it.handler == null && it.status == "PENDING" }
            ?: newControl(signal.control, DeploymentSource.INTERNAL) ?: return
        row.handler = now; row.pending = signal.pendingInput; row.native = signal.nativeInput; row.status = "HANDLING"
        activeControl = row
    }

    private fun newControl(control: DeploymentControl, source: DeploymentSource): Control? {
        if (controls.size == MAX_CONTROLS) { drop(); return null }
        return Control(controls.size + 1, control, source).also { controls.add(it) }
    }

    private fun error() { if (errors < Int.MAX_VALUE) errors++ }
    private fun drop() { if (dropped < Int.MAX_VALUE) dropped++ }
    private data class LocalKey(val role: DeploymentRole, val phase: Phase, val index: Int, val part: String)
    private class Step(val seq: Int, val role: DeploymentRole, val phase: Phase, val index: Int) {
        var pre: Long? = null; var response: Long? = null; var validation: Long? = null
        var called = false
        var responseOutcome = DeploymentResponseOutcome.UNKNOWN
        var callStatus = DeploymentCallStatus.NONE
        var actionRecorded = false
        fun json(): Map<String, Any?> = linkedMapOf("seq" to seq, "role" to role.name, "phase" to phase.name,
            "index" to index, "pre_ns" to pre, "response_ns" to response, "validation_ns" to validation,
            "response_outcome" to responseOutcome.name, "call_status" to callStatus.name)
    }
    private class Control(val seq: Int, val control: DeploymentControl, val source: DeploymentSource) {
        var input: Long? = null; var handler: Long? = null; var gate: Long? = null; var manual: Long? = null
        var nativeTerminal: Long? = null; var returnAccepted: Long? = null; var frameReady: Long? = null
        var pending = false; var native = false; var status = "PENDING"
        private fun duration(a: Long?, b: Long?): Long? = if (a != null && b != null && b >= a) b - a else null
        fun json(): Map<String, Any?> = linkedMapOf("seq" to seq, "control" to control.name, "source" to source.name,
            "status" to status, "entry_time_available" to (input != null), "pending_input_at_gate" to pending,
            "native_input_at_gate" to native, "entry_to_handler_ms" to duration(input, handler),
            "handler_to_gate_ms" to duration(handler, gate), "gate_to_manual_ms" to duration(gate, manual),
            "entry_to_manual_ms" to duration(input, manual), "handler_to_manual_ms" to duration(handler, manual),
            "native_to_manual_ms" to duration(nativeTerminal, manual),
            "return_to_frame_ms" to duration(returnAccepted, frameReady))
    }

    companion object {
        const val VERSION = "0.17.0-DEPLOYMENT"
        const val MAX_STEPS = 256
        const val MAX_CONTROLS = 32
        const val MAX_INTERVALS = 4096
        const val MAX_SAMPLES = 4096
        const val MAX_OPEN_SPANS = 32
        private val FINAL = setOf("COMPLETE", "CENSORED", "INVALID")
        private val MANUAL_ALLOWED = setOf(DeploymentPoint.CONTROL_INPUT, DeploymentPoint.CONTROL_HANDLER,
            DeploymentPoint.MANUAL_GRANTED, DeploymentPoint.RETURN_ACCEPTED, DeploymentPoint.RETURN_FRAME_READY, DeploymentPoint.STATE,
            DeploymentPoint.TASK_TERMINAL, DeploymentPoint.ENVIRONMENT_UNAVAILABLE)
        private val HANDOFF_POINTS = MANUAL_ALLOWED + setOf(DeploymentPoint.SUBMIT, DeploymentPoint.STARTUP_END,
            DeploymentPoint.TASK_START, DeploymentPoint.DISPATCH_GATE, DeploymentPoint.INPUT_BEGIN, DeploymentPoint.NATIVE_TERMINAL)

        internal fun unionDuration(spans: List<Pair<Long, Long>>): Long {
            if (spans.isEmpty()) return 0
            val sorted = spans.sortedWith(compareBy<Pair<Long, Long>> { it.first }.thenBy { it.second })
            var begin = sorted.first().first; var end = sorted.first().second; var total = 0L
            for ((nextBegin, nextEnd) in sorted.drop(1)) {
                if (nextBegin <= end) end = maxOf(end, nextEnd)
                else { total = Math.addExact(total, end - begin); begin = nextBegin; end = nextEnd }
            }
            return Math.addExact(total, end - begin)
        }
    }
}
