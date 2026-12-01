package org.mobileharness.app.model

import org.mobileharness.app.diagnostic.preflightGui


import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import org.mobileharness.app.measurement.MeasureStage
import org.mobileharness.app.measurement.MeasureStatus
import org.mobileharness.app.measurement.MeasureTrace
import org.mobileharness.app.measurement.MeasurementRecorder
import org.mobileharness.app.measurement.PerformanceMarkers
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/** Real request assembly/protocol paths with synthetic payloads and an in-memory transport. */
class MeasurementTransparencyTest {
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "prompts/v1.1.0") }.first { it.isDirectory }
    private val assets: (String) -> String = { File(promptRoot, it).readText(Charsets.UTF_8) }
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
    private val profile = ModelProfile("https://synthetic.example/v1", "synthetic-model", "synthetic-key", "synthetic-profile")
    private val context = GuiContext(
        SessionOptions("Synthetic task only", "org.example.synthetic", setOf("org.example.synthetic"), true, 30, profile, profile),
        Phase.ORIGINAL, frame = ScreenFrame("synthetic-frame", png, 1, 1),
    )
    private val validReply = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_synthetic","type":"function","function":{"name":"tap","arguments":"{\"x\":500,\"y\":500}"}}]}}]}"""

    private class Transport(private val response: String) : ModelTransport {
        var body = byteArrayOf()
        var retainedBody: ByteArray? = null
        var retainedResponse: ByteArray? = null
        var calls = 0
        override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
            calls++
            this.body = body.copyOf()
            retainedBody = body
            return response.toByteArray().also { retainedResponse = it }
        }
        override fun cancelAll() = Unit
    }

    @Test fun enabledMarkersPreserveRequestBytesProtocolResultAndBufferCleanup() = runTest {
        val baselineTransport = Transport(validReply)
        val baseline = QwenGateway(assets, baselineTransport)
        baseline.preflightGui(context)
        val expected = baseline.gui(context)

        val ticks = AtomicLong()
        val recorder = MeasurementRecorder(clock = { ticks.incrementAndGet() })
        val measuredTransport = Transport(validReply)
        assertTrue(PerformanceMarkers.install(recorder))
        try {
            val measured = QwenGateway(assets, measuredTransport)
            measured.preflightGui(context)
            assertEquals(expected, measured.gui(context))
        } finally {
            PerformanceMarkers.remove(recorder)
        }
        assertArrayEquals(baselineTransport.body, measuredTransport.body)
        assertEquals(1, measuredTransport.calls)
        assertTrue(measuredTransport.retainedBody!!.all { it == 0.toByte() })
        assertTrue(measuredTransport.retainedResponse!!.all { it == 0.toByte() })
        val snapshot = recorder.snapshot()
        assertEquals(0, snapshot.errors)
        assertEquals(0, snapshot.incomplete)
        assertTrue(snapshot.records.map { it.stage }.containsAll(listOf(
            MeasureStage.REQUEST_PREFLIGHT, MeasureStage.KEY_RESOLVE, MeasureStage.BASE64_ENCODE,
            MeasureStage.JSON_ENCODE, MeasureStage.RESPONSE_PARSE,
        )))
        assertTrue(snapshot.records.all { it.status == MeasureStatus.COMPLETE })
        val exportedMetadata = snapshot.toString()
        listOf(context.options.task, profile.apiKey, profile.baseUrl, context.frame.id, "data:image/png", "arguments").forEach {
            assertFalse(exportedMetadata.contains(it))
        }
        baselineTransport.body.fill(0)
        measuredTransport.body.fill(0)
    }

    @Test fun failingMeasurementBridgePreservesControlledProtocolFailureAndCleanup() = runTest {
        suspend fun failure(transport: Transport): RunFailure {
            val gateway = QwenGateway(assets, transport)
            gateway.preflightGui(context)
            try {
                gateway.gui(context)
                fail("Malformed synthetic response must fail")
            } catch (failure: RunFailure) {
                return failure
            }
            throw AssertionError("Unreachable")
        }
        val baselineTransport = Transport("{}")
        val expected = failure(baselineTransport)
        val ticks = AtomicLong()
        val recorder = MeasurementRecorder(clock = { ticks.incrementAndGet() }, trace = object : MeasureTrace {
            override fun begin(stage: MeasureStage, cookie: Int) { throw IllegalStateException("synthetic trace failure") }
            override fun end(stage: MeasureStage, cookie: Int) { throw IllegalStateException("synthetic trace failure") }
        })
        val measuredTransport = Transport("{}")
        assertTrue(PerformanceMarkers.install(recorder))
        try {
            val actual = failure(measuredTransport)
            assertEquals(expected.category, actual.category)
            assertEquals(expected.code, actual.code)
            assertEquals(expected.protocolReason, actual.protocolReason)
            assertEquals(expected.message, actual.message)
            assertNull(actual.cause)
        } finally {
            PerformanceMarkers.remove(recorder)
        }
        assertEquals(1, measuredTransport.calls)
        assertTrue(measuredTransport.retainedBody!!.all { it == 0.toByte() })
        assertTrue(measuredTransport.retainedResponse!!.all { it == 0.toByte() })
        val snapshot = recorder.snapshot()
        assertTrue(snapshot.errors > 0)
        assertEquals(0, snapshot.incomplete)
        assertEquals(MeasureStatus.FAILED, snapshot.records.single { it.stage == MeasureStage.RESPONSE_PARSE }.status)
        baselineTransport.body.fill(0)
        measuredTransport.body.fill(0)
    }
}
