package org.mobileharness.app.model

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Timeout
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.RunFailure
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException

/** Exercises the production OkHttp callback bridge without sockets or a model substitute. */
@OptIn(ExperimentalCoroutinesApi::class)
class OkHttpResponseOwnershipTest {
    @Test fun cancellationAfterResumeBeforeConsumptionWipesTheDiscardedResponse() = runTest {
        val factory = ControlledCalls()
        val transport = OkHttpModelTransport(factory)
        val requestBytes = "{}".toByteArray()
        val response = ObservedBody()
        val expected = response.bytes.copyOf()
        var consumed = false
        val owner = launch {
            val bytes = transport.exchange(ENDPOINT, "synthetic", requestBytes)
            consumed = true
            bytes.fill(0)
        }
        runCurrent()

        // The callback resumes the continuation, but the test dispatcher has not
        // run its consumer. This is the ownership gap guarded by onCancellation.
        factory.only().respond(response)
        assertEquals(1, response.reads)
        assertEquals(1, response.closes)
        assertArrayEquals(expected, response.bytes)
        assertFalse(consumed)
        owner.cancel()
        runCurrent()

        assertTrue(owner.isCancelled)
        assertTrue(owner.isCompleted)
        assertFalse("Discarded responses must not reach the parser", consumed)
        assertTrue("The discarded response remains callback-owned until it is wiped", response.bytes.all { it == 0.toByte() })
        assertRetiredRequest(factory.only())
        requestBytes.fill(0)
        expected.fill(0)
    }

    @Test fun normalDeliveryTransfersTheOriginalResponseWithoutEarlyWiping() = runTest {
        val factory = ControlledCalls()
        val transport = OkHttpModelTransport(factory)
        val requestBytes = "{}".toByteArray()
        val response = ObservedBody()
        val expected = response.bytes.copyOf()
        val owner = async { transport.exchange(ENDPOINT, "synthetic", requestBytes) }
        runCurrent()
        factory.only().respond(response)
        assertArrayEquals(expected, response.bytes)
        runCurrent()

        val delivered = owner.await()
        assertSame("The bridge transfers ownership instead of making another response copy", response.bytes, delivered)
        assertArrayEquals(expected, delivered)
        assertEquals(1, response.reads)
        assertEquals(1, response.closes)
        assertFalse(factory.only().isCanceled())
        assertRetiredRequest(factory.only())
        delivered.fill(0)
        requestBytes.fill(0)
        expected.fill(0)
    }

    @Test fun responseArrivingAfterExternalCancellationIsClosedAndWiped() = runTest {
        val factory = ControlledCalls()
        val transport = OkHttpModelTransport(factory)
        val requestBytes = "{}".toByteArray()
        var consumed = false
        val owner = launch {
            val bytes = transport.exchange(ENDPOINT, "synthetic", requestBytes)
            consumed = true
            bytes.fill(0)
        }
        runCurrent()
        owner.cancel()
        runCurrent()
        assertTrue(factory.only().isCanceled())
        assertRetiredRequest(factory.only())

        val response = ObservedBody()
        factory.only().respond(response)
        runCurrent()
        assertFalse(consumed)
        assertEquals(1, response.reads)
        assertEquals(1, response.closes)
        assertTrue(response.bytes.all { it == 0.toByte() })
        requestBytes.fill(0)
    }

    @Test fun httpFailureKeepsItsStatusAndClosesWithoutReadingTheBody() = runTest {
        val factory = ControlledCalls()
        val transport = OkHttpModelTransport(factory)
        val requestBytes = "{}".toByteArray()
        val owner = async { runCatching { transport.exchange(ENDPOINT, "synthetic", requestBytes) } }
        runCurrent()
        val response = ObservedBody()
        factory.only().respond(response, code = 503)
        runCurrent()

        val failure = owner.await().exceptionOrNull() as RunFailure
        assertEquals("MODEL", failure.category)
        assertEquals("API_ERROR", failure.code)
        assertEquals(503, failure.httpStatus)
        assertEquals(0, response.reads)
        assertEquals(1, response.closes)
        assertRetiredRequest(factory.only())
        response.bytes.fill(0)
        requestBytes.fill(0)
    }

