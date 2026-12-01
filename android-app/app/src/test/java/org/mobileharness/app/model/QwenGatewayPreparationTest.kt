package org.mobileharness.app.model

import org.mobileharness.app.diagnostic.preflightGui
import org.mobileharness.app.diagnostic.preflightPlanner


import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import java.io.File
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Synthetic ownership races, without a device, network, real credentials or timing-based speed assertions. */
@OptIn(ExperimentalCoroutinesApi::class)
class QwenGatewayPreparationTest {
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "prompts/v1.1.0") }.first { it.isDirectory }
    private val assets: (String) -> String = { File(promptRoot, it).readText(Charsets.UTF_8) }
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII=")
    private fun gui() = GuiContext(options(), Phase.ORIGINAL, frame = frame("current"))
    private fun planner() = PlannerContext(options(), 1, emptyList(), listOf(frame("returned")), "returned", null)
    private fun frame(id: String) = ScreenFrame(id, png.copyOf(), 1, 1)
    private fun options() = SessionOptions("Synthetic task", "org.synthetic.app", setOf("org.synthetic.app"), true, 30,
        ModelProfile("https://gui.example/v1", "gui", "test"), ModelProfile("https://planner.example/v1", "planner", "test"))

    @Test fun suspendPreparationUsesWorkerAndReusesItsOneResolvedRequest() = runTest {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val resolverThread = AtomicLong()
            val resolutions = AtomicInteger()
            val callerThread = Thread.currentThread().id
            val transport = Transport(guiResponse())
            val gateway = QwenGateway(assets, transport, prepareDispatcher = worker) {
                resolutions.incrementAndGet(); resolverThread.set(Thread.currentThread().id); "test"
            }
            val context = gui()
            val imageBefore = context.frame.png.copyOf()
            gateway.prepareGui(context)
            assertNotEquals(callerThread, resolverThread.get())
            assertEquals(0, transport.calls)
            assertEquals(1, resolutions.get())
            assertEquals("tap", gateway.gui(context).action.name)
            assertEquals(1, resolutions.get())
            assertEquals(1, transport.calls)
            assertTrue(transport.retainedBody!!.all { it == 0.toByte() })
            assertArrayEquals(imageBefore, context.frame.png)
        }
    }

    @Test fun blockedPreparationDoesNotHoldCancelLockOrReplaceNewPlanner() = runTest {
        verifyLatePreparation(cancelFirst = true)
    }

    @Test fun newerPreparationAlsoWinsWithinTheSameGeneration() = runTest {
        verifyLatePreparation(cancelFirst = false)
    }

    private suspend fun verifyLatePreparation(cancelFirst: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val resolutions = AtomicInteger()
        val transport = Transport(plannerResponse())
        val gateway = QwenGateway(assets, transport) {
            if (resolutions.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            "test"
        }
        try {
            val old = executor.submit<Throwable?> {
                try { gateway.preflightGui(gui()); null } catch (failure: Throwable) { failure }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (cancelFirst) {
                // Completion before releasing the blocked resolver is the assertion;
                // the timeout only keeps a regression from hanging the test process.
                executor.submit { gateway.cancelAll() }.get(5, TimeUnit.SECONDS)
                assertEquals(1L, release.count)
            }
            val latest = planner()
            gateway.preflightPlanner(latest)
            val latestBody = preparedBody(gateway)!!
            assertTrue(latestBody.any { it != 0.toByte() })
            release.countDown()
            assertTrue(old.get(5, TimeUnit.SECONDS) is CancellationException)
            assertSame(latestBody, preparedBody(gateway))
            assertEquals("FALLBACK", gateway.planner(latest).decision)
            assertEquals(2, resolutions.get())
            assertEquals(1, transport.calls)
            assertEquals("planner", transport.model)
            assertTrue(latestBody.all { it == 0.toByte() })
            assertNull(preparedBody(gateway))
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun failedReplacementAndCancellationClearCachedBytesWithoutSendingThem() = runTest {
        val transport = Transport(guiResponse())
        val gateway = QwenGateway(assets, transport)
        val context = gui()
        gateway.preflightGui(context)
        val firstBody = preparedBody(gateway)!!
        try {
            gateway.preflightGui(context.copy(frame = context.frame.copy(width = 2)))
            fail("Invalid image metadata must fail before an exchange")
        } catch (failure: RunFailure) {
            assertEquals("COORDINATOR", failure.category)
            assertEquals("OBSERVATION_UNAVAILABLE", failure.code)
        }
        assertTrue(firstBody.all { it == 0.toByte() })
        assertNull(preparedBody(gateway))
        assertEquals(0, transport.calls)
        gateway.preflightGui(context)
        val secondBody = preparedBody(gateway)!!
        gateway.cancelAll()
        assertTrue(secondBody.all { it == 0.toByte() })
        assertNull(preparedBody(gateway))
        assertEquals(0, transport.calls)
        // A fresh direct call can prepare once outside the lock and then clean up.
        assertEquals("tap", gateway.gui(context).action.name)
        assertEquals(1, transport.calls)
        assertTrue(transport.retainedBody!!.all { it == 0.toByte() })
    }

    @Test fun cancellationDuringDispatcherResultHandoffClearsPublishedCache() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { worker ->
            val gateway = QwenGateway(assets, Transport(guiResponse()), prepareDispatcher = worker) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                "test"
            }
            val preparation = launch { gateway.prepareGui(gui()) }
            try {
                runCurrent()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                release.countDown()
                // The worker is finished, while its result is queued on the test dispatcher.
                executor.submit {}.get(5, TimeUnit.SECONDS)
                val bytes = preparedBody(gateway)!!
                preparation.cancel()
                runCurrent()
                assertTrue(preparation.isCancelled)
                assertTrue(bytes.all { it == 0.toByte() })
                assertNull(preparedBody(gateway))
            } finally {
                release.countDown()
                preparation.cancel()
            }
        }
    }

    // Inspect only the synthetic byte ownership to test cleanup before any transport
    // has seen a request. No production inspection or diagnostic export is added.
    private fun preparedBody(gateway: QwenGateway): ByteArray? {
        val field = QwenGateway::class.java.getDeclaredField("prepared").apply { isAccessible = true }
        val request = field.get(gateway) ?: return null
        return request.javaClass.getDeclaredField("body").apply { isAccessible = true }.get(request) as ByteArray
    }

    private class Transport(private val response: String) : ModelTransport {
        var calls = 0
        var retainedBody: ByteArray? = null
        var model: String? = null
        override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
            calls++
            retainedBody = body
            model = StrictJson.parse(body.toString(Charsets.UTF_8)).asJsonObject["model"].asString
            return response.toByteArray(Charsets.UTF_8)
        }
        override fun cancelAll() = Unit
    }

    private fun guiResponse() = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"synthetic","type":"function","function":{"name":"tap","arguments":"{\"x\":500,\"y\":500}"}}]}}]}"""
    private fun plannerResponse(): String {
        val decision = JsonObject().apply {
            addProperty("completion_status", "INCOMPLETE"); addProperty("decision", "FALLBACK")
            addProperty("objective", "Synthetic original task"); add("completion_conditions", JsonArray())
        }
        return JsonObject().apply {
            add("choices", JsonArray().apply { add(JsonObject().apply {
                addProperty("index", 0); addProperty("finish_reason", "stop")
                add("message", JsonObject().apply { addProperty("role", "assistant"); addProperty("content", decision.toString()) })
            }) })
        }.toString()
    }
}
