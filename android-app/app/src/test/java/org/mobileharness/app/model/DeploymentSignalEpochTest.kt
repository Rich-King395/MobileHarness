package org.mobileharness.app.model

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import org.mobileharness.app.measurement.*
import java.io.File
import java.util.Base64
import kotlin.coroutines.CoroutineContext

/** Only synthetic buffers and manually advanced dispatchers; no network or device. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeploymentSignalEpochTest {
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "prompts/v1.1.0") }.first { it.isDirectory }
    private val assets: (String) -> String = { File(promptRoot, it).readText(Charsets.UTF_8) }
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")

    @Test fun scopeIsCapturedBeforeWorkerDispatchAndCachedRequestKeepsIt() = runTest {
        val sink = EpochSink(7L)
        val dispatcher = ManualDispatcher()
        val transport = Transport()
        val context = context()
        val expectedBody = ModelRequestAssembler(assets).gui(context)
        val gateway = QwenGateway(assets, transport, prepareDispatcher = dispatcher)
        assertTrue(DeploymentProbe.install(sink))
        try {
            val preparation = launch(start = CoroutineStart.UNDISPATCHED) { gateway.prepareGui(context) }
            assertEquals(1, sink.scopeReads)
            assertEquals(1, dispatcher.pending)
            sink.epoch = 8L
            dispatcher.drain()
            runCurrent()
            assertTrue(preparation.isCompleted)
            assertEquals("finish", gateway.gui(context).action.name)
            assertEquals(listOf(7L, 7L), sink.responses.map { it.signalEpoch })
            assertEquals(1, sink.scopeReads)
            assertArrayEquals(expectedBody, transport.requestCopy)
            assertTrue(transport.requestReference!!.all { it == 0.toByte() })
            assertTrue(transport.responseReference!!.all { it == 0.toByte() })
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun responseCleanupKeepsRequestScopeWhenScopeChangesAtReplyArrival() = runTest {
        val sink = EpochSink(21L).apply {
            onResponse = { signal -> if (signal.point == DeploymentPoint.RESPONSE_BYTES_READY) epoch = 22L }
        }
        val transport = Transport()
        val gateway = QwenGateway(assets, transport, prepareDispatcher = StandardTestDispatcher(testScheduler))
        assertTrue(DeploymentProbe.install(sink))
        try {
            assertEquals("finish", gateway.gui(context()).action.name)
            assertEquals(22L, sink.epoch)
            assertEquals(listOf(DeploymentPoint.RESPONSE_BYTES_READY, DeploymentPoint.RESPONSE_LOCAL_END), sink.responses.map { it.point })
            assertEquals(listOf(21L, 21L), sink.responses.map { it.signalEpoch })
            assertTrue(transport.responseReference!!.all { it == 0.toByte() })
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun cancelledOldTransportFailureCannotBorrowTheNewResponseScope() = runTest {
        val sink = EpochSink(31L)
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                if (++calls == 1) return withContext(NonCancellable) {
                    release.await()
                    throw RunFailure("MODEL", "TRANSPORT_ERROR")
                }
                return response()
            }
            override fun cancelAll() = Unit
        }
        val gateway = QwenGateway(assets, transport, prepareDispatcher = StandardTestDispatcher(testScheduler))
        assertTrue(DeploymentProbe.install(sink))
        try {
            val old = launch { runCatching { gateway.gui(context()) } }
            runCurrent()
            assertEquals(1, calls)
            sink.epoch = 32L
            gateway.cancelAll()
            release.complete(Unit)
            runCurrent()
            old.join()
            val late = sink.responses.single()
            assertEquals(DeploymentPoint.RESPONSE_UNAVAILABLE, late.point)
            assertEquals(31L, late.signalEpoch)
            assertEquals("finish", gateway.gui(context("new")).action.name)
            assertEquals(listOf(31L, 32L, 32L), sink.responses.map { it.signalEpoch })
        } finally { release.complete(Unit); DeploymentProbe.remove(sink) }
    }

    @Test fun scopeReaderFailureDoesNotChangeRequestReplyOrBufferCleanup() = runTest {
        var faultNotifications = 0
        val sink = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) = Unit
            override fun signalEpoch(): Long? = error("SYNTHETIC_SCOPE_FAILURE")
            override fun onProbeFault() { faultNotifications++ }
        }
        val transport = Transport()
        val context = context()
        val expectedBody = ModelRequestAssembler(assets).gui(context)
        val gateway = QwenGateway(assets, transport, prepareDispatcher = StandardTestDispatcher(testScheduler))
        assertTrue(DeploymentProbe.install(sink))
        try {
            assertEquals("finish", gateway.gui(context).action.name)
            assertEquals(1, faultNotifications)
            assertArrayEquals(expectedBody, transport.requestCopy)
            assertTrue(transport.requestReference!!.all { it == 0.toByte() })
            assertTrue(transport.responseReference!!.all { it == 0.toByte() })
        } finally { DeploymentProbe.remove(sink) }
    }

    private fun context(frameId: String = "synthetic-current") = GuiContext(
        SessionOptions("SYNTHETIC_TASK", "org.synthetic.app", setOf("org.synthetic.app"), true, 30,
            ModelProfile("https://gui.example/v1", "synthetic-model", "synthetic-key"),
            ModelProfile("https://planner.example/v1", "synthetic-model", "synthetic-key")),
        Phase.ORIGINAL, frame = ScreenFrame(frameId, png.copyOf(), 1, 1),
    )

    private class ManualDispatcher : CoroutineDispatcher() {
        private val work = ArrayDeque<Runnable>()
        val pending: Int get() = work.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { work.addLast(block) }
        fun drain() { while (work.isNotEmpty()) work.removeFirst().run() }
    }

    private class EpochSink(var epoch: Long) : DeploymentSink {
        var scopeReads = 0
        val responses = mutableListOf<DeploymentSignal>()
        var onResponse: (DeploymentSignal) -> Unit = {}
        override fun signalEpoch(): Long { scopeReads++; return epoch }
        override fun onSignal(signal: DeploymentSignal) {
            if (signal.point in RESPONSE_POINTS) { responses.add(signal); onResponse(signal) }
        }
    }

    private class Transport : ModelTransport {
        var requestCopy: ByteArray? = null
        var requestReference: ByteArray? = null
        var responseReference: ByteArray? = null
        override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
            requestCopy = body.copyOf(); requestReference = body
            return response().also { responseReference = it }
        }
        override fun cancelAll() = Unit
    }

    companion object {
        private val RESPONSE_POINTS = setOf(DeploymentPoint.RESPONSE_BYTES_READY,
            DeploymentPoint.RESPONSE_LOCAL_END, DeploymentPoint.RESPONSE_UNAVAILABLE)
        private fun response(): ByteArray {
            val function = JsonObject().apply {
                addProperty("name", "finish")
                addProperty("arguments", "{\"outcome\":\"completed\",\"message\":\"SYNTHETIC_RESULT\"}")
            }
            val message = JsonObject().apply {
                addProperty("role", "assistant")
                add("tool_calls", JsonArray().apply { add(JsonObject().apply {
                    addProperty("id", "synthetic-call"); addProperty("type", "function"); add("function", function)
                }) })
            }
            return JsonObject().apply { add("choices", JsonArray().apply { add(JsonObject().apply {
                addProperty("finish_reason", "tool_calls"); add("message", message)
            }) }) }.toString().toByteArray(Charsets.UTF_8)
        }
    }
}
