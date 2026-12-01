package org.mobileharness.app.model

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import org.mobileharness.app.measurement.*
import java.io.File
import java.util.Base64

/** The real Gateway/assembler/protocol feeds the actual probe and bounded session. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DeploymentResponseCoverageTest {
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "prompts/v1.1.0/request-profiles.json").isFile }
    private val assets: (String) -> String = { name ->
        File(promptRoot, PromptBundles.assetPath("1.1.0", name)).readText(Charsets.UTF_8)
    }
    private val automaticAssets: (String) -> String = { name ->
        File(promptRoot, PromptBundles.assetPath("1.2.0", name)).readText(Charsets.UTF_8)
    }
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
    private val profile = ModelProfile("https://synthetic.example/v1", "synthetic-model", "synthetic-key", "synthetic-profile")
    private val guiResponse = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_synthetic","type":"function","function":{"name":"tap","arguments":"{\"x\":500,\"y\":500}"}}]}}]}"""
    private val plannerResponse = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\"completion_status\":\"COMPLETE\",\"decision\":\"FINISH\",\"objective\":\"\",\"completion_conditions\":[]}"}}]}"""

    private fun options(automatic: Boolean) = SessionOptions("Synthetic task", "org.example.home",
        setOf("org.example.synthetic"), true, 30, profile, profile,
        startMode = if (automatic) StartMode.HOME_AUTO else StartMode.SELECTED_APP,
        homePackage = if (automatic) "org.example.home" else "")

    @Test fun actualPipelinedGuiEmitsResponsePairAndBindsToNonzeroCoreIndexInBothBundles() = runTest {
        for (automatic in listOf(false, true)) {
            val context = GuiContext(options(automatic), Phase.RECOVERY, objective = "Synthetic remainder",
                frame = ScreenFrame("synthetic-current", png, 1, 1))
            val transport = Transport(guiResponse)
            val gateway = QwenGateway(assets, transport, automaticAssets,
                prepareDispatcher = StandardTestDispatcher(testScheduler), preparationMode = PreparationMode.PIPELINED)
            val sink = SessionSink()
            assertTrue(DeploymentProbe.install(sink))
            try {
                sink.start()
                DeploymentProbe.emit(DeploymentPoint.GUI_PRE_BEGIN, role = DeploymentRole.GUI, phase = Phase.RECOVERY, index = 7)
                gateway.prepareGui(context)
                DeploymentProbe.emit(DeploymentPoint.GUI_PRE_END, role = DeploymentRole.GUI, phase = Phase.RECOVERY, index = 7)
                DeploymentProbe.emit(DeploymentPoint.GUI_CALL_BEGIN, role = DeploymentRole.GUI, phase = Phase.RECOVERY, index = 7)
                assertEquals("tap", gateway.gui(context).action.name)
                DeploymentProbe.emit(DeploymentPoint.GUI_CALL_END, role = DeploymentRole.GUI, phase = Phase.RECOVERY, index = 7)
                DeploymentProbe.emit(DeploymentPoint.GUI_LOCAL_END, role = DeploymentRole.GUI, phase = Phase.RECOVERY, index = 7)
                sink.complete()
                val responsePoints = sink.signals.filter { it.point in RESPONSE_POINTS }
                assertEquals(listOf(DeploymentPoint.RESPONSE_BYTES_READY, DeploymentPoint.RESPONSE_LOCAL_END), responsePoints.map { it.point })
                assertTrue(responsePoints.all { it.role == DeploymentRole.GUI && it.phase == Phase.RECOVERY })
                assertEquals("COMPLETE", sink.session.snapshot()["status"])
                assertEquals(0, sink.session.snapshot()["errors"])
                val row = sink.steps().single()
                assertEquals(7, row["index"])
                assertEquals("RECOVERY", row["phase"])
                assertNotNull(row["response_ns"])
                assertTrue(row["response_ns"] as Long > 0)
                assertEquals(sink.started, sink.ended)
                assertTrue(transport.retainedBody!!.all { it == 0.toByte() })
                assertTrue(transport.retainedResponse!!.all { it == 0.toByte() })
            } finally { DeploymentProbe.remove(sink); transport.copiedBody.fill(0) }
        }
    }

    @Test fun actualPipelinedPlannerSecondCallBindsCoreRecoveryPhaseAndKeepsBytesEquivalent() = runTest {
        val context = PlannerContext(options(true), 2, emptyList(),
            listOf(ScreenFrame("synthetic-before", png, 1, 1), ScreenFrame("synthetic-current", png, 1, 1)),
            "synthetic-current", "synthetic-before", "Synthetic check", emptyList(), "Synthetic report")
        val expectedTransport = Transport(plannerResponse)
        val reference = QwenGateway(assets, expectedTransport, automaticAssets,
            prepareDispatcher = StandardTestDispatcher(testScheduler), preparationMode = PreparationMode.PIPELINED)
        reference.preparePlanner(context)
        val expected = reference.planner(context)
        val actualTransport = Transport(plannerResponse)
        val gateway = QwenGateway(assets, actualTransport, automaticAssets,
            prepareDispatcher = StandardTestDispatcher(testScheduler), preparationMode = PreparationMode.PIPELINED)
        val sink = SessionSink()
        assertTrue(DeploymentProbe.install(sink))
        try {
            sink.start()
            DeploymentProbe.emit(DeploymentPoint.PLANNER_PRE_BEGIN, role = DeploymentRole.PLANNER, phase = Phase.RECOVERY, index = 2)
            gateway.preparePlanner(context)
            DeploymentProbe.emit(DeploymentPoint.PLANNER_PRE_END, role = DeploymentRole.PLANNER, phase = Phase.RECOVERY, index = 2)
            DeploymentProbe.emit(DeploymentPoint.PLANNER_CALL_BEGIN, role = DeploymentRole.PLANNER, phase = Phase.RECOVERY, index = 2)
            assertEquals(expected, gateway.planner(context))
            DeploymentProbe.emit(DeploymentPoint.PLANNER_CALL_END, role = DeploymentRole.PLANNER, phase = Phase.RECOVERY, index = 2)
            DeploymentProbe.emit(DeploymentPoint.PLANNER_LOCAL_END, role = DeploymentRole.PLANNER, phase = Phase.RECOVERY, index = 2)
            sink.complete()
            assertEquals(listOf(DeploymentPoint.RESPONSE_BYTES_READY, DeploymentPoint.RESPONSE_LOCAL_END),
                sink.signals.filter { it.point in RESPONSE_POINTS }.map { it.point })
            val row = sink.steps().single()
            assertEquals(2, row["index"])
            assertEquals("RECOVERY", row["phase"])
            assertNotNull(row["response_ns"])
            assertArrayEquals(expectedTransport.copiedBody, actualTransport.copiedBody)
            assertEquals(sink.started, sink.ended)
            assertEquals("COMPLETE", sink.session.snapshot()["status"])
        } finally {
            DeploymentProbe.remove(sink)
            expectedTransport.copiedBody.fill(0); actualTransport.copiedBody.fill(0)
        }
    }

    @Test fun threeFailedExchangesAndTwoBackoffsReproduceThreeAttemptsFiveRuntimeOwnersWithoutAnyResponseBuffer() = runTest {
        val sink = SessionSink()
        var calls = 0
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                calls++
                throw RunFailure("MODEL", "API_ERROR", httpStatus = 503)
            }
            override fun cancelAll() = Unit
        }
        val gateway = QwenGateway(assets, transport, automaticAssets,
            prepareDispatcher = StandardTestDispatcher(testScheduler), preparationMode = PreparationMode.PIPELINED)
        val phone = Phone(png)
        val audit = Audit()
        val coordinator = Coordinator(this, gateway, phone, audit)
        assertTrue(DeploymentProbe.install(sink))
        try {
            coordinator.start(options(true))
            advanceUntilIdle()
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
            assertEquals(3, calls)
            assertEquals(0, phone.performed)
            assertEquals(3, coordinator.snapshot.value.guiUsed)
            assertEquals(5, sink.started.getValue(DeploymentWorkKind.RUNTIME))
            assertEquals(sink.started, sink.ended)
            assertEquals("runtime_failure", audit.events.single { it.first == "session_ended" }.second["reason"])
            assertEquals(2, audit.events.count { it.first == "recovery" && it.second["status"] == "scheduled" })
            assertTrue(sink.signals.none { it.point in RESPONSE_POINTS })
            assertEquals(3, sink.signals.count { it.point == DeploymentPoint.RESPONSE_UNAVAILABLE })
            sink.completeAfterTerminal()
            assertEquals("COMPLETE", sink.session.snapshot()["status"]) // Complete accounting is not a successful task.
            assertEquals("MEASURED_KNOWN_SEGMENTS", sink.session.snapshot()["local_availability"])
            assertEquals("RUNTIME_FAILURE", sink.session.snapshot()["runtime_end_reason"])
            assertTrue(sink.steps().all { it["response_ns"] == null && it["validation_ns"] != null })
            assertTrue(sink.steps().all { it["response_outcome"] == "NO_BUFFER_ERROR" && it["call_status"] == "API_ERROR" })
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun twoSuccessfulInputsThenFinishAlsoUseThreeAttemptsFiveOwnersButHaveThreeMeasuredResponses() = runTest {
        val sink = SessionSink()
        var calls = 0
        val finish = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_finish","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"completed\",\"message\":\"Synthetic done\"}"}}]}}]}"""
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray =
                (if (++calls == 3) finish else guiResponse).toByteArray()
            override fun cancelAll() = Unit
        }
        val gateway = QwenGateway(assets, transport, automaticAssets,
            prepareDispatcher = StandardTestDispatcher(testScheduler), preparationMode = PreparationMode.PIPELINED)
        val phone = Phone(png)
        val audit = Audit()
        val coordinator = Coordinator(this, gateway, phone, audit)
        assertTrue(DeploymentProbe.install(sink))
        try {
            coordinator.start(options(true))
            advanceUntilIdle()
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
            assertEquals(3, calls)
            assertEquals(2, phone.performed)
            assertEquals(5, sink.started.getValue(DeploymentWorkKind.RUNTIME))
            assertEquals(sink.started, sink.ended)
            assertEquals("model_declared_complete", audit.events.single { it.first == "session_ended" }.second["reason"])
            sink.completeAfterTerminal()
            assertEquals("COMPLETE", sink.session.snapshot()["status"])
            assertTrue(sink.steps().all { it["response_ns"] != null })
            assertTrue(sink.steps().all { it["response_outcome"] == "BUFFER_RECEIVED" && it["call_status"] == "SUCCEEDED" })
            assertEquals("MODEL_DECLARED_COMPLETE", sink.session.snapshot()["runtime_end_reason"])
            assertEquals(3, sink.signals.count { it.point == DeploymentPoint.RESPONSE_BYTES_READY })
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun failingDeploymentObserverCannotChangeActualReplyRequestBytesOrBufferCleanup() = runTest {
        val context = GuiContext(options(true), Phase.ORIGINAL, frame = ScreenFrame("synthetic-current", png, 1, 1))
        val referenceTransport = Transport(guiResponse)
        val reference = QwenGateway(assets, referenceTransport, automaticAssets,
            prepareDispatcher = StandardTestDispatcher(testScheduler), preparationMode = PreparationMode.PIPELINED)
        reference.prepareGui(context)
        val expected = reference.gui(context)
        val transport = Transport(guiResponse)
        val gateway = QwenGateway(assets, transport, automaticAssets,
            prepareDispatcher = StandardTestDispatcher(testScheduler), preparationMode = PreparationMode.PIPELINED)
        var faults = 0
        val sink = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) { throw IllegalStateException("SYNTHETIC_OBSERVER_FAILURE") }
            override fun onProbeFault() { faults++ }
        }
        assertTrue(DeploymentProbe.install(sink))
        try {
            gateway.prepareGui(context)
            assertEquals(expected, gateway.gui(context))
            assertEquals(2, faults)
            assertArrayEquals(referenceTransport.copiedBody, transport.copiedBody)
            assertTrue(transport.retainedBody!!.all { it == 0.toByte() })
            assertTrue(transport.retainedResponse!!.all { it == 0.toByte() })
        } finally {
            DeploymentProbe.remove(sink)
            referenceTransport.copiedBody.fill(0); transport.copiedBody.fill(0)
        }
    }

    @Test fun actualCoreHandoffPlannerStatusesFreezeExecutionPhaseWhileAuditRemainsPlanning() = runTest {
        var calls = 0
        val originalReply = CompletableDeferred<ByteArray>()
        val verify = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\"completion_status\":\"INCOMPLETE\",\"decision\":\"VERIFY\",\"objective\":\"Synthetic read-only verification\",\"completion_conditions\":[\"Synthetic visible evidence\"]}"}}]}"""
        val confirm = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_confirm","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"completed\",\"message\":\"Synthetic evidence observed\"}"}}]}}]}"""
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray = when (++calls) {
                1 -> originalReply.await()
                2 -> verify.toByteArray()
                3 -> confirm.toByteArray()
                4 -> plannerResponse.toByteArray()
                else -> error("UNEXPECTED_SYNTHETIC_EXCHANGE")
            }
            override fun cancelAll() = Unit
        }
        val gateway = QwenGateway(assets, transport, automaticAssets,
            prepareDispatcher = StandardTestDispatcher(testScheduler), preparationMode = PreparationMode.PIPELINED)
        val phone = Phone(png)
        val audit = Audit()
        val coordinator = Coordinator(this, gateway, phone, audit)
        val signals = mutableListOf<DeploymentSignal>()
        val collector = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) { signals.add(signal) }
        }
        assertTrue(DeploymentProbe.install(collector))
        try {
            coordinator.start(options(true)); runCurrent()
            assertEquals(1, calls)
            coordinator.takeover(); runCurrent()
            assertEquals(RunState.MANUAL, coordinator.snapshot.value.state)
            val manualFrames = phone.observations
            runCurrent()
            assertEquals(manualFrames, phone.observations)
            coordinator.giveBack(); advanceUntilIdle()
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
            assertEquals(2, coordinator.snapshot.value.plannerUsed)
            assertEquals(4, calls)
            val plannerTerminals = signals.filter { it.point == DeploymentPoint.CALL_STATUS && it.role == DeploymentRole.PLANNER }
            assertEquals(listOf(1, 2), plannerTerminals.map { it.index })
            assertEquals(listOf(Phase.ORIGINAL, Phase.VERIFY), plannerTerminals.map { it.phase })
            assertTrue(plannerTerminals.all { it.callStatus == DeploymentCallStatus.SUCCEEDED })
            assertTrue(audit.events.filter { it.first == "model_call" && it.second["role"] == "PLANNER" }
                .all { it.second["phase"] == "PLANNING" })

            // Metadata-only replay starts after control return. This is not a production
            // RESOURCE window across MANUAL and never samples Android resources or clocks.
            val replay = SessionSink()
            replay.onSignal(DeploymentSignal(DeploymentPoint.TASK_START, harness = true))
            val returned = signals.indexOfFirst { it.point == DeploymentPoint.RETURN_ACCEPTED }
            assertTrue(returned >= 0)
            signals.drop(returned + 1).forEach(replay::onSignal)
            replay.completeAfterTerminal()
            val value = replay.session.snapshot()
            assertEquals("COMPLETE", value["status"])
            assertEquals(0, value["errors"])
            assertEquals(0, value["incomplete_local_spans"])
            val rows = replay.steps()
            assertEquals(3, rows.size) // P1, the single verification GUI reply, P2.
            val planners = rows.filter { it["role"] == "PLANNER" }
            assertEquals(listOf("ORIGINAL", "VERIFY"), planners.map { it["phase"] })
            assertTrue(planners.all { it["call_status"] == "SUCCEEDED" && it["response_outcome"] == "BUFFER_RECEIVED" && it["response_ns"] != null })
        } finally { DeploymentProbe.remove(collector) }
    }

    private class Transport(private val text: String) : ModelTransport {
        var retainedBody: ByteArray? = null
        var retainedResponse: ByteArray? = null
        var copiedBody = byteArrayOf()
        override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
            retainedBody = body; copiedBody = body.copyOf()
            return text.toByteArray().also { retainedResponse = it }
        }
        override fun cancelAll() = Unit
    }

    private class SessionSink : DeploymentSink {
        val session = DeploymentSession("D1", "RESOURCE")
        val signals = mutableListOf<DeploymentSignal>()
        val started = DeploymentWorkKind.entries.associateWith { 0 }.toMutableMap()
        val ended = DeploymentWorkKind.entries.associateWith { 0 }.toMutableMap()
        private var ticks = 0L
        override fun onSignal(signal: DeploymentSignal) {
            signals.add(signal)
            ticks++
            session.accept(signal, ticks, ticks, ticks)
        }
        override fun beginWork(kind: DeploymentWorkKind): DeploymentWork {
            started[kind] = started.getValue(kind) + 1
            return DeploymentWork { ended[kind] = ended.getValue(kind) + 1 }
        }
        fun start() {
            DeploymentProbe.emit(DeploymentPoint.SUBMIT, harness = true)
            DeploymentProbe.emit(DeploymentPoint.TASK_START, harness = true)
        }
        fun complete() {
            DeploymentProbe.emit(DeploymentPoint.TASK_TERMINAL)
            completeAfterTerminal()
        }
        fun completeAfterTerminal() {
            ticks++
            session.finish(ticks, ticks, started == ended, DeploymentEndReason.COMPLETED)
        }
        @Suppress("UNCHECKED_CAST") fun steps() = session.snapshot()["steps"] as List<Map<String, Any?>>
    }

    private class Phone(private val png: ByteArray) : PhonePort {
        override val connected = true
        override val inputInFlight = false
        var performed = 0
        private var frames = 0
        val observations: Int get() = frames
        override suspend fun observe(): ScreenFrame {
            val owner = DeploymentProbe.beginOwned(DeploymentWorkKind.CAPTURE)
            return try { ScreenFrame("synthetic-${++frames}", png, 1, 1) }
                finally { DeploymentProbe.endOwned(owner) }
        }
        override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
            check(canDispatch()); performed++
            return ActionResult("completed")
        }
        override fun setCaptureEnabled(enabled: Boolean) = Unit
        override fun showState(snapshot: RunSnapshot) = Unit
    }

    private class Audit : AuditSink {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        override fun begin(sessionId: String, options: SessionOptions) = Unit
        override fun event(event: String, data: Map<String, Any?>) { events.add(event to data.toMap()) }
    }

    companion object {
        private val RESPONSE_POINTS = setOf(DeploymentPoint.RESPONSE_BYTES_READY, DeploymentPoint.RESPONSE_LOCAL_END)
    }
}
