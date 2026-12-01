package org.mobileharness.app.model

import org.mobileharness.app.diagnostic.preflightGui


import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import java.io.File
import java.util.Base64

/** Synthetic data only: coarse instrumentation must preserve bytes, exceptions and ownership. */
class PreparationCostTransparencyTest {
    @Test fun disabledCostMarkersNeitherCheckCancellationNorReadAnObserver() {
        var checks = 0
        val control = PreparationControl(PreparationMode.CANCELLABLE, checkOwner = { checks++ })
        control.invalidate()
        assertEquals(42, control.cost(PreparationCostStage.BODY_COPY) { 42 })
        assertEquals(0, checks)
        try { control.boundary(); fail("Expected the original boundary to cancel") }
        catch (_: CancellationException) { assertEquals(1, checks) }
    }

    @Test fun lifecycleOnlyObservationHasNoPerBlockCallbacksAndRetainsSingleCleanupEvents() {
        val events = mutableListOf<String>()
        val lifecycle = object : PreparationLifecycleObserver {
            override fun started(control: PreparationControl, role: PreparationRole) { events.add(role.name) }
            override fun workExited(control: PreparationControl) { events.add("exit") }
            override fun workerCleaned(control: PreparationControl) { events.add("clean") }
            override fun bodyCreated(control: PreparationControl) { events.add("created") }
            override fun bodyCleared(control: PreparationControl) { events.add("cleared") }
        }
        val control = PreparationControl(PreparationMode.CANCELLABLE, lifecycleObserver = lifecycle)
        control.started(PreparationRole.GUI)
        repeat(500) { control.checkpoint(PreparationStage.BASE64) }
        assertEquals(listOf("GUI"), events)
        control.bodyCreated(); control.workExited(); control.workerCleaned(); control.bodyCleared()
        control.workExited(); control.workerCleaned(); control.bodyCleared()
        assertEquals(listOf("GUI", "created", "exit", "clean", "cleared"), events)
    }

    @Test fun costObserverFailurePreservesProductValuesAndFailureIdentity() {
        for (failBegin in listOf(false, true)) for (diagnostic in listOf(
            IllegalStateException("SYNTHETIC_DIAGNOSTIC"), AssertionError("SYNTHETIC_DIAGNOSTIC_ERROR"))) {
            val observer = object : PreparationCostObserver {
                override fun begin(control: PreparationControl, stage: PreparationCostStage, imageOrdinal: Int): Any {
                    if (failBegin) throw diagnostic
                    return Any()
                }
                override fun end(control: PreparationControl, token: Any, status: PreparationCostStatus,
                    capacityBytes: Long, writtenBytes: Long, clearedBytes: Long) { throw diagnostic }
            }
            val control = PreparationControl(costObserver = observer)
            assertEquals("synthetic", control.cost(PreparationCostStage.JSON_SERIALIZE) { "synthetic" })
            for (failure in listOf(CancellationException("SYNTHETIC_CANCEL"), IllegalArgumentException("SYNTHETIC_FAILURE"), AssertionError("SYNTHETIC_PRODUCT_ERROR"))) {
                try { control.cost(PreparationCostStage.JSON_SERIALIZE) { throw failure }; fail() }
                catch (seen: Throwable) { assertSame(failure, seen) }
            }
        }
    }

    @Test fun lifecycleDiagnosticErrorsCannotRetireOrBreakPreparation() {
        val diagnostic = AssertionError("SYNTHETIC_DIAGNOSTIC_ERROR")
        val lifecycle = object : PreparationLifecycleObserver {
            override fun started(control: PreparationControl, role: PreparationRole) { throw diagnostic }
            override fun workExited(control: PreparationControl) { throw diagnostic }
            override fun workerCleaned(control: PreparationControl) { throw diagnostic }
            override fun bodyCreated(control: PreparationControl) { throw diagnostic }
            override fun bodyCleared(control: PreparationControl) { throw diagnostic }
        }
        val control = PreparationControl(PreparationMode.CANCELLABLE, lifecycleObserver = lifecycle)
        control.started(PreparationRole.GUI); control.bodyCreated(); control.workExited()
        control.workerCleaned(); control.bodyCleared()
        control.boundary()
    }

    @Test fun activeCostMarkersDoNotCheckOwnerAndReportCancellationWithoutReplacingIt() {
        var checks = 0
        val observer = RecordingCost()
        val control = PreparationControl(PreparationMode.CANCELLABLE, { checks++ }, costObserver = observer)
        val cancelled = CancellationException("SYNTHETIC_CANCEL")
        control.invalidate()
        try { control.cost(PreparationCostStage.JSON_FLUSH) { throw cancelled }; fail() }
        catch (seen: CancellationException) { assertSame(cancelled, seen) }
        assertEquals(0, checks)
        assertEquals(listOf(PreparationCostStatus.CANCELLED), observer.ends.map { it.second })
    }

