package org.mobileharness.app.measurement

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class MeasurementRecorderTest {
    private val installed = mutableListOf<MeasurementRecorder>()

    @After fun clearActiveRecorder() {
        installed.forEach { PerformanceMarkers.remove(it) }
    }

    private fun install(recorder: MeasurementRecorder): MeasurementRecorder = recorder.also {
        assertTrue(PerformanceMarkers.install(it))
        installed.add(it)
    }

    @Test fun disabledPathDoesNotReadClockOrRecordAndStillRunsWork() {
        val reads = AtomicInteger()
        val recorder = MeasurementRecorder(clock = { reads.incrementAndGet().toLong() })
        val initialReads = reads.get()
        assertNull(PerformanceMarkers.begin(MeasureStage.SYNTHETIC_WORK))
        PerformanceMarkers.end(null)
        PerformanceMarkers.mark(MeasureStage.SYNTHETIC_WORK)
        assertEquals(42, PerformanceMarkers.measure(MeasureStage.SYNTHETIC_WORK) { 42 })
        assertEquals(initialReads, reads.get())
        assertTrue(recorder.snapshot().records.isEmpty())
    }

    @Test fun recordsOnlyRelativeTimesWithOneOwnerAndSequence() {
        val now = AtomicLong(1_000_000)
        val recorder = install(MeasurementRecorder(clock = now::get))
        now.set(1_000_010)
        val span = PerformanceMarkers.begin(MeasureStage.PNG_ENCODE)
        now.set(1_000_040)
        PerformanceMarkers.end(span)
        val row = recorder.snapshot().records.single()
        assertEquals(1, row.seq)
        assertEquals(MeasureStage.PNG_ENCODE, row.stage)
        assertEquals(10L, row.startOffsetNs)
        assertEquals(40L, row.endOffsetNs)
        assertEquals(30L, row.durationNs)
        assertEquals(MeasureStatus.COMPLETE, row.status)
    }

    @Test fun capacityIsFixedAndDropsAreExplicit() {
        val recorder = install(MeasurementRecorder(capacity = 2))
        repeat(7) { PerformanceMarkers.mark(MeasureStage.SYNTHETIC_WORK) }
        val result = recorder.snapshot()
        assertEquals(listOf(1, 2), result.records.map { it.seq })
        assertEquals(5, result.dropped)
        assertEquals(0, result.incomplete)
        assertEquals(0, result.errors)
    }

    @Test fun workFailuresAreRecordedAndRethrownByIdentity() {
        val recorder = install(MeasurementRecorder())
        val failure = IllegalStateException("SYNTHETIC_FAILURE")
        try {
            PerformanceMarkers.measure(MeasureStage.SYNTHETIC_WORK) { throw failure }
            fail("Expected work failure")
        } catch (caught: IllegalStateException) {
            assertSame(failure, caught)
        }
        assertEquals(MeasureStatus.FAILED, recorder.snapshot().records.single().status)
    }

    @Test fun cancellationIsDistinctAndRethrownByIdentity() {
        val recorder = install(MeasurementRecorder())
        val cancellation = CancellationException()
        try {
            PerformanceMarkers.measure(MeasureStage.SYNTHETIC_WORK) { throw cancellation }
            fail("Expected cancellation")
        } catch (caught: CancellationException) {
            assertSame(cancellation, caught)
        }
        assertEquals(MeasureStatus.CANCELLED, recorder.snapshot().records.single().status)
    }

    @Test fun inlineNonLocalReturnsStillCloseTheirSpan() {
        val recorder = install(MeasurementRecorder())
        fun work(): Int {
            return PerformanceMarkers.measure(MeasureStage.SYNTHETIC_WORK) { return 17 }
        }
        assertEquals(17, work())
        val result = recorder.snapshot()
        assertEquals(1, result.records.size)
        assertEquals(MeasureStatus.COMPLETE, result.records.single().status)
        assertEquals(0, result.incomplete)
    }

    @Test fun traceFailuresCannotChangeWorkResultOrEscape() {
        val begins = AtomicInteger()
        val recorder = install(MeasurementRecorder(trace = object : MeasureTrace {
            override fun begin(stage: MeasureStage, cookie: Int) {
                if (begins.incrementAndGet() == 1) throw IllegalStateException()
            }
            override fun end(stage: MeasureStage, cookie: Int) { throw AssertionError() }
        }))
        assertEquals(7, PerformanceMarkers.measure(MeasureStage.SYNTHETIC_WORK) { 7 })
        assertEquals(8, PerformanceMarkers.measure(MeasureStage.SYNTHETIC_WORK) { 8 })
        val result = recorder.snapshot()
        assertEquals(2, result.records.size)
        assertEquals(2, result.errors)
        assertTrue(result.records.all { it.status == MeasureStatus.COMPLETE })
    }

    @Test fun spansCanTerminateOnAnotherThreadWithoutLosingOwnership() {
        val recorder = install(MeasurementRecorder(capacity = 64))
        val spans = List(32) { PerformanceMarkers.begin(MeasureStage.SYNTHETIC_WORK) }
        val worker = Thread { spans.forEach { PerformanceMarkers.end(it) } }
        worker.start()
        worker.join(2_000)
        assertFalse(worker.isAlive)
        val result = recorder.snapshot()
        assertEquals(32, result.records.size)
        assertEquals(0, result.incomplete)
        assertEquals(0, result.errors)
        assertTrue(result.records.all { it.durationNs >= 0 })
    }

    @Test fun duplicateEndsDoNotDuplicateRecordsOrTraceTerminals() {
        val terminals = AtomicInteger()
        val recorder = install(MeasurementRecorder(trace = object : MeasureTrace {
            override fun begin(stage: MeasureStage, cookie: Int) = Unit
            override fun end(stage: MeasureStage, cookie: Int) { terminals.incrementAndGet() }
        }))
        val span = PerformanceMarkers.begin(MeasureStage.CAPTURE_REQUEST)
        PerformanceMarkers.end(span)
        PerformanceMarkers.end(span, MeasureStatus.FAILED)
        assertEquals(1, recorder.snapshot().records.size)
        assertEquals(1, terminals.get())
    }

    @Test fun staleSpansAndRemovalsCannotPolluteOrDisableTheNextTrial() {
        val old = install(MeasurementRecorder())
        val oldSpan = PerformanceMarkers.begin(MeasureStage.CAPTURE_REQUEST)
        PerformanceMarkers.remove(old)
        assertFalse(PerformanceMarkers.install(old))
        val next = install(MeasurementRecorder())
        PerformanceMarkers.remove(old)
        PerformanceMarkers.end(oldSpan)
        PerformanceMarkers.mark(MeasureStage.SYNTHETIC_WORK)
        assertTrue(old.snapshot().records.isEmpty())
        assertEquals(1, old.snapshot().incomplete)
        assertEquals(MeasureStage.SYNTHETIC_WORK, next.snapshot().records.single().stage)
    }

    @Test fun installingWhileAnotherRecorderIsActiveFailsWithoutReplacingIt() {
        val first = install(MeasurementRecorder())
        val second = MeasurementRecorder()
        assertFalse(PerformanceMarkers.install(second))
        PerformanceMarkers.mark(MeasureStage.CONTROL_HANDLER)
        assertEquals(1, first.snapshot().records.size)
        assertTrue(second.snapshot().records.isEmpty())
    }

    @Test fun removeAndReinstallCannotLeaveAClosedRecorderActive() {
        val reads = AtomicInteger()
        val clockEntered = CountDownLatch(1)
        val releaseClock = CountDownLatch(1)
        val recorder = install(MeasurementRecorder(clock = {
            if (reads.incrementAndGet() == 2) {
                clockEntered.countDown()
                check(releaseClock.await(10, TimeUnit.SECONDS))
            }
            reads.get().toLong()
        }))
        val result = AtomicReference<Boolean?>()
        val begin = Thread { PerformanceMarkers.begin(MeasureStage.CAPTURE_REQUEST) }.apply { isDaemon = true }
        val remove = Thread { PerformanceMarkers.remove(recorder) }.apply { isDaemon = true }
        val reinstall = Thread { result.set(PerformanceMarkers.install(recorder)) }.apply { isDaemon = true }
        try {
            begin.start()
            assertTrue(clockEntered.await(2, TimeUnit.SECONDS))
            // begin holds the recorder lock. remove must finish closing it before
            // another activation can inspect isClosed and publish the same owner.
            remove.start()
            awaitBlocked(remove)
            reinstall.start()
            awaitBlocked(reinstall)
        } finally {
            releaseClock.countDown()
            begin.join(2_000)
            remove.join(2_000)
            reinstall.join(2_000)
        }
        assertFalse(begin.isAlive)
        assertFalse(remove.isAlive)
        assertFalse(reinstall.isAlive)
        assertEquals(false, result.get())
        assertNull(PerformanceMarkers.begin(MeasureStage.SYNTHETIC_WORK))
        val next = install(MeasurementRecorder())
        PerformanceMarkers.mark(MeasureStage.SYNTHETIC_WORK)
        assertEquals(1, next.snapshot().records.size)
    }

    private fun awaitBlocked(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (thread.isAlive && thread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
        assertEquals(Thread.State.BLOCKED, thread.state)
    }

    @Test fun closeBalancesTraceButDoesNotInventACompletedDuration() {
        val terminals = AtomicInteger()
        val recorder = install(MeasurementRecorder(trace = object : MeasureTrace {
            override fun begin(stage: MeasureStage, cookie: Int) = Unit
            override fun end(stage: MeasureStage, cookie: Int) { terminals.incrementAndGet() }
        }))
        val span = PerformanceMarkers.begin(MeasureStage.CAPTURE_REQUEST)
        PerformanceMarkers.remove(recorder)
        PerformanceMarkers.end(span)
        val result = recorder.snapshot()
        assertTrue(result.records.isEmpty())
        assertEquals(1, result.incomplete)
        assertEquals(1, terminals.get())
    }

    @Test fun clockFailuresAreVisibleWithoutChangingWorkExecution() {
        val reads = AtomicInteger()
        val recorder = install(MeasurementRecorder(clock = {
            if (reads.incrementAndGet() == 1) 100L else throw IllegalStateException()
        }))
        assertEquals(3, PerformanceMarkers.measure(MeasureStage.SYNTHETIC_WORK) { 3 })
        assertEquals(1, recorder.snapshot().errors)
        assertTrue(recorder.snapshot().records.isEmpty())
    }

    @Test fun backwardsClockIsIncompleteInsteadOfAClampedDuration() {
        val now = AtomicLong(100)
        val recorder = install(MeasurementRecorder(clock = now::get))
        now.set(120)
        val span = PerformanceMarkers.begin(MeasureStage.SYNTHETIC_WORK)
        now.set(110)
        PerformanceMarkers.end(span)
        val result = recorder.snapshot()
        assertTrue(result.records.isEmpty())
        assertEquals(1, result.incomplete)
        assertEquals(1, result.errors)
    }

    @Test fun snapshotDoesNotGrowWhenLaterRecordsAreAdded() {
        val recorder = install(MeasurementRecorder())
        PerformanceMarkers.mark(MeasureStage.CONTROL_HANDLER)
        val first = recorder.snapshot()
        PerformanceMarkers.mark(MeasureStage.DISPATCH_GATE)
        assertEquals(1, first.records.size)
        assertEquals(2, recorder.snapshot().records.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun capacityCannotCreateAnUnboundedBuffer() {
        MeasurementRecorder(capacity = Int.MAX_VALUE)
    }
}
