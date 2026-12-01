package org.mobileharness.app.verification

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.mobileharness.app.core.RunState
import org.mobileharness.app.core.RuntimeControls
import org.mobileharness.app.core.RunFailure
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.OverlayControlPanel
import org.mobileharness.app.platform.PlatformDiagnosticObserver
import org.mobileharness.app.platform.PngEncodingMode
import org.mobileharness.app.platform.PngEncodingRoute
import java.util.concurrent.atomic.AtomicInteger

/** One fixed fixture capture. Pixels and our own overlay rectangle remain solely in RAM. */
class OverlayExclusionVerification(context: Context) {
    private val context = context.applicationContext

    data class Result(
        val status: String = "RUNNING", val code: String = "PENDING",
        val stage: String = "BEFORE_FIXTURE", val fixtureSetupStage: String = "NOT_ENTERED",
        val exceptionType: String = "NONE", val failureCategory: String = "NONE",
        val capturesStarted: Int = 0, val capturesReleased: Int = 0,
        val checkedOverlayPixels: Int = 0,
        val sourceOverlayRegionWhite: Boolean = false, val decodedOverlayRegionWhite: Boolean = false,
        val pngGeometryEqual: Boolean = false, val pngSourceRawPixelsEqual: Boolean = false,
        val colorMetadataValid: Boolean = false, val sourceColorSpace: String = "UNKNOWN",
        val solidSceneConfirmed: Boolean = false,
        val overlayRegionCoversStopControl: Boolean = false, val noNativeInput: Boolean = false,
        val controlsRestored: Boolean = false, val modeRestored: Boolean = false,
        val fastRoutes: Int = 0, val fallbackRoutes: Int = 0,
    )

    private enum class Stage {
        BEFORE_FIXTURE, SERVICE_CHECK, FIXTURE_SETUP, SCENE_LAUNCH, SCENE_SETTLE,
        SCENE_CHECK, OBSERVER_INSTALL, CAPTURE_START, CAPTURE_WAIT, PIXEL_ASSERTIONS, FINISH_WAIT, COMPLETE,
    }

