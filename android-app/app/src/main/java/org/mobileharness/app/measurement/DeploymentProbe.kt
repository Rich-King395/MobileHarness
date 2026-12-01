package org.mobileharness.app.measurement

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

/** Closed values only. No task, model, profile, frame, gesture or platform event can enter this seam. */
internal enum class DeploymentPoint {
    SUBMIT, STARTUP_END, TASK_START, TASK_TERMINAL, STATE, ENVIRONMENT_UNAVAILABLE,
    GUI_PRE_BEGIN, GUI_PRE_END, GUI_CALL_BEGIN, GUI_CALL_END, GUI_LOCAL_END,
    PLANNER_PRE_BEGIN, PLANNER_PRE_END, PLANNER_CALL_BEGIN, PLANNER_CALL_END, PLANNER_LOCAL_END,
    RESPONSE_BYTES_READY, RESPONSE_LOCAL_END, RESPONSE_UNAVAILABLE, CALL_STATUS, ACTION_RESULT,
    CONTROL_INPUT, CONTROL_HANDLER, DISPATCH_GATE, MANUAL_GRANTED,
    RETURN_ACCEPTED, RETURN_FRAME_READY, INPUT_BEGIN, NATIVE_TERMINAL,
    RETURN_RESOURCE_BEGIN, GUI_REQUEST_READY, PLANNER_FINISH,
}
internal enum class DeploymentRole { NONE, GUI, PLANNER }
internal enum class DeploymentControl { NONE, TAKEOVER, RETURN, STOP }
internal enum class DeploymentSource { INTERNAL, OVERLAY, NOTIFICATION }
internal enum class DeploymentWorkKind { CAPTURE, PREPARATION, BODY, TRANSPORT, RUNTIME }
internal enum class DeploymentResponseOutcome { UNKNOWN, BUFFER_RECEIVED, NO_BUFFER_ERROR }
internal enum class DeploymentCallStatus { NONE, SUCCEEDED, TRANSPORT_ERROR, API_ERROR, INVALID_OUTPUT, CANCELLED, LATE_DISCARDED }
internal enum class DeploymentActionKind(val field: String) {
    NONE(""), TAP("tap"), LONG_PRESS("long_press"), SWIPE("swipe"), INPUT_TEXT("input_text"),
    PRESS_KEY("press_key"), LAUNCH_APP("launch_app"), WAIT("wait"), FINISH("finish"),
}
internal enum class DeploymentActionResult(val field: String) {
    NONE(""), COMPLETED("completed"), REJECTED("rejected"), UNKNOWN("unknown"), DEVICE_ERROR("device_error"),
}
internal enum class DeploymentRuntimeEndReason {
    NONE, MODEL_DECLARED_COMPLETE, MODEL_UNABLE, USER_STOP, BUDGET_EXHAUSTED, INTERRUPTED, RUNTIME_FAILURE,
}

internal data class DeploymentSignal(
    val point: DeploymentPoint,
    val role: DeploymentRole = DeploymentRole.NONE,
    val phase: Phase = Phase.ORIGINAL,
    val index: Int = 0,
    val control: DeploymentControl = DeploymentControl.NONE,
    val source: DeploymentSource = DeploymentSource.INTERNAL,
    val inputUptimeMs: Long? = null,
    val pendingInput: Boolean = false,
    val nativeInput: Boolean = false,
    val harness: Boolean = false,
    val state: RunState? = null,
    val callStatus: DeploymentCallStatus = DeploymentCallStatus.NONE,
    val runtimeEndReason: DeploymentRuntimeEndReason = DeploymentRuntimeEndReason.NONE,
    val actionKind: DeploymentActionKind = DeploymentActionKind.NONE,
    val actionResult: DeploymentActionResult = DeploymentActionResult.NONE,
    val signalEpoch: Long? = null,
)

