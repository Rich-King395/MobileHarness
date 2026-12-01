package org.mobileharness.app.model

import org.mobileharness.app.diagnostic.preflightGui
import org.mobileharness.app.diagnostic.preflightPlanner


import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.mobileharness.app.core.*
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32

/** Real Gateway/assembler cancellation on synthetic inputs; no device, network or timing assertions. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
internal class QwenGatewayInternalCancellationTest(private val mode: PreparationMode) {
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "prompts/v1.1.0").isDirectory }
    private val assets: (String) -> String = { File(promptRoot, PromptBundles.assetPath("1.1.0", it)).readText(Charsets.UTF_8) }

    @Test fun syncPreflightCancellationInsideBase64JsonAndCopyPublishesNothing() {
        for (stage in listOf(PreparationStage.BASE64, PreparationStage.JSON, PreparationStage.COPY)) {
            val gate = Gate(stage)
            val transport = RecordingTransport()
            val gateway = gateway(transport, gate)
            val context = gui()
            val before = context.frame.png.copyOf()
            val worker = Executors.newSingleThreadExecutor()
            try {
                val result = worker.submit<Throwable?> {
                    try { gateway.preflightGui(context); null } catch (failure: Throwable) { failure }
                }
                gate.awaitEntered()
                gateway.cancelAll()
                assertEquals("Cancellation must not wait for the preparation worker", 1L, gate.release.count)
                gate.release.countDown()
                assertTrue("$stage must preserve CancellationException", result.get(5, TimeUnit.SECONDS) is CancellationException)
                assertNull(preparedBody(gateway))
                assertTrue(transport.models.isEmpty())
                assertArrayEquals(before, context.frame.png)
                assertFalse(gate.timedOut.get())
            } finally {
                gate.release.countDown(); gateway.cancelAll(); worker.shutdownNow()
                worker.awaitTermination(5, TimeUnit.SECONDS); before.fill(0); context.frame.png.fill(0)
            }
        }
    }

    @Test fun cancellationDuringAssetReadStopsBeforeTheNextTaskAsset() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val timedOut = AtomicBoolean()
        val reads = CopyOnWriteArrayList<String>()
        val reader: (String) -> String = { name ->
            reads.add(name)
            if (name == "gui/system.txt") {
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) timedOut.set(true)
            }
            assets(name)
        }
        val transport = RecordingTransport()
        val gateway = QwenGateway(reader, transport, preparationMode = mode)
        val context = gui()
        val before = context.frame.png.copyOf()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Throwable?> {
                try { gateway.preflightGui(context); null } catch (failure: Throwable) { failure }
            }
            assertTrue("System asset read did not start", entered.await(5, TimeUnit.SECONDS))
            gateway.cancelAll()
            assertEquals("Cancellation must not wait for asset I/O", 1L, release.count)
            release.countDown()
            val failure = result.get(5, TimeUnit.SECONDS)
            assertTrue("Asset-boundary cancellation must escape unchanged", failure is CancellationException)
            assertEquals("PREPARATION_RETIRED", failure!!.message)
            assertFalse("Retired preparation must not read the subsequent task asset", reads.contains("gui/original.task.txt"))
            assertNull(preparedBody(gateway))
            assertTrue(transport.models.isEmpty())
            assertArrayEquals(before, context.frame.png)
            assertFalse(timedOut.get())
        } finally {
            release.countDown(); gateway.cancelAll(); executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS); before.fill(0); context.frame.png.fill(0)
        }
    }

    @Test fun candidateCancellationDuringCachedResultHandoffClearsPublishedBody() = runTest {
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { worker ->
            val transport = RecordingTransport()
            val gateway = QwenGateway(assets, transport, prepareDispatcher = worker,
                preparationMode = mode)
            val context = gui()
            val before = context.frame.png.copyOf()
            val preparation = launch { gateway.prepareGui(context) }
            try {
                runCurrent()
                // The worker returned; its result is still queued on this test dispatcher.
                executor.submit {}.get(5, TimeUnit.SECONDS)
                val body = checkNotNull(preparedBody(gateway))
                assertTrue(body.any { it != 0.toByte() })
                preparation.cancel()
                runCurrent()
                assertTrue(preparation.isCancelled)
                assertTrue(body.all { it == 0.toByte() })
                assertNull(preparedBody(gateway))
                assertTrue(transport.models.isEmpty())
                assertArrayEquals(before, context.frame.png)
            } finally {
                preparation.cancel(); gateway.cancelAll(); before.fill(0); context.frame.png.fill(0)
            }
        }
    }

    @Test fun cancelledOldResultHandoffCannotClearNewlyPublishedPlannerBody() = runTest {
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { worker ->
            val transport = RecordingTransport(reply = PLANNER_REPLY)
            val gateway = QwenGateway(assets, transport, prepareDispatcher = worker,
                preparationMode = mode)
            val old = gui()
            val next = planner()
            val original = old.frame.png.copyOf()
            val preparation = launch { gateway.prepareGui(old) }
            try {
                runCurrent()
                executor.submit {}.get(5, TimeUnit.SECONDS)
                val oldBody = checkNotNull(preparedBody(gateway))
                gateway.preflightPlanner(next)
                val nextBody = checkNotNull(preparedBody(gateway))
                assertNotSame(oldBody, nextBody)
                assertTrue(oldBody.all { it == 0.toByte() })
                preparation.cancel()
                runCurrent()
                assertTrue(preparation.isCancelled)
                assertSame(nextBody, preparedBody(gateway))
                assertTrue(nextBody.any { it != 0.toByte() })
                assertEquals("FALLBACK", gateway.planner(next).decision)
                assertEquals(listOf("planner_model"), transport.models)
                assertTrue(nextBody.all { it == 0.toByte() })
                assertArrayEquals(original, old.frame.png)
            } finally {
                preparation.cancel(); gateway.cancelAll(); original.fill(0); old.frame.png.fill(0)
                next.frames.forEach { it.png.fill(0) }
            }
        }
    }

    @Test fun candidateDirectFallbackResultHandoffClearsItsUncachedBody() = runTest {
        val created = AtomicInteger()
        val cleared = AtomicInteger()
        val observer = object : PreparationObserver {
            override fun bodyCreated(control: PreparationControl) { created.incrementAndGet() }
            override fun bodyCleared(control: PreparationControl) { cleared.incrementAndGet() }
        }
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { worker ->
            val transport = RecordingTransport()
            val gateway = QwenGateway(assets, transport, prepareDispatcher = worker,
                preparationMode = mode, preparationObserver = observer)
            val context = gui()
            val before = context.frame.png.copyOf()
            val call = launch { gateway.gui(context) }
            try {
                runCurrent()
                executor.submit {}.get(5, TimeUnit.SECONDS)
                assertEquals(1, created.get())
                assertEquals(0, cleared.get())
                assertNull(preparedBody(gateway))
                call.cancel()
                runCurrent()
                assertTrue(call.isCancelled)
                assertEquals("Uncached handoff body must be wiped by its caller owner", 1, cleared.get())
                assertTrue(transport.models.isEmpty())
                assertArrayEquals(before, context.frame.png)
            } finally {
                call.cancel(); gateway.cancelAll(); before.fill(0); context.frame.png.fill(0)
            }
        }
    }

    @Test fun newerSameGenerationPreparationWinsAndOldFinallyCannotClearItsCache() = runBlocking {
        replacement(cancelFirst = false)
    }

    @Test fun cancelledOldGenerationCannotReplaceANewPlannerPreparation() = runBlocking {
        replacement(cancelFirst = true)
    }

    private suspend fun replacement(cancelFirst: Boolean) {
        val gate = Gate(PreparationStage.BASE64)
        val transport = RecordingTransport(reply = PLANNER_REPLY)
        val gateway = gateway(transport, gate)
        val old = gui()
        val original = old.frame.png.copyOf()
        val next = planner()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<Throwable?> {
                try { gateway.preflightGui(old); null } catch (failure: Throwable) { failure }
            }
            gate.awaitEntered()
            if (cancelFirst) gateway.cancelAll()
            gateway.preflightPlanner(next)
            val nextBody = checkNotNull(preparedBody(gateway))
            assertTrue(nextBody.any { it != 0.toByte() })
            gate.release.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS) is CancellationException)
            assertSame(nextBody, preparedBody(gateway))
            assertTrue(nextBody.any { it != 0.toByte() })
            assertEquals("FALLBACK", gateway.planner(next).decision)
            assertEquals(listOf("planner_model"), transport.models)
            assertTrue(nextBody.all { it == 0.toByte() })
            assertArrayEquals(original, old.frame.png)
            assertFalse(gate.timedOut.get())
        } finally {
            gate.release.countDown(); gateway.cancelAll(); worker.shutdownNow()
            worker.awaitTermination(5, TimeUnit.SECONDS)
            old.frame.png.fill(0); original.fill(0); next.frames.forEach { it.png.fill(0) }
        }
    }

    @Test fun coroutineCancellationDuringAnInternalChunkPreservesBorrowedInput() = runTest {
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { worker ->
            val gate = Gate(PreparationStage.BASE64)
            val transport = RecordingTransport()
            val gateway = QwenGateway(assets, transport, prepareDispatcher = worker,
                preparationMode = mode, preparationObserver = gate)
            val context = gui()
            val before = context.frame.png.copyOf()
            val preparation = launch { gateway.prepareGui(context) }
            try {
                runCurrent(); gate.awaitEntered()
                preparation.cancel()
                gate.release.countDown()
                executor.submit {}.get(5, TimeUnit.SECONDS)
                runCurrent()
                assertTrue(preparation.isCancelled)
                assertTrue(gate.internalObserved.get())
                assertTrue(transport.models.isEmpty())
                assertNull(preparedBody(gateway))
                assertArrayEquals(before, context.frame.png)
                assertFalse(gate.timedOut.get())
            } finally {
                gate.release.countDown(); preparation.cancel(); gateway.cancelAll()
                before.fill(0); context.frame.png.fill(0)
            }
        }
    }

    @Test fun directGuiFallbackAlsoCancelsInsidePreparationAndNextCallSucceeds() = runBlocking {
        val gate = Gate(PreparationStage.COPY)
        val transport = RecordingTransport(reply = GUI_REPLY)
        val gateway = gateway(transport, gate)
        val old = gui()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Throwable?> {
                try { runBlocking { gateway.gui(old) }; null } catch (failure: Throwable) { failure }
            }
            gate.awaitEntered(); gateway.cancelAll(); gate.release.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS) is CancellationException)
            assertTrue(transport.models.isEmpty())
            val fresh = gui("fresh")
            try { assertEquals("finish", gateway.gui(fresh).action.name) }
            finally { fresh.frame.png.fill(0) }
            assertEquals(listOf("gui_model"), transport.models)
            assertNull(preparedBody(gateway))
            assertFalse(gate.timedOut.get())
        } finally {
            gate.release.countDown(); gateway.cancelAll(); executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS); old.frame.png.fill(0)
        }
    }

    @Test fun candidateKeepsOrdinaryKeyAndImageFailuresInTheirOriginalCategories() {
        val context = gui()
        try {
            val keyFailure = QwenGateway(assets, RecordingTransport(), preparationMode = mode) {
                throw IllegalArgumentException("SYNTHETIC_KEY_FAILURE")
            }
            try { keyFailure.preflightGui(context); fail("Expected key error") }
            catch (failure: RunFailure) {
                assertEquals("COORDINATOR", failure.category); assertEquals("INVALID_STATE", failure.code)
            }
            val gateway = gateway(RecordingTransport(), null)
            try { gateway.preflightGui(context.copy(frame = context.frame.copy(width = 2))); fail("Expected image error") }
            catch (failure: RunFailure) {
                assertEquals("COORDINATOR", failure.category); assertEquals("OBSERVATION_UNAVAILABLE", failure.code)
            }
        } finally { context.frame.png.fill(0) }
    }

    @Test fun realGatewayGuiCancellationDoesNotChargeAndReturnUsesFreshObservationOnOrOff() = runTest {
        for (harness in listOf(false, true)) {
            val gate = Gate(PreparationStage.BASE64)
            val transport = RecordingTransport()
            val executor = Executors.newSingleThreadExecutor()
            executor.asCoroutineDispatcher().use { worker ->
                val gateway = QwenGateway(assets, transport, prepareDispatcher = worker,
                    preparationMode = mode, preparationObserver = gate)
                val phone = Phone()
                val audit = Audit()
                val coordinator = Coordinator(backgroundScope, gateway, phone, audit)
                try {
                    coordinator.start(options(harness)); runCurrent(); gate.awaitEntered()
                    assertEquals(0, coordinator.snapshot.value.guiUsed)
                    coordinator.takeover(); runCurrent()
                    assertEquals(RunState.MANUAL, coordinator.snapshot.value.state)
                    assertFalse(phone.captureAllowed)
                    val observations = phone.frames.size
                    runCurrent()
                    assertEquals(observations, phone.frames.size)
                    assertTrue(transport.models.isEmpty())
                    gate.release.countDown()
                    settle(executor)
                    assertTrue(gate.internalObserved.get())
                    assertEquals(0, coordinator.snapshot.value.guiUsed)
                    coordinator.giveBack(); settle(executor)
                    assertEquals(2, phone.frames.size)
                    assertNotEquals(phone.frames[0].id, phone.frames[1].id)
                    assertTrue(phone.frames.all { it.png.contentEquals(png()) })
                    assertEquals(if (harness) 0 else 1, coordinator.snapshot.value.guiUsed)
                    assertEquals(if (harness) 1 else 0, coordinator.snapshot.value.plannerUsed)
                    assertEquals(listOf(if (harness) "planner_model" else "gui_model"), transport.models)
                    assertEquals(0, phone.nativeInputs)
                    assertTrue(audit.events.none { it.first == "error" })
                    assertFalse(gate.timedOut.get())
                } finally {
                    gate.release.countDown(); coordinator.stop(); runCurrent(); gateway.cancelAll()
                    settle(executor); phone.frames.forEach { it.png.fill(0) }
                }
            }
        }
    }

    @Test fun realGatewayPlannerPreparationStopDoesNotSpendItsOrdinal() = runTest {
        val gate = Gate(PreparationStage.JSON, PreparationRole.PLANNER)
        val transport = RecordingTransport()
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { worker ->
            val gateway = QwenGateway(assets, transport, prepareDispatcher = worker,
                preparationMode = mode, preparationObserver = gate)
            val phone = Phone()
            val audit = Audit()
            val coordinator = Coordinator(backgroundScope, gateway, phone, audit)
            try {
                coordinator.start(options()); settle(executor)
                assertEquals(listOf("gui_model"), transport.models)
                assertEquals(1, coordinator.snapshot.value.guiUsed)
                coordinator.takeover(); runCurrent()
                assertEquals(RunState.MANUAL, coordinator.snapshot.value.state)
                assertFalse(phone.captureAllowed)
                coordinator.giveBack(); runCurrent(); gate.awaitEntered()
                assertEquals(0, coordinator.snapshot.value.plannerUsed)
                coordinator.stop(); runCurrent()
                assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
                gate.release.countDown(); settle(executor)
                assertEquals(1, coordinator.snapshot.value.guiUsed)
                assertEquals(0, coordinator.snapshot.value.plannerUsed)
                assertEquals(listOf("gui_model"), transport.models)
                assertTrue(audit.events.none { it.first == "error" })
                assertTrue(gate.internalObserved.get())
                assertFalse(gate.timedOut.get())
                assertEquals(0, phone.nativeInputs)
            } finally {
                gate.release.countDown(); coordinator.stop(); runCurrent(); gateway.cancelAll()
                settle(executor); phone.frames.forEach { it.png.fill(0) }
            }
        }
    }

    /** Synchronize actual work with the test actor; durations are deadlock watchdogs only. */
    private fun TestScope.settle(executor: java.util.concurrent.ExecutorService) {
        repeat(4) {
            runCurrent()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            runCurrent()
        }
    }

    private fun gateway(transport: ModelTransport, observer: PreparationObserver?) =
        QwenGateway(assets, transport, preparationMode = mode, preparationObserver = observer)

    private class Gate(private val target: PreparationStage, private val role: PreparationRole = PreparationRole.GUI) : PreparationObserver {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val timedOut = AtomicBoolean()
        val internalObserved = AtomicBoolean()
        private val claimed = AtomicBoolean()
        private val selected = AtomicReference<PreparationControl?>()
        private val roles = ConcurrentHashMap<PreparationControl, PreparationRole>()
        private val counts = ConcurrentHashMap<PreparationControl, AtomicInteger>()
        override fun started(control: PreparationControl, role: PreparationRole) { roles[control] = role }
        override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
            if (stage != target || roles[control] != role) return
            val count = counts.computeIfAbsent(control) { AtomicInteger() }.incrementAndGet()
            val point = when (target) {
                PreparationStage.BASE64 -> completed >= ChunkedBase64Encoder.INPUT_CHUNK_BYTES && total > 0
                PreparationStage.COPY -> count == 4
                PreparationStage.JSON -> completed > 0 && total > 8_192
                else -> count == 25
            }
            if (!point || !claimed.compareAndSet(false, true)) return
            selected.set(control); entered.countDown()
            if (!release.await(5, TimeUnit.SECONDS)) timedOut.set(true)
        }
        override fun cancellationObserved(control: PreparationControl, stage: PreparationStage, internalCheck: Boolean) {
            if (selected.get() === control && internalCheck) internalObserved.set(true)
        }
        fun awaitEntered() { assertTrue("Internal checkpoint was not reached", entered.await(5, TimeUnit.SECONDS)) }
    }

    private class RecordingTransport(private val reply: String? = null) : ModelTransport {
        val models = CopyOnWriteArrayList<String>()
        override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
            models.add(StrictJson.parse(body.toString(Charsets.UTF_8)).asJsonObject["model"].asString)
            return reply?.toByteArray(Charsets.UTF_8) ?: CompletableDeferred<ByteArray>().await()
        }
        override fun cancelAll() = Unit
    }

    private class Phone : PhonePort {
        override val connected = true
        override val inputInFlight = false
        var captureAllowed = false
        var nativeInputs = 0
        val frames = mutableListOf<ScreenFrame>()
        override suspend fun observe(): ScreenFrame {
            check(captureAllowed)
            return ScreenFrame("synthetic-${frames.size + 1}", png(), 1, 1).also { frames.add(it) }
        }
        override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
            nativeInputs++; error("No action is returned by these tests")
        }
        override fun setCaptureEnabled(enabled: Boolean) { captureAllowed = enabled }
        override fun showState(snapshot: RunSnapshot) = Unit
    }

    private class Audit : AuditSink {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        override fun begin(sessionId: String, options: SessionOptions) = Unit
        override fun event(event: String, data: Map<String, Any?>) { events.add(event to data) }
    }

    private fun preparedBody(gateway: QwenGateway): ByteArray? {
        val value = QwenGateway::class.java.getDeclaredField("prepared").apply { isAccessible = true }.get(gateway) ?: return null
        return value.javaClass.getDeclaredField("body").apply { isAccessible = true }.get(value) as ByteArray
    }
    private fun gui(id: String = "current") = GuiContext(options(), Phase.ORIGINAL, frame = ScreenFrame(id, png(), 1, 1))
    private fun planner() = PlannerContext(options(), 1, emptyList(), listOf(ScreenFrame("returned", png(), 1, 1)), "returned", null)
    private fun options(harness: Boolean = true) = SessionOptions("Synthetic task", "org.synthetic.app", setOf("org.synthetic.app"), harness, 30,
        ModelProfile("https://gui.example/v1", "gui_model", "test"), ModelProfile("https://planner.example/v1", "planner_model", "test"),
        automaticRecovery = false)

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): Collection<Array<Any>> = listOf(
            arrayOf(PreparationMode.CANCELLABLE), arrayOf(PreparationMode.PIPELINED),
        )

        // A valid 1x1 PNG with a private ancillary chunk; enough bytes to cross actual encoding blocks.
        private fun png(): ByteArray {
            val original = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
            val data = ByteArray(200_001) { (it * 29).toByte() }
            val type = "raNd".toByteArray(Charsets.US_ASCII)
            val crc = CRC32().apply { update(type); update(data) }.value.toInt()
            return ByteBuffer.allocate(original.size + data.size + 12).apply {
                put(original, 0, original.size - 12)
                putInt(data.size); put(type); put(data); putInt(crc)
                put(original, original.size - 12, 12)
            }.array().also { original.fill(0); data.fill(0) }
        }
        private const val GUI_REPLY = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"synthetic","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"completed\",\"message\":\"Synthetic\"}"}}]}}]}"""
        private const val PLANNER_REPLY = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\"completion_status\":\"INCOMPLETE\",\"decision\":\"FALLBACK\",\"objective\":\"Synthetic original task\",\"completion_conditions\":[]}"}}]}"""
    }
}
