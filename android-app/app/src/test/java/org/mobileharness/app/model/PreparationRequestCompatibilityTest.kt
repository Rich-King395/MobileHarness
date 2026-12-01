package org.mobileharness.app.model

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import java.io.File
import java.util.Base64

/** Fixed in-memory contexts only. Never serializes source data or requests to a diagnostic. */
class PreparationRequestCompatibilityTest {
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "prompts") }.first { File(it, "v1.1.0/request-profiles.json").isFile }
    private val image = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
    private fun assembler(version: String) = ModelRequestAssembler {
        File(promptRoot, PromptBundles.assetPath(version, it).removePrefix("prompts/")).readText(Charsets.UTF_8)
    }
    private fun options(version: String) = SessionOptions(
        "Synthetic task 中文<&>\n" + "x".repeat(8_189) + "\uD83D\uDE80\uD800",
        if (version == "1.2.0") "org.synthetic.home" else "org.synthetic.app",
        setOf("org.synthetic.app"), true, 30, ModelProfile(model = "synthetic"), ModelProfile(model = "synthetic"),
        startMode = if (version == "1.2.0") StartMode.HOME_AUTO else StartMode.SELECTED_APP,
        homePackage = if (version == "1.2.0") "org.synthetic.home" else "",
        authorizedAppLabels = mapOf("org.synthetic.app" to "合成 App"),
    )
    private fun frame(id: String) = ScreenFrame(id, image.copyOf(), 1, 1)
    private fun history() = List(3) { index -> Turn(
        GuiReply("own-$index", PhoneAction("wait", mapOf("duration_ms" to 100)), "{\"duration_ms\":100}"),
        ActionResult("completed"),
    ) }

    @Test fun allGuiPhasesAndBothBundlesPreserveExactReferenceBytesAndBorrowedPng() {
        for (version in listOf("1.1.0", "1.2.0")) for (phase in Phase.entries) {
            val source = frame("current")
            val context = GuiContext(options(version), phase, "Synthetic remaining objective", listOf("Visible fixture"),
                history(), source, if (phase == Phase.ORIGINAL) 1 else 0)
            val codec = assembler(version)
            val expected = codec.gui(context)
            try {
                for (mode in PreparationMode.entries) {
                    val actual = codec.gui(context, PreparationControl(mode))
                    try { assertArrayEquals("$version/$phase/$mode", expected, actual) }
                    finally { actual.fill(0) }
                    assertArrayEquals(image, source.png)
                }
            } finally { expected.fill(0); source.png.fill(0) }
        }
    }

    @Test fun bothPlannerCallsAndBundlesPreserveExactReferenceBytesAndImages() {
        for (version in listOf("1.1.0", "1.2.0")) for (call in 1..2) {
            val current = frame("returned")
            val previous = if (call == 1) frame("before") else null
            val frames = listOfNotNull(previous, current)
            val context = PlannerContext(options(version), call, history(), frames, current.id, previous?.id,
                "Synthetic check", listOf("Visible fixture"), "Synthetic report", call == 2)
            val codec = assembler(version)
            val expected = codec.planner(context)
            try {
                for (mode in PreparationMode.entries) {
                    val actual = codec.planner(context, PreparationControl(mode))
                    try { assertArrayEquals("$version/P$call/$mode", expected, actual) }
                    finally { actual.fill(0) }
                    frames.forEach { assertArrayEquals(image, it.png) }
                }
            } finally { expected.fill(0); frames.forEach { it.png.fill(0) } }
        }
    }

    @Test fun assemblerPropagatesCancellationFromEachInternalStageWithoutInvalidStateWrapping() {
        for (targetStage in listOf(PreparationStage.CONTEXT, PreparationStage.BASE64, PreparationStage.JSON, PreparationStage.COPY)) {
            var triggered = false
            val observer = object : PreparationObserver {
                override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                    if (stage == targetStage) { triggered = true; control.invalidate() }
                }
            }
            val source = frame("current")
            val context = GuiContext(options("1.1.0"), Phase.ORIGINAL, history = history(), frame = source)
            try {
                assembler("1.1.0").gui(context, PreparationControl(PreparationMode.CANCELLABLE, observer = observer))
                fail("Cancellation must escape the assembler")
            } catch (_: CancellationException) {
                assertTrue(triggered)
                assertArrayEquals(image, source.png)
            } finally { source.png.fill(0) }
        }
    }

    @Test fun ordinaryInvalidImageStillHasTheOriginalClosedFailureInEveryMode() {
        for (mode in PreparationMode.entries) {
            val source = frame("current").copy(width = 2)
            try {
                assembler("1.1.0").gui(GuiContext(options("1.1.0"), Phase.ORIGINAL, frame = source), PreparationControl(mode))
                fail("Invalid geometry must fail")
            } catch (failure: RunFailure) {
                assertEquals("COORDINATOR", failure.category)
                assertEquals("OBSERVATION_UNAVAILABLE", failure.code)
            } finally { source.png.fill(0) }
        }
    }

    @Test fun plannerSecondImageAndSecondCallCancellationPreserveAllBorrowedEvidence() {
        for (call in 1..2) for (targetStage in listOf(PreparationStage.BASE64, PreparationStage.JSON, PreparationStage.COPY)) {
            val current = frame("returned")
            val previous = if (call == 1) frame("before") else null
            val frames = listOfNotNull(previous, current)
            var triggered = false
            val observer = object : PreparationObserver {
                override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                    if (stage == targetStage && (stage != PreparationStage.BASE64 || imageOrdinal == frames.lastIndex)) {
                        triggered = true
                        control.invalidate()
                    }
                }
            }
            val context = PlannerContext(options("1.2.0"), call, history(), frames, current.id, previous?.id,
                "Synthetic check", listOf("Visible fixture"), "Synthetic report", call == 2)
            try {
                assembler("1.2.0").planner(context, PreparationControl(PreparationMode.CANCELLABLE, observer = observer)).fill(0)
                fail("P$call/$targetStage must preserve cancellation")
            } catch (_: CancellationException) {
                assertTrue(triggered)
                frames.forEach { assertArrayEquals(image, it.png) }
            } finally { frames.forEach { it.png.fill(0) } }
        }
    }

    @Test fun assetCancellationIsNotConvertedIntoAConfigurationFailure() {
        try {
            ModelRequestAssembler { throw CancellationException("SYNTHETIC_CANCEL") }
            fail("Asset cancellation must escape")
        } catch (cancelled: CancellationException) { assertEquals("SYNTHETIC_CANCEL", cancelled.message) }
    }
}
