package org.mobileharness.app.measurement

import android.os.Debug
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.HarnessApplication
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

/** Numerical component calibration, never a task or the real Controller's timer path. */
internal class DeploymentSupplementCalibration(private val app: HarnessApplication) {
    fun canRun(): Boolean = onMain() && BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED &&
        !running.get() && app.connected.value &&
        app.phoneConnection.value?.readiness?.value?.unlocked == true &&
        app.runtime.snapshot.value.state == RunState.IDLE && !DeploymentProbe.isActive

    suspend fun run(): DeploymentSupplementCalibrationReport = withContext(Dispatchers.Main.immediate) {
        if (!canRun() || !running.compareAndSet(false, true)) return@withContext unavailable()
        val identity = app.runtime.snapshot.value.sessionId
        val origin = DeploymentProbe.failureCount
        val job = currentCoroutineContext()[Job] ?: error("CALIBRATION_JOB_UNAVAILABLE")
        val rows = ArrayList<SupplementCalibrationRow>(12)
        val reads = ArrayList<SupplementCalibrationRead>(SupplementCalibrationPlan.RSS_READS)
        var active: DeploymentSupplementObserver? = null

        fun safe() {
            job.ensureActive()
            if (!onMain() || !BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED || !app.connected.value ||
                app.phoneConnection.value?.readiness?.value?.unlocked != true)
                throw Interrupted("ENVIRONMENT_CHANGED")
            val actual = app.runtime.snapshot.value
            if (actual.state != RunState.IDLE || actual.sessionId != identity)
                throw Interrupted("ENVIRONMENT_CHANGED")
            if (DeploymentProbe.failureCount != origin) throw Interrupted("PROBE_FAILURE")
            if (DeploymentProbe.isActive != (active != null)) throw Interrupted("PROBE_INTERFERENCE")
        }
        fun wall(): Long { safe(); return System.nanoTime().also { check(it >= 0) } }
        fun uptime(): Long { safe(); return SystemClock.uptimeMillis().also { check(it >= 0) } }
        fun cpu(): Long? { safe(); return runCatching { Process.getElapsedCpuTime().takeIf { it >= 0 } }.getOrNull() }
        fun threadCpu(): Long? { safe(); return runCatching { Debug.threadCpuTimeNanos().takeIf { it >= 0 } }.getOrNull() }
        fun rss(): Long? { safe(); return VisualMemoryRssSampler.readOnce() }

        try {
            for ((block, order) in SupplementCalibrationPlan.orders.withIndex()) {
                for ((position, arm) in order.withIndex()) {
                    safe()
                    val sessions = ArrayList<DeploymentSupplementSession>(SupplementCalibrationPlan.LOOPS)
                    val observers = ArrayList<DeploymentSupplementObserver>(SupplementCalibrationPlan.LOOPS)
                    val beginWall = wall(); val beginCpu = cpu(); val beginThread = threadCpu()
                    var signals = 0
                    repeat(SupplementCalibrationPlan.LOOPS) {
                        safe()
                        // Only this numeric fixture changes state; the actual runtime remains IDLE.
                        var numericState = RunState.IDLE
                        if (arm == SupplementCalibrationArm.FULL) {
                            val session = DeploymentSupplementSession("D2", "RECOVERY_PREFIX")
                            lateinit var observer: DeploymentSupplementObserver
                            observer = DeploymentSupplementObserver(session, { numericState },
                                { safe(); true }, ::onMain, ::wall, ::uptime, ::cpu, ::rss,
                                { epochs.incrementAndGet() }, { it() }, {
                                    DeploymentProbe.remove(observer)
                                    active = null
                                })
                            if (!DeploymentProbe.install(observer)) throw Interrupted("PROBE_INTERFERENCE")
                            active = observer
                            sessions.add(session); observers.add(observer)
                        }
                        fun emit(point: DeploymentPoint, role: DeploymentRole = DeploymentRole.NONE,
                                 phase: Phase = Phase.ORIGINAL, index: Int = 0,
                                 state: RunState? = null, control: DeploymentControl = DeploymentControl.NONE) {
                            safe()
                            DeploymentProbe.emit(point, role = role, phase = phase, index = index,
                                state = state, control = control, harness = true)
                            signals++
                            safe()
                        }
                        emit(DeploymentPoint.SUBMIT)
                        emit(DeploymentPoint.TASK_START)
                        emit(DeploymentPoint.STATE, state = RunState.AUTO); numericState = RunState.AUTO
                        emit(DeploymentPoint.CONTROL_INPUT, control = DeploymentControl.TAKEOVER)
                        emit(DeploymentPoint.CONTROL_HANDLER, control = DeploymentControl.TAKEOVER)
                        emit(DeploymentPoint.DISPATCH_GATE)
                        emit(DeploymentPoint.STATE, state = RunState.MANUAL); numericState = RunState.MANUAL
                        emit(DeploymentPoint.MANUAL_GRANTED)
                        emit(DeploymentPoint.CONTROL_INPUT, control = DeploymentControl.RETURN)
                        emit(DeploymentPoint.CONTROL_HANDLER, control = DeploymentControl.RETURN)
                        emit(DeploymentPoint.RETURN_ACCEPTED)
                        emit(DeploymentPoint.STATE, state = RunState.PREPARING); numericState = RunState.PREPARING
                        emit(DeploymentPoint.RETURN_RESOURCE_BEGIN, index = 3)
                        safe()
                        val runtime = DeploymentProbe.beginOwned(DeploymentWorkKind.RUNTIME)
                        val capture = DeploymentProbe.beginOwned(DeploymentWorkKind.CAPTURE)
                        emit(DeploymentPoint.RETURN_FRAME_READY)
                        DeploymentProbe.endOwned(capture)
                        val preparation = DeploymentProbe.beginOwned(DeploymentWorkKind.PREPARATION)
                        val body = DeploymentProbe.beginOwned(DeploymentWorkKind.BODY)
                        emit(DeploymentPoint.GUI_PRE_BEGIN, DeploymentRole.GUI, Phase.RECOVERY, 4)
                        emit(DeploymentPoint.GUI_PRE_END, DeploymentRole.GUI, Phase.RECOVERY, 4)
                        DeploymentProbe.endOwned(preparation)
                        emit(DeploymentPoint.GUI_REQUEST_READY, DeploymentRole.GUI, Phase.RECOVERY, 4)
                        DeploymentProbe.endOwned(body)
                        DeploymentProbe.endOwned(runtime)
                        check(active == null && !DeploymentProbe.isActive)
                    }
                    val endThread = threadCpu(); val endCpu = cpu(); val endWall = wall()
                    check(signals == SupplementCalibrationPlan.SIGNALS_PER_LOOP * SupplementCalibrationPlan.LOOPS)
                    // Detached maps and export formatting do not belong in the timed envelope.
                    var samples = 0; var rssErrors = 0; var complete = 0
                    var errors = 0; var dropped = 0; var incomplete = 0
                    for ((index, session) in sessions.withIndex()) {
                        val snapshot = session.snapshot()
                        check(snapshot["status"] == "COMPLETE" && snapshot["reason"] == "EXECUTION_REQUEST_READY")
                        complete++
                        fun number(key: String) = (snapshot[key] as Number).toInt()
                        samples += number("rss_samples"); errors += number("errors")
                        dropped += number("dropped"); incomplete += number("incomplete_local_spans")
                        val health = checkNotNull(observers[index].health())
                        rssErrors += (health["rss_errors"] as Number).toInt()
                        check(health["manual_resource_reads"] == 0 && health["wrong_thread_signals"] == 0)
                    }
                    check(errors == 0 && dropped == 0 && incomplete == 0 && rssErrors == 0)
                    rows.add(SupplementCalibrationRow(block + 1, position + 1, arm,
                        SupplementCalibrationPlan.LOOPS, signals, difference(beginCpu, endCpu),
                        difference(beginThread, endThread), checkNotNull(difference(beginWall, endWall)),
                        samples, rssErrors, complete, errors, dropped, incomplete))
                    sessions.clear(); observers.clear()
                    delay(1)
                }
            }
            repeat(SupplementCalibrationPlan.RSS_READS) { index ->
                val beginWall = wall(); val beginThread = threadCpu()
                val value = rss()
                val endThread = threadCpu(); val endWall = wall()
                reads.add(SupplementCalibrationRead(index + 1, value != null,
                    checkNotNull(difference(beginWall, endWall)), difference(beginThread, endThread)))
                delay(1)
            }
            safe()
            DeploymentSupplementCalibrationReport("COMPLETE", "NONE", rows.toList(), reads.toList(), 0)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: Interrupted) {
            DeploymentSupplementCalibrationReport("INTERRUPTED", interrupted.code, rows.toList(), reads.toList(),
                (DeploymentProbe.failureCount - origin).coerceAtLeast(0))
        } catch (_: Exception) {
            DeploymentSupplementCalibrationReport("INTERRUPTED", "CALIBRATION_ERROR", rows.toList(), reads.toList(),
                (DeploymentProbe.failureCount - origin).coerceAtLeast(0))
        } finally {
            active?.let {
                // Closing a component fixture must never obtain a final resource endpoint.
                it.closeWithoutRead("INTERRUPTED")
                DeploymentProbe.remove(it)
            }
            running.set(false)
        }
    }

    private class Interrupted(val code: String) : RuntimeException()
    companion object {
        private val running = AtomicBoolean()
        private val epochs = AtomicLong()
        private fun onMain() = Looper.myLooper() === Looper.getMainLooper()
        private fun unavailable() = DeploymentSupplementCalibrationReport("UNAVAILABLE", "NOT_READY", emptyList(), emptyList(), 0)
        private fun difference(begin: Long?, end: Long?): Long? =
            if (begin != null && end != null && end >= begin) end - begin else null
    }
}
