package org.mobileharness.app.measurement

import java.util.concurrent.atomic.AtomicInteger

data class MeasurementRecord(
    val seq: Int,
    val stage: MeasureStage,
    val startOffsetNs: Long,
    val endOffsetNs: Long,
    val durationNs: Long,
    val status: MeasureStatus,
)

data class MeasurementSnapshot(
    val records: List<MeasurementRecord>,
    val dropped: Int,
    val incomplete: Int,
    val errors: Int,
)

/**
 * Bounded, in-memory metadata recorder. Array storage is allocated before the trial;
 * formatting and snapshots happen afterwards. No source objects or absolute clocks
 * are stored in output records. A span may terminate on a different thread.
 */
class MeasurementRecorder(
    private val clock: () -> Long = System::nanoTime,
    capacity: Int = 4096,
    private val trace: MeasureTrace? = null,
) {
    init { require(capacity in 1..65_536) }

    private val origin = clock()
    private val lock = Any()
    private val stages = arrayOfNulls<MeasureStage>(capacity)
    private val statuses = arrayOfNulls<MeasureStatus>(capacity)
    private val starts = LongArray(capacity)
    private val ends = LongArray(capacity)
    private val states = ByteArray(capacity)
    private val cookies = IntArray(capacity)
    private val traced = BooleanArray(capacity)
    private var used = 0
    private var dropped = 0
    private var errors = 0
    @Volatile internal var isClosed = false
        private set

    internal fun begin(stage: MeasureStage): MeasureSpan? = synchronized(lock) {
        if (isClosed) return@synchronized null
        if (used == stages.size) {
            if (dropped < Int.MAX_VALUE) dropped++
            return@synchronized null
        }
        val now = readClock() ?: return@synchronized null
        if (now < origin) { error(); return@synchronized null }
        val slot = used++
        stages[slot] = stage
        starts[slot] = now - origin
        states[slot] = PENDING
        val cookie = nextCookie.updateAndGet { if (it == Int.MAX_VALUE) 1 else it + 1 }
        cookies[slot] = cookie
        if (trace != null) {
            try { trace.begin(stage, cookie); traced[slot] = true } catch (_: Throwable) { error() }
        }
        MeasureSpan(this, slot)
    }

    internal fun end(span: MeasureSpan, status: MeasureStatus) = synchronized(lock) {
        val slot = span.index
        if (span.owner !== this || isClosed || slot !in 0 until used || states[slot] != PENDING) return@synchronized
        val now = readClock()
        if (now == null || now < origin || now - origin < starts[slot]) {
            if (now != null) error()
            states[slot] = ABANDONED
        } else {
            ends[slot] = now - origin
            statuses[slot] = status
            states[slot] = COMPLETE
        }
        endTrace(slot)
    }

    internal fun mark(stage: MeasureStage) {
        // Use the same bounded ownership and error handling as a duration span.
        val span = begin(stage) ?: return
        end(span, MeasureStatus.COMPLETE)
    }

    internal fun close() = synchronized(lock) {
        if (isClosed) return@synchronized
        isClosed = true
        for (slot in 0 until used) {
            if (states[slot] == PENDING) {
                states[slot] = ABANDONED
                endTrace(slot)
            }
        }
    }

    fun snapshot(): MeasurementSnapshot = synchronized(lock) {
        val records = ArrayList<MeasurementRecord>(used)
        var incomplete = 0
        for (slot in 0 until used) {
            if (states[slot] == COMPLETE) {
                records.add(MeasurementRecord(slot + 1, stages[slot]!!, starts[slot], ends[slot],
                    ends[slot] - starts[slot], statuses[slot]!!))
            } else incomplete++
        }
        MeasurementSnapshot(records, dropped, incomplete, errors)
    }

    private fun readClock(): Long? = try { clock() } catch (_: Throwable) { error(); null }

    private fun endTrace(slot: Int) {
        if (!traced[slot]) return
        traced[slot] = false
        try { trace?.end(stages[slot]!!, cookies[slot]) } catch (_: Throwable) { error() }
    }

    private fun error() { if (errors < Int.MAX_VALUE) errors++ }

    private companion object {
        const val PENDING: Byte = 1
        const val COMPLETE: Byte = 2
        const val ABANDONED: Byte = 3
        val nextCookie = AtomicInteger()
    }
}
