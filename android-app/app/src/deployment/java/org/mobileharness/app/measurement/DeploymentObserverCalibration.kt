package org.mobileharness.app.measurement

import android.os.Debug
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.HarnessApplication
import org.mobileharness.app.core.RunState

/**
 * Idle, synthetic observer calibration only. The actual Controller, task runtime, PhonePort,
 * model, owner-token lifecycle and Android timer/phase sampling path are not exercised.
 * All three arms share the same bounded numeric stream and outer timing reads.
 */
internal class DeploymentObserverCalibration(private val app: HarnessApplication) {
    fun canRun(): Boolean = onMain() && BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED &&
        !running.get() && app.connected.value && app.phoneConnection.value?.readiness?.value?.unlocked == true &&
        app.runtime.snapshot.value.state in IDLE && !DeploymentProbe.isActive

    suspend fun run(): DeploymentObserverCalibrationReport = withContext(Dispatchers.Main.immediate) {
        if (!canRun() || !running.compareAndSet(false, true)) return@withContext unavailable()
        val origin = DeploymentProbe.failureCount
        // Compared in RAM only. Even a very short intervening task invalidates this calibration.
        val initialIdentity = app.runtime.snapshot.value.sessionId
        val job = currentCoroutineContext()[Job] ?: error("CALIBRATION_JOB_UNAVAILABLE")
        val rows = ArrayList<ObserverCalibrationRow>(18)
        val reads = ArrayList<ObserverRssRead>(ObserverCalibrationPlan.RSS_READS)
        var activeSink: CalibrationSink? = null

        fun safe() {
            job.ensureActive()
            if (!onMain() || !BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED || !app.connected.value ||
                app.phoneConnection.value?.readiness?.value?.unlocked != true)
                throw Interrupted("ENVIRONMENT_CHANGED")
            val actual = app.runtime.snapshot.value
            if (actual.state !in IDLE || actual.sessionId != initialIdentity) throw Interrupted("ENVIRONMENT_CHANGED")
            if (DeploymentProbe.failureCount != origin) throw Interrupted("PROBE_FAILURE")
            activeSink?.failure?.let { throw Interrupted(it) }
            if (DeploymentProbe.isActive != (activeSink != null)) throw Interrupted("PROBE_INTERFERENCE")
        }

        // Revalidate before EVERY clock or resource read, including each member of an endpoint.
        fun wall(): Long { safe(); return System.nanoTime().also { check(it >= 0) } }
        fun cpu(): Long? { safe(); return runCatching { Process.getElapsedCpuTime().takeIf { it >= 0 } }.getOrNull() }
        fun threadCpu(): Long? { safe(); return runCatching { Debug.threadCpuTimeNanos().takeIf { it >= 0 } }.getOrNull() }
        fun uptime(): Long { safe(); return SystemClock.uptimeMillis().also { check(it >= 0) } }
        fun rss(): Long? { safe(); return VisualMemoryRssSampler.readOnce() }

        fun emit(point: DeploymentPoint, index: Int = 0, role: DeploymentRole = DeploymentRole.NONE,
            state: RunState? = null) {
            safe()
            val sink = activeSink
            sink?.feeding = true
            try { DeploymentProbe.emit(point, role = role, index = index, state = state) }
            finally { sink?.feeding = false }
            safe()
        }

        try {
            for ((block, order) in ObserverCalibrationPlan.orders.withIndex()) {
                for ((position, arm) in order.withIndex()) {
                    safe()
                    val sink = if (arm == ObserverCalibrationArm.OFF) null else CalibrationSink(
                        arm, ::safe, ::wall, ::uptime, ::cpu, ::rss)
                    if (sink != null) {
                        if (!DeploymentProbe.install(sink)) throw Interrupted("PROBE_INTERFERENCE")
                        activeSink = sink
                    }
                    try {
                        val beginWall = wall()
                        val beginCpu = cpu()
                        val beginThread = threadCpu()
                        var signals = 0
                        fun signal(point: DeploymentPoint, index: Int = 0, role: DeploymentRole = DeploymentRole.NONE,
                            state: RunState? = null) {
                            emit(point, index, role, state)
                            signals++
                        }
                        signal(DeploymentPoint.SUBMIT)
                        signal(DeploymentPoint.TASK_START)
                        signal(DeploymentPoint.DISPATCH_GATE)
                        signal(DeploymentPoint.STATE, state = RunState.AUTO)
                        repeat(ObserverCalibrationPlan.SLICES) { slice ->
                            repeat(ObserverCalibrationPlan.GUI_PER_SLICE) { offset ->
                                val index = slice * ObserverCalibrationPlan.GUI_PER_SLICE + offset + 1
                                signal(DeploymentPoint.GUI_PRE_BEGIN, index, DeploymentRole.GUI)
                                signal(DeploymentPoint.GUI_PRE_END, index, DeploymentRole.GUI)
                                signal(DeploymentPoint.GUI_CALL_BEGIN, index, DeploymentRole.GUI)
                                signal(DeploymentPoint.RESPONSE_BYTES_READY, index, DeploymentRole.GUI)
                                signal(DeploymentPoint.RESPONSE_LOCAL_END, index, DeploymentRole.GUI)
                                signal(DeploymentPoint.GUI_CALL_END, index, DeploymentRole.GUI)
                                signal(DeploymentPoint.GUI_LOCAL_END, index, DeploymentRole.GUI)
                                // Numeric events only; no native input or phone callback is invoked.
                                signal(DeploymentPoint.INPUT_BEGIN, index)
                                signal(DeploymentPoint.NATIVE_TERMINAL, index)
                            }
                            // Fixed pacing is common to every arm; this is not real task wall time.
                            delay(ObserverCalibrationPlan.SLICE_DELAY_MS)
                            safe()
                        }
                        signal(DeploymentPoint.STATE, state = RunState.STOPPING)
                        signal(DeploymentPoint.STATE, state = RunState.ENDED)
                        signal(DeploymentPoint.TASK_TERMINAL)
                        sink?.finish()
                        val endThread = threadCpu()
                        val endCpu = cpu()
                        val endWall = wall()
                        check(signals == ObserverCalibrationPlan.SIGNALS)
                        // Session snapshots allocate export maps, so keep them outside the envelope.
                        val snapshot = sink?.session?.snapshot()
                        fun count(name: String): Int = (snapshot?.get(name) as? Number)?.toInt() ?: 0
                        val errors = count("errors")
                        val dropped = count("dropped")
                        val incomplete = count("incomplete_local_spans")
                        check(errors == 0 && dropped == 0 && incomplete == 0)
                        if (snapshot != null) {
                            check(snapshot["status"] == "COMPLETE" && count("gui_attempts") == ObserverCalibrationPlan.GUI_STEPS &&
                                count("planner_attempts") == 0)
                            if (arm == ObserverCalibrationArm.ACCOUNTING_RSS)
                                check(checkNotNull(sink).rssSamples + sink.rssErrors >= 2)
                        }
                        rows.add(ObserverCalibrationRow(block + 1, position + 1, arm, signals,
                            difference(beginCpu, endCpu), difference(beginThread, endThread), checkNotNull(difference(beginWall, endWall)),
                            sink?.rssSamples ?: 0, sink?.rssErrors ?: 0, sink?.rssReadWallNs ?: 0,
                            errors, dropped, incomplete))
                    } finally {
                        // Cleanup never reads cumulative counters, clocks, RSS or runtime content.
                        if (sink != null) { sink.feeding = false; DeploymentProbe.remove(sink) }
                        activeSink = null
                    }
                }
            }
            repeat(ObserverCalibrationPlan.RSS_READS) { index ->
                safe()
                val beginWall = wall()
                val beginThread = threadCpu()
                val value = rss()
                val endThread = threadCpu()
                val endWall = wall()
                reads.add(ObserverRssRead(index + 1, value != null, checkNotNull(difference(beginWall, endWall)),
                    difference(beginThread, endThread)))
                // Cooperate between reads so state changes are admitted before another read.
                delay(1)
            }
            safe()
            DeploymentObserverCalibrationReport("COMPLETE", "NONE", rows.toList(), reads.toList(), 0)
        } catch (cancelled: CancellationException) {
            // No final CPU endpoint can lawfully straddle an interrupted/manual period.
            throw cancelled
        } catch (interrupted: Interrupted) {
            DeploymentObserverCalibrationReport("INTERRUPTED", interrupted.code, rows.toList(), reads.toList(),
                (DeploymentProbe.failureCount - origin).coerceAtLeast(0))
        } catch (_: Exception) {
            DeploymentObserverCalibrationReport("INTERRUPTED", "CALIBRATION_ERROR", rows.toList(), reads.toList(),
                (DeploymentProbe.failureCount - origin).coerceAtLeast(0))
        } finally {
            activeSink?.let { it.feeding = false; DeploymentProbe.remove(it) }
            running.set(false)
        }
    }

