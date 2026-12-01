package org.mobileharness.app.model

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import org.mobileharness.app.diagnostic.preflightGui
import org.mobileharness.app.diagnostic.preflightPlanner
import java.io.File
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation

/** Adapter correctness only. Frozen APKs retain historical caller-thread performance semantics. */
class LegacyPreflightAdapterTest {
    private val project = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "prompts/v1.1.0").isDirectory }
    private val assets: (String) -> String = { File(project, PromptBundles.assetPath("1.1.0", it)).readText(Charsets.UTF_8) }
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
    private val profile = ModelProfile("https://example.invalid/v1", "test", "test")
    private val options = SessionOptions("Test", "test.target", setOf("test.target"), true, 30, profile, profile)
    private fun gui() = GuiContext(options, Phase.ORIGINAL, frame = ScreenFrame("FRAME", png.copyOf(), 1, 1))
    private fun planner() = PlannerContext(options, 1, emptyList(), listOf(gui().frame), "FRAME", null)

    @Test fun compatibilityCallsOnlyTheCorrespondingSuspendPreparation() {
        val calls = mutableListOf<String>()
        val gui = gui(); val planner = planner()
        val gateway = object : ModelGateway {
            override suspend fun prepareGui(context: GuiContext) { assertSame(gui, context); calls.add("GUI_PREPARE") }
            override suspend fun preparePlanner(context: PlannerContext) { assertSame(planner, context); calls.add("PLANNER_PREPARE") }
            override suspend fun gui(context: GuiContext): GuiReply = error("HTTP_NOT_PERMITTED")
            override suspend fun planner(context: PlannerContext): PlannerDecision = error("HTTP_NOT_PERMITTED")
            override fun cancelAll() = Unit
        }
        gateway.preflightGui(gui); gateway.preflightPlanner(planner)
        assertEquals(listOf("GUI_PREPARE", "PLANNER_PREPARE"), calls)
    }

    @Test fun realGatewayPreparationRunsOnWorkerAndReusesOneCachedRequestForEachRole() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val caller = Thread.currentThread().id
            val resolverThread = AtomicLong()
            val resolved = AtomicInteger()
            var exchanges = 0
            var returnedBody: ByteArray? = null
            var response = guiResponse()
            val transport = object : ModelTransport {
                override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                    exchanges++; returnedBody = body
                    return response.toByteArray(Charsets.UTF_8)
                }
                override fun cancelAll() = Unit
            }
            val gateway = QwenGateway(assets, transport, prepareDispatcher = worker) {
                resolved.incrementAndGet(); resolverThread.set(Thread.currentThread().id); "test"
            }
            val gui = gui()
            gateway.preflightGui(gui)
            assertEquals(0, exchanges)
            assertEquals(1, resolved.get())
            assertNotEquals(caller, resolverThread.get())
            runBlocking { assertEquals("tap", gateway.gui(gui).action.name) }
            assertEquals(1, exchanges); assertEquals(1, resolved.get())
            assertTrue(checkNotNull(returnedBody).all { it == 0.toByte() })
            val planner = planner()
            response = plannerResponse()
            gateway.preflightPlanner(planner)
            assertEquals(1, exchanges); assertEquals(2, resolved.get())
            runBlocking { assertEquals("FALLBACK", gateway.planner(planner).decision) }
            assertEquals(2, exchanges); assertEquals(2, resolved.get())
            assertTrue(checkNotNull(returnedBody).all { it == 0.toByte() })
        }
    }

    @Test fun preparationFailuresAndCancellationPropagateWithoutAnExchangeOrWrapper() {
        for (failure in listOf(RunFailure("COORDINATOR", "INVALID_STATE"), CancellationException("PREPARATION_RETIRED"))) {
            val gateway = object : ModelGateway {
                override suspend fun prepareGui(context: GuiContext) { throw failure }
                override suspend fun preparePlanner(context: PlannerContext) { throw failure }
                override suspend fun gui(context: GuiContext): GuiReply = error("HTTP_NOT_PERMITTED")
                override suspend fun planner(context: PlannerContext): PlannerDecision = error("HTTP_NOT_PERMITTED")
                override fun cancelAll() = Unit
            }
            for (prepare in listOf<() -> Unit>({ gateway.preflightGui(gui()) }, { gateway.preflightPlanner(planner()) })) {
                try { prepare(); fail("Expected preparation failure") }
                catch (actual: Exception) {
                    assertEquals(failure.javaClass, actual.javaClass)
                    assertEquals(failure.message, actual.message)
                    if (failure is RunFailure) {
                        assertEquals(failure.category, (actual as RunFailure).category)
                        assertEquals(failure.code, actual.code)
                    }
                }
            }
        }
    }

    @Test fun productionGatewayApiHasOnlySuspendPreparationMembers() {
        for (type in listOf(ModelGateway::class.java, QwenGateway::class.java)) {
            assertFalse(type.declaredMethods.any { it.name in setOf("preflightGui", "preflightPlanner") })
            for (name in listOf("prepareGui", "preparePlanner")) {
                val methods = type.declaredMethods.filter { it.name == name }
                assertEquals(1, methods.size)
                assertEquals(Continuation::class.java, methods.single().parameterTypes.last())
            }
        }
    }

    @Test fun diagnosticImplementationIsWhitelistedForDiagnosticVariantsAndCommonTestsOnly() {
        val gradle = File(project, "android-app/app/build.gradle.kts").readText(Charsets.UTF_8)
        val entries = Regex("""getByName\("([A-Za-z]+)"\)\.kotlin\.directories\s*\+=\s*"src/diagnostic/java"\s*""")
            .findAll(gradle).map { it.groupValues[1] }.toList()
        assertEquals(3, entries.size)
        assertEquals(setOf("debug", "measurement", "test"), entries.toSet())
        for (name in listOf("main", "release", "deployment")) {
            val sources = File(project, "android-app/app/src/$name").walkTopDown().filter { it.isFile && it.extension == "kt" }
            assertFalse(sources.any { it.readLines(Charsets.UTF_8).any { line ->
                line.trimStart().startsWith("import org.mobileharness.app.diagnostic.")
            } })
        }
    }

    private fun guiResponse() = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"test","type":"function","function":{"name":"tap","arguments":"{\"x\":500,\"y\":500}"}}]}}]}"""
    private fun plannerResponse(): String {
        val decision = JsonObject().apply {
            addProperty("completion_status", "INCOMPLETE"); addProperty("decision", "FALLBACK")
            addProperty("objective", "Original task"); add("completion_conditions", JsonArray())
        }
        return JsonObject().apply {
            add("choices", JsonArray().apply { add(JsonObject().apply {
                addProperty("index", 0); addProperty("finish_reason", "stop")
                add("message", JsonObject().apply { addProperty("role", "assistant"); addProperty("content", decision.toString()) })
            }) })
        }.toString()
    }
}