internal interface DeploymentSink {
    fun onSignal(signal: DeploymentSignal)
    fun beginWork(kind: DeploymentWorkKind): DeploymentWork? = null
    fun beginAction(phase: Phase, index: Int): DeploymentActionReceipt? = null
    /** Numeric observer scope only; never a task identity or model-visible value. */
    fun signalEpoch(): Long? = null
    /** Fail closed without receiving the exception or reading more application data. */
    fun onProbeFault() = Unit
}

/** A token holds only an owner's numeric retirement callback, never the owned application data. */
internal class DeploymentWork(private val onEnd: () -> Unit) {
    private val ended = AtomicBoolean()
    fun end() {
        if (ended.compareAndSet(false, true)) {
            try { onEnd() } catch (_: Throwable) { DeploymentProbe.failed() }
        }
    }
}

/** One accepted GUI decision owns this closed, one-shot numeric callback, never its payload. */
internal class DeploymentActionReceipt(
    private val isCurrent: () -> Boolean = { true },
    private val onResult: (DeploymentActionKind, DeploymentActionResult) -> Unit,
) {
    private val ended = AtomicBoolean()
    fun record(kind: DeploymentActionKind, result: DeploymentActionResult) {
        if (!ended.compareAndSet(false, true)) return
        try { if (isCurrent()) onResult(kind, result) } catch (_: Throwable) { DeploymentProbe.failed() }
    }
}

/** Default-off observer: the disabled path performs no clock read, allocation or I/O. */
internal object DeploymentProbe {
    private val active = AtomicReference<DeploymentSink?>(null)
    private val faults = AtomicInteger()
    val isActive: Boolean get() = active.get() != null
    val failureCount: Int get() = faults.get()

    fun install(owner: DeploymentSink): Boolean = active.compareAndSet(null, owner)
    fun remove(owner: DeploymentSink): Boolean = active.compareAndSet(owner, null)

    fun emit(
        point: DeploymentPoint,
        role: DeploymentRole = DeploymentRole.NONE,
        phase: Phase = Phase.ORIGINAL,
        index: Int = 0,
        control: DeploymentControl = DeploymentControl.NONE,
        source: DeploymentSource = DeploymentSource.INTERNAL,
        inputUptimeMs: Long? = null,
        pendingInput: Boolean = false,
        nativeInput: Boolean = false,
        harness: Boolean = false,
        state: RunState? = null,
        callStatus: DeploymentCallStatus = DeploymentCallStatus.NONE,
        runtimeEndReason: DeploymentRuntimeEndReason = DeploymentRuntimeEndReason.NONE,
        actionKind: DeploymentActionKind = DeploymentActionKind.NONE,
        actionResult: DeploymentActionResult = DeploymentActionResult.NONE,
        signalEpoch: Long? = null,
    ) {
        val owner = active.get() ?: return
        try {
            owner.onSignal(DeploymentSignal(point, role, phase, index, control, source,
                inputUptimeMs, pendingInput, nativeInput, harness, state, callStatus, runtimeEndReason, actionKind, actionResult, signalEpoch))
        } catch (_: Throwable) { fault(owner) }
    }

    fun beginOwned(kind: DeploymentWorkKind): DeploymentWork? {
        val owner = active.get() ?: return null
        return try { owner.beginWork(kind) } catch (_: Throwable) { fault(owner); null }
    }

    fun endOwned(work: DeploymentWork?) { work?.end() }

    fun signalEpoch(): Long? {
        val owner = active.get() ?: return null
        return try { owner.signalEpoch() } catch (_: Throwable) { fault(owner); null }
    }

    fun beginAction(phase: Phase, index: Int): DeploymentActionReceipt? {
        val owner = active.get() ?: return null
        return try { owner.beginAction(phase, index) } catch (_: Throwable) { fault(owner); null }
    }

    private fun fault(owner: DeploymentSink) {
        failed()
        // Never recurse if the fail-closed callback also fails. Harness execution still wins.
        try { owner.onProbeFault() } catch (_: Throwable) { failed() }
    }

    internal fun failed() { faults.updateAndGet { if (it == Int.MAX_VALUE) it else it + 1 } }
}