    private class CalibrationSink(
        private val arm: ObserverCalibrationArm,
        private val safe: () -> Unit,
        private val wall: () -> Long,
        private val uptime: () -> Long,
        private val cpu: () -> Long?,
        private val rss: () -> Long?,
    ) : DeploymentSink {
        val session = DeploymentSession("D1", "RESOURCE")
        var feeding = false
        @Volatile var failure: String? = null
            private set
        var rssSamples = 0
            private set
        var rssErrors = 0
            private set
        var rssReadWallNs = 0L
            private set
        private var nextRssNs: Long? = null

        override fun onSignal(signal: DeploymentSignal) {
            // Real runtime signals must never be mistaken for a synthetic calibration stream.
            if (!feeding) { fail("PROBE_INTERFERENCE"); return }
            try {
                safe()
                val now = wall()
                val nowUptime = uptime()
                val processCpu = if (signal.point == DeploymentPoint.SUBMIT) cpu() else null
                session.accept(signal, now, nowUptime, processCpu)
                if (arm == ObserverCalibrationArm.ACCOUNTING_RSS && session.maySampleResources &&
                    (nextRssNs == null || now >= checkNotNull(nextRssNs))) {
                    val begin = wall()
                    val value = rss()
                    val end = wall()
                    check(end >= begin)
                    rssReadWallNs = Math.addExact(rssReadWallNs, end - begin)
                    if (value == null) rssErrors++ else { rssSamples++; session.sampleRss(value, end) }
                    nextRssNs = Math.addExact(end, ObserverCalibrationPlan.RSS_INTERVAL_MS * 1_000_000L)
                }
            } catch (interrupted: Interrupted) { fail(interrupted.code)
            } catch (_: CancellationException) { fail("ENVIRONMENT_CHANGED")
            } catch (_: Exception) { fail("CALIBRATION_ERROR") }
        }

        fun finish() {
            safe()
            val end = wall()
            val processCpu = cpu()
            session.finish(end, processCpu, true, DeploymentEndReason.COMPLETED)
        }

        override fun onProbeFault() { fail("PROBE_FAILURE") }

        private fun fail(code: String) {
            failure = code
            DeploymentProbe.remove(this)
        }
    }

    private class Interrupted(val code: String) : RuntimeException()

    companion object {
        private val running = AtomicBoolean()
        private val IDLE = setOf(RunState.IDLE, RunState.ENDED)
        private fun onMain() = Looper.myLooper() === Looper.getMainLooper()
        private fun unavailable() = DeploymentObserverCalibrationReport("UNAVAILABLE", "NOT_READY", emptyList(), emptyList(), 0)
        private fun difference(begin: Long?, end: Long?): Long? =
            if (begin != null && end != null && end >= begin) end - begin else null
    }
}
