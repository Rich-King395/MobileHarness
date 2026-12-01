package org.mobileharness.app.platform

import java.io.IOException
import java.io.OutputStream

/** Fixed, payload-free cancellation; Android's native encoder may clear it and return false. */
internal class CapturePngCancelledIOException : IOException("CAPTURE_PNG_CANCELLED") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Cooperatively rejects PNG output after the capture owner becomes invalid.
 *
 * A single encoding worker owns this stream. [isInvalid] must read only thread-safe state;
 * it must not inspect the screen or change capture ownership. One write that already passed
 * the check may finish after invalidation. Once a write is rejected, later writes stay rejected.
 * The encoding owner must wait for the native call to return before clearing or releasing its
 * destination or source Bitmap. This adapter neither owns nor clears those resources.
 */
internal class CapturePngOutputStream(
    private val destination: OutputStream,
    private val isInvalid: () -> Boolean,
) : OutputStream() {
    private val cancellation = CapturePngCancelledIOException()
    var hasRejected: Boolean = false
        private set

    private fun checkWrite() {
        if (hasRejected || isInvalid()) {
            hasRejected = true
            throw cancellation
        }
    }

    override fun write(value: Int) {
        checkWrite()
        destination.write(value)
    }

    override fun write(value: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > value.size - length) {
            throw IndexOutOfBoundsException("CAPTURE_PNG_WRITE_RANGE")
        }
        checkWrite()
        destination.write(value, offset, length)
    }

    override fun flush() = destination.flush()
    override fun close() = destination.close()
}