    @Test fun responseReadFailureKeepsTransportClassificationAndClosesTheResponse() = runTest {
        val factory = ControlledCalls()
        val transport = OkHttpModelTransport(factory)
        val requestBytes = "{}".toByteArray()
        val owner = async { runCatching { transport.exchange(ENDPOINT, "synthetic", requestBytes) } }
        runCurrent()
        val response = ObservedBody(readFailure = IOException("SYNTHETIC_READ_FAILURE"))
        factory.only().respond(response)
        runCurrent()

        val failure = owner.await().exceptionOrNull() as RunFailure
        assertEquals("TRANSPORT_ERROR", failure.code)
        assertEquals("NETWORK_IO", failure.transportReason)
        assertEquals(1, response.reads)
        assertEquals(1, response.closes)
        assertRetiredRequest(factory.only())
        response.bytes.fill(0)
        requestBytes.fill(0)
    }

    @Test fun networkFailureKeepsItsClosedReasonAndRetiresTheRequest() = runTest {
        val factory = ControlledCalls()
        val transport = OkHttpModelTransport(factory)
        val requestBytes = "{}".toByteArray()
        val owner = async { runCatching { transport.exchange(ENDPOINT, "synthetic", requestBytes) } }
        runCurrent()
        factory.only().fail(SSLHandshakeException("SYNTHETIC_HANDSHAKE_FAILURE"))
        runCurrent()

        val failure = owner.await().exceptionOrNull() as RunFailure
        assertEquals("TRANSPORT_ERROR", failure.code)
        assertEquals("TLS_HANDSHAKE_FAILED", failure.transportReason)
        assertNull(failure.httpStatus)
        assertRetiredRequest(factory.only())
        requestBytes.fill(0)
    }

    private fun assertRetiredRequest(call: ControlledCall) {
        val sink = Buffer()
        try {
            try {
                // The controlled Call never started writeTo: rejection therefore
                // proves retirement, rather than the separate one-shot write flag.
                call.request().body!!.writeTo(sink)
                fail("The bridge must retire its request reader on every exit")
            } catch (_: RequestReplayBlockedException) { }
            assertEquals(0L, sink.size)
        } finally { sink.clear() }
    }

    private class ControlledCalls : Call.Factory {
        private val calls = mutableListOf<ControlledCall>()
        override fun newCall(request: Request): Call = ControlledCall(request).also { calls.add(it) }
        fun only(): ControlledCall { assertEquals(1, calls.size); return calls.single() }
    }

    private class ControlledCall(private val requestValue: Request) : Call {
        private val cancelled = AtomicBoolean()
        private var callback: Callback? = null
        override fun request() = requestValue
        override fun execute(): Response = error("Synchronous network execution is forbidden in this fixture")
        override fun enqueue(responseCallback: Callback) {
            check(callback == null)
            callback = responseCallback
        }
        override fun cancel() { cancelled.set(true) }
        override fun isExecuted() = callback != null
        override fun isCanceled() = cancelled.get()
        override fun timeout() = Timeout()
        override fun clone(): Call = ControlledCall(requestValue)
        fun respond(body: ResponseBody, code: Int = 200) {
            checkNotNull(callback).onResponse(this, Response.Builder().request(requestValue)
                .protocol(Protocol.HTTP_1_1).code(code).message("SYNTHETIC").body(body).build())
        }
        fun fail(failure: IOException) { checkNotNull(callback).onFailure(this, failure) }
    }

    private class ObservedBody(private val readFailure: IOException? = null) : ResponseBody() {
        val bytes = "{\"synthetic\":\"response ownership\"}".toByteArray()
        var reads = 0
        var closes = 0
        private val delegate = Buffer().write(bytes)

        // BufferedSource is Kotlin-sealed; a JVM interface proxy lets this fixture
        // expose the exact array returned by the real bridge's readByteArray call.
        // No production callback or observer can inspect response payloads.
        private val observed = Proxy.newProxyInstance(BufferedSource::class.java.classLoader,
            arrayOf(BufferedSource::class.java)) { _, method, arguments ->
            when {
                method.name == "readByteArray" && method.parameterCount == 0 -> {
                    reads++
                    readFailure?.let { throw it }
                    bytes
                }
                method.name == "close" && method.parameterCount == 0 -> {
                    closes++
                    delegate.clear()
                    null
                }
                else -> try { method.invoke(delegate, *(arguments ?: emptyArray())) }
                    catch (failure: InvocationTargetException) { throw failure.targetException }
            }
        } as BufferedSource

        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun source() = observed
    }

    private companion object { const val ENDPOINT = "https://example.invalid/v1/chat/completions" }
}
