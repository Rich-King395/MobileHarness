package org.mobileharness.app.measurement

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.HarnessApplication
import org.mobileharness.app.core.RunState
import org.mobileharness.app.core.Phase
import org.mobileharness.app.model.PreparationDefaults
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PngEncodingDefaults

/**
 * Explicit, deployment-only observer of the actual application runtime. It never starts,
 * stops, replaces or waits inside the Harness. Resource reads are confined to Main so a
 * control transition cannot race a background memory reader. No content callbacks are used.
 */
internal class DeploymentMeasurementController private constructor(private val app: HarnessApplication) : DeploymentSink {
    private val main = Handler(Looper.getMainLooper())
    private val workLock = Any()
    private val workStarted = IntArray(DeploymentWorkKind.entries.size)
    private val workEnded = IntArray(DeploymentWorkKind.entries.size)
    private val wrongThread = AtomicInteger()
    private var session: DeploymentSession? = null
    private var supplement: DeploymentSupplementController? = null
    private var routeObservation: DeploymentRouteObservation? = null
    private var armedPngMode = PngEncodingDefaults.productionMode.name
    @Volatile private var tracking = false
    private var generation = 0L
    private var initialized = false
    private var setupFailed = false
    private var apkSha256: String? = null
    private var probeOrigin = 0
    private var rssErrors = 0
    private var exported = true
    private var cachedJson: String? = null
    private var sealedHealth: Map<String, Any?>? = null
    private var exportInvalid = false
    private var finishQueued = false
    private var drainStartedUptime = 0L
    private var completedMeasuredIdentity: String? = null
    private var freshRuntimeRequired = false
    private val faulted = AtomicBoolean()
    private var lastSafeWallNs = 0L
    private val resourceReads = DeploymentResourceReads(::onMain,
        { Process.getElapsedCpuTime() }, VisualMemoryRssSampler::readOnce)

