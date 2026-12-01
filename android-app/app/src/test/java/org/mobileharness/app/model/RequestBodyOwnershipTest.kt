package org.mobileharness.app.model

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.BufferedSink
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Synchronous body readers may still be running after their coroutine receives cancellation. */
class RequestBodyOwnershipTest {
    @Test(timeout = 15_000) fun cancellingTheWriterJobDoesNotMeanItsBodyReaderHasStopped() = runBlocking {
        val bytes = "{\"synthetic\":\"borrowed request body\"}".toByteArray()
        val expected = bytes.copyOf()
        val sink = PausedArraySink()
        val body = OneShotJsonBody(bytes)
        val writer = launch(Dispatchers.Default) { body.writeTo(sink.buffered) }
        try {
            assertTrue("Body write did not start", sink.entered.await(5, TimeUnit.SECONDS))
            assertSame("The body lends the original array to its synchronous reader", bytes, sink.source.get())

            writer.cancel()
            assertTrue(writer.isCancelled)
            assertFalse("Cancellation is not a reader-quiescence acknowledgement", writer.isCompleted)
            assertArrayEquals("The owner must retain live bytes until the reader exits", expected, bytes)

            sink.release.countDown()
            writer.join()
            assertTrue(writer.isCompleted)
            assertArrayEquals(expected, sink.output.readByteArray())
            bytes.fill(0)
            assertTrue(bytes.all { it == 0.toByte() })
        } finally {
            sink.release.countDown()
            writer.cancel()
            writer.join()
            bytes.fill(0)
            expected.fill(0)
            sink.output.clear()
        }
    }

    @Test(timeout = 15_000) fun retirementWaitsForTheEnteredReaderBeforeOwnerCleanup() = runBlocking {
        val bytes = "{\"synthetic\":\"retain until reader exit\"}".toByteArray()
        val expected = bytes.copyOf()
        val sink = PausedArraySink()
        val body = OneShotJsonBody(bytes)
        val writer = async(Dispatchers.Default) { runCatching { body.writeTo(sink.buffered) }.exceptionOrNull() }
        try {
            assertTrue(sink.entered.await(5, TimeUnit.SECONDS))
            // Undispatched execution reaches the await itself before this test continues.
            val cleanup = async(start = CoroutineStart.UNDISPATCHED) {
                body.retireAndAwaitReader()
                bytes.fill(0)
            }
            assertFalse("Cleanup cannot pass a still-running synchronous reader", cleanup.isCompleted)
            assertArrayEquals(expected, bytes)

            sink.release.countDown()
            cleanup.await()
            assertNull(writer.await())
            assertArrayEquals("The reader must see the original body", expected, sink.output.readByteArray())
            assertTrue(bytes.all { it == 0.toByte() })
            // Repeated retirement remains safe and does not reopen the body.
            body.retireAndAwaitReader()
        } finally {
            sink.release.countDown()
            writer.await()
            bytes.fill(0)
            expected.fill(0)
            sink.output.clear()
        }
    }

    @Test(timeout = 15_000) fun writerFailureStillReleasesTheReaderForCleanup() = runBlocking {
        val bytes = "{\"synthetic\":\"failed writer\"}".toByteArray()
        val expected = bytes.copyOf()
        val failure = IOException("SYNTHETIC_WRITE_FAILURE")
        val sink = PausedArraySink(failure = failure)
        val body = OneShotJsonBody(bytes)
        val writer = async(Dispatchers.Default) { runCatching { body.writeTo(sink.buffered) }.exceptionOrNull() }
        try {
            assertTrue(sink.entered.await(5, TimeUnit.SECONDS))
            val cleanup = async(start = CoroutineStart.UNDISPATCHED) {
                body.retireAndAwaitReader()
                bytes.fill(0)
            }
            assertFalse(cleanup.isCompleted)
            assertArrayEquals(expected, bytes)
            sink.release.countDown()

            assertSame("Writer failure must not be replaced by retirement", failure, writer.await())
            cleanup.await()
            assertEquals(0L, sink.output.size)
            assertTrue(bytes.all { it == 0.toByte() })
        } finally {
            sink.release.countDown()
            writer.await()
            bytes.fill(0)
            expected.fill(0)
            sink.output.clear()
        }
    }

