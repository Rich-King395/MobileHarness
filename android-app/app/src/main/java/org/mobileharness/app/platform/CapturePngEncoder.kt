package org.mobileharness.app.platform

import android.graphics.Bitmap
import android.graphics.ColorSpace

/**
 * One synchronous encoder call. Output/Bitmap ownership and the final PNG copy remain with
 * the existing screenshot worker. Ordinary A never evaluates candidate metadata or loads JNI.
 */
internal object CapturePngEncoder {
    fun encode(
        pixels: Bitmap,
        output: CapturePngOutputStream,
        isInvalid: () -> Boolean,
        mode: PngEncodingMode = PngEncodingDefaults.productionMode,
        diagnostics: FastPngDiagnostics? = null,
        onRouteSelected: ((PngEncodingRoute) -> Unit)? = null,
        onCompleted: ((PngEncodingResult) -> Unit)? = null,
    ): PngEncodingResult {
        diagnostics?.reset()
        // Evaluated only by candidate routing; A retains its original direct system call.
        var sourceColor: PngSourceColor? = null
        val operations = object : PngEncodingOperations {
            override fun unsupportedReason(): PngFallbackReason? {
                if (pixels.config != Bitmap.Config.ARGB_8888) return PngFallbackReason.PIXEL_FORMAT
                sourceColor = when {
                    pixels.colorSpace?.isSrgb == true -> PngSourceColor.SRGB
                    pixels.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> PngSourceColor.DISPLAY_P3
                    else -> null
                }
                if (sourceColor == null) return PngFallbackReason.COLOR_SPACE
                if (!FastPngNative.isAvailable()) return PngFallbackReason.LIBRARY_UNAVAILABLE
                return null
            }

            override fun encodeSystem(): Boolean = pixels.compress(Bitmap.CompressFormat.PNG, 100, output)

            override fun encodeFast(guard: FastPngGuard): FastPngStatus = when (
                FastPngNative.encodeNative(pixels, output, guard, diagnostics?.nativeStats,
                    checkNotNull(sourceColor).nativeCode)
            ) {
                0 -> FastPngStatus.ENCODED
                1 -> FastPngStatus.UNSUPPORTED
                2 -> FastPngStatus.CANCELLED
                3 -> FastPngStatus.FAILED
                else -> FastPngStatus.FAILED
            }
        }
        return PngEncoderRouter.encode(mode, isInvalid, { output.hasRejected }, operations,
            routeSelected = {
                diagnostics?.selectedRoute = it
                onRouteSelected?.invoke(it)
            }, onCompleted = {
                diagnostics?.result = it
                onCompleted?.invoke(it)
            })
    }
}

/** Fixed internal codes; no caller-supplied ICC data enters the native encoder. */
internal enum class PngSourceColor(val nativeCode: Int) { SRGB(0), DISPLAY_P3(1) }
