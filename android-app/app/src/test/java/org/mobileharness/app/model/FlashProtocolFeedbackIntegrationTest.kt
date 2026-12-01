package org.mobileharness.app.model

import com.google.gson.JsonObject
import java.io.File
import java.util.Base64
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*

/** Real assembler/parser/coordinator; scripted provider replies and no network or device input. */
@OptIn(ExperimentalCoroutinesApi::class)
class FlashProtocolFeedbackIntegrationTest {
    @Test fun invalidArrayIsRejectedThenFreshChargedRequestCarriesFeedbackAndOnlyValidActionExecutes() = runTest {
        val root = generateSequence(File(".").absoluteFile) { it.parentFile }
            .first { File(it, "prompts/v1.2.0").isDirectory }
        fun asset(version: String): (String) -> String = { File(root, PromptBundles.assetPath(version, it)).readText(Charsets.UTF_8) }
        val requests = mutableListOf<JsonObject>()
        fun response(name: String, arguments: String, id: String) = JsonObject().apply {
            add("choices", com.google.gson.JsonArray().apply { add(JsonObject().apply {
                addProperty("index", 0); addProperty("finish_reason", "tool_calls")
                add("message", JsonObject().apply {
                    addProperty("role", "assistant"); addProperty("content", "SYNTHETIC_PRIVATE_PROSE")
                    add("tool_calls", com.google.gson.JsonArray().apply { add(JsonObject().apply {
                        addProperty("type", "function"); addProperty("id", id)
                        add("function", JsonObject().apply { addProperty("name", name); addProperty("arguments", arguments) })
                    }) })
                })
            }) })
        }.toString().toByteArray(Charsets.UTF_8)
        val replies = listOf(response("mh_tap_xy", """{"x":[241,350],"y":350}""", "bad"),
            response("mh_tap_xy", """{"x":240,"y":350}""", "valid"),
            response("mh_finish", """{"outcome":"completed","message":"Synthetic completion"}""", "finish"))
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                requests.add(StrictJson.parse(body.toString(Charsets.UTF_8)).asJsonObject)
                check(requests.size <= replies.size) // No hidden transport/model retries.
                return replies[requests.size - 1].copyOf()
            }
            override fun cancelAll() = Unit
        }
        val model = QwenGateway(asset("1.1.0"), transport, asset("1.2.0"),
            prepareDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val diagnostics = mutableListOf<ProtocolDiagnostic>()
        model.protocolDiagnosticObserver = { diagnostics.add(it) }
        val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
        val actions = mutableListOf<PhoneAction>()
        var captures = 0
        val phone = object : PhonePort {
            override val connected = true
            override val inputInFlight = false
            override suspend fun observe() = ScreenFrame("frame-${++captures}", png.copyOf(), 1, 1)
            override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
                check(canDispatch()); actions.add(action); return ActionResult("completed")
            }
            override fun setCaptureEnabled(enabled: Boolean) = Unit
            override fun showState(snapshot: RunSnapshot) = Unit
        }
        val audit = mutableListOf<Pair<String, Map<String, Any?>>>()
        val sink = object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) = Unit
            override fun event(event: String, data: Map<String, Any?>) { audit.add(event to data.toMap()) }
        }
        val runtime = Coordinator(this, model, phone, sink)
        runtime.start(SessionOptions("Synthetic task", "org.synthetic.notes", setOf("org.synthetic.notes"), false, 3,
            ModelProfile(baseUrl = "https://example.invalid/v1", model = "qwen3.8-flash", apiKey = "test-key"), ModelProfile()))
        runCurrent(); advanceUntilIdle()
        assertEquals(RunState.ENDED, runtime.snapshot.value.state)
        assertEquals(3, runtime.snapshot.value.guiUsed)
        assertEquals(3, requests.size)
        assertEquals(3, captures)
        assertEquals(listOf(PhoneAction("tap", mapOf("x" to 240, "y" to 350))), actions)
        assertEquals(ProtocolReason.SCHEMA_WRONG_TYPE, diagnostics[0].reason)
        assertEquals(ProtocolArrayShape.MULTIPLE_INTEGERS, diagnostics[0].argumentArrayShape)
        assertEquals(ProtocolCorrectionState.PARAMETER_FEEDBACK, diagnostics[1].correctionState)
        assertEquals(ProtocolCorrectionState.NONE, diagnostics[2].correctionState)
        val feedback = requests[1]["messages"].asJsonArray.last().asJsonObject["content"].asJsonArray[1].asJsonObject["text"].asString
        assertTrue(feedback.contains("SCHEMA_WRONG_TYPE"))
        assertFalse(feedback.contains("241"))
        assertFalse(requests[1].toString().contains("SYNTHETIC_PRIVATE_PROSE"))
        assertEquals(2, requests[2]["messages"].asJsonArray.last().asJsonObject["content"].asJsonArray.size())
        val history = requests[2]["messages"].asJsonArray[2].asJsonObject["tool_calls"].asJsonArray[0].asJsonObject["function"].asJsonObject
        assertEquals("mh_tap_xy", history["name"].asString)
        assertEquals("""{"x":240,"y":350}""", history["arguments"].asString)
        assertEquals(1, audit.count { it.first == "model_call" && it.second["status"] == "invalid_output" })
        assertEquals(2, audit.count { it.first == "model_call" && it.second["status"] == "succeeded" })
    }
}
