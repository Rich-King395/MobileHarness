package org.mobileharness.app.measurement

import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

/** Bounded numerical windows. No platform read or application payload enters this ledger. */
internal class DeploymentSupplementSession(
    val slot: String,
    val mode: String,
    private val idleDurationNs: Long = 30_000_000_000L,
) {
    init {
        require(slot in setOf("D1", "D2", "D3", "D4"))
        require(mode in setOf("IDLE", "RECOVERY_PREFIX"))
        require(idleDurationNs in 1..MAX_IDLE_NS)
    }

    var status: String = "ARMED"
        private set
    val isFinal: Boolean get() = status in FINAL
    var started: Boolean = false
        private set
    val resourceOpen: Boolean get() = started && !isFinal && !manual
    var guiCutoff: Int = 0
        private set
    val directFinishPending: Boolean get() = pendingDirectFinish

    /** Deadline decisions use the same monotonic domain as the actual resource start. */
    fun idleDue(wallNs: Long): Boolean = mode == "IDLE" && resourceOpen && beginNs != null &&
        wallNs >= beginNs!! && wallNs - beginNs!! >= idleDurationNs

    private val controls = DeploymentSession(slot, "HANDOFF")
    private var resource: DeploymentSession? = null
    private var harness: Boolean? = null
    private var sawTaskStart = false
    private var beginNs: Long? = null
    private var beginCpu: Long? = null
    private var endNs: Long? = null
    private var endCpu: Long? = null
    private var lastWallNs: Long? = null
    private var lastRssNs: Long? = null
    private var reason = "NONE"
    private var manual = false
    private var sawManual = false
    private var returnAccepted = false
    private var returnedFrame = false
    private var pendingDirectFinish = false
    private var directFinish = false
    private var confirmationFinish = false
    private var lastGuiPhase: Phase? = null
    private var executionReady = false
    private var executionPhase: Phase? = null
    private var checkUsed = false
    private var oldWork = false
    private var runtimeReason = DeploymentRuntimeEndReason.NONE
    private var errors = 0
    private var dropped = 0
    private var rssFirst: Long? = null
    private var rssPeak: Long? = null
    private var rssLast: Long? = null
    private var rssSum: Long? = null
    private var rssSamples = 0

    fun startIdle(wallNs: Long, cpuMs: Long?) {
        require(mode == "IDLE")
        if (isFinal) return
        if (started || wallNs < 0 || cpuMs != null && cpuMs < 0) {
            invalidate(wallNs.coerceAtLeast(0)); return
        }
        open(wallNs, cpuMs)
    }

    fun onSignal(
        signal: DeploymentSignal,
        wallNs: Long,
        uptimeMs: Long,
        cpuMs: Long? = null,
        oldWorkInFlight: Boolean = false,
    ) {
        if (isFinal) return
        if (mode == "IDLE") {
            if (signal.point in IDLE_INTERRUPTS ||
                signal.point == DeploymentPoint.STATE && signal.state !in INACTIVE) {
                close(wallNs, cpuMs, "INTERRUPTED")
            }
            return
        }
        // Old GUI indices cannot mutate the new window, including its clock validity.
        if (started && signal.role == DeploymentRole.GUI && signal.index in 1..guiCutoff) return
        if (!started && signal.point !in PRE_RETURN_POINTS) return
        if (!validTime(wallNs)) { invalidate(wallNs.coerceAtLeast(beginNs ?: 0)); return }
        if (controls.acceptsSignal(signal)) controls.accept(signal, wallNs, uptimeMs, null)
        when (signal.point) {
            DeploymentPoint.SUBMIT, DeploymentPoint.TASK_START -> {
                if (started) { close(wallNs, cpuMs, "INTERRUPTED"); return }
                if (harness != null && harness != signal.harness) {
                    invalidate(wallNs); return
                }
                harness = signal.harness
                if (signal.point == DeploymentPoint.TASK_START) sawTaskStart = true
            }
            DeploymentPoint.MANUAL_GRANTED -> { manual = true; sawManual = true }
            DeploymentPoint.RETURN_ACCEPTED -> { returnAccepted = sawManual }
            DeploymentPoint.STATE -> {
                if (signal.state == RunState.MANUAL) {
                    // An already committed MANUAL state forbids a final CPU read.
                    if (resourceOpen) close(wallNs, null, "INTERRUPTED")
                    manual = true; sawManual = true
                } else if (signal.state in setOf(RunState.PAUSING, RunState.BLOCKED, RunState.UNCERTAIN)) {
                    if (resourceOpen) close(wallNs, cpuMs, "INTERRUPTED")
                } else if (returnAccepted && signal.state != null) manual = false
            }
            DeploymentPoint.RETURN_RESOURCE_BEGIN -> {
                if (started || manual || !sawManual || !returnAccepted || signal.index < 0) {
                    invalidate(wallNs); return
                }
                guiCutoff = signal.index
                oldWork = oldWorkInFlight
                open(wallNs, cpuMs)
                // Reuse normal-runtime bounded span accounting; this is not a task submission.
                resource = DeploymentSession(slot, "RESOURCE").also {
                    it.accept(DeploymentSignal(DeploymentPoint.TASK_START, harness = harness == true),
                        wallNs, uptimeMs, cpuMs)
                }
            }
            DeploymentPoint.RETURN_FRAME_READY -> if (resourceOpen && !returnedFrame) {
                returnedFrame = true
                resource?.addLocalInterval(checkNotNull(beginNs), wallNs)
            }
            DeploymentPoint.GUI_REQUEST_READY -> if (resourceOpen && signal.index > guiCutoff &&
                signal.phase in setOf(Phase.ORIGINAL, Phase.RECOVERY)) {
                executionReady = true; executionPhase = signal.phase
                close(wallNs, cpuMs, "EXECUTION_REQUEST_READY")
            }
            DeploymentPoint.PLANNER_FINISH -> if (resourceOpen) {
                if (harness != true || signal.index != 2) { invalidate(wallNs); return }
                pendingDirectFinish = true
            }
            DeploymentPoint.TASK_TERMINAL -> {
                runtimeReason = signal.runtimeEndReason
                if (resourceOpen && pendingDirectFinish &&
                    runtimeReason == DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE) {
                    directFinish = true
                    close(wallNs, cpuMs, "DIRECT_FINISH")
                } else if (resourceOpen && harness == true && checkUsed && lastGuiPhase == Phase.CONFIRM &&
                    runtimeReason == DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE) {
                    confirmationFinish = true
                    close(wallNs, cpuMs, "CONFIRMATION_FINISH")
                } else close(wallNs, cpuMs, "TASK_TERMINAL_OTHER")
            }
            DeploymentPoint.ENVIRONMENT_UNAVAILABLE -> close(wallNs, null, "ENVIRONMENT_UNAVAILABLE")
            DeploymentPoint.STARTUP_END -> if (!sawTaskStart) close(wallNs, null, "STARTUP_FAILED")
            DeploymentPoint.CONTROL_INPUT, DeploymentPoint.CONTROL_HANDLER -> {
                if (resourceOpen) close(wallNs, cpuMs, "INTERRUPTED")
            }
            else -> if (resourceOpen && signal.point in RESOURCE_POINTS) {
                if (signal.phase in setOf(Phase.VERIFY, Phase.CONFIRM)) checkUsed = true
                if (signal.point == DeploymentPoint.GUI_CALL_BEGIN) lastGuiPhase = signal.phase
                resource?.accept(signal, wallNs, uptimeMs, cpuMs)
            }
        }
    }

    fun sampleRss(kb: Long, wallNs: Long) {
        if (!resourceOpen) return
        if (kb < 0 || wallNs < checkNotNull(beginNs) || lastRssNs != null && wallNs < lastRssNs!! ||
            lastWallNs != null && wallNs < lastWallNs!!) {
            invalidate(wallNs.coerceAtLeast(beginNs ?: 0)); return
        }
        if (rssSamples == DeploymentSession.MAX_SAMPLES) {
            dropped++; close(wallNs, null, "INVALIDATED"); return
        }
        val sum = try { Math.addExact(rssSum ?: 0, kb) } catch (_: ArithmeticException) {
            invalidate(wallNs); return
        }
        rssFirst = rssFirst ?: kb
        rssPeak = maxOf(rssPeak ?: kb, kb)
        rssLast = kb; rssSum = sum; rssSamples++; lastRssNs = wallNs; lastWallNs = wallNs
    }

    fun close(wallNs: Long, cpuMs: Long?, reason: String) {
        require(reason in REASONS && reason != "NONE")
        if (isFinal) return
        val timeValid = wallNs >= 0 && (beginNs == null || wallNs >= beginNs!!) &&
            (lastWallNs == null || wallNs >= lastWallNs!!)
        if (!timeValid) errors++
        endNs = if (started && timeValid) wallNs else null
        endCpu = cpuMs?.takeIf { it >= 0 && beginCpu != null && it >= beginCpu!! && !manual }
        if (cpuMs != null && (cpuMs < 0 || beginCpu != null && cpuMs < beginCpu!!)) errors++
        resource?.finish(if (timeValid) wallNs else beginNs ?: 0, endCpu, false, DeploymentEndReason.USER_FINISH)
        controls.finish(if (timeValid) wallNs else beginNs ?: 0, null, false, DeploymentEndReason.USER_FINISH)
        this.reason = reason
        val ledger = resource?.snapshot()
        val badLedger = (ledger?.get("errors") as? Int ?: 0) > 0 || (ledger?.get("dropped") as? Int ?: 0) > 0
        val complete = started && when (reason) {
            "IDLE_TIMER" -> mode == "IDLE" && endNs != null && endNs!! - checkNotNull(beginNs) >= idleDurationNs
            "EXECUTION_REQUEST_READY" -> mode == "RECOVERY_PREFIX" && executionReady
            "DIRECT_FINISH" -> mode == "RECOVERY_PREFIX" && directFinish
            "CONFIRMATION_FINISH" -> mode == "RECOVERY_PREFIX" && confirmationFinish
            else -> false
        }
        status = when {
            errors > 0 || dropped > 0 || badLedger || reason == "INVALIDATED" -> "INVALID"
            complete -> "COMPLETE"
            else -> "CENSORED"
        }
    }

    fun snapshot(): Map<String, Any?> {
        val ledger = resource?.snapshot()
        val duration = if (beginNs != null && endNs != null) endNs!! - beginNs!! else null
        val cpu = if (beginCpu != null && endCpu != null) endCpu!! - beginCpu!! else null
        val incomplete = if (mode == "IDLE" || !started) 0 else
            ((ledger?.get("incomplete_local_spans") as? Int ?: 0).toLong() + if (returnedFrame) 0 else 1)
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val allErrors = (errors.toLong() + (ledger?.get("errors") as? Int ?: 0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val allDropped = (dropped.toLong() + (ledger?.get("dropped") as? Int ?: 0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return linkedMapOf(
            "version" to VERSION, "slot" to slot, "mode" to mode, "status" to status, "reason" to reason,
            "scope" to if (mode == "IDLE") "OWN_PROCESS_IDLE_WINDOW" else "OWN_PROCESS_RETURN_PREPARATION_PREFIX",
            "started" to started, "harness_enabled" to if (mode == "IDLE") null else harness,
            "runtime_end_reason" to runtimeReason.name, "duration_ns" to duration,
            "idle_target_ns" to if (mode == "IDLE") idleDurationNs else null,
            "cpu_ms" to cpu, "cpu_availability" to when {
                status == "INVALID" -> "INVALID"; cpu == null -> "UNAVAILABLE"
                status != "COMPLETE" -> "CENSORED"; cpu == 0L -> "BELOW_RESOLUTION"; else -> "MEASURED"
            },
            "cpu_ms_per_second" to if (mode == "IDLE" && cpu != null && duration != null && duration > 0)
                cpu.toDouble() * 1_000_000_000.0 / duration else null,
            "rss_baseline_kb" to rssFirst, "rss_peak_kb" to rssPeak, "rss_last_kb" to rssLast,
            "rss_sum_kb" to rssSum, "rss_mean_kb" to rssSum?.toDouble()?.div(rssSamples),
            "rss_samples" to rssSamples, "rss_availability" to if (rssSamples > 0) "MEASURED" else "UNAVAILABLE",
            "local_known_ns" to if (mode == "IDLE" || !started) null else ledger?.get("local_known_ns"),
            "local_availability" to when {
                mode == "IDLE" -> "NOT_APPLICABLE"; status == "INVALID" -> "INVALID"
                !started || status != "COMPLETE" || incomplete > 0 -> "PARTIAL"; else -> "MEASURED_KNOWN_SEGMENTS"
            },
            "incomplete_local_spans" to incomplete,
            "gui_attempts" to if (mode == "IDLE") null else ledger?.get("gui_attempts") ?: 0,
            "planner_attempts" to if (mode == "IDLE") null else ledger?.get("planner_attempts") ?: 0,
            "check_used" to checkUsed, "execution_phase" to executionPhase?.name,
            "execution_request_ready" to executionReady, "direct_finish" to directFinish,
            "confirmation_finish" to confirmationFinish,
            "old_work_in_flight_at_start" to oldWork,
            "controls" to if (mode == "IDLE") emptyList<Map<String, Any?>>() else controls.snapshot()["controls"],
            "errors" to allErrors, "dropped" to allDropped,
        )
    }

    private fun open(wallNs: Long, cpuMs: Long?) {
        beginNs = wallNs; beginCpu = cpuMs?.takeIf { it >= 0 }; lastWallNs = wallNs
        started = true; status = "RUNNING"
    }

    private fun validTime(wallNs: Long): Boolean {
        if (wallNs < 0 || lastWallNs != null && wallNs < lastWallNs!!) return false
        lastWallNs = wallNs
        return true
    }

    private fun invalidate(wallNs: Long) {
        errors++
        close(maxOf(wallNs, lastWallNs ?: 0), null, "INVALIDATED")
    }

    companion object {
        const val VERSION = "0.19.0-SUPPLEMENT"
        const val MAX_IDLE_NS = 300_000_000_000L
        private val FINAL = setOf("COMPLETE", "CENSORED", "INVALID")
        private val INACTIVE = setOf(RunState.IDLE, RunState.ENDED)
        private val REASONS = setOf("NONE", "IDLE_TIMER", "EXECUTION_REQUEST_READY", "DIRECT_FINISH", "CONFIRMATION_FINISH",
            "TASK_TERMINAL_OTHER", "INTERRUPTED", "USER_FINISH", "INVALIDATED", "ENVIRONMENT_UNAVAILABLE",
            "STARTUP_FAILED", "OWNER_TIMEOUT")
        private val IDLE_INTERRUPTS = setOf(DeploymentPoint.SUBMIT, DeploymentPoint.TASK_START,
            DeploymentPoint.CONTROL_INPUT, DeploymentPoint.CONTROL_HANDLER, DeploymentPoint.ENVIRONMENT_UNAVAILABLE)
        private val PRE_RETURN_POINTS = setOf(DeploymentPoint.SUBMIT, DeploymentPoint.TASK_START,
            DeploymentPoint.TASK_TERMINAL, DeploymentPoint.STATE, DeploymentPoint.STARTUP_END,
            DeploymentPoint.CONTROL_INPUT, DeploymentPoint.CONTROL_HANDLER, DeploymentPoint.DISPATCH_GATE,
            DeploymentPoint.MANUAL_GRANTED, DeploymentPoint.RETURN_ACCEPTED, DeploymentPoint.RETURN_RESOURCE_BEGIN,
            DeploymentPoint.RETURN_FRAME_READY, DeploymentPoint.INPUT_BEGIN, DeploymentPoint.NATIVE_TERMINAL,
            DeploymentPoint.ENVIRONMENT_UNAVAILABLE)
        private val RESOURCE_POINTS = setOf(DeploymentPoint.GUI_PRE_BEGIN, DeploymentPoint.GUI_PRE_END,
            DeploymentPoint.GUI_CALL_BEGIN, DeploymentPoint.GUI_CALL_END, DeploymentPoint.GUI_LOCAL_END,
            DeploymentPoint.PLANNER_PRE_BEGIN, DeploymentPoint.PLANNER_PRE_END, DeploymentPoint.PLANNER_CALL_BEGIN,
            DeploymentPoint.PLANNER_CALL_END, DeploymentPoint.PLANNER_LOCAL_END, DeploymentPoint.RESPONSE_BYTES_READY,
            DeploymentPoint.RESPONSE_LOCAL_END, DeploymentPoint.RESPONSE_UNAVAILABLE, DeploymentPoint.CALL_STATUS,
            DeploymentPoint.ACTION_RESULT)
    }
}
