package org.mobileharness.app.measurement

import android.os.Looper
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.HarnessApplication
import org.mobileharness.app.core.RunState
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PngEncodingDefaults
import org.mobileharness.app.platform.PngEncodingMode

/** Explicit, RAM-only PNG selection. Every task continues through the real remote client. */
internal object DeploymentRuntimeSelection {
    @Volatile private var selected: PngEncodingMode? = null
    @Volatile private var observation: DeploymentRouteObservation? = null
    private val observationLock = Any()

    val currentPngMode: PngEncodingMode
        get() = if (BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED) selected ?: PngEncodingDefaults.productionMode
            else PngEncodingDefaults.productionMode
    const val workload: String = "REAL_REMOTE"

    /** Select only PNG policy; the runtime always retains its original remote transport. */
    fun install(app: HarnessApplication, png: PngEncodingMode?): Boolean {
        if (!BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED || Looper.myLooper() !== Looper.getMainLooper() ||
            DeploymentProbe.isActive) return false
        val runtime = app.runtime
        if (runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED)) return false
        val phone = HarnessAccessibilityService.instance ?: return false
        if (!phone.connected || phone.controls !== runtime || phone.inputInFlight || phone.competingServiceEnabled) return false
        observation?.close()
        selected = png
        return true
    }

    /** A new recorder cannot inherit late writes or the counts of a previous task. */
    fun beginResourceRoutes(): DeploymentRouteObservation {
        val next = DeploymentRouteObservation()
        if (!BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED) return next.also { it.close() }
        synchronized(observationLock) {
            observation?.close()
            observation = next
        }
        return next
    }

    /** Capture this lease at screenshot entry, before asynchronous encoding begins. */
    fun captureRouteOwner(): DeploymentRouteObservation? {
        if (!BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED || !DeploymentProbe.isActive) return null
        return observation?.takeIf { it.isOpen }
    }
}
