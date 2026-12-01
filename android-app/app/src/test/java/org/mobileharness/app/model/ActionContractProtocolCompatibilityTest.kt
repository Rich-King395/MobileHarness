package org.mobileharness.app.model

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.ActionContract
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.PhoneAction
import org.mobileharness.app.core.RunFailure

class ActionContractProtocolCompatibilityTest {
    private val root = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "prompts/v1.1.0") }.first { it.isDirectory }
    private val assembler = ModelRequestAssembler { File(root, it).readText(Charsets.UTF_8) }
    private val protocol = QwenProtocol(assembler.executionTools, assembler.observationTools)

    @Test fun frozenWireSchemaAcceptedActionsRemainAcceptedByBothTypedLayers() {
        for ((name, args) in validActions()) {
            for (phase in listOf(Phase.ORIGINAL, Phase.RECOVERY)) {
                val reply = protocol.gui(response(name, args), phase)
                assertTrue(ActionContract.validArguments(reply.action))
                assertTrue(ActionContract.validForExecution(reply.action))
            }
            if (name in setOf("wait", "finish")) for (phase in listOf(Phase.VERIFY, Phase.CONFIRM)) {
                val reply = protocol.gui(response(name, args), phase)
                assertTrue(ActionContract.validArguments(reply.action))
            }
        }
    }

    @Test fun readonlyWireRestrictionRemainsOutsideThePureParameterContract() {
        for ((name, args) in validActions().filter { it.first !in setOf("wait", "finish") }) {
            assertTrue(ActionContract.validArguments(protocol.gui(response(name, args), Phase.ORIGINAL).action))
            for (phase in listOf(Phase.VERIFY, Phase.CONFIRM)) {
                expectProtocolReason("TOOL_NOT_ALLOWED") { protocol.gui(response(name, args), phase) }
            }
        }
    }

    @Test fun whitespaceDifferencesKeepTheirOriginalWireAndTypedAcceptanceBoundaries() {
        // Frozen minLength=1 accepts whitespace; the existing Core semantic guard still rejects it.
        val finish = protocol.gui(response("finish", "{\"outcome\":\"completed\",\"message\":\" \"}"), Phase.ORIGINAL)
        assertEquals(" ", finish.action.arguments["message"])
        assertFalse(ActionContract.validArguments(finish.action))
        assertFalse(ActionContract.validForExecution(finish.action))
        val launch = protocol.gui(response("launch_app", "{\"package_name\":\" \"}"), Phase.ORIGINAL)
        assertTrue(ActionContract.validArguments(launch.action))
        assertFalse(ActionContract.validForExecution(launch.action))
        // The Core parameter predicate alone historically allowed empty strings; wire minLength does not.
        assertTrue(ActionContract.validArguments(PhoneAction("launch_app", mapOf("package_name" to ""))))
        expectProtocolReason("SCHEMA_STRING_TOO_SHORT") {
            protocol.gui(response("launch_app", "{\"package_name\":\"\"}"), Phase.ORIGINAL)
        }
    }

    private fun expectProtocolReason(reason: String, block: () -> Unit) {
        try { block(); fail("Expected unchanged wire rejection") }
        catch (failure: RunFailure) {
            assertEquals("MODEL", failure.category)
            assertEquals("INVALID_OUTPUT", failure.code)
            assertEquals(reason, failure.protocolReason)
        }
    }

    private fun validActions() = listOf(
        "tap" to "{\"x\":0,\"y\":999}",
        "long_press" to "{\"x\":0,\"y\":999,\"duration_ms\":300}",
        "swipe" to "{\"from_x\":0,\"from_y\":999,\"to_x\":999,\"to_y\":0,\"duration_ms\":2000}",
        "input_text" to "{\"text\":\"\"}",
        "press_key" to "{\"key\":\"enter\"}",
        "launch_app" to "{\"package_name\":\"test.target\"}",
        "wait" to "{\"duration_ms\":100}",
        "finish" to "{\"outcome\":\"completed\",\"message\":\"Report\"}",
    )

    private fun response(name: String, args: String): String = JsonObject().apply {
        add("choices", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("index", 0)
                addProperty("finish_reason", "tool_calls")
                add("message", JsonObject().apply {
                    addProperty("role", "assistant")
                    add("content", JsonNull.INSTANCE)
                    add("tool_calls", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("id", "test-call")
                            addProperty("type", "function")
                            add("function", JsonObject().apply {
                                addProperty("name", name)
                                addProperty("arguments", args)
                            })
                        })
                    })
                })
            })
        })
    }.toString()
}
