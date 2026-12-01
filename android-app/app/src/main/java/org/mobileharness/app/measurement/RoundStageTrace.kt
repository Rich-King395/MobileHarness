package org.mobileharness.app.measurement

/** Relative, payload-free endpoint measurements; CPU is absent unless both endpoints are comparable. */
internal data class RoundStageRecord(
    val seq: Int,
    val stage: MeasureStage,
    val startOffsetNs: Long,
    val endOffsetNs: Long,
    val wallNs: Long,
    val cpuNs: Long?,
    val cpuValid: Boolean,
)

internal data class RoundStageSnapshot(
    val records: List<RoundStageRecord>,
    val dropped: Int,
    val incomplete: Int,
    val errors: Int,
)

/**
 * An explicit diagnostic trace, never installed by ordinary execution.
 *
 * Storage and the bounded cookie index are allocated before measurement. begin/end retain only
 * enums and numeric endpoints, without constructing rows, JSON, maps or per-write observations.
 * Thread identity is an internal equality check and is never included in a snapshot. Synchronous
 * CPU spans include the instrumented work; they are not a correction for measurement overhead.
 * Nested spans must not be summed with their parents.
 *
 * A trace endpoint does not imply that its parent MeasurementRecord completed successfully:
 * MeasurementRecorder also ends traces when abandoning a pending span. Consumers must retain
 * recorder status/incomplete checks and must close this collector to suppress any late endpoints.
 */
internal class RoundStageTrace(
    private val originNanos: Long,
    private val clock: () -> Long = System::nanoTime,
    private val cpuClock: () -> Long?,
    private val threadIdentity: () -> Long,
    capacity: Int = 4096,
) : MeasureTrace {
    init { require(capacity in 1..65_536) }

    private val lock = Any()
    private val stages = arrayOfNulls<MeasureStage>(capacity)
    private val starts = LongArray(capacity)
    private val ends = LongArray(capacity)
    private val cpuStarts = LongArray(capacity) { UNAVAILABLE }
    private val cpuDurations = LongArray(capacity) { UNAVAILABLE }
    private val threads = LongArray(capacity) { UNAVAILABLE }
    private val states = ByteArray(capacity)
    private val indexCookies = IntArray(tableSize(capacity))
    private val indexSlots = IntArray(indexCookies.size)
    private var used = 0
    private var dropped = 0
    private var errors = 0
    private var closed = false

    override fun begin(stage: MeasureStage, cookie: Int) = synchronized(lock) {
        if (closed) return@synchronized
        if (cookie <= 0) { error(); return@synchronized }
        if (used == stages.size) { if (dropped < Int.MAX_VALUE) dropped++; return@synchronized }
        val entry = entry(cookie)
        if (indexCookies[entry] == cookie) { error(); return@synchronized }
        val now = readClock() ?: return@synchronized
        val offset = now - originNanos
        if (offset < 0) { error(); return@synchronized }
        val slot = used++
        indexCookies[entry] = cookie
        indexSlots[entry] = slot
        stages[slot] = stage
        starts[slot] = offset
        if (measuresCpu(stage)) {
            threads[slot] = readThread()
            cpuStarts[slot] = readCpu()
        }
        states[slot] = PENDING
    }

    override fun end(stage: MeasureStage, cookie: Int) = synchronized(lock) {
        if (closed || cookie <= 0) return@synchronized
        val entry = entry(cookie)
        // A dropped or foreign span has no slot; late/duplicate terminals cannot create a record.
        if (indexCookies[entry] != cookie) return@synchronized
        val slot = indexSlots[entry]
        if (states[slot] != PENDING) return@synchronized
        if (stages[slot] != stage) { error(); return@synchronized }
        val now = readClock()
        val offset = now?.let { it - originNanos }
        if (offset == null || offset < starts[slot]) {
            if (offset != null) error()
            states[slot] = ABANDONED
            return@synchronized
        }
        ends[slot] = offset
        if (measuresCpu(stage)) {
            val endThread = readThread()
            val endCpu = readCpu()
            val startCpu = cpuStarts[slot]
            if (threads[slot] != UNAVAILABLE && threads[slot] == endThread &&
                startCpu != UNAVAILABLE && endCpu != UNAVAILABLE && endCpu >= startCpu) {
                cpuDurations[slot] = endCpu - startCpu
            }
        }
        states[slot] = COMPLETE
    }

    /** Stops clock/CPU reads immediately; pending slots remain explicitly incomplete. */
    fun close() = synchronized(lock) {
        if (closed) return@synchronized
        closed = true
        for (slot in 0 until used) if (states[slot] == PENDING) states[slot] = ABANDONED
    }

    /** Allocate/form rows after the measured window; this never exports a thread identity. */
    fun snapshot(): RoundStageSnapshot = synchronized(lock) {
        val rows = ArrayList<RoundStageRecord>(used)
        var incomplete = 0
        for (slot in 0 until used) {
            if (states[slot] != COMPLETE) { incomplete++; continue }
            val cpu = cpuDurations[slot].takeIf { it != UNAVAILABLE }
            rows.add(RoundStageRecord(slot + 1, stages[slot]!!, starts[slot], ends[slot],
                ends[slot] - starts[slot], cpu, cpu != null))
        }
        RoundStageSnapshot(rows, dropped, incomplete, errors)
    }

    private fun readClock(): Long? = try { clock() } catch (_: Throwable) { error(); null }

    private fun readCpu(): Long {
        val value = try { cpuClock() } catch (_: Throwable) { error(); null }
        return value?.takeIf { it >= 0 } ?: UNAVAILABLE
    }

    private fun readThread(): Long = try { threadIdentity().takeIf { it >= 0 } ?: UNAVAILABLE }
        catch (_: Throwable) { error(); UNAVAILABLE }

    private fun error() { if (errors < Int.MAX_VALUE) errors++ }

    /** Fixed open-addressed table, at most half full; no per-event lookup allocation. */
    private fun entry(cookie: Int): Int {
        var position = (cookie * -1640531527) and (indexCookies.size - 1)
        while (indexCookies[position] != 0 && indexCookies[position] != cookie) {
            position = (position + 1) and (indexCookies.size - 1)
        }
        return position
    }

    internal companion object {
        private const val PENDING: Byte = 1
        private const val COMPLETE: Byte = 2
        private const val ABANDONED: Byte = 3
        private const val UNAVAILABLE = Long.MIN_VALUE

        fun measuresCpu(stage: MeasureStage): Boolean = when (stage) {
            MeasureStage.PIXEL_COPY, MeasureStage.PNG_ENCODE, MeasureStage.PNG_OUTPUT_COPY, MeasureStage.PNG_COMPLETE,
            MeasureStage.REQUEST_PREFLIGHT, MeasureStage.KEY_RESOLVE, MeasureStage.BASE64_ENCODE,
            MeasureStage.JSON_ENCODE, MeasureStage.HTTP_UPLOAD, MeasureStage.HTTP_RESPONSE_READ,
            MeasureStage.RESPONSE_PARSE, MeasureStage.AUDIT_APPEND -> true
            else -> false
        }

        private fun tableSize(capacity: Int): Int {
            var result = 2
            while (result < capacity * 2) result = result shl 1
            return result
        }
    }
}