    @Test(timeout = 15_000) fun retiringBeforeTheWriterStartsPreventsAnyBorrowedRead() = runBlocking {
        val bytes = "{\"synthetic\":true}".toByteArray()
        val body = OneShotJsonBody(bytes)
        val sink = PausedArraySink()
        try {
            body.retireAndAwaitReader()
            body.retireAndAwaitReader()
            try { body.writeTo(sink.buffered); fail("Retired body must not start a new reader") }
            catch (_: IOException) { /* Cancellation retirement closes the read entry point. */ }
            assertEquals(1L, sink.entered.count)
            assertNull(sink.source.get())
            assertEquals(0L, sink.output.size)
        } finally {
            sink.release.countDown()
            bytes.fill(0)
            sink.output.clear()
        }
    }

    @Test(timeout = 15_000) fun completedAndRetiredBodiesStillBlockAutomaticReplay() = runBlocking {
        val bytes = "{}".toByteArray()
        val body = OneShotJsonBody(bytes)
        val output = Buffer()
        try {
            body.writeTo(output)
            assertEquals("{}", output.readUtf8())
            body.retireAndAwaitReader()
            assertTrue(body.isOneShot())
            assertEquals(bytes.size.toLong(), body.contentLength())
            try { body.writeTo(output); fail("Repeated body must remain blocked") }
            catch (_: RequestReplayBlockedException) { /* Existing one-shot contract is unchanged. */ }
            assertEquals(0L, output.size)
        } finally {
            bytes.fill(0)
            output.clear()
        }
    }

    @Test(timeout = 15_000) fun cancelledOwnerStillWaitsForItsReaderBeforeWiping() = runBlocking {
        val bytes = "{\"synthetic\":\"cancelled owner\"}".toByteArray()
        val expected = bytes.copyOf()
        val body = OneShotJsonBody(bytes)
        val sink = PausedArraySink()
        val cleanupEntered = CompletableDeferred<Unit>()
        val writer = async(Dispatchers.Default) { runCatching { body.writeTo(sink.buffered) }.exceptionOrNull() }
        try {
            assertTrue(sink.entered.await(5, TimeUnit.SECONDS))
            val owner = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() }
                finally {
                    cleanupEntered.complete(Unit)
                    body.retireAndAwaitReader()
                    bytes.fill(0)
                }
            }
            owner.cancel()
            cleanupEntered.await()
            assertFalse("A cancelled owner must still await reader retirement", owner.isCompleted)
            assertArrayEquals(expected, bytes)
            sink.release.countDown()

            owner.join()
            assertNull(writer.await())
            assertTrue(owner.isCancelled)
            assertTrue(bytes.all { it == 0.toByte() })
            assertArrayEquals(expected, sink.output.readByteArray())
        } finally {
            sink.release.countDown()
            writer.await()
            bytes.fill(0)
            expected.fill(0)
            sink.output.clear()
        }
    }

    private class PausedArraySink(
        private val delegate: Buffer = Buffer(),
        private val failure: IOException? = null,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = AtomicReference<ByteArray?>()
        val output get() = delegate

        // BufferedSink is Kotlin-sealed in Okio, but its JVM8 interface permits Java proxies.
        // Intercept before Buffer.write copies the array; blocking a lower Sink would be too late.
        val buffered = Proxy.newProxyInstance(BufferedSink::class.java.classLoader,
            arrayOf(BufferedSink::class.java)) { proxy, method, arguments ->
            if (method.name == "write" && method.parameterTypes.contentEquals(arrayOf(ByteArray::class.java))) {
                writeArray(arguments!![0] as ByteArray)
                proxy
            } else {
                try { method.invoke(delegate, *(arguments ?: emptyArray())) }
                catch (failure: InvocationTargetException) { throw failure.targetException }
            }
        } as BufferedSink

        private fun writeArray(source: ByteArray) {
            this.source.set(source)
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Synthetic body reader was not released" }
            failure?.let { throw it }
            delegate.write(source)
        }
    }
}