    suspend fun run(report: (Result) -> Unit) {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            report(Result(status = "BLOCKED", code = "VERIFICATION_ALREADY_RUNNING"))
            return
        }
        var value = Result()
        var service: HarnessAccessibilityService? = null
        var originalControls: RuntimeControls? = null
        var originalMode: PngEncodingMode? = null
        var observer: Observer? = null
        var modeChanged = false
        var restoredMode = false
        var uncertain = false
        var failure: String? = null
        var stage = Stage.BEFORE_FIXTURE
        var setupStage = "NOT_ENTERED"
        var exceptionType = "NONE"
        var failureCategory = "NONE"
        try {
            report(value)
            stage = Stage.SERVICE_CHECK
            withContext(Dispatchers.Main.immediate) {
                val real = HarnessAccessibilityService.instance ?: fail("SERVICE_UNAVAILABLE")
                if (!real.connected || real.inputInFlight || real.captureEnabled ||
                    real.controls?.snapshot?.value?.state !in setOf(RunState.IDLE, RunState.ENDED)) fail("SERVICE_NOT_IDLE")
                if (real.diagnosticObserver != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
                service = real
                originalControls = real.controls
                originalMode = real.diagnosticPngMode
            }
            stage = Stage.FIXTURE_SETUP
            DeviceVerification(context).withFixture(onSetupStage = { setupStage = it.name }) { fixture ->
                if (fixture.real !== service || fixture.real.diagnosticObserver != null) fail("OBSERVER_OWNER_CHANGED")
                stage = Stage.SCENE_LAUNCH
                withContext(Dispatchers.Main.immediate) {
                    context.startActivity(Intent().setClassName(DeviceVerification.PACKAGE,
                        DeviceVerification.PACKAGE + ".VisualAbSceneActivity")
                        .putExtra("scene", "SOLID_WHITE").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                stage = Stage.SCENE_SETTLE
                delay(650)
                stage = Stage.SCENE_CHECK
                withContext(Dispatchers.Main.immediate) {
                    val root = fixture.phone.checkedRoot()
                    try {
                        val matches = root.findAccessibilityNodeInfosByText("Synthetic visual A B SOLID_WHITE")
                        try {
                            if (matches.none { it.contentDescription?.toString() == "Synthetic visual A B SOLID_WHITE" })
                                fail("SOLID_SCENE_NOT_READY")
                        } finally { matches.forEach { it.recycle() } }
                    } finally { root.recycle() }
                }
                value = value.copy(solidSceneConfirmed = true)
                stage = Stage.OBSERVER_INSTALL
                val evidence = Observer {
                    // The native screenshot callback runs on Default. Read only our own
                    // AUTO controls on Main after the capture has restored their visibility.
                    runBlocking {
                        withContext(Dispatchers.Main.immediate) {
                            if (fixture.state().state != RunState.AUTO || !fixture.real.captureEnabled) null
                            else ownOverlayRegion(fixture.real)
                        }
                    }
                }.also { observer = it }
                fixture.real.diagnosticPngMode = PngEncodingMode.FAST_LOSSLESS
                modeChanged = true
                fixture.real.diagnosticObserver = evidence
                try {
                    stage = Stage.CAPTURE_START
                    fixture.start(harness = false, budget = 1)
                    stage = Stage.CAPTURE_WAIT
                    val call = fixture.gui(0)
                    awaitReleased { evidence.released.get() == 1 }
                    stage = Stage.PIXEL_ASSERTIONS
                    val pixels = evidence.pixels
                    value = value.copy(
                        checkedOverlayPixels = pixels.checked, sourceOverlayRegionWhite = pixels.sourceWhite,
                        decodedOverlayRegionWhite = pixels.decodedWhite,
                        pngGeometryEqual = pixels.geometry && evidence.width == call.width && evidence.height == call.height,
                        pngSourceRawPixelsEqual = pixels.rawEqual, colorMetadataValid = pixels.metadata,
                        sourceColorSpace = pixels.colorSpace,
                        overlayRegionCoversStopControl = pixels.coversStop,
                        noNativeInput = fixture.phone.performCalls.get() == 0 && !fixture.real.inputInFlight,
                    )
                    if (!pixels.sourceWhite || !pixels.decodedWhite || !value.pngGeometryEqual || !pixels.rawEqual ||
                        !pixels.metadata || !pixels.coversStop || !value.noNativeInput || pixels.checked == 0 ||
                        evidence.fast.get() != 1 || evidence.fallback.get() != 0) fail("OVERLAY_PIXEL_ASSERTION_FAILED")
                    fixture.gateway.answer(call, DeviceVerification.finish("completed"))
                    stage = Stage.FINISH_WAIT
                    awaitReleased { fixture.state().state == RunState.ENDED }
                } finally {
                    withContext(NonCancellable) {
                        var retired = false
                        try {
                            awaitReleased { evidence.released.get() == fixture.phone.observeCalls.get() }
                            retired = true
                        } finally {
                            if (retired && HarnessAccessibilityService.instance === fixture.real &&
                                fixture.real.diagnosticObserver === evidence &&
                                fixture.real.diagnosticPngMode == PngEncodingMode.FAST_LOSSLESS) {
                                fixture.real.diagnosticObserver = null
                                fixture.real.diagnosticPngMode = originalMode
                                restoredMode = true
                            } else uncertain = true
                        }
                    }
                }
            }
            stage = Stage.COMPLETE
        } catch (cancelled: CancellationException) {
            failure = "CANCELLED"
            exceptionType = "CANCELLED"
            throw cancelled
        } catch (problem: RunFailure) {
            failure = problem.code.takeIf { it in setOf(
                "AUTHORIZATION_UNAVAILABLE", "SCREENSHOT_FAILED", "INPUT_FAILED", "INPUT_STATUS_UNKNOWN",
                "SERVICE_DISCONNECTED", "INVALID_STATE", "PAUSE_UNCONFIRMED", "STOP_ENTRY_UNAVAILABLE",
                "OBSERVATION_UNAVAILABLE", "TRANSPORT_ERROR", "API_ERROR", "INVALID_OUTPUT",
            ) } ?: "RUN_FAILURE"
            failureCategory = problem.category.takeIf { it in setOf("DEVICE", "MODEL", "COORDINATOR") } ?: "UNKNOWN"
            exceptionType = "RUN_FAILURE"
        } catch (problem: Failure) {
            failure = problem.code
            exceptionType = "CHECK_FAILURE"
        } catch (problem: Exception) {
            failure = "VERIFICATION_FAILURE"
            exceptionType = when {
                problem is SecurityException -> "SECURITY"
                problem is android.content.ActivityNotFoundException -> "ACTIVITY_NOT_FOUND"
                problem is IllegalArgumentException -> "ILLEGAL_ARGUMENT"
                problem is IllegalStateException -> "ILLEGAL_STATE"
                problem is NullPointerException -> "NULL_POINTER"
                problem is UnsupportedOperationException -> "UNSUPPORTED_OPERATION"
                problem.javaClass.name == "org.mobileharness.app.verification.DeviceVerification\$VerificationFailure" -> "FIXTURE_ASSERTION"
                else -> "OTHER"
            }
        } finally {
            val evidence = observer
            val restoredControls = originalControls != null && service?.controls === originalControls &&
                service?.diagnosticObserver == null
            val modePreserved = originalControls != null && (!modeChanged || restoredMode) &&
                service?.diagnosticPngMode == originalMode
            val clean = restoredControls && modePreserved
            value = value.copy(
                status = if (uncertain) "UNCERTAIN" else if (failure == "CANCELLED") "CANCELLED"
                    else if (failure == null && clean) "PASS" else "FAIL",
                code = failure ?: if (clean) "OK" else "CONTROLS_NOT_RESTORED",
                stage = stage.name, fixtureSetupStage = setupStage,
                exceptionType = exceptionType, failureCategory = failureCategory,
                capturesStarted = evidence?.started?.get() ?: 0,
                capturesReleased = evidence?.released?.get() ?: 0,
                fastRoutes = evidence?.fast?.get() ?: 0, fallbackRoutes = evidence?.fallback?.get() ?: 0,
                controlsRestored = restoredControls, modeRestored = modePreserved,
            )
            report(value)
            if (!uncertain) DeviceVerification.RUNNING.set(false)
        }
    }

    private data class OverlayRegion(val panel: Rect, val stop: Rect)

    private fun ownOverlayRegion(service: HarnessAccessibilityService): OverlayRegion {
        // Reflection is limited to our own class. No Android hidden API or target view is queried.
        val field = HarnessAccessibilityService::class.java.getDeclaredField("overlay")
        field.isAccessible = true
        val panel = field.get(service) as? OverlayControlPanel ?: fail("OVERLAY_UNAVAILABLE")
        val panelBounds = panel.bounds()?.let(::Rect) ?: fail("OVERLAY_UNAVAILABLE")
        val stopField = OverlayControlPanel::class.java.getDeclaredField("stop")
        stopField.isAccessible = true
        val stop = stopField.get(panel) as? View ?: fail("STOP_CONTROL_UNAVAILABLE")
        if (!stop.isShown || !stop.isEnabled || stop.width <= 0 || stop.height <= 0) fail("STOP_CONTROL_UNAVAILABLE")
        val location = IntArray(2)
        stop.getLocationOnScreen(location)
        val stopBounds = Rect(location[0], location[1], location[0] + stop.width, location[1] + stop.height)
        if (!panelBounds.contains(stopBounds)) fail("STOP_CONTROL_OUTSIDE_OVERLAY")
        return OverlayRegion(panelBounds, stopBounds)
    }

    private data class Pixels(
        val checked: Int = 0, val sourceWhite: Boolean = false, val decodedWhite: Boolean = false,
        val geometry: Boolean = false, val rawEqual: Boolean = false, val metadata: Boolean = false,
        val colorSpace: String = "UNKNOWN", val coversStop: Boolean = false,
    )

    private class Observer(private val ownRegion: () -> OverlayRegion?) : PlatformDiagnosticObserver {
        val started = AtomicInteger()
        val released = AtomicInteger()
        val fast = AtomicInteger()
        val fallback = AtomicInteger()
        @Volatile var width = 0
        @Volatile var height = 0
        @Volatile var pixels = Pixels()
        override fun pngEncodingStarted() { started.incrementAndGet() }
        override fun pngEncodingSelected(route: PngEncodingRoute) {
            if (route == PngEncodingRoute.FAST_LOSSLESS) fast.incrementAndGet() else fallback.incrementAndGet()
        }
        override fun screenshotResourcesReleased() { released.incrementAndGet() }
        override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
            var decoded: Bitmap? = null
            try {
                val region = ownRegion() ?: return
                val bounds = Rect(region.stop)
                val coversStop = !bounds.isEmpty && region.panel.contains(bounds) && bounds.contains(region.stop)
                if (!coversStop) return
                width = source.width
                height = source.height
                val current = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return
                decoded = current
                val geometry = source.width == current.width && source.height == current.height
                if (!geometry || bounds.isEmpty || bounds.left < 0 || bounds.top < 0 ||
                    bounds.right > source.width || bounds.bottom > source.height) return
                var sourceWhite = true
                var decodedWhite = true
                for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
                    if (source.getPixel(x, y) != Color.WHITE) sourceWhite = false
                    if (current.getPixel(x, y) != Color.WHITE) decodedWhite = false
                }
                val space = source.colorSpace
                val color = when {
                    space?.isSrgb == true -> "SRGB"
                    space == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> "DISPLAY_P3"
                    else -> "OTHER"
                }
                pixels = Pixels(bounds.width() * bounds.height(), sourceWhite, decodedWhite, geometry,
                    PngColorContract.sourceRawPixelsEqual(png, source), PngColorContract.metadataValid(png, space), color,
                    coversStop)
            } catch (_: Exception) {
                pixels = Pixels()
            } finally { decoded?.recycle() }
        }
    }

    private class Failure(val code: String) : Exception(code)
    private fun fail(code: String): Nothing = throw Failure(code)
    private suspend fun awaitReleased(predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() >= deadline) fail("CAPTURE_OR_CLEANUP_TIMEOUT")
            delay(20)
        }
    }
}
