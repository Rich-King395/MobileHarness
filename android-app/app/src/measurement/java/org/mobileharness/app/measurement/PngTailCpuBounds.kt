package org.mobileharness.app.measurement

/** Numeric checkpoints only. Values and thread identity never leave the isolated process. */
internal class PngCpuCheckpoints(private val capacity: Int = 16_384) {
    init { require(capacity in 2..65_536) }
    private val before = LongArray(capacity)
    private val cpu = LongArray(capacity)
    private val after = LongArray(capacity)
    private var ownerThread = 0L
    var size = 0
        private set
    var dropped = 0
        private set
    @Volatile var threadMatch = true
        private set
    var monotonic = true
        private set
    var maxReadWallNs = 0L
        private set
    var maxGapWallNs = 0L
        private set

    fun observeThread(thread: Long): Boolean {
        if (ownerThread == 0L) ownerThread = thread
        if (thread != ownerThread) threadMatch = false
        return thread == ownerThread
    }

    /** Called only by the encoding owner; foreign callers are rejected before touching arrays. */
    fun add(readBefore: Long, threadCpu: Long, readAfter: Long, thread: Long) {
        if (!observeThread(thread)) return
        if (readBefore < 0 || threadCpu < 0 || readAfter < readBefore ||
            (size > 0 && (readBefore < after[size - 1] || threadCpu < cpu[size - 1]))) {
            monotonic = false
            return
        }
        maxReadWallNs = maxOf(maxReadWallNs, readAfter - readBefore)
        if (size > 0) maxGapWallNs = maxOf(maxGapWallNs, readBefore - after[size - 1])
        if (size == capacity) { dropped++; return }
        before[size] = readBefore; cpu[size] = threadCpu; after[size] = readAfter; size++
    }

    fun firstCpu(): Long? = if (size > 0 && threadMatch && monotonic && dropped == 0) cpu[0] else null
    fun lastCpu(): Long? = if (size > 0 && threadMatch && monotonic && dropped == 0) cpu[size - 1] else null

    /** L(t) <= C(t) <= U(t), using only reads definitely before/after the wall boundary. */
    fun bracket(boundary: Long): PngCpuBracket? {
        var lower = -1
        var upper = -1
        for (index in 0 until size) {
            if (after[index] <= boundary) lower = index
            if (upper < 0 && before[index] >= boundary) upper = index
        }
        if (lower < 0 || upper < 0 || lower > upper) return null
        return PngCpuBracket(cpu[lower], cpu[upper], before[upper] - after[lower])
    }

    /** Bounds C(return marker)-C(control marker), not an endpoint-as-exact approximation. */
    fun remaining(boundary: Long?, firstWrite: Long, returned: Long, enabled: Boolean): PngCpuRemaining {
        if (!enabled) return PngCpuRemaining("DISABLED")
        if (boundary == null || firstWrite <= 0L || boundary < firstWrite || boundary >= returned)
            return PngCpuRemaining("BOUNDARY_OUTSIDE_ENCODING")
        if (dropped > 0) return PngCpuRemaining("SAMPLE_OVERFLOW")
        if (!threadMatch) return PngCpuRemaining("CROSS_THREAD")
        if (!monotonic) return PngCpuRemaining("CLOCK_INVALID")
        // Adjacent equal readings are legal. A complete PNG workload with no
        // counter advance is unavailable evidence, never proof of zero CPU.
        if (size < 2 || cpu[size - 1] <= cpu[0]) return PngCpuRemaining("CLOCK_INVALID")
        val point = bracket(boundary) ?: return PngCpuRemaining("BRACKET_MISSING")
        val end = bracket(returned) ?: return PngCpuRemaining("BRACKET_MISSING")
        val lower = (end.lowerCpu - point.upperCpu).coerceAtLeast(0)
        val upper = (end.upperCpu - point.lowerCpu).coerceAtLeast(0)
        if (upper < lower) return PngCpuRemaining("CLOCK_INVALID")
        return PngCpuRemaining("BOUNDED", lower, upper, upper - lower, point.gapWallNs)
    }
}

internal data class PngCpuBracket(val lowerCpu: Long, val upperCpu: Long, val gapWallNs: Long)
internal data class PngCpuRemaining(
    val availability: String,
    val lowerNs: Long? = null,
    val upperNs: Long? = null,
    val widthNs: Long? = null,
    val gapWallNs: Long? = null,
)
