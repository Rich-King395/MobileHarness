package org.mobileharness.app.measurement

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.HarnessApplication
import org.mobileharness.app.core.RunState
import org.mobileharness.app.model.PreparationDefaults
import org.mobileharness.app.platform.HarnessAccessibilityService

/** Android scheduling and explicit export only; the numeric observer owns the read gate. */
internal class DeploymentSupplementController(
    private val app: HarnessApplication,
    slot: String,
    private val mode: String,
    private val apkSha256: String,
    private val pngMode: String,
) {
    private val main = Handler(Looper.getMainLooper())
    private val session = DeploymentSupplementSession(slot, mode)
    private var probeOrigin = 0
    private var exported = false
    private var cachedJson: String? = null
    private var exportInvalid = false
    private var idleReadySince: Long? = null
    private var armedAt = 0L
    private var sealedHealth: Map<String, Any?>? = null
    private val observer = DeploymentSupplementObserver(
        session, { app.runtime.snapshot.value.state }, ::environmentReady, ::onMain,
        System::nanoTime, SystemClock::uptimeMillis,
        { Process.getElapsedCpuTime() }, VisualMemoryRssSampler::readOnce,
        { epochs.incrementAndGet() }, { action -> main.post { action() } }, ::sealed,
    )

    val blocksNext: Boolean get() = !exported
    val isFinal: Boolean get() = session.isFinal

    fun start(): Boolean {
        if (!onMain() || !BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED ||
            app.runtime.snapshot.value.state != RunState.IDLE || !DeploymentProbe.install(observer)) return false
        probeOrigin = DeploymentProbe.failureCount
        armedAt = SystemClock.uptimeMillis()
        if (mode == "IDLE") main.postDelayed(tick, 100)
        else main.postDelayed(tick, RSS_INTERVAL_MS)
        return true
    }

    fun finish() {
        if (onMain()) observer.finish()
    }

    fun exportCompleted() {
        if (onMain() && session.isFinal && cachedJson != null) exported = true
    }

    fun statusText(): String = when {
        exportInvalid -> "SUPPLEMENT_REPORT_INVALID"
        session.isFinal && !exported -> "SEALED · EXPORT_BEFORE_NEXT_RUN"
        session.isFinal -> "EXPORTED"
        session.resourceOpen -> if (mode == "IDLE") "MEASURING_IDLE_30S" else "MEASURING_RETURN_PREPARATION"
        mode == "IDLE" -> "IDLE_WAIT · HOME_AND_SERVICE_STABLE_10S"
        else -> "ARMED · START_TASK_AND_HANDOFF"
    }

    fun sealedForDiagnostics(): Boolean = onMain() && session.isFinal && sealedHealth != null &&
        !exportInvalid && app.runtime.snapshot.value.state in INACTIVE

    fun summaryJson(): String? {
        if (!onMain() || !BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED ||
            app.runtime.snapshot.value.state !in INACTIVE || !session.isFinal || exportInvalid) return null
        cachedJson?.let { return it }
        return runCatching {
            DeploymentSupplementReportCodec.encode(linkedMapOf(
                "schema" to DeploymentSupplementReportCodec.SCHEMA,
                "build" to linkedMapOf(
                    "apk_sha256" to apkSha256, "version_code" to BuildConfig.VERSION_CODE,
                    "version_name" to BuildConfig.VERSION_NAME, "build_type" to "deployment", "debuggable" to false,
                    "preparation" to PreparationDefaults.productionMode.name, "png" to pngMode,
                    "workload" to DeploymentRuntimeSelection.workload, "sdk_int" to Build.VERSION.SDK_INT,
                    "rss_interval_ms" to RSS_INTERVAL_MS, "rss_source" to "PROC_SELF_STATM",
                ),
                "measurement" to session.snapshot(), "health" to checkNotNull(sealedHealth),
            ))
        }.onFailure { exportInvalid = true }.getOrNull()?.also { cachedJson = it }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (session.isFinal) return
            if (DeploymentProbe.failureCount != probeOrigin) {
                observer.onProbeFault()
                return
            }
            if (mode == "IDLE" && !session.started) {
                if (app.runtime.snapshot.value.state != RunState.IDLE) {
                    observer.closeWithoutRead("INTERRUPTED")
                    return
                }
                val now = SystemClock.uptimeMillis()
                if (environmentReady()) {
                    val readySince = idleReadySince ?: now.also { idleReadySince = it }
                    if (now - readySince >= IDLE_SETTLE_MS) observer.startIdle()
                } else idleReadySince = null
                if (now - armedAt >= IDLE_ARM_TIMEOUT_MS && !session.started) {
                    observer.closeWithoutRead("ENVIRONMENT_UNAVAILABLE")
                    return
                }
            } else if (session.resourceOpen) {
                if (mode != "IDLE" || !observer.finishIdleIfDue()) observer.sample()
            }
            if (!session.isFinal) main.postDelayed(this,
                if (mode == "IDLE" && !session.started) 100L else RSS_INTERVAL_MS)
        }
    }

    private fun environmentReady(): Boolean {
        val phone = HarnessAccessibilityService.instance ?: return false
        val ready = phone.readiness.value
        return phone.connected && phone.controls === app.runtime && !phone.competingServiceEnabled &&
            ready.unlocked && !ready.sensitivePageVisible && !HarnessAccessibilityService.sensitivePageVisible
    }

    private fun sealed() {
        main.removeCallbacks(tick)
        DeploymentProbe.remove(observer)
        if (sealedHealth == null) sealedHealth = checkNotNull(observer.health()) +
            ("probe_failures" to (DeploymentProbe.failureCount - probeOrigin).coerceAtLeast(0))
    }

    private fun onMain() = Looper.myLooper() === Looper.getMainLooper()

    companion object {
        private val epochs = AtomicLong()
        private const val RSS_INTERVAL_MS = 1000L
        private const val IDLE_SETTLE_MS = 10_000L
        private const val IDLE_ARM_TIMEOUT_MS = 120_000L
        private val INACTIVE = setOf(RunState.IDLE, RunState.ENDED)
    }
}
