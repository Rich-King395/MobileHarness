package org.mobileharness.app.platform

/** Production uses the accepted lossless path; unsupported inputs retain system fallback. */
internal enum class PngEncodingMode { SYSTEM_BASELINE, FAST_LOSSLESS }

internal object PngEncodingDefaults {
    val productionMode: PngEncodingMode = PngEncodingMode.FAST_LOSSLESS
}

internal enum class PngEncodingRoute { SYSTEM_BASELINE, FAST_LOSSLESS, SYSTEM_FALLBACK }
internal enum class PngEncodingStatus { ENCODED, CANCELLED, FAILED }
internal enum class PngFallbackReason { PIXEL_FORMAT, COLOR_SPACE, LIBRARY_UNAVAILABLE, NATIVE_INPUT }
internal enum class FastPngStatus { ENCODED, UNSUPPORTED, CANCELLED, FAILED }

internal data class PngEncodingResult(
    val route: PngEncodingRoute,
    val status: PngEncodingStatus,
    val fallbackReason: PngFallbackReason? = null,
    /** Actual encoding-call return, separate from later ownership invalidation. */
    val codecReturned: Boolean = false,
    val codecEncoded: Boolean? = null,
    val controlledExceptionCaught: Boolean = false,
) {
    /** Late owner retirement changes publication status, never the actual codec return. */
    fun withOwnerInvalidated(invalid: Boolean): PngEncodingResult =
        if (invalid && status != PngEncodingStatus.CANCELLED) copy(status = PngEncodingStatus.CANCELLED) else this
}

/** A fixed callback. Implementations inspect only the capture's existing ownership state. */
internal fun interface FastPngGuard { fun isInvalid(): Boolean }

/** Pure seam for routing tests; implementations must not retain source or destination objects. */
internal interface PngEncodingOperations {
    /** Metadata/library checks only, before any candidate output is written. */
    fun unsupportedReason(): PngFallbackReason?
    fun encodeSystem(): Boolean
    /** UNSUPPORTED is legal only before writing any output. Exceptions propagate unchanged. */
    fun encodeFast(guard: FastPngGuard): FastPngStatus
}

/**
 * Routes one owner invocation. The caller owns partial output and its eventual disposal.
 * Unexpected codec, I/O, predicate and route callback exceptions are never converted into fallback.
 * Only a rejected output's fixed cancellation exception becomes a CANCELLED result.
 */
internal object PngEncoderRouter {
    fun encode(
        mode: PngEncodingMode,
        isInvalid: () -> Boolean,
        outputRejected: () -> Boolean,
        operations: PngEncodingOperations,
        routeSelected: (PngEncodingRoute) -> Unit = {},
        onCompleted: ((PngEncodingResult) -> Unit)? = null,
    ): PngEncodingResult {
        val guard = StickyGuard { outputRejected() || isInvalid() }
        var route = if (mode == PngEncodingMode.SYSTEM_BASELINE) PngEncodingRoute.SYSTEM_BASELINE else PngEncodingRoute.FAST_LOSSLESS
        var fallbackReason: PngFallbackReason? = null
        var codecReturned = false
        var codecEncoded: Boolean? = null
        var controlledExceptionCaught = false
        var outcome: PngEncodingResult? = null
        fun snapshot(status: PngEncodingStatus) = PngEncodingResult(route, status, fallbackReason,
            codecReturned, codecEncoded, controlledExceptionCaught)
        fun select(next: PngEncodingRoute, reason: PngFallbackReason? = null) {
            route = next
            fallbackReason = reason
            // An unsupported scan is not the final encoding return. A fallback
            // that is cancelled before its system call must not invent one.
            codecReturned = false
            codecEncoded = null
            routeSelected(next)
        }
        fun system(next: PngEncodingRoute, reason: PngFallbackReason? = null): PngEncodingResult {
            select(next, reason)
            if (guard.isInvalid()) return snapshot(PngEncodingStatus.CANCELLED)
            val encoded = operations.encodeSystem()
            codecReturned = true
            codecEncoded = encoded
            return snapshot(when {
                guard.isInvalid() -> PngEncodingStatus.CANCELLED
                encoded -> PngEncodingStatus.ENCODED
                else -> PngEncodingStatus.FAILED
            })
        }
        fun encode(): PngEncodingResult {
            if (mode == PngEncodingMode.SYSTEM_BASELINE) return system(PngEncodingRoute.SYSTEM_BASELINE)
            if (guard.isInvalid()) return snapshot(PngEncodingStatus.CANCELLED)
            val unsupported = operations.unsupportedReason()
            if (unsupported != null) return system(PngEncodingRoute.SYSTEM_FALLBACK, unsupported)
            select(PngEncodingRoute.FAST_LOSSLESS)
            if (guard.isInvalid()) return snapshot(PngEncodingStatus.CANCELLED)
            val result = operations.encodeFast(guard)
            if (result == FastPngStatus.UNSUPPORTED)
                return system(PngEncodingRoute.SYSTEM_FALLBACK, PngFallbackReason.NATIVE_INPUT)
            codecReturned = true
            codecEncoded = result == FastPngStatus.ENCODED
            return snapshot(when {
                guard.isInvalid() || result == FastPngStatus.CANCELLED -> PngEncodingStatus.CANCELLED
                result == FastPngStatus.ENCODED -> PngEncodingStatus.ENCODED
                else -> PngEncodingStatus.FAILED
            })
        }
        try {
            val result = try { encode() }
            catch (cancelled: CapturePngCancelledIOException) {
                if (!outputRejected()) throw cancelled
                controlledExceptionCaught = true
                snapshot(PngEncodingStatus.CANCELLED)
            }
            outcome = result
            return result
        } finally {
            // Publish one metadata-only snapshot, including exceptional exits.
            // Observers cannot replace the codec's result or original exception.
            if (onCompleted != null) {
                val result = outcome ?: snapshot(PngEncodingStatus.FAILED)
                try { onCompleted(result) } catch (_: Throwable) { }
            }
        }
    }

    private class StickyGuard(private val predicate: () -> Boolean) : FastPngGuard {
        private var invalid = false
        override fun isInvalid(): Boolean {
            if (!invalid) invalid = predicate()
            return invalid
        }
    }
}
