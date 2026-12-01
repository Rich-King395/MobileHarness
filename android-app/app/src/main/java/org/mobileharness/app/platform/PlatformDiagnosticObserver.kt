package org.mobileharness.app.platform

import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import org.mobileharness.app.core.ScreenFrame

/** Optional in-process debug probe. Implementations must not retain pixels or change inputs. */
internal interface PlatformDiagnosticObserver {
    // Lifecycle-only debug hooks. Fixed synthetic regression probes may synchronize here;
    // they must not persist pixels or interpret these barrier trials as performance samples.
    fun pngEncodingStarted() = Unit
    fun pngEncodingSelected(route: PngEncodingRoute) = Unit
    /** Fixed enums/booleans only; never exposes pixels or encoded output. */
    fun pngEncodingResult(result: PngEncodingResult) = Unit
    fun pngWriteCheckpoint() = Unit
    fun pngEncodingFinished(cancelled: Boolean, encoded: Boolean, rejected: Boolean,
        nativeReturned: Boolean, controlledExceptionCaught: Boolean) = Unit
    fun screenshotResourcesReleased() = Unit
    fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) = Unit
    fun gestureDispatch(description: GestureDescription, frame: ScreenFrame) = Unit
    fun gestureTerminal(description: GestureDescription, status: String) = Unit
}