    @Test fun allPhasesAndBundlesKeepExactRequestBytesWithCoarseMarkers() {
        for (version in listOf("1.1.0", "1.2.0")) {
            val codec = ModelRequestAssembler(assets(version))
            for (mode in PreparationMode.entries) {
                for (phase in Phase.entries) {
                    val context = GuiContext(options(version), phase, "Synthetic remaining", listOf("visible"), frame = frame("current"))
                    val expected = codec.gui(context)
                    val observer = RecordingCost()
                    val actual = codec.gui(context, PreparationControl(mode, costObserver = observer))
                    try {
                        assertArrayEquals(expected, actual)
                        assertArrayEquals(image, context.frame.png)
                        assertTrue(observer.ends.all { it.second == PreparationCostStatus.COMPLETE })
                        assertEquals(1, observer.ends.count { it.first == PreparationCostStage.BODY_COPY })
                    } finally { expected.fill(0); actual.fill(0); context.frame.png.fill(0) }
                }
                for (call in 1..2) {
                    val before = if (call == 1) frame("before") else null
                    val current = frame("returned")
                    val frames = listOfNotNull(before, current)
                    val context = PlannerContext(options(version), call, emptyList(), frames, current.id, before?.id)
                    val expected = codec.planner(context)
                    val observer = RecordingCost()
                    val actual = codec.planner(context, PreparationControl(mode, costObserver = observer))
                    try {
                        assertArrayEquals(expected, actual)
                        assertEquals(frames.size, observer.ends.count { it.first == PreparationCostStage.BASE64_TOTAL })
                        frames.forEach { assertArrayEquals(image, it.png) }
                    } finally { expected.fill(0); actual.fill(0); frames.forEach { it.png.fill(0) } }
                }
            }
        }
    }

    @Test fun gatewayBodyCleanupStaysOwnedAndMeasuredAfterTheOriginalWipe() = runBlocking {
        for (mode in PreparationMode.entries) {
            val observer = RecordingCost()
            val transport = RecordingTransport()
            var bodyCleared = false
            val lifecycle = object : PreparationLifecycleObserver {
                override fun bodyCleared(control: PreparationControl) {
                    assertTrue(checkNotNull(transport.borrowed).all { it == 0.toByte() })
                    bodyCleared = true
                }
            }
            val gateway = QwenGateway(assets("1.1.0"), transport, assets("1.2.0"), preparationMode = mode,
                preparationLifecycleObserver = lifecycle, preparationCostObserver = observer)
            val context = GuiContext(options("1.2.0"), Phase.ORIGINAL, frame = frame("current"))
            try {
                gateway.preflightGui(context)
                assertEquals("tap", gateway.gui(context).action.name)
                assertTrue(bodyCleared)
                assertEquals(1, observer.ends.count { it.first == PreparationCostStage.BODY_CLEANUP })
                val cleanup = observer.bytes.last()
                assertEquals(transport.saved!!.size.toLong(), cleanup.first)
                assertEquals(cleanup.first, cleanup.third)
                assertArrayEquals(image, context.frame.png)
            } finally { gateway.cancelAll(); transport.saved?.fill(0); context.frame.png.fill(0) }
        }
    }

    private class RecordingCost : PreparationCostObserver {
        val ends = mutableListOf<Pair<PreparationCostStage, PreparationCostStatus>>()
        val bytes = mutableListOf<Triple<Long, Long, Long>>()
        override fun begin(control: PreparationControl, stage: PreparationCostStage, imageOrdinal: Int): Any = stage
        override fun end(control: PreparationControl, token: Any, status: PreparationCostStatus,
            capacityBytes: Long, writtenBytes: Long, clearedBytes: Long) {
            ends.add((token as PreparationCostStage) to status)
            bytes.add(Triple(capacityBytes, writtenBytes, clearedBytes))
        }
    }
    private class RecordingTransport : ModelTransport {
        var borrowed: ByteArray? = null
        var saved: ByteArray? = null
        override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
            borrowed = body; saved = body.copyOf()
            return """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"synthetic","type":"function","function":{"name":"tap","arguments":"{\"x\":500,\"y\":500}"}}]}}]}""".toByteArray()
        }
        override fun cancelAll() = Unit
    }
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "prompts") }.first { File(it, "v1.1.0/request-profiles.json").isFile }
    private fun assets(version: String): (String) -> String = {
        File(promptRoot, PromptBundles.assetPath(version, it).removePrefix("prompts/")).readText(Charsets.UTF_8)
    }
    private val image = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
    private fun frame(id: String) = ScreenFrame(id, image.copyOf(), 1, 1)
    private fun options(version: String) = SessionOptions("Synthetic task 中文<&>\n\uD83D\uDE80", "synthetic.home",
        setOf("synthetic.fixture"), true, 30,
        ModelProfile("https://example.invalid/v1", "synthetic-gui", "test"), ModelProfile("https://example.invalid/v1", "synthetic-planner", "test"),
        startMode = if (version == "1.2.0") StartMode.HOME_AUTO else StartMode.SELECTED_APP,
        homePackage = if (version == "1.2.0") "synthetic.home" else "",
        authorizedAppLabels = mapOf("synthetic.fixture" to "Synthetic fixture"))
}
