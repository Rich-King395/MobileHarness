package org.mobileharness.app.measurement

import java.util.concurrent.atomic.AtomicBoolean
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

/** Numeric observer with a serial resource gate; it never commands or waits for the runtime. */
internal class DeploymentSupplementObserver(
    val session: DeploymentSupplementSession,
    private val runtimeState: () -> RunState,
    private val environmentReady: () -> Boolean,
    private val ownerThread: () -> Boolean,
    private val wallClock: () -> Long,
    private val uptimeClock: () -> Long,
    cpuReader: () -> Long?,
    rssReader: () -> Long?,
    private val nextEpoch: () -> Long,
    private val postOwner: (() -> Unit) -> Unit = { it() },
    private val onSealed: () -> Unit = {},
) : DeploymentSink {
    private val reads = DeploymentResourceReads(ownerThread, cpuReader, rssReader)
    private val faulted = AtomicBoolean()
    private val lock = Any()
    private val starts = IntArray(DeploymentWorkKind.entries.size)
    private val ends = IntArray(DeploymentWorkKind.entries.size)
    @Volatile private var epoch = nextEpoch()
    private var lastWall = 0L
    private var sealedOnce = false
    private var frozenHealth: Map<String, Any?>? = null
    private var wrongThread = 0
    private var rssErrors = 0
    private var outstandingAtStart = 0

    override fun signalEpoch(): Long = epoch

    private fun mayRead(): Boolean = ownerThread() && !faulted.get() &&
        runtimeState() !in FORBIDDEN && environmentReady() &&
        (session.mode != "IDLE" || runtimeState() == RunState.IDLE)

    fun startIdle(): Boolean {
        if (session.mode != "IDLE" || session.started || session.isFinal || !mayRead()) return false
        epoch = nextEpoch()
        val wall = wallClock().also { lastWall = it }
        session.startIdle(wall, reads.openCpu())
        sample()
        notifySealed()
        return session.resourceOpen
    }

    override fun onSignal(signal: DeploymentSignal) {
        if (faulted.get() || session.isFinal) return
        if (!ownerThread()) {
            wrongThread++
            onProbeFault()
            return
        }
        if (signal.point in RESPONSE_POINTS && signal.signalEpoch != epoch) return
        if (session.started && signal.role == DeploymentRole.GUI && signal.index > 0 &&
            signal.index <= session.guiCutoff) return
        val state = runtimeState()
        if (state in FORBIDDEN && reads.isOpen) {
            closeWithoutRead("INTERRUPTED")
            return
        }
        if (state == RunState.MANUAL && signal.point !in MANUAL_POINTS) return
        if (session.mode == "IDLE" && !session.started) {
            if (signal.point in setOf(DeploymentPoint.SUBMIT, DeploymentPoint.TASK_START) ||
                signal.point == DeploymentPoint.STATE && signal.state != RunState.IDLE)
                closeWithoutRead("INTERRUPTED")
            return
        }
        val opens = session.mode == "RECOVERY_PREFIX" && !session.started &&
            signal.point == DeploymentPoint.RETURN_RESOURCE_BEGIN
        if (opens && (state != RunState.PREPARING || !mayRead())) {
            closeWithoutRead("ENVIRONMENT_UNAVAILABLE")
            return
        }
        val ready = session.resourceOpen && signal.point == DeploymentPoint.GUI_REQUEST_READY &&
            signal.phase in EXECUTION_PHASES && signal.index > session.guiCutoff
        val terminal = session.resourceOpen && signal.point == DeploymentPoint.TASK_TERMINAL
        val interrupted = signal.point == DeploymentPoint.ENVIRONMENT_UNAVAILABLE ||
            signal.point == DeploymentPoint.STATE && signal.state in FORBIDDEN ||
            signal.point in setOf(DeploymentPoint.CONTROL_INPUT, DeploymentPoint.CONTROL_HANDLER) &&
                signal.control in setOf(DeploymentControl.TAKEOVER, DeploymentControl.STOP)
        if (session.resourceOpen && (ready || terminal || interrupted)) {
            if (!mayRead()) {
                closeWithoutRead("INTERRUPTED")
                return
            }
            sample()
            if (session.isFinal) return
        }
        val wall = wallClock().also { lastWall = it }
        val cpu = when {
            opens -> {
                epoch = nextEpoch()
                outstandingAtStart = synchronized(lock) {
                    starts.indices.sumOf { (starts[it] - ends[it]).toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                reads.openCpu()
            }
            session.resourceOpen && (ready || terminal || interrupted) -> reads.closeCpu()
            else -> null
        }
        session.onSignal(signal, wall, uptimeClock(), cpu, outstandingAtStart > 0)
        if (opens && session.resourceOpen) sample()
        if (interrupted && !session.isFinal) {
            // This is a bounded prefix, not a task-wide resource collector.
            if (session.resourceOpen) session.close(wall, cpu, "INTERRUPTED")
        }
        notifySealed()
    }

    /** Called at a fixed low-frequency cadence, never from a worker or while human-owned. */
    fun sample() {
        if (session.isFinal || !session.resourceOpen || faulted.get()) return
        if (!mayRead()) {
            closeWithoutRead("ENVIRONMENT_UNAVAILABLE")
            return
        }
        val rss = reads.rss()
        if (rss == null) rssErrors++ else {
            val wall = wallClock().also { lastWall = it }
            session.sampleRss(rss, wall)
        }
        notifySealed()
    }

    fun finish(reason: String = "USER_FINISH") {
        if (session.isFinal) return
        if (!ownerThread() || !mayRead()) {
            closeWithoutRead(reason)
            return
        }
        if (session.resourceOpen) sample()
        if (session.isFinal) return
        val wall = wallClock().also { lastWall = it }
        val cpu = if (reads.isOpen) reads.closeCpu() else null
        session.close(wall, cpu, reason)
        notifySealed()
    }

    fun finishIdleIfDue(): Boolean {
        if (session.mode != "IDLE" || !session.resourceOpen || session.isFinal) return false
        if (!mayRead()) {
            closeWithoutRead("ENVIRONMENT_UNAVAILABLE")
            return true
        }
        val wall = wallClock().also { lastWall = it }
        if (!session.idleDue(wall)) return false
        finish("IDLE_TIMER")
        return true
    }

    fun closeWithoutRead(reason: String) {
        reads.closeWithoutRead()
        if (!ownerThread()) {
            postOwner { closeWithoutRead(reason) }
            return
        }
        if (!session.isFinal) session.close(lastWall, null, reason)
        notifySealed()
    }

    override fun onProbeFault() {
        if (!faulted.compareAndSet(false, true)) return
        reads.closeWithoutRead()
        if (ownerThread()) closeWithoutRead("INVALIDATED")
        else postOwner { closeWithoutRead("INVALIDATED") }
    }

    /** Old tokens retire only their own numeric counters, including across a return boundary. */
    override fun beginWork(kind: DeploymentWorkKind): DeploymentWork? = synchronized(lock) {
        if (session.isFinal || faulted.get()) return@synchronized null
        val index = kind.ordinal
        if (starts[index] == Int.MAX_VALUE) {
            onProbeFault()
            return@synchronized null
        }
        starts[index]++
        DeploymentWork {
            synchronized(lock) {
                if (ends[index] < starts[index]) ends[index]++
            }
        }
    }

    private fun notifySealed() {
        if (!session.isFinal || sealedOnce) return
        reads.closeWithoutRead()
        sealedOnce = true
        frozenHealth = synchronized(lock) {
            linkedMapOf(
                "wrong_thread_signals" to wrongThread, "rss_errors" to rssErrors,
                "work_started" to DeploymentWorkKind.entries.associate { it.name to starts[it.ordinal] },
                "work_ended" to DeploymentWorkKind.entries.associate { it.name to ends[it.ordinal] },
                "outstanding_at_window_start" to outstandingAtStart,
                "resource_sampling_active" to false, "formatting_after_seal" to true,
                "model_content_exported" to false, "screenshots_exported" to false,
                "task_success_evaluated" to false, "manual_resource_reads" to 0,
                "prefix_is_task_retirement" to false,
            )
        }
        onSealed()
    }

    fun health(): Map<String, Any?>? = frozenHealth

    companion object {
        private val FORBIDDEN = setOf(RunState.PAUSING, RunState.MANUAL, RunState.BLOCKED, RunState.UNCERTAIN)
        private val EXECUTION_PHASES = setOf(Phase.ORIGINAL, Phase.RECOVERY)
        private val RESPONSE_POINTS = setOf(DeploymentPoint.RESPONSE_BYTES_READY,
            DeploymentPoint.RESPONSE_LOCAL_END, DeploymentPoint.RESPONSE_UNAVAILABLE)
        private val MANUAL_POINTS = setOf(DeploymentPoint.CONTROL_INPUT, DeploymentPoint.CONTROL_HANDLER,
            DeploymentPoint.MANUAL_GRANTED, DeploymentPoint.RETURN_ACCEPTED, DeploymentPoint.STATE,
            DeploymentPoint.TASK_TERMINAL, DeploymentPoint.ENVIRONMENT_UNAVAILABLE)
    }
}