    init {
        if (BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED) {
            // Software identity only, while no measurement can be armed. No key or user file.
            app.scope.launch {
                apkSha256 = withContext(Dispatchers.IO) {
                    runCatching {
                        val digest = MessageDigest.getInstance("SHA-256")
                        FileInputStream(app.applicationInfo.sourceDir).use { input ->
                            val buffer = ByteArray(8192)
                            try {
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    digest.update(buffer, 0, count)
                                }
                            } finally { buffer.fill(0) }
                        }
                        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    }.getOrNull()
                }
                setupFailed = apkSha256 == null
                initialized = true
            }
        }
    }

    fun canArm(): Boolean {
        if (!onMain() || !BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED || !initialized || setupFailed || !exported) return false
        if (supplement?.blocksNext == true) return false
        if (session?.isFinal == false || DeploymentProbe.isActive || !ownersRetired()) return false
        val phone = HarnessAccessibilityService.instance ?: return false
        return phone.connected && phone.controls === app.runtime && !phone.inputInFlight && !phone.competingServiceEnabled &&
            app.runtime.snapshot.value.state in INACTIVE
    }

    fun arm(slot: String, mode: String): Boolean {
        if (!canArm() || slot !in setOf("D1", "D2", "D3", "D4") ||
            mode !in setOf("RESOURCE", "HANDOFF", "IDLE", "RECOVERY_PREFIX")) return false
        if (mode in setOf("IDLE", "RECOVERY_PREFIX")) {
            if (app.runtime.snapshot.value.state != RunState.IDLE) {
                freshRuntimeRequired = true
                return false
            }
            val next = DeploymentSupplementController(app, slot, mode, checkNotNull(apkSha256),
                DeploymentRuntimeSelection.currentPngMode.name)
            if (!next.start()) return false
            supplement = next
            session = null
            completedMeasuredIdentity = null
            freshRuntimeRequired = false
            return true
        }
        val runtimeState = app.runtime.snapshot.value
        if (mode == "RESOURCE" && !DeploymentArmPolicy.resourceAllowed(runtimeState.state,
                completedMeasuredIdentity, runtimeState.sessionId)) {
            freshRuntimeRequired = true
            return false
        }
        supplement = null
        val next = DeploymentSession(slot, mode)
        armedPngMode = DeploymentRuntimeSelection.currentPngMode.name
        synchronized(workLock) {
            generation++
            workStarted.fill(0); workEnded.fill(0)
            tracking = false
        }
        wrongThread.set(0); rssErrors = 0; probeOrigin = DeploymentProbe.failureCount
        faulted.set(false); lastSafeWallNs = 0L
        freshRuntimeRequired = false
        completedMeasuredIdentity = null
        session = next; exported = false; cachedJson = null; sealedHealth = null; exportInvalid = false
        finishQueued = false; drainStartedUptime = 0
        if (!DeploymentProbe.install(this)) {
            session = null; exported = true
            return false
        }
        routeObservation = if (mode == "RESOURCE") DeploymentRuntimeSelection.beginResourceRoutes() else null
        return true
    }

    /** Ends measurement only. It deliberately never calls runtime.stop(). */
    fun finish() {
        if (!onMain()) return
        supplement?.let { it.finish(); return }
        val current = session ?: return
        if (!current.isFinal) seal(current, DeploymentEndReason.USER_FINISH, ownersRetired())
    }

    fun exportCompleted() {
        if (!onMain()) { main.post { exportCompleted() }; return }
        supplement?.let { it.exportCompleted(); return }
        if (cachedJson != null && session?.isFinal == true) exported = true
    }

    /** Formatting occurs on explicit review in an inactive UI, never on the control hot path. */
    fun summaryJson(): String? {
        if (!onMain() || !BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED || app.runtime.snapshot.value.state !in INACTIVE) return null
        supplement?.let { return it.summaryJson() }
        val current = session?.takeIf { it.isFinal } ?: return null
        cachedJson?.let { return it }
        if (exportInvalid) return null
        return runCatching {
            DeploymentReportCodec.encode(linkedMapOf(
                "schema" to DeploymentReportCodec.SCHEMA,
                "build" to linkedMapOf(
                    "apk_sha256" to checkNotNull(apkSha256), "version_code" to BuildConfig.VERSION_CODE,
                    "version_name" to BuildConfig.VERSION_NAME, "build_type" to "deployment", "debuggable" to false,
                    "preparation" to PreparationDefaults.productionMode.name, "png" to armedPngMode,
                    "workload" to DeploymentRuntimeSelection.workload,
                    "sdk_int" to Build.VERSION.SDK_INT, "rss_interval_ms" to RSS_INTERVAL_MS,
                    "rss_source" to "PROC_SELF_STATM",
                ),
                "measurement" to current.snapshot(),
                "health" to checkNotNull(sealedHealth),
                "trial_receipt" to current.trialReceipt(),
            ))
        }.onFailure { exportInvalid = true }.getOrNull()?.also { cachedJson = it }
    }

    fun statusText(): String = if (freshRuntimeRequired) "RESOURCE_REQUIRES_FRESH_RUNTIME · HANDOFF_AVAILABLE"
        else supplement?.statusText() ?: when {
        !BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED -> "DISABLED"
        !initialized -> "PREPARING_BUILD_IDENTITY"
        setupFailed -> "BUILD_IDENTITY_UNAVAILABLE"
        exportInvalid -> "REPORT_INVALID"
        freshRuntimeRequired -> "RESOURCE_REQUIRES_FRESH_RUNTIME · HANDOFF_AVAILABLE"
        session == null -> "READY"
        session?.isFinal == true && !exported -> "SEALED · EXPORT_BEFORE_NEXT_RUN"
        session?.isFinal == true -> "EXPORTED"
        session?.terminalSeen == true -> "WAITING_KNOWN_OWNERS"
        session?.started == true -> "MEASURING"
        else -> "ARMED · START_A_NORMAL_TASK"
    }

    /** Inactive diagnostic predicate only. It never formats or samples a report. */
    private fun sealedForDiagnostics(): Boolean {
        supplement?.let { return it.sealedForDiagnostics() }
        return onMain() && BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED &&
            app.runtime.snapshot.value.state in INACTIVE && session?.isFinal == true &&
            sealedHealth != null && !exportInvalid
    }

    override fun onSignal(signal: DeploymentSignal) {
        if (!BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED) return
        val current = session ?: return
        if (faulted.get() || !current.acceptsSignal(signal)) return // No reads for ignored/manual activity.
        if (!onMain()) {
            wrongThread.incrementAndGet()
            onProbeFault()
            return
        }
        if (signal.point == DeploymentPoint.ACTION_RESULT) {
            current.acceptAction(signal)
            return // A closed counter event requires neither clocks nor CPU/RSS reads.
        }
        val interrupt = signal.point == DeploymentPoint.ENVIRONMENT_UNAVAILABLE ||
            signal.point in setOf(DeploymentPoint.CONTROL_INPUT, DeploymentPoint.CONTROL_HANDLER) ||
            (signal.point == DeploymentPoint.STATE && signal.state in FORBIDDEN)
        val needsCpu = current.mode == "RESOURCE" && (
            signal.point == DeploymentPoint.SUBMIT ||
                signal.point == DeploymentPoint.TASK_START && !current.resourceOpen ||
                signal.point == DeploymentPoint.STARTUP_END && !current.started ||
                interrupt && current.resourceOpen)
        if (interrupt && current.mode == "RESOURCE") stopSampling()
        val wall = System.nanoTime()
        lastSafeWallNs = wall
        val uptime = SystemClock.uptimeMillis()
        val cpu = if (!needsCpu) null else if (current.resourceOpen) resourceReads.closeCpu() else resourceReads.openCpu()
        current.accept(signal, wall, uptime, cpu)
        if (current.isFinal) {
            sealed(current)
            return
        }
        if (current.resourceOpen && !tracking && !current.terminalSeen) {
            synchronized(workLock) { tracking = true }
            sampleRss(current)
            main.postDelayed(rssTick, RSS_INTERVAL_MS)
        }
        // One phase-boundary sample improves short-task coverage without per-write sampling.
        if (signal.point in setOf(DeploymentPoint.GUI_PRE_END, DeploymentPoint.PLANNER_PRE_END)) sampleRss(current)
        if (signal.point == DeploymentPoint.TASK_TERMINAL) {
            main.removeCallbacks(rssTick)
            drainStartedUptime = uptime
            queueFinish()
        }
    }

    /** Fault isolation must stop sampling as well as preserve the application's control flow. */
    override fun onProbeFault() {
        if (!faulted.compareAndSet(false, true)) return
        resourceReads.closeWithoutRead()
        stopSampling()
        DeploymentProbe.remove(this)
        val revision = generation
        main.post {
            if (revision == generation) sealWithoutRead(DeploymentEndReason.INVALIDATED)
        }
    }

    override fun beginWork(kind: DeploymentWorkKind): DeploymentWork? = synchronized(workLock) {
        if (!tracking || session?.mode != "RESOURCE" || session?.isFinal != false) return@synchronized null
        val revision = generation
        val index = kind.ordinal
        if (workStarted[index] == Int.MAX_VALUE) return@synchronized null
        workStarted[index]++
        DeploymentWork {
            var notify = false
            synchronized(workLock) {
                if (generation == revision) {
                    if (workEnded[index] < workStarted[index]) workEnded[index]++ else wrongThread.incrementAndGet()
                    notify = tracking && session?.terminalSeen == true
                }
            }
            // A late retired token only clears ownership, never reads clocks, pixels or CPU.
            if (notify) main.post { if (revision == generation) queueFinish() }
        }
    }

    override fun beginAction(phase: Phase, index: Int): DeploymentActionReceipt? {
        if (!onMain()) return null
        val current = session ?: return null
        if (!tracking || faulted.get() || !current.resourceOpen || current.terminalSeen) return null
        val revision = generation
        return DeploymentActionReceipt(
            isCurrent = { revision == generation && session === current && tracking && !faulted.get() &&
                current.resourceOpen && !current.terminalSeen },
        ) { kind, result ->
            onSignal(DeploymentSignal(DeploymentPoint.ACTION_RESULT, role = DeploymentRole.GUI,
                phase = phase, index = index, actionKind = kind, actionResult = result))
        }
    }

    private fun ownersRetired(): Boolean = synchronized(workLock) {
        workStarted.indices.all { workStarted[it] == workEnded[it] }
    }

    private fun queueFinish() {
        if (finishQueued || session?.isFinal != false || session?.terminalSeen != true) return
        finishQueued = true
        main.post(finishTick)
    }

    private val finishTick = object : Runnable {
        override fun run() {
            finishQueued = false
            val current = session?.takeIf { !it.isFinal && it.terminalSeen } ?: return
            if (faulted.get() || DeploymentProbe.failureCount != probeOrigin) {
                sealWithoutRead(DeploymentEndReason.INVALIDATED)
                return
            }
            if (current.mode == "HANDOFF") {
                seal(current, DeploymentEndReason.COMPLETED, false)
            } else if (ownersRetired() && HarnessAccessibilityService.instance?.inputInFlight != true &&
                app.runtime.snapshot.value.state == RunState.ENDED) {
                seal(current, if (wrongThread.get() == 0 && DeploymentProbe.failureCount == probeOrigin)
                    DeploymentEndReason.COMPLETED else DeploymentEndReason.INVALIDATED, true)
            } else if (SystemClock.uptimeMillis() - drainStartedUptime >= OWNER_TIMEOUT_MS) {
                seal(current, DeploymentEndReason.OWNER_TIMEOUT, false)
            } else {
                finishQueued = true
                main.postDelayed(this, 20)
            }
        }
    }

    private val rssTick = object : Runnable {
        override fun run() {
            val current = session ?: return
            if (!tracking || !current.maySampleResources || current.isFinal) return
            val actualState = app.runtime.snapshot.value.state
            if (faulted.get() || DeploymentProbe.failureCount != probeOrigin || actualState in FORBIDDEN ||
                current.started && actualState == RunState.ENDED && !current.terminalSeen) {
                sealWithoutRead(DeploymentEndReason.INVALIDATED)
                return
            }
            val phone = HarnessAccessibilityService.instance
            if (current.started && (phone?.connected != true || !phone.readiness.value.unlocked ||
                    phone.readiness.value.sensitivePageVisible)) {
                sealWithoutRead(DeploymentEndReason.STATE_INTERRUPTED)
                return
            }
            sampleRss(current)
            if (tracking && current.maySampleResources) main.postDelayed(this, RSS_INTERVAL_MS)
        }
    }

    private fun sampleRss(current: DeploymentSession) {
        if (!onMain() || !tracking || !current.maySampleResources || current.mode != "RESOURCE") return
        if (!resourceReads.isOpen) return
        val value = resourceReads.rss()
        if (value == null) rssErrors++ else current.sampleRss(value, System.nanoTime())
    }

    private fun stopSampling() {
        routeObservation?.close()
        synchronized(workLock) { tracking = false }
        main.removeCallbacks(rssTick)
        main.removeCallbacks(finishTick)
        finishQueued = false
    }

    private fun seal(current: DeploymentSession, reason: DeploymentEndReason, retired: Boolean) {
        stopSampling()
        val cpu = if (current.resourceOpen) resourceReads.closeCpu() else null
        resourceReads.closeWithoutRead()
        current.finish(System.nanoTime(), cpu, retired, reason)
        if (current.mode == "RESOURCE" && reason == DeploymentEndReason.COMPLETED && retired)
            completedMeasuredIdentity = app.runtime.snapshot.value.sessionId
        else completedMeasuredIdentity = null
        sealed(current)
    }

    private fun sealWithoutRead(reason: DeploymentEndReason) {
        stopSampling()
        resourceReads.closeWithoutRead()
        val current = session?.takeIf { !it.isFinal } ?: return
        // A missed/faulted transition has no lawful final CPU endpoint. Do not backfill it.
        current.finish(lastSafeWallNs, null, false, reason)
        sealed(current)
    }

    private fun sealed(current: DeploymentSession) {
        stopSampling()
        resourceReads.closeWithoutRead()
        DeploymentProbe.remove(this)
        if (sealedHealth == null) {
            fun counts(values: IntArray): Map<String, Int> = DeploymentWorkKind.entries.associate { it.name to values[it.ordinal] }
            // Only numeric counters already collected before sealing. No serialization or I/O.
            sealedHealth = synchronized(workLock) { linkedMapOf(
                "probe_failures" to (DeploymentProbe.failureCount - probeOrigin).coerceAtLeast(0),
                "wrong_thread_signals" to wrongThread.get(), "rss_errors" to rssErrors,
                "work_started" to counts(workStarted), "work_ended" to counts(workEnded),
                "encoding_routes" to routeObservation?.snapshot(),
                "resource_tracking" to (current.mode == "RESOURCE"), "resource_sampling_active" to false,
                "formatting_after_seal" to true, "model_content_exported" to false,
                "screenshots_exported" to false, "task_success_evaluated" to false,
            ) }
        }
    }

    private fun onMain() = Looper.myLooper() === Looper.getMainLooper()

    companion object {
        private const val RSS_INTERVAL_MS = 1000L
        private const val OWNER_TIMEOUT_MS = 15_000L
        private val INACTIVE = setOf(RunState.IDLE, RunState.ENDED)
        private val FORBIDDEN = setOf(RunState.PAUSING, RunState.MANUAL, RunState.BLOCKED, RunState.UNCERTAIN)
        @Volatile private var instance: DeploymentMeasurementController? = null
        fun sealedForDiagnostics(application: HarnessApplication): Boolean =
            instance?.takeIf { it.app === application }?.sealedForDiagnostics() ?: false
        fun get(application: HarnessApplication): DeploymentMeasurementController = instance ?: synchronized(this) {
            instance ?: DeploymentMeasurementController(application).also { instance = it }
        }
    }
}
