package org.mobileharness.app.platform

import kotlinx.coroutines.delay
import kotlin.math.ceil

/** The overlay's next frame may stop after it becomes invisible on some OEMs. */
internal object OverlayCaptureSettling {
    private const val FALLBACK_REFRESH_HZ = 60.0
    private const val MIN_REFRESH_HZ = 10.0
    private const val MAX_REFRESH_HZ = 240.0
    private const val MIN_SETTLE_MS = 50L
    private const val MAX_SETTLE_MS = 200L

    fun durationMs(refreshRateHz: Float?): Long {
        val rate = refreshRateHz?.toDouble()?.takeIf {
            it.isFinite() && it in MIN_REFRESH_HZ..MAX_REFRESH_HZ
        } ?: FALLBACK_REFRESH_HZ
        return ceil(2_000.0 / rate).toLong().coerceIn(MIN_SETTLE_MS, MAX_SETTLE_MS)
    }

    /** Coroutine cancellation wins before the caller validates and requests a screenshot. */
    suspend fun await(refreshRateHz: Float?) {
        delay(durationMs(refreshRateHz))
    }
}
