package org.mobileharness.app.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.measurement.DeploymentProbe
import org.mobileharness.app.measurement.DeploymentSupplementObserver
import org.mobileharness.app.measurement.DeploymentSupplementSession

/** Actual Coordinator events drive the numeric window; only platform/model work is fake. */
@OptIn(ExperimentalCoroutinesApi::class)
class CoordinatorSupplementObserverTest {
    @Test fun disabledHarnessCompletesPrefixAtTheFirstOriginalRequestAfterReturn() = runTest {
        val outcome = exercise(Path.OFF)
        assertEquals("EXECUTION_REQUEST_READY", outcome.report["reason"])
        assertEquals("ORIGINAL", outcome.report["execution_phase"])
        assertEquals(false, outcome.report["harness_enabled"])
        assertEquals(false, outcome.report["check_used"])
        assertEquals(0, outcome.plannerCalls)
        assertEquals(2, outcome.guiCalls)
    }

    @Test fun enabledHarnessCompletesPrefixAtItsFirstRecoveryExecutionRequest() = runTest {
        val outcome = exercise(Path.EXECUTE)
        assertEquals("EXECUTION_REQUEST_READY", outcome.report["reason"])
        assertEquals("RECOVERY", outcome.report["execution_phase"])
        assertEquals(true, outcome.report["harness_enabled"])
        assertEquals(false, outcome.report["check_used"])
        assertEquals(1, outcome.plannerCalls)
        assertEquals(2, outcome.guiCalls)
    }

    @Test fun successfulConfirmationCompletesWithoutAnExecutionRequestOrSecondPlannerCall() = runTest {
        val outcome = exercise(Path.CONFIRM)
        assertEquals("CONFIRMATION_FINISH", outcome.report["reason"])
        assertEquals(true, outcome.report["confirmation_finish"])
        assertEquals(true, outcome.report["check_used"])
        assertEquals(false, outcome.report["execution_request_ready"])
        assertEquals(false, outcome.report["direct_finish"])
        assertNull(outcome.report["execution_phase"])
        assertEquals(1, outcome.plannerCalls)
        assertEquals(2, outcome.guiCalls)
    }

