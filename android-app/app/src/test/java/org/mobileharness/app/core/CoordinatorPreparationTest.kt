package org.mobileharness.app.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

/** Delayed preparation is deliberately uncancellable, so epoch checks must reject late work. */
@OptIn(ExperimentalCoroutinesApi::class)
class CoordinatorPreparationTest {
    @Test fun takeoverDuringGuiPreparationChargesNothingAndCannotContaminateReturnedPlanner() = runTest {
        val f = Fixture(backgroundScope, blockGui = true)
        try {
            f.coordinator.start(options()); runCurrent()
            assertEquals(1, f.gateway.guiPreparations.size)
            assertEquals(0, f.state.guiUsed)
            assertTrue(f.gateway.guiRequests.isEmpty())
            assertTrue(f.audit.of("model_call").isEmpty())
            f.coordinator.takeover(); runCurrent()
            assertEquals(RunState.MANUAL, f.state.state)
            assertFalse(f.phone.captureAllowed)
            val manualObservations = f.phone.observations
            f.coordinator.giveBack(); runCurrent()
            assertEquals(0, f.state.guiUsed)
            assertEquals(1, f.state.plannerUsed)
            assertEquals(1, f.gateway.plannerRequests.size)
            val plan = f.gateway.plannerRequests.single()
            assertTrue(plan.completedActions.isEmpty())
            assertEquals(2, plan.frames.size)
            assertNotEquals(plan.preHandoffFrameId, plan.currentFrameId)
            f.gateway.guiReady.complete(Unit); runCurrent()
            assertTrue(f.gateway.guiRequests.isEmpty())
            assertEquals(1, f.gateway.plannerRequests.size)
            assertEquals(manualObservations + 1, f.phone.observations)
            assertEquals(0, f.phone.nativeInputs)
            assertTrue(f.audit.of("error").isEmpty())
            assertEquals(1, f.audit.of("model_call").count { it["status"] == "started" && it["role"] == "PLANNER" })
            assertTrue(f.audit.of("model_call").none { it["role"] == "GUI" })
        } finally { f.close(); runCurrent() }
    }

    @Test fun stoppedPreparationCannotStartOrChargeAnAttemptInANewerSession() = runTest {
        val f = Fixture(backgroundScope, blockGui = true)
        try {
            f.coordinator.start(options()); runCurrent()
            val oldSession = f.state.sessionId
            f.coordinator.stop(); runCurrent()
            assertEquals(RunState.ENDED, f.state.state)
            assertEquals(0, f.state.guiUsed)
            f.coordinator.start(options().copy(task = "New synthetic task")); runCurrent()
            assertNotEquals(oldSession, f.state.sessionId)
            assertEquals(1, f.state.guiUsed)
            assertEquals(1, f.gateway.guiRequests.size)
            assertEquals("New synthetic task", f.gateway.guiRequests.single().options.task)
            f.gateway.guiReady.complete(Unit); runCurrent()
            assertEquals(1, f.gateway.guiRequests.size)
            assertEquals(1, f.state.guiUsed)
            assertEquals(0, f.phone.nativeInputs)
            assertTrue(f.audit.of("error").isEmpty())
            assertEquals(1, f.audit.of("model_call").count { it["status"] == "started" })
        } finally { f.close(); runCurrent() }
    }

    @Test fun stopDuringPlannerPreparationDoesNotSpendThePlannerOrdinal() = runTest {
        val f = Fixture(backgroundScope, blockGui = false, blockPlanner = true)
        try {
            f.coordinator.start(options()); runCurrent()
            assertEquals(1, f.state.guiUsed)
            f.coordinator.takeover(); runCurrent()
            f.coordinator.giveBack(); runCurrent()
            assertEquals(1, f.gateway.plannerPreparations.size)
            assertEquals(0, f.state.plannerUsed)
            assertTrue(f.gateway.plannerRequests.isEmpty())
            f.coordinator.stop(); runCurrent()
            assertEquals(RunState.ENDED, f.state.state)
            f.gateway.plannerReady.complete(Unit); runCurrent()
            assertEquals(0, f.state.plannerUsed)
            assertTrue(f.gateway.plannerRequests.isEmpty())
            assertTrue(f.audit.of("model_call").none { it["role"] == "PLANNER" })
            assertTrue(f.audit.of("error").isEmpty())
            assertFalse(f.phone.captureAllowed)
        } finally { f.close(); runCurrent() }
    }

    private class Fixture(scope: CoroutineScope, blockGui: Boolean, blockPlanner: Boolean = false) {
        val gateway = Gateway(blockGui, blockPlanner)
        val phone = Phone()
        val audit = Audit()
        val coordinator = Coordinator(scope, gateway, phone, audit)
        val state get() = coordinator.snapshot.value
        fun close() {
            gateway.guiReady.complete(Unit)
            gateway.plannerReady.complete(Unit)
            coordinator.stop()
        }
    }

    private class Gateway(private val blockGui: Boolean, private val blockPlanner: Boolean) : ModelGateway {
        val guiReady = CompletableDeferred<Unit>()
        val plannerReady = CompletableDeferred<Unit>()
        val guiPreparations = mutableListOf<GuiContext>()
        val plannerPreparations = mutableListOf<PlannerContext>()
        val guiRequests = mutableListOf<GuiContext>()
        val plannerRequests = mutableListOf<PlannerContext>()
        override suspend fun prepareGui(context: GuiContext) {
            guiPreparations.add(context)
            if (blockGui && guiPreparations.size == 1) withContext(NonCancellable) { guiReady.await() }
        }
        override suspend fun preparePlanner(context: PlannerContext) {
            plannerPreparations.add(context)
            if (blockPlanner) withContext(NonCancellable) { plannerReady.await() }
        }
        override suspend fun gui(context: GuiContext): GuiReply {
            guiRequests.add(context)
            return CompletableDeferred<GuiReply>().await()
        }
        override suspend fun planner(context: PlannerContext): PlannerDecision {
            plannerRequests.add(context)
            return CompletableDeferred<PlannerDecision>().await()
        }
        override fun cancelAll() = Unit
    }

    private class Phone : PhonePort {
        override val connected = true
        override val inputInFlight = false
        var captureAllowed = false
        var observations = 0
        var nativeInputs = 0
        override suspend fun observe(): ScreenFrame {
            check(captureAllowed)
            observations++
            return ScreenFrame("synthetic-$observations", byteArrayOf(observations.toByte()), 1, 1)
        }
        override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
            nativeInputs++
            error("No model action is returned by these fixtures")
        }
        override fun setCaptureEnabled(enabled: Boolean) { captureAllowed = enabled }
        override fun showState(snapshot: RunSnapshot) = Unit
    }

    private class Audit : AuditSink {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        override fun begin(sessionId: String, options: SessionOptions) = Unit
        override fun event(event: String, data: Map<String, Any?>) { events.add(event to data) }
        fun of(name: String) = events.filter { it.first == name }.map { it.second }
    }

    private fun options() = SessionOptions("Synthetic task", "org.synthetic.app", setOf("org.synthetic.app"), true, 30,
        ModelProfile(), ModelProfile(), automaticRecovery = false)
}
