package org.mobileharness.app.model

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*

class FlashToolProtocolTest {
    private val root = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "prompts/v1.1.0").isDirectory }
    private fun tools(name: String) = StrictJson.parse(File(root, "prompts/v1.1.0/gui/tools.$name.json").readText()).asJsonArray
    private val execution = tools("execution")
    private val observation = tools("observation")
    private val flash = QwenProtocol(FlashToolProtocol.tools(execution), FlashToolProtocol.tools(observation), true)
    private val baseline = QwenProtocol(execution, observation)
    private fun response(name: String, arguments: String): String = JsonObject().apply {
        add("choices", JsonArray().apply { add(JsonObject().apply {
            addProperty("finish_reason", "tool_calls")
            add("message", JsonObject().apply {
                addProperty("role", "assistant")
                add("tool_calls", JsonArray().apply { add(JsonObject().apply {
                    addProperty("type", "function"); addProperty("id", "synthetic-call")
                    add("function", JsonObject().apply { addProperty("name", name); addProperty("arguments", arguments) })
                }) })
            })
        }) })
    }.toString()

    @Test fun wireNamesAreBijectiveAndSchemasAreByteEquivalentAfterRevertingNamesAndDescriptions() {
        val adapted = FlashToolProtocol.tools(execution)
        assertEquals(8, adapted.size())
        adapted.forEachIndexed { i, entry ->
            val function = entry.asJsonObject["function"].asJsonObject
            val original = execution[i].asJsonObject["function"].asJsonObject
            assertEquals(original["name"].asString, FlashToolProtocol.canonicalName(function["name"].asString))
            assertEquals(original["parameters"], function["parameters"])
            function.add("name", original["name"].deepCopy())
            function.add("description", original["description"].deepCopy())
        }
        assertEquals(execution, adapted)
        assertEquals("tap", execution[0].asJsonObject["function"].asJsonObject["name"].asString)
    }

    @Test fun allEightToolsKeepOriginalArgumentsCoordinatesAndFinishMeaning() {
        val cases = listOf(
            "tap" to """{"x":0,"y":999}""",
            "long_press" to """{"x":241,"y":350,"duration_ms":500}""",
            "swipe" to """{"from_x":200,"from_y":700,"to_x":200,"to_y":300,"duration_ms":400}""",
            "input_text" to """{"text":"Alpha\nBeta\"\\"}""",
            "press_key" to """{"key":"back"}""",
            "launch_app" to """{"package_name":"org.synthetic.notes"}""",
            "wait" to """{"duration_ms":500}""",
            "finish" to """{"outcome":"unable","message":"Synthetic inability"}""",
        )
        for ((canonical, arguments) in cases) {
            val actual = flash.gui(response(FlashToolProtocol.wireName(canonical), arguments), Phase.ORIGINAL)
            assertEquals(baseline.gui(response(canonical, arguments), Phase.ORIGINAL), actual)
            assertEquals(arguments, actual.argumentsJson)
            assertTrue(ActionContract.validArguments(actual.action))
        }
    }

    @Test fun malformedCoordinatesMissingFieldsUnknownToolsAndReadOnlyViolationsRemainRejected() {
        val arguments = listOf("""{"x":[241,350]}""", """{"x":[241,350],"y":350}""",
            """{"x":241}""", """{"x":"241","y":350}""", """{"x":241.0,"y":350}""",
            """{"x":1000,"y":350}""", """{"x":241,"x":243,"y":350}""",
            """{"coordinate":[241,350]}""")
        arguments.forEach { args ->
            assertNotEquals(ProtocolReason.VALID, flash.inspectGui(response("mh_tap_xy", args), Phase.ORIGINAL).reason)
            try { flash.gui(response("mh_tap_xy", args), Phase.ORIGINAL); fail("Invalid parameters accepted") }
            catch (e: RunFailure) { assertEquals("INVALID_OUTPUT", e.code) }
        }
        for (name in listOf("tap", "mh_unknown"))
            assertEquals(ProtocolReason.TOOL_NOT_ALLOWED, flash.inspectGui(response(name, """{"x":241,"y":350}"""), Phase.ORIGINAL).reason)
        assertEquals(ProtocolReason.TOOL_NOT_ALLOWED, baseline.inspectGui(response("mh_tap_xy", """{"x":241,"y":350}"""), Phase.ORIGINAL).reason)
        for (phase in listOf(Phase.VERIFY, Phase.CONFIRM)) {
            assertEquals(ProtocolReason.TOOL_NOT_ALLOWED, flash.inspectGui(response("mh_tap_xy", """{"x":241,"y":350}"""), phase).reason)
            assertEquals("wait", flash.gui(response("mh_wait", """{"duration_ms":500}"""), phase).action.name)
        }
    }
}
