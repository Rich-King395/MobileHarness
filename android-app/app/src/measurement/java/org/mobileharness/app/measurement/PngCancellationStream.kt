package org.mobileharness.app.measurement

import java.io.IOException
import java.io.OutputStream

/** A fixed, payload-free failure. JNI may describe and clear it instead of propagating it. */
internal class PngWriteCancelledIOException : IOException("PNG_WRITE_CANCELLED") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Measurement-only cancellation at an existing write callback, with no pixel transformation.
 * Writes are confined to the encoding owner. The cancellation predicate may be atomic/volatile.
 * Cancellation can race with an already-entered write; only rejection is sticky.
 * This adapter does not own, persist, inspect, or clear the destination bytes.
 */
internal class PngCancellationStream(
    private val destination: OutputStream,
    private val cancellationEnabled: Boolean,
    private val cancelRequested: () -> Boolean,
    private val beforeWrite: () -> Unit = {},
    private val onRejected: (first: Boolean) -> Unit = {},
    private val now: () -> Long = System::nanoTime,
) : OutputStream() {
    private val cancellation = PngWriteCancelledIOException()
    var writeCallbacks = 0L
        private set
    var forwardedBytes = 0L
        private set
    var firstRejectionNs: Long? = null
        private set
    var rejectedCount = 0L
        private set
    /** Later write invocations, excluding the invocation that first rejected. */
    var callbacksAfterRejection = 0L
        private set
    var delegatedBytesAfterRejection = 0L
        private set
    var hasRejected = false
        private set

    private fun checkWrite() {
        writeCallbacks++
        if (hasRejected) callbacksAfterRejection++
        // CPU checkpoints must precede the cancellation observation in both strategies.
        beforeWrite()
        if (hasRejected || (cancellationEnabled && cancelRequested())) {
            val first = !hasRejected
            if (first) {
                firstRejectionNs = now()
                hasRejected = true
            }
            rejectedCount++
            onRejected(first)
            throw cancellation
        }
    }

    override fun write(value: Int) {
        checkWrite()
        destination.write(value)
        forwardedBytes++
        if (hasRejected) delegatedBytesAfterRejection++
    }

    override fun write(value: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > value.size - length)
            throw IndexOutOfBoundsException("PNG_WRITE_RANGE")
        checkWrite()
        destination.write(value, offset, length)
        forwardedBytes += length
        if (hasRejected) delegatedBytesAfterRejection += length
    }

    override fun flush() = destination.flush()
    override fun close() = destination.close()
}
