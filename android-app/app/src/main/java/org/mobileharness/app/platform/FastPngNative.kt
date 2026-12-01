package org.mobileharness.app.platform

import android.graphics.Bitmap
import java.io.OutputStream

/** Numeric diagnostics only. Never retain source Bitmap, destination, guard or exception. */
internal class FastPngDiagnostics {
    val nativeStats: LongArray = LongArray(FastPngNativeStat.SIZE)
    var selectedRoute: PngEncodingRoute? = null
        internal set
    var result: PngEncodingResult? = null
        internal set
    internal fun reset() {
        nativeStats.fill(0)
        selectedRoute = null
        result = null
    }
}

/** This schema describes resource events, not pixels, pointers or native thread identity. */
internal object FastPngNativeStat {
    const val LOCKS = 0
    const val UNLOCKS = 1
    const val PNG_CREATE = 2
    const val PNG_DESTROY = 3
    const val ROWS_WRITTEN = 4
    const val WRITE_CALLS = 5
    const val FORWARDED_BYTES = 6
    const val REJECTED_WRITES = 7
    const val GUARD_CHECKS = 8
    const val ALPHA_ROWS_SCANNED = 9
    const val ALLOCATIONS = 10
    const val FREES = 11
    const val SIZE = 12
}

/** Merely loading this Kotlin object does not load a native library. */
internal object FastPngNative {
    @Volatile private var attempted = false
    /** Reading this flag never initializes the native loader; used by default-path acceptance. */
    val loadAttempted: Boolean get() = attempted
    private val available: Boolean by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        attempted = true
        try { System.loadLibrary("mobileharness_png"); true }
        catch (_: UnsatisfiedLinkError) { false }
    }

    fun isAvailable(): Boolean = available

    /** Raw API is used only after isAvailable() and metadata checks. */
    @JvmStatic external fun encodeNative(
        bitmap: Bitmap,
        output: OutputStream,
        guard: FastPngGuard,
        stats: LongArray?,
        colorSpaceCode: Int,
    ): Int

    /** Fixed native-only synthetic stride probe; no application image is accepted/exported. */
    @JvmStatic external fun verifyPaddedStrideNative(): Boolean
}