    private fun TestScope.exercise(path: Path): Outcome {
        lateinit var coordinator: Coordinator
        lateinit var observer: DeploymentSupplementObserver
        val session = DeploymentSupplementSession("D1", "RECOVERY_PREFIX")
        val resourceReadStates = mutableListOf<RunState>()
        var wallNs = 0L
        var uptimeMs = 0L
        var cpu = 100L
        var rss = 200_000L
        var epoch = 0L
        var seals = 0
        var guiCalls = 0
        var plannerCalls = 0
        val preparedPhases = mutableListOf<Phase>()
        val phone = Phone()
        val gateway = object : ModelGateway {
            override suspend fun prepareGui(context: GuiContext) {
                preparedPhases.add(context.phase)
                if (preparedPhases.size > 1) {
                    assertTrue(session.resourceOpen)
                    assertFalse(session.isFinal)
                }
            }

            override suspend fun gui(context: GuiContext): GuiReply {
                guiCalls++
                if (guiCalls == 1) return CompletableDeferred<GuiReply>().await()
                if (path == Path.CONFIRM) {
                    assertEquals(Phase.CONFIRM, context.phase)
                    // The real CONFIRM GUI_REQUEST_READY has already reached the observer.
                    assertTrue("Confirmation preparation must not close the prefix", session.resourceOpen)
                    assertFalse(session.isFinal)
                } else {
                    assertTrue("Execution preparation must close before transport", session.isFinal)
                    assertEquals("EXECUTION_REQUEST_READY", session.snapshot()["reason"])
                }
                return GuiReply("SYNTHETIC_FINISH", PhoneAction("finish", mapOf(
                    "outcome" to "completed", "message" to "SYNTHETIC_REPORT")), "{}")
            }

            override suspend fun planner(context: PlannerContext): PlannerDecision {
                plannerCalls++
                assertNotEquals(Path.OFF, path)
                assertEquals(1, context.callIndex)
                assertTrue(session.resourceOpen)
                return if (path == Path.CONFIRM)
                    PlannerDecision("COMPLETE", "VERIFY", "SYNTHETIC_CONFIRM", listOf("SYNTHETIC_VISIBLE"))
                else PlannerDecision("INCOMPLETE", "EXECUTE", "SYNTHETIC_REMAINDER", listOf("SYNTHETIC_FINAL_STATE"))
            }

            override fun cancelAll() = Unit
        }
        coordinator = Coordinator(backgroundScope, gateway, phone, object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) = Unit
            override fun event(event: String, data: Map<String, Any?>) = Unit
        })
        fun recordRead() {
            val state = coordinator.snapshot.value.state
            assertTrue("Resource reader must remain outside human/unsafe states", state !in FORBIDDEN)
            resourceReadStates.add(state)
        }
        observer = DeploymentSupplementObserver(
            session = session,
            runtimeState = { coordinator.snapshot.value.state },
            environmentReady = { true },
            ownerThread = { true },
            wallClock = { wallNs += 1_000_000L; wallNs },
            uptimeClock = { ++uptimeMs },
            cpuReader = { recordRead(); cpu += 5L; cpu },
            rssReader = { recordRead(); rss += 1024L; rss },
            nextEpoch = { ++epoch },
            onSealed = { seals++; DeploymentProbe.remove(observer) },
        )
        assertTrue(DeploymentProbe.install(observer))
        try {
            coordinator.start(options(path != Path.OFF)); runCurrent()
            assertEquals(RunState.AUTO, coordinator.snapshot.value.state)
            assertEquals(1, guiCalls)
            assertFalse(session.started)
            assertTrue(resourceReadStates.isEmpty())

            coordinator.takeover(); runCurrent()
            assertEquals(RunState.MANUAL, coordinator.snapshot.value.state)
            assertFalse(session.started)
            assertFalse(session.resourceOpen)
            val observationsAtManual = phone.observations
            val readsAtManual = resourceReadStates.size
            observer.sample()
            advanceTimeBy(200); runCurrent()
            assertEquals(readsAtManual, resourceReadStates.size)
            assertEquals(observationsAtManual, phone.observations)

            coordinator.giveBack(); runCurrent()
            val report = session.snapshot()
            assertEquals("COMPLETE", report["status"])
            assertEquals(1, seals)
            assertEquals(0, report["errors"])
            assertEquals(0, report["dropped"])
            assertEquals(5L, report["cpu_ms"])
            assertEquals(RunState.PREPARING, resourceReadStates.first())
            assertEquals(4, resourceReadStates.size) // Two CPU endpoints plus two RSS boundary samples.
            assertTrue((report["rss_peak_kb"] as Long) >= (report["rss_baseline_kb"] as Long))
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
            assertEquals(2, coordinator.snapshot.value.guiUsed)
            assertEquals(plannerCalls, coordinator.snapshot.value.plannerUsed)
            assertTrue(coordinator.snapshot.value.handoffUsed)
            assertEquals(0, phone.observationsDuringManual)
            assertEquals(0, phone.nativeInputs)
            assertEquals(listOf(Phase.ORIGINAL, when (path) {
                Path.OFF -> Phase.ORIGINAL
                Path.EXECUTE -> Phase.RECOVERY
                Path.CONFIRM -> Phase.CONFIRM
            }), preparedPhases)
            return Outcome(report, guiCalls, plannerCalls)
        } finally { DeploymentProbe.remove(observer) }
    }

    private data class Outcome(val report: Map<String, Any?>, val guiCalls: Int, val plannerCalls: Int)
    private enum class Path { OFF, EXECUTE, CONFIRM }

    private class Phone : PhonePort {
        override val connected = true
        override val inputInFlight = false
        private var state = RunState.IDLE
        private var captureAllowed = false
        private var configured = false
        var observations = 0
        var observationsDuringManual = 0
        var nativeInputs = 0
        override fun configureSession(options: SessionOptions?) { configured = options != null }
        override suspend fun observe(): ScreenFrame {
            if (state == RunState.MANUAL) observationsDuringManual++
            check(captureAllowed && configured)
            observations++
            return ScreenFrame("SYNTHETIC_FRAME_$observations", byteArrayOf(observations.toByte()), 32, 64)
        }
        override suspend fun perform(action: PhoneAction, frame: ScreenFrame,
            allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
            nativeInputs++
            error("No native action belongs to this fixture")
        }
        override fun setCaptureEnabled(enabled: Boolean) { captureAllowed = enabled }
        override fun showState(snapshot: RunSnapshot) { state = snapshot.state }
    }

    companion object {
        private val FORBIDDEN = setOf(RunState.MANUAL, RunState.PAUSING, RunState.BLOCKED, RunState.UNCERTAIN)
        private fun options(harness: Boolean) = SessionOptions(
            "SYNTHETIC_TASK", "SYNTHETIC_PACKAGE", setOf("SYNTHETIC_PACKAGE"), harness, 6,
            ModelProfile(id = "SYNTHETIC_GUI"), ModelProfile(id = "SYNTHETIC_PLANNER"),
        )
    }
}
