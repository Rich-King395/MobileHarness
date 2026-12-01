package org.mobileharness.app.model

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32

/** Real request assembly with synthetic PNGs and the original prompts as the byte oracle. */
class PipelineRequestCompatibilityTest {
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "prompts/v1.1.0/request-profiles.json").isFile }

    @Test fun multiBlockImagesMatchReferenceForAllGuiPhasesAndBothPromptBundles() {
        for (version in listOf("1.1.0", "1.2.0")) for (phase in Phase.entries) {
            val image = png(100_003)
            val before = image.copyOf()
            val context = GuiContext(options(version), phase,
                "Synthetic recovery <&='\uD83D\uDE80", listOf("Visible synthetic evidence"), history(),
                ScreenFrame("current", image, 1, 1), if (phase == Phase.ORIGINAL) 1 else 0)
            val codec = assembler(version)
            val expected = codec.gui(context, PreparationControl(PreparationMode.REFERENCE))
            val actual = codec.gui(context, PreparationControl(PreparationMode.PIPELINED))
            try {
                assertArrayEquals("$version/$phase", expected, actual)
                assertArrayEquals(before, image)
            } finally { expected.fill(0); actual.fill(0); before.fill(0); image.fill(0) }
        }
    }

    @Test fun plannerBothCallsWithTwoAndThreeEvidenceFramesMatchReferenceWithoutOwningPng() {
        for (version in listOf("1.1.0", "1.2.0")) for (call in 1..2) {
            // The first two frames share storage deliberately; ownership stays with the caller.
            val shared = png(98_305)
            val current = png(49_154)
            val sharedBefore = shared.copyOf()
            val currentBefore = current.copyOf()
            val frames = if (call == 1) listOf(ScreenFrame("before", shared, 1, 1), ScreenFrame("current", current, 1, 1))
            else listOf(ScreenFrame("before", shared, 1, 1), ScreenFrame("returned", shared, 1, 1), ScreenFrame("current", current, 1, 1))
            val context = PlannerContext(options(version), call, history(), frames, "current", "before",
                "Synthetic check", listOf("Visible synthetic evidence"), "Synthetic unverified report", call == 2)
            val codec = assembler(version)
            val expected = codec.planner(context, PreparationControl(PreparationMode.REFERENCE))
            val actual = codec.planner(context, PreparationControl(PreparationMode.PIPELINED))
            try {
                assertArrayEquals("$version/P$call", expected, actual)
                assertArrayEquals(sharedBefore, shared)
                assertArrayEquals(currentBefore, current)
            } finally {
                expected.fill(0); actual.fill(0); sharedBefore.fill(0); currentBefore.fill(0)
                shared.fill(0); current.fill(0)
            }
        }
    }

    @Test fun cancellationInEveryProductiveStageEscapesWithoutConfigurationFailureOrPngMutation() {
        for (version in listOf("1.1.0", "1.2.0")) {
            for (target in listOf(PreparationStage.CONTEXT, PreparationStage.BASE64, PreparationStage.JSON, PreparationStage.COPY)) {
                val image = png(100_003)
                val before = image.copyOf()
                var invalidated = false
                var internallyObserved = false
                val observer = object : PreparationObserver {
                    override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                        if (stage == target && !invalidated) {
                            invalidated = true
                            control.invalidate()
                        }
                    }
                    override fun cancellationObserved(control: PreparationControl, stage: PreparationStage, internalCheck: Boolean) {
                        internallyObserved = internalCheck && stage == target
                    }
                }
                val context = GuiContext(options(version), Phase.ORIGINAL, history = history(), frame = ScreenFrame("current", image, 1, 1))
                try {
                    assembler(version).gui(context, PreparationControl(PreparationMode.PIPELINED, observer = observer))
                    fail("$version/$target must escape as cancellation")
                } catch (_: CancellationException) {
                    assertTrue(invalidated)
                    assertTrue(internallyObserved)
                    assertArrayEquals(before, image)
                } finally { before.fill(0); image.fill(0) }
            }
        }
    }

    @Test fun cancellingThirdPlannerImagePreservesAllBorrowedEvidenceAndStopsLaterWork() {
        val images = List(3) { png(98_305 + it) }
        val before = images.map { it.copyOf() }
        val frames = images.mapIndexed { index, bytes -> ScreenFrame("frame-$index", bytes, 1, 1) }
        val context = PlannerContext(options("1.2.0"), 2, history(), frames, "frame-2", "frame-0",
            "Synthetic check", listOf("Synthetic condition"), "Synthetic report", true)
        var thirdImageReached = false
        var checks = 0
        var invalidatedAt = -1
        val observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                checks++
                if (stage == PreparationStage.BASE64 && imageOrdinal == 2 && completed >= 49_152) {
                    thirdImageReached = true
                    invalidatedAt = checks
                    control.invalidate()
                }
            }
        }
        try {
            assembler("1.2.0").planner(context, PreparationControl(PreparationMode.PIPELINED, observer = observer))
            fail("The final evidence image must remain cancellable")
        } catch (_: CancellationException) {
            assertTrue(thirdImageReached)
            assertEquals("Cancellation cleanup must not continue productive work", invalidatedAt, checks)
            images.indices.forEach { assertArrayEquals(before[it], images[it]) }
        } finally { before.forEach { it.fill(0) }; images.forEach { it.fill(0) } }
    }

    @Test fun taskAndHistoryThatLookLikeImageReferencesStayVerbatim() {
        val image = png(2)
        val text = "synthetic image reference data:image/png;base64, \"url\":\"\" <&='\n\uD800"
        val context = GuiContext(options("1.2.0").copy(task = text), Phase.ORIGINAL,
            history = listOf(Turn(GuiReply("own-synthetic", PhoneAction("finish", mapOf("outcome" to "completed", "message" to text)),
                "{\"outcome\":\"completed\",\"message\":\"synthetic image reference\"}"), ActionResult("completed"))),
            frame = ScreenFrame("current", image, 1, 1))
        val codec = assembler("1.2.0")
        val expected = codec.gui(context)
        val actual = codec.gui(context, PreparationControl(PreparationMode.PIPELINED))
        try { assertArrayEquals(expected, actual) }
        finally { expected.fill(0); actual.fill(0); image.fill(0) }
    }

    private fun assembler(version: String) = ModelRequestAssembler { name ->
        File(promptRoot, PromptBundles.assetPath(version, name)).readText(Charsets.UTF_8)
    }

    private fun options(version: String) = SessionOptions(
        "Synthetic task 中文<&='\n" + "x".repeat(16_387) + "\uD83D\uDE80\uD800",
        if (version == "1.2.0") "org.synthetic.home" else "org.synthetic.app",
        setOf("org.synthetic.app"), true, 30,
        ModelProfile("https://example.invalid/v1", "synthetic-gui", "test"),
        ModelProfile("https://example.invalid/v1", "synthetic-planner", "test"),
        startMode = if (version == "1.2.0") StartMode.HOME_AUTO else StartMode.SELECTED_APP,
        homePackage = if (version == "1.2.0") "org.synthetic.home" else "",
        authorizedAppLabels = mapOf("org.synthetic.app" to "合成 App"),
    )

    private fun history() = List(3) { index -> Turn(
        GuiReply("own-$index", PhoneAction("wait", mapOf("duration_ms" to 100)), "{\"duration_ms\":100}"),
        ActionResult("completed"),
    ) }

    private fun png(extraBytes: Int): ByteArray {
        val original = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
        val data = ByteArray(extraBytes) { (it * 29 + 7).toByte() }
        val type = "raNd".toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(type); update(data) }.value.toInt()
        return ByteBuffer.allocate(original.size + data.size + 12).apply {
            put(original, 0, original.size - 12)
            putInt(data.size); put(type); put(data); putInt(crc)
            put(original, original.size - 12, 12)
        }.array().also { original.fill(0); data.fill(0); type.fill(0) }
    }
}
