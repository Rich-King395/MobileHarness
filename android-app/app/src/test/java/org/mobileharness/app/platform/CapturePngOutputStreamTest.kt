package org.mobileharness.app.platform

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class CapturePngOutputStreamTest {
    @Test fun validCapturePreservesEveryWriteFormExactly() {
        val expected = ByteArrayOutputStream()
        val actual = ByteArrayOutputStream()
        val stream = CapturePngOutputStream(actual) { false }
        val data = ByteArray(513) { (it * 37).toByte() }
        for (output in listOf(expected, stream)) {
            output.write(0x181)
            output.write(-1)
            output.write(data)
            output.write(data, 3, 217)
            output.write(data, data.size, 0)
            output.flush()
        }
        assertArrayEquals(expected.toByteArray(), actual.toByteArray())
        assertFalse(stream.hasRejected)
    }

    @Test fun rejectionStaysStickyAndDoesNotRecheckOrForwardLaterWrites() {
        val output = ByteArrayOutputStream()
        var invalid = false
        var checks = 0
        val stream = CapturePngOutputStream(output) { checks++; invalid }
        stream.write(byteArrayOf(1, 2))
        invalid = true
        val first = rejected { stream.write(byteArrayOf(3, 4), 0, 2) }
        invalid = false
        val second = rejected { stream.write(5) }
        val third = rejected { stream.write(byteArrayOf(6, 7)) }
        assertSame(first, second)
        assertSame(first, third)
        assertEquals(2, checks)
        assertTrue(stream.hasRejected)
        assertArrayEquals(byteArrayOf(1, 2), output.toByteArray())
    }

    @Test fun initiallyInvalidCaptureRejectsEveryWriteFormWithoutOutput() {
        for (write in listOf<(OutputStream) -> Unit>(
            { it.write(1) },
            { it.write(byteArrayOf(1, 2)) },
            { it.write(byteArrayOf(1, 2), 1, 1) },
            { it.write(byteArrayOf(1, 2), 2, 0) },
        )) {
            val output = ByteArrayOutputStream()
            val stream = CapturePngOutputStream(output) { true }
            rejected { write(stream) }
            assertTrue(stream.hasRejected)
            assertEquals(0, output.size())
        }
    }

    @Test fun invalidRangesFailBeforeReadingOwnershipOrMarkingCancellation() {
        val output = ByteArrayOutputStream()
        var checks = 0
        val stream = CapturePngOutputStream(output) { checks++; true }
        for ((offset, length) in listOf(
            -1 to 1, 0 to -1, 3 to 2, 4 to 0, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE,
        )) {
            try {
                stream.write(byteArrayOf(1, 2, 3), offset, length)
                fail("Expected invalid range")
            } catch (_: IndexOutOfBoundsException) { }
        }
        assertEquals(0, checks)
        assertFalse(stream.hasRejected)
        assertEquals(0, output.size())
    }

    @Test fun enteredWriteCanFinishAfterInvalidationAndNextWriteIsRejected() {
        val invalid = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val output = object : ByteArrayOutputStream() {
            override fun write(value: ByteArray, offset: Int, length: Int) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Synthetic writer was not released" }
                super.write(value, offset, length)
            }
        }
        val stream = CapturePngOutputStream(output, invalid::get)
        val worker = Thread {
            try {
                stream.write(byteArrayOf(1, 2, 3))
                rejected { stream.write(byteArrayOf(4, 5)) }
            } catch (caught: Throwable) {
                failure.set(caught)
            }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            invalid.set(true)
            // Invalidation does not clear or close a destination still owned by native encoding.
            assertEquals(0, output.size())
        } finally {
            release.countDown()
            worker.join(5_000)
        }
        assertFalse("Synthetic writer must exit", worker.isAlive)
        failure.get()?.let { throw AssertionError("Synthetic writer failed", it) }
        assertTrue(stream.hasRejected)
        assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
    }

    @Test fun destinationIoFailureIsNotReclassifiedAsCaptureCancellation() {
        val expected = IOException("SYNTHETIC_DESTINATION_FAILURE")
        val output = object : OutputStream() {
            override fun write(value: Int) { throw expected }
        }
        val stream = CapturePngOutputStream(output) { false }
        try {
            stream.write(1)
            fail("Expected destination failure")
        } catch (actual: IOException) {
            assertSame(expected, actual)
        }
        assertFalse(stream.hasRejected)
    }

    @Test fun predicateFailureIsNotReclassifiedAsObservedCancellation() {
        val expected = IllegalStateException("SYNTHETIC_PREDICATE_FAILURE")
        val output = ByteArrayOutputStream()
        val stream = CapturePngOutputStream(output) { throw expected }
        try {
            stream.write(1)
            fail("Expected predicate failure")
        } catch (actual: IllegalStateException) {
            assertSame(expected, actual)
        }
        assertFalse(stream.hasRejected)
        assertEquals(0, output.size())
    }

    @Test fun cancellationExceptionContainsOnlyFixedTextAndNoCapturedStackOrCause() {
        val stream = CapturePngOutputStream(ByteArrayOutputStream()) { true }
        val failure = rejected { stream.write(1) }
        assertEquals("CAPTURE_PNG_CANCELLED", failure.message)
        assertTrue(failure.stackTrace.isEmpty())
        assertNull(failure.cause)
        assertSame(failure, failure.fillInStackTrace())
        assertTrue(failure.stackTrace.isEmpty())
    }

    @Test fun flushAndCloseKeepDestinationContractEvenAfterRejection() {
        var flushes = 0
        var closes = 0
        val output = object : ByteArrayOutputStream() {
            override fun flush() { flushes++ }
            override fun close() { closes++ }
        }
        val stream = CapturePngOutputStream(output) { true }
        rejected { stream.write(1) }
        stream.flush()
        stream.close()
        assertEquals(1, flushes)
        assertEquals(1, closes)
        assertEquals(0, output.size())
        assertTrue(stream.hasRejected)
    }

    private fun rejected(block: () -> Unit): CapturePngCancelledIOException {
        try {
            block()
            fail("Expected controlled PNG rejection")
        } catch (failure: CapturePngCancelledIOException) {
            return failure
        }
        throw AssertionError("Controlled PNG rejection was absent")
    }
}
