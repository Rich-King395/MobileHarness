package org.mobileharness.app.measurement

import org.mobileharness.app.platform.PngEncodingResult
import org.mobileharness.app.platform.PngEncodingRoute
import org.mobileharness.app.platform.PngEncodingStatus

/**
 * One resource trial owns one numeric receipt. A capture retains its own receipt rather than
 * looking up a later trial at callback time. Closing is synchronous with record(), so once
 * close() returns no callback can mutate these counters. No encoding result is retained.
 */
internal class DeploymentRouteObservation {
    private var open = true
    private val counts = IntArray(PngEncodingRoute.entries.size + 1)

    val isOpen: Boolean
        @Synchronized get() = open

    @Synchronized fun record(result: PngEncodingResult) {
        if (!open) return
        val index = if (result.status == PngEncodingStatus.ENCODED) result.route.ordinal else counts.lastIndex
        if (counts[index] < Int.MAX_VALUE) counts[index]++
    }

    @Synchronized fun close() { open = false }

    /** Detached fixed keys only; caller mutations cannot alter a receipt. */
    @Synchronized fun snapshot(): Map<String, Int> = linkedMapOf(
        "SYSTEM_BASELINE" to counts[PngEncodingRoute.SYSTEM_BASELINE.ordinal],
        "FAST_LOSSLESS" to counts[PngEncodingRoute.FAST_LOSSLESS.ordinal],
        "SYSTEM_FALLBACK" to counts[PngEncodingRoute.SYSTEM_FALLBACK.ordinal],
        "NOT_ENCODED" to counts.last(),
    )
}
