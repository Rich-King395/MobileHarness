package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class PngCancellationStreamTest {
    @Test fun normalWritesOfAllFormsPreserveBytesExactly() {
        val expected = ByteArrayOutputStream()
        val actual = ByteArrayOutputStream()
        val stream = PngCancellationStream(actual, true, { false })
        val data = ByteArray(513) { (it * 37).toByte() }
        for (out in listOf(expected, stream)) {
            out.write(0x181); out.write(-1); out.write(data); out.write(data, 3, 217)
            out.write(data, data.size, 0); out.flush()
        }
        assertArrayEquals(expected.toByteArray(), actual.toByteArray())
        assertEquals(expected.size().toLong(), stream.forwardedBytes)
        assertEquals(5L, stream.writeCallbacks)
        assertFalse(stream.hasRejected)
        assertNull(stream.firstRejectionNs)
        assertEquals(0L, stream.rejectedCount)
        assertEquals(0L, stream.delegatedBytesAfterRejection)
    }

    @Test fun baselineNeverReadsTheCancellationPredicate() {
        val sink = ByteArrayOutputStream()
        val stream = PngCancellationStream(sink, false, { error("Baseline must not read candidate cancellation") })
        stream.write(byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), sink.toByteArray())
        assertFalse(stream.hasRejected)
    }

    @Test fun cancellationRejectsBeforeAnyForwardingAndCannotBeReset() {
        val sink = ByteArrayOutputStream()
        var cancelled = false
        val rejections = ArrayList<Boolean>()
        val stream = PngCancellationStream(sink, true, { cancelled }, onRejected = { rejections.add(it) }, now = { 123L })
        stream.write(byteArrayOf(1, 2))
        cancelled = true
        val first = rejected { stream.write(byteArrayOf(3, 4)) }
        cancelled = false
        val second = rejected { stream.write(5) }
        assertSame(first, second)
        assertArrayEquals(byteArrayOf(1, 2), sink.toByteArray())
        assertEquals(listOf(true, false), rejections)
        assertEquals(123L, stream.firstRejectionNs)
        assertEquals(3L, stream.writeCallbacks)
        assertEquals(2L, stream.rejectedCount)
        assertEquals(1L, stream.callbacksAfterRejection)
        assertEquals(2L, stream.forwardedBytes)
        assertEquals(0L, stream.delegatedBytesAfterRejection)
    }

    @Test fun checkpointHookRunsBeforeCancellationPredicateAndFirstRejection() {
        val events = ArrayList<String>()
        val stream = PngCancellationStream(ByteArrayOutputStream(), true,
            { events.add("predicate"); true }, { events.add("checkpoint") },
            { first -> events.add(if (first) "first_rejection" else "later_rejection") }, { 10L })
        rejected { stream.write(1) }
        rejected { stream.write(2) }
        assertEquals(listOf("checkpoint", "predicate", "first_rejection", "checkpoint", "later_rejection"), events)
    }

    @Test fun invalidRangesFailBeforeCallbacksOrCancellationChecks() {
        val sink = ByteArrayOutputStream()
        var hooks = 0
        val stream = PngCancellationStream(sink, true, { hooks++; true }, { hooks++ })
        for ((offset, length) in listOf(-1 to 1, 0 to -1, 3 to 2, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE)) {
            try { stream.write(byteArrayOf(1, 2, 3), offset, length); fail("Range must fail") }
            catch (_: IndexOutOfBoundsException) { }
        }
        assertEquals(0, hooks)
        assertEquals(0L, stream.writeCallbacks)
        assertFalse(stream.hasRejected)
        assertEquals(0, sink.size())
    }

    @Test fun alreadyEnteredWriteMayFinishButNoWriteFollowsFirstRejection() {
        var cancelled = false
        val sink = object : ByteArrayOutputStream() {
            override fun write(value: ByteArray, offset: Int, length: Int) {
                cancelled = true // Models the allowed check/delegate race, not a post-rejection write.
                super.write(value, offset, length)
            }
        }
        val stream = PngCancellationStream(sink, true, { cancelled })
        stream.write(byteArrayOf(1, 2, 3))
        rejected { stream.write(byteArrayOf(4, 5)) }
        assertEquals(3L, stream.forwardedBytes)
        assertEquals(0L, stream.delegatedBytesAfterRejection)
        assertArrayEquals(byteArrayOf(1, 2, 3), sink.toByteArray())
    }

    @Test fun ordinarySinkFailureRemainsDistinctFromCancellation() {
        val failure = IOException("SYNTHETIC_SINK_FAILURE")
        val sink = object : OutputStream() { override fun write(value: Int) { throw failure } }
        val stream = PngCancellationStream(sink, true, { false })
        try { stream.write(1); fail("Synthetic sink must fail") }
        catch (actual: IOException) { assertSame(failure, actual) }
        assertFalse(stream.hasRejected)
        assertEquals(0L, stream.forwardedBytes)
        assertEquals(0L, stream.rejectedCount)
    }

    @Test fun cancellationFailureHasFixedTextAndNoCapturedStackOrCause() {
        val stream = PngCancellationStream(ByteArrayOutputStream(), true, { true })
        val failure = rejected { stream.write(1) }
        assertEquals("PNG_WRITE_CANCELLED", failure.message)
        assertEquals(0, failure.stackTrace.size)
        assertNull(failure.cause)
    }

    @Test fun flushAndCloseKeepDestinationContractWithoutWritingNewBytes() {
        var flushed = 0
        var closed = 0
        val sink = object : ByteArrayOutputStream() {
            override fun flush() { flushed++ }
            override fun close() { closed++ }
        }
        val stream = PngCancellationStream(sink, true, { false })
        stream.write(7); stream.flush(); stream.close()
        assertEquals(1, flushed); assertEquals(1, closed)
        assertEquals(1L, stream.forwardedBytes)
        assertEquals(1L, stream.writeCallbacks)
    }

    private fun rejected(block: () -> Unit): PngWriteCancelledIOException {
        try { block(); fail("Expected a controlled write rejection") }
        catch (failure: PngWriteCancelledIOException) { return failure }
        throw AssertionError("Controlled rejection was absent")
    }
}
