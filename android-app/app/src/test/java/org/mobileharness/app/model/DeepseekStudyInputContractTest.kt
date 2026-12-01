package org.mobileharness.app.model

import java.io.File
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*

/** Freeze the selected study pair without importing Qwen Flash's experimental wire changes. */
class DeepseekStudyInputContractTest {
    private val root = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "prompts/v1.2.0").isDirectory }
    private val asset: (String) -> String = { File(root, PromptBundles.assetPath("1.2.0", it)).readText(Charsets.UTF_8) }
    private val assembler = ModelRequestAssembler(asset)
    private val frame = ScreenFrame("synthetic", Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII="), 1, 1)
    private fun options(harness: Boolean) = SessionOptions("Synthetic original task", "org.synthetic.home",
        setOf("org.synthetic.notes"), harness, 30, ModelProfile(model = "deepseek-v4.1-flash"),
        ModelProfile(model = "qwen3.8-max"), StartMode.HOME_AUTO, "org.synthetic.home")

    @Test fun selectedPairUsesExistingGenericProtocolAndOnOffHaveIdenticalInitialInputs() {
        val on = options(true)
        val off = on.copy(harness = false)
        assertEquals("1.4.0", on.adapterVersion)
        assertEquals("1.2.0", on.promptBundleVersion)
        assertEquals("1.2.0", on.executionPolicyVersion)
        fun request(o: SessionOptions) = assembler.gui(GuiContext(o, Phase.ORIGINAL, frame = frame))
        assertArrayEquals(request(on), request(off))
        val body = StrictJson.parse(request(on).toString(Charsets.UTF_8)).asJsonObject
        assertEquals("deepseek-v4.1-flash", body["model"].asString)
        assertEquals(asset("gui/system.txt"), body["messages"].asJsonArray[0].asJsonObject["content"].asString)
        assertEquals(assembler.executionTools, body["tools"])
        assertFalse(body.toString().contains("mh_tap_xy"))
        assertFalse(body["enable_thinking"].asBoolean)
        assertEquals(4096, body["max_completion_tokens"].asInt)
        assertEquals(0, body["temperature"].asInt)
        assertFalse(body.has("response_format"))
    }

    @Test fun phaseRestrictionsSuccessfulHistoryAndPlannerRequestRetainExistingContracts() {
        val o = options(true)
        val turn = Turn(GuiReply("synthetic-call", PhoneAction("tap", mapOf("x" to 137, "y" to 581)),
            """{"x":137,"y":581}"""), ActionResult("completed"))
        val body = StrictJson.parse(assembler.gui(GuiContext(o, Phase.ORIGINAL, history = listOf(turn), frame = frame))
            .toString(Charsets.UTF_8)).asJsonObject
        val function = body["messages"].asJsonArray[2].asJsonObject["tool_calls"].asJsonArray[0].asJsonObject["function"].asJsonObject
        assertEquals("tap", function["name"].asString)
        assertEquals(turn.reply.argumentsJson, function["arguments"].asString)
        for (phase in listOf(Phase.VERIFY, Phase.CONFIRM)) {
            val request = StrictJson.parse(assembler.gui(GuiContext(o, phase, "Synthetic check", listOf("Synthetic evidence"), frame = frame))
                .toString(Charsets.UTF_8)).asJsonObject
            assertEquals(setOf("wait", "finish"), request["tools"].asJsonArray.map {
                it.asJsonObject["function"].asJsonObject["name"].asString }.toSet())
        }
        val current = PlannerContext(o, 1, listOf(turn), listOf(frame), frame.id, null)
        val previousGui = o.copy(gui = o.gui.copy(model = "qwen3.8-max"))
        assertArrayEquals(assembler.planner(current), assembler.planner(current.copy(options = previousGui)))
    }
}
