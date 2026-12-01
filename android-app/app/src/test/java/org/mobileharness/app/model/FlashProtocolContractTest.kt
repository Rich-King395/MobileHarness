package org.mobileharness.app.model

import java.io.File
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*

class FlashProtocolContractTest {
    private val root = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "prompts/v1.2.0").isDirectory }
    private val asset: (String) -> String = { File(root, PromptBundles.assetPath("1.2.0", it)).readText(Charsets.UTF_8) }
    private val assembler = ModelRequestAssembler(asset)
    private val frame = ScreenFrame("synthetic", Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII="), 1, 1)
    private fun options(harness: Boolean, model: String = "qwen3.8-flash") = SessionOptions(
        "SYNTHETIC original task", "org.synthetic.home", setOf("org.synthetic.notes"), harness, 30,
        ModelProfile(model = model), ModelProfile(model = "qwen3.8-max"), StartMode.HOME_AUTO, "org.synthetic.home")
    private fun request(options: SessionOptions, phase: Phase = Phase.ORIGINAL, feedback: String? = null) = StrictJson.parse(
        assembler.gui(GuiContext(options, phase, "synthetic objective", listOf("synthetic condition"), emptyList(), frame,
            protocolFailureReason = feedback)).toString(Charsets.UTF_8)).asJsonObject

    @Test fun flashHasExplicitAdapterVersionAndFrozenBaseBundle() {
        assertEquals("1.7.0", options(true).adapterVersion)
        assertEquals("1.2.0", options(true).promptBundleVersion)
        assertEquals("1.4.0", options(true, "qwen3.8-max").adapterVersion)
        assertEquals("1.7.0", options(true).copy(startMode = StartMode.SELECTED_APP).adapterVersion)
    }

    @Test fun onlyGuiWireNamesDescriptionsAndInstructionChangeAndHarnessInformationRemainsEqual() {
        val flash = request(options(true))
        val max = request(options(true, "qwen3.8-max"))
        val system = flash["messages"].asJsonArray[0].asJsonObject["content"].asString
        assertEquals(asset("gui/system.txt") + "\n\n" + asset("gui/flash-namespaced.system.txt"), system)
        assertTrue(system.contains("mh_tap_xy"))
        assertEquals(FlashToolProtocol.tools(max["tools"].asJsonArray), flash["tools"])
        flash.add("tools", max["tools"].deepCopy())
        flash["messages"].asJsonArray[0].asJsonObject.addProperty("content", asset("gui/system.txt"))
        flash.addProperty("model", "qwen3.8-max")
        assertEquals(max, flash)
        assertEquals(request(options(true)), request(options(false)))
    }

    @Test fun readonlyToolsAndPhaseHistoryAreUnchanged() {
        for (phase in listOf(Phase.ORIGINAL, Phase.RECOVERY, Phase.VERIFY, Phase.CONFIRM)) {
            val body = request(options(true), phase)
            val names = body["tools"].asJsonArray.map { it.asJsonObject["function"].asJsonObject["name"].asString }.toSet()
            if (phase in setOf(Phase.VERIFY, Phase.CONFIRM)) assertEquals(setOf("mh_wait", "mh_finish"), names)
            else assertEquals(8, names.size)
            assertEquals(3, body["messages"].asJsonArray.size())
        }
    }

    @Test fun plannerRequestIsUnchangedForFlashGuiAndHarnessOffStillCannotPlan() {
        fun planner(o: SessionOptions) = assembler.planner(PlannerContext(o, 1, emptyList(), listOf(frame), frame.id, null))
        assertArrayEquals(planner(options(true)), planner(options(true, "qwen3.8-max")))
        try { planner(options(false)); fail("Harness off must not plan") }
        catch (e: RunFailure) { assertEquals("INVALID_STATE", e.code) }
    }

    @Test fun rejectionFeedbackOnlyAddsOneCurrentObservationTextPartWithNoActionRewrite() {
        for (reason in listOf("SCHEMA_WRONG_TYPE", "ARGUMENTS_JSON_INVALID", "SCHEMA_VALUE_OUT_OF_RANGE")) {
            val ordinary = request(options(true))
            val corrected = request(options(true), feedback = reason)
            val messages = corrected["messages"].asJsonArray
            assertEquals(3, messages.size())
            val parts = messages[2].asJsonObject["content"].asJsonArray
            assertEquals(3, parts.size())
            val hint = parts[1].asJsonObject["text"].asString
            assertTrue(hint.contains(reason))
            assertTrue(hint.contains("primitive JSON integers"))
            assertTrue(hint.contains("Do not replay"))
            assertEquals("image_url", parts[2].asJsonObject["type"].asString)
            parts.remove(1)
            assertEquals(ordinary, corrected)
            assertEquals(request(options(true), feedback = reason), request(options(false), feedback = reason))
        }
    }

    @Test fun unknownFeedbackCannotInjectTextAndInternalSchemaErrorsDoNotBlameModel() {
        try { request(options(true), feedback = "PRIVATE_EVALUATOR_TEXT"); fail("Unknown feedback must be rejected") }
        catch (e: RunFailure) { assertEquals("INVALID_STATE", e.code); assertNull(e.cause) }
        assertEquals(request(options(true)), request(options(true), feedback = "SCHEMA_UNSUPPORTED"))
        try { request(options(true, "qwen3.8-max"), feedback = "SCHEMA_WRONG_TYPE"); fail("Other models remain unchanged") }
        catch (e: RunFailure) { assertEquals("INVALID_STATE", e.code) }
        for (phase in listOf(Phase.VERIFY, Phase.CONFIRM)) {
            val names = request(options(true), phase, "ARGUMENTS_JSON_INVALID")["tools"].asJsonArray
                .map { it.asJsonObject["function"].asJsonObject["name"].asString }.toSet()
            assertEquals(setOf("mh_wait", "mh_finish"), names)
        }
    }
}
