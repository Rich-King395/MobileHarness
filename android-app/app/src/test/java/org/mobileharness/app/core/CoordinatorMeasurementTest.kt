package org.mobileharness.app.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.measurement.MeasureStage
import org.mobileharness.app.measurement.MeasurementRecorder
import org.mobileharness.app.measurement.MeasurementSnapshot
import org.mobileharness.app.measurement.PerformanceMarkers
import org.mobileharness.app.measurement.DeploymentProbe
import org.mobileharness.app.measurement.DeploymentPoint
import org.mobileharness.app.measurement.DeploymentRole
import org.mobileharness.app.measurement.DeploymentSignal
import org.mobileharness.app.measurement.DeploymentSink
import org.mobileharness.app.measurement.DeploymentWork
import org.mobileharness.app.measurement.DeploymentWorkKind

/** Synthetic control-path checks; no Android APIs, files, models or native input. */
@OptIn(ExperimentalCoroutinesApi::class)
class CoordinatorMeasurementTest {
    @Test fun measurementsAreTransparentToHarnessFallbackAndSharedBudget() = runTest {
        checkTransparent(harness = true)
    }

    @Test fun measurementsAreTransparentWhenHarnessIsDisabled() = runTest {
        checkTransparent(harness = false)
    }

    @Test fun inactiveDeploymentStopDoesNotAddPhoneStateReads() = runTest {
        assertFalse(DeploymentProbe.isActive)
        val phone = SyntheticPhone()
        val coordinator = Coordinator(backgroundScope, SyntheticGateway(), phone, SyntheticAudit(null))
        coordinator.stop()
        runCurrent()
        assertEquals(RunState.IDLE, coordinator.snapshot.value.state)
        assertEquals(0, phone.inputStateReads)
    }

    @Test fun deploymentHooksPreserveHarnessOnAndOffInformationAndBudget() = runTest {
        for (harness in listOf(false, true)) {
            val expected = exercise(harness, measured = false)
            val sink = DeploymentEvents()
            val actual = exercise(harness, measured = false, deployment = sink)
            assertEquivalent(expected, actual)
            assertTrue(sink.signals.isNotEmpty())
            assertTrue(sink.started > 0)
            assertEquals(sink.started, sink.ended)
            assertEquals(1, sink.signals.count { it.point == DeploymentPoint.RETURN_RESOURCE_BEGIN })
            assertEquals(2, sink.signals.count { it.point == DeploymentPoint.GUI_REQUEST_READY })
        }
    }

    @Test fun failingDeploymentObserverCannotChangeControlOrModelFlow() = runTest {
        val expected = exercise(harness = true, measured = false)
        val sink = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) { throw IllegalStateException("SYNTHETIC_PROBE_FAILURE") }
            override fun beginWork(kind: DeploymentWorkKind): DeploymentWork? = throw IllegalStateException("SYNTHETIC_PROBE_FAILURE")
        }
        val actual = exercise(harness = true, measured = false, deployment = sink)
        assertEquivalent(expected, actual)
    }

    @Test fun deploymentWaitPrefetchKeepsActualObservationsAndExactlyOnePreSegmentPerCall() = runTest {
        val baseline = exerciseWait(null)
        val sink = DeploymentEvents()
        val measured = exerciseWait(sink)
        assertEquivalent(baseline, measured)
        assertEquals(RunState.ENDED, measured.finalState.state)
        assertEquals(2, measured.finalState.guiUsed)
        assertEquals(2, measured.observations)
        assertEquals(listOf(1, 2), sink.signals.filter { it.point == DeploymentPoint.GUI_PRE_BEGIN }.map { it.index })
        assertEquals(listOf(1, 2), sink.signals.filter { it.point == DeploymentPoint.GUI_PRE_END }.map { it.index })
        assertEquals(sink.started, sink.ended)
    }

    @Test fun observationFailuresClosePreparationBeforeBackoffIncludingWaitPrefetch() = runTest {
        for (prefetch in listOf(false, true)) {
            val sink = DeploymentEvents()
            assertTrue(DeploymentProbe.install(sink))
            try {
                var observations = 0
                val failureObservation = if (prefetch) 2 else 1
                val phone = SyntheticPhone {
                    observations++
                    if (observations == failureObservation) throw RunFailure("DEVICE", "SCREENSHOT_FAILED")
                }
                var calls = 0
                val gateway = object : ModelGateway {
                    override suspend fun gui(context: GuiContext): GuiReply {
                        calls++
                        return if (prefetch && calls == 1) waitReply() else finishReply()
                    }
                    override suspend fun planner(context: PlannerContext): PlannerDecision = error("No planner expected")
                    override fun cancelAll() = Unit
                }
                val coordinator = Coordinator(backgroundScope, gateway, phone, SyntheticAudit(null))
                coordinator.start(options(false).copy(automaticRecovery = true))
                runCurrent()
                if (prefetch) { advanceTimeBy(100); runCurrent() }
                val failedIndex = if (prefetch) 2 else 1
                assertEquals(failedIndex, sink.signals.last { it.point == DeploymentPoint.GUI_PRE_END }.index)
                assertEquals(failedIndex - 1, coordinator.snapshot.value.guiUsed)
                val beginsBeforeRetry = sink.signals.count { it.point == DeploymentPoint.GUI_PRE_BEGIN }
                advanceTimeBy(999); runCurrent()
                assertEquals(beginsBeforeRetry, sink.signals.count { it.point == DeploymentPoint.GUI_PRE_BEGIN })
                advanceTimeBy(1); runCurrent()
                assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
                assertEquals(failedIndex, coordinator.snapshot.value.guiUsed)
                assertEquals(if (prefetch) 3 else 2, phone.observations)
                val expected = if (prefetch) listOf(1, 2, 2) else listOf(1, 1)
                assertEquals(expected, sink.signals.filter { it.point == DeploymentPoint.GUI_PRE_BEGIN }.map { it.index })
                assertEquals(expected, sink.signals.filter { it.point == DeploymentPoint.GUI_PRE_END }.map { it.index })
                assertEquals(sink.started, sink.ended)
            } finally { DeploymentProbe.remove(sink) }
        }
    }

    @Test fun guiPreparationFailureClosesBeforeRetryWithoutChargingTheFailedPreparation() = runTest {
        val sink = DeploymentEvents()
        assertTrue(DeploymentProbe.install(sink))
        try {
            var preparations = 0
            var calls = 0
            val gateway = object : ModelGateway {
                override suspend fun prepareGui(context: GuiContext) {
                    if (++preparations == 1) throw RunFailure("DEVICE", "SCREENSHOT_FAILED")
                }
                override suspend fun gui(context: GuiContext): GuiReply { calls++; return finishReply() }
                override suspend fun planner(context: PlannerContext): PlannerDecision = error("No planner expected")
                override fun cancelAll() = Unit
            }
            val coordinator = Coordinator(backgroundScope, gateway, SyntheticPhone(), SyntheticAudit(null))
            coordinator.start(options(false).copy(automaticRecovery = true))
            runCurrent()
            assertEquals(0, calls)
            assertEquals(0, coordinator.snapshot.value.guiUsed)
            assertEquals(listOf(1), sink.signals.filter { it.point == DeploymentPoint.GUI_PRE_END }.map { it.index })
            assertTrue(sink.signals.none { it.point == DeploymentPoint.GUI_REQUEST_READY })
            advanceTimeBy(1000); runCurrent()
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
            assertEquals(1, calls)
            assertEquals(1, coordinator.snapshot.value.guiUsed)
            assertEquals(listOf(1, 1), sink.signals.filter { it.point == DeploymentPoint.GUI_PRE_END }.map { it.index })
            assertEquals(1, sink.signals.count { it.point == DeploymentPoint.GUI_REQUEST_READY })
            assertEquals(sink.started, sink.ended)
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun plannerPreparationFailureClosesBeforeRetryAndPreservesPlannerOrdinal() = runTest {
        val sink = DeploymentEvents()
        assertTrue(DeploymentProbe.install(sink))
        try {
            var guiCalls = 0
            var plannerPreparations = 0
            var plannerCalls = 0
            val gateway = object : ModelGateway {
                override suspend fun gui(context: GuiContext): GuiReply {
                    guiCalls++
                    return if (guiCalls == 1) CompletableDeferred<GuiReply>().await() else finishReply()
                }
                override suspend fun preparePlanner(context: PlannerContext) {
                    if (++plannerPreparations == 1) throw RunFailure("DEVICE", "SCREENSHOT_FAILED")
                }
                override suspend fun planner(context: PlannerContext): PlannerDecision {
                    plannerCalls++
                    return PlannerDecision("INCOMPLETE", "FALLBACK", "SYNTHETIC_ORIGINAL_OBJECTIVE", emptyList())
                }
                override fun cancelAll() = Unit
            }
            val coordinator = Coordinator(backgroundScope, gateway, SyntheticPhone(), SyntheticAudit(null))
            coordinator.start(options(true).copy(automaticRecovery = true))
            runCurrent()
            coordinator.takeover(); runCurrent()
            coordinator.giveBack(); runCurrent()
            assertEquals(0, plannerCalls)
            assertEquals(0, coordinator.snapshot.value.plannerUsed)
            assertEquals(listOf(1), sink.signals.filter { it.point == DeploymentPoint.PLANNER_PRE_END }.map { it.index })
            advanceTimeBy(1000); runCurrent()
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
            assertEquals(1, plannerCalls)
            assertEquals(1, coordinator.snapshot.value.plannerUsed)
            assertEquals(listOf(1, 1), sink.signals.filter { it.point == DeploymentPoint.PLANNER_PRE_END }.map { it.index })
            assertEquals(sink.started, sink.ended)
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun takeoverRejectsLatePreparationEndAndLateModelCall() = runTest {
        val sink = DeploymentEvents()
        assertTrue(DeploymentProbe.install(sink))
        try {
            val prepared = CompletableDeferred<Unit>()
            var calls = 0
            val gateway = object : ModelGateway {
                override suspend fun prepareGui(context: GuiContext) = withContext(NonCancellable) { prepared.await() }
                override suspend fun gui(context: GuiContext): GuiReply { calls++; return finishReply() }
                override suspend fun planner(context: PlannerContext): PlannerDecision = error("No planner expected")
                override fun cancelAll() = Unit
            }
            val coordinator = Coordinator(backgroundScope, gateway, SyntheticPhone(), SyntheticAudit(null))
            coordinator.start(options(false))
            runCurrent()
            coordinator.takeover(); runCurrent()
            assertEquals(RunState.MANUAL, coordinator.snapshot.value.state)
            val countAtManual = sink.signals.size
            prepared.complete(Unit); runCurrent()
            assertEquals(countAtManual, sink.signals.size)
            assertTrue(sink.signals.none { it.point == DeploymentPoint.GUI_PRE_END })
            assertEquals(0, calls)
            assertEquals(0, coordinator.snapshot.value.guiUsed)
            assertEquals(sink.started, sink.ended)
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun returnResourceBeginSeesCommittedNonManualStateBeforeTheFirstReturnedObservation() = runTest {
        lateinit var coordinator: Coordinator
        val returnStates = mutableListOf<Pair<DeploymentPoint, RunState>>()
        val events = mutableListOf<DeploymentSignal>()
        val sink = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) {
                events.add(signal)
                if (signal.point in setOf(DeploymentPoint.RETURN_ACCEPTED, DeploymentPoint.RETURN_RESOURCE_BEGIN))
                    returnStates.add(signal.point to coordinator.snapshot.value.state)
            }
        }
        var observations = 0
        val phone = SyntheticPhone {
            if (++observations == 2) {
                assertEquals(RunState.PREPARING, coordinator.snapshot.value.state)
                assertEquals(DeploymentPoint.RETURN_RESOURCE_BEGIN, events.last().point)
                assertEquals(1, events.last().index)
                assertFalse(events.last().harness)
            }
        }
        assertTrue(DeploymentProbe.install(sink))
        try {
            coordinator = Coordinator(backgroundScope, SyntheticGateway(), phone, SyntheticAudit(null))
            coordinator.start(options(false)); runCurrent()
            coordinator.takeover(); runCurrent()
            assertEquals(RunState.MANUAL, coordinator.snapshot.value.state)
            assertTrue(returnStates.isEmpty())
            coordinator.giveBack(); runCurrent()
            assertEquals(listOf(
                DeploymentPoint.RETURN_ACCEPTED to RunState.MANUAL,
                DeploymentPoint.RETURN_RESOURCE_BEGIN to RunState.PREPARING,
            ), returnStates)
            assertEquals(2, observations)
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun plannerDirectFinishHasItsOwnEndpointAndDoesNotInventAnExecutionRequest() = runTest {
        val sink = DeploymentEvents()
        var guiCalls = 0
        val gateway = object : ModelGateway {
            override suspend fun gui(context: GuiContext): GuiReply {
                guiCalls++
                if (guiCalls == 1) return CompletableDeferred<GuiReply>().await()
                assertEquals(Phase.VERIFY, context.phase)
                return finishReply()
            }
            override suspend fun planner(context: PlannerContext): PlannerDecision =
                if (context.callIndex == 1) PlannerDecision("INCOMPLETE", "VERIFY", "SYNTHETIC_CHECK", listOf("SYNTHETIC_VISIBLE"))
                else PlannerDecision("COMPLETE", "FINISH", "", emptyList())
            override fun cancelAll() = Unit
        }
        assertTrue(DeploymentProbe.install(sink))
        try {
            val coordinator = Coordinator(backgroundScope, gateway, SyntheticPhone(), SyntheticAudit(null))
            coordinator.start(options(true)); runCurrent()
            coordinator.takeover(); runCurrent()
            coordinator.giveBack(); runCurrent()
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
            assertEquals(2, guiCalls)
            assertEquals(2, coordinator.snapshot.value.guiUsed)
            assertEquals(2, coordinator.snapshot.value.plannerUsed)
            val ready = sink.signals.filter { it.point == DeploymentPoint.GUI_REQUEST_READY }
            assertEquals(listOf(Phase.ORIGINAL, Phase.VERIFY), ready.map { it.phase })
            val finish = sink.signals.single { it.point == DeploymentPoint.PLANNER_FINISH }
            assertEquals(2, finish.index)
            assertEquals(DeploymentRole.PLANNER, finish.role)
            assertTrue(sink.signals.indexOf(finish) < sink.signals.indexOfFirst { it.point == DeploymentPoint.TASK_TERMINAL })
            assertEquals(sink.started, sink.ended)
        } finally { DeploymentProbe.remove(sink) }
    }

    private fun TestScope.exerciseWait(sink: DeploymentEvents?): Outcome {
        if (sink != null) assertTrue(DeploymentProbe.install(sink))
        try {
            val contexts = mutableListOf<GuiContext>()
            val phone = SyntheticPhone {
                if (sink != null) assertEquals(DeploymentPoint.GUI_PRE_BEGIN, sink.signals.last().point)
            }
            val gateway = object : ModelGateway {
                override suspend fun gui(context: GuiContext): GuiReply {
                    contexts.add(context)
                    return if (contexts.size == 1) GuiReply("SYNTHETIC_WAIT", PhoneAction("wait", mapOf("duration_ms" to 100)), "{}")
                    else GuiReply("SYNTHETIC_FINISH", PhoneAction("finish", mapOf("outcome" to "completed", "message" to "SYNTHETIC_REPORT")), "{}")
                }
                override suspend fun planner(context: PlannerContext): PlannerDecision = error("No planner expected")
                override fun cancelAll() = Unit
            }
            val audit = SyntheticAudit(null)
            val coordinator = Coordinator(backgroundScope, gateway, phone, audit)
            coordinator.start(options(false))
            runCurrent()
            advanceTimeBy(100)
            runCurrent()
            return Outcome(coordinator.snapshot.value.copy(sessionId = ""), contexts.map(::guiProjection), emptyList(),
                audit.events.toList(), phone.observations, phone.nativeInputs, 0, null)
        } finally { if (sink != null) DeploymentProbe.remove(sink) }
    }

    private fun assertEquivalent(expected: Outcome, actual: Outcome) {
        assertEquals(expected.finalState, actual.finalState)
        assertEquals(expected.guiContexts, actual.guiContexts)
        assertEquals(expected.plannerContexts, actual.plannerContexts)
        assertEquals(expected.audit, actual.audit)
        assertEquals(expected.observations, actual.observations)
        assertEquals(expected.guiCancellations, actual.guiCancellations)
        assertEquals(expected.nativeInputs, actual.nativeInputs)
    }

    private class DeploymentEvents : DeploymentSink {
        val signals = mutableListOf<DeploymentSignal>()
        var started = 0
        var ended = 0
        override fun onSignal(signal: DeploymentSignal) { signals.add(signal) }
        override fun beginWork(kind: DeploymentWorkKind): DeploymentWork {
            started++
            return DeploymentWork { ended++ }
        }
    }

    private fun TestScope.checkTransparent(harness: Boolean) {
        val baseline = exercise(harness, measured = false)
        val observed = exercise(harness, measured = true)
        assertEquals(baseline.finalState, observed.finalState)
        assertEquals(baseline.guiContexts, observed.guiContexts)
        assertEquals(baseline.plannerContexts, observed.plannerContexts)
        assertEquals(baseline.audit, observed.audit)
        assertEquals(baseline.observations, observed.observations)
        assertEquals(baseline.guiCancellations, observed.guiCancellations)
        assertEquals(0, baseline.nativeInputs)
        assertEquals(0, observed.nativeInputs)
        assertEquals(RunState.ENDED, observed.finalState.state)
        assertEquals(2, observed.finalState.guiUsed)
        assertEquals(if (harness) 1 else 0, observed.finalState.plannerUsed)
        assertEquals(6, observed.finalState.budget)
        assertTrue(observed.finalState.handoffUsed)
        assertEquals(2, observed.observations)
        assertEquals(1, observed.guiCancellations)
        assertEquals(listOf(emptyList<Turn>(), emptyList()), observed.guiContexts.map { it.history })
        assertEquals(listOf(null, 0), observed.guiContexts.map { it.returnNoticeIndex })
        assertTrue(observed.guiContexts.all { it.phase == Phase.ORIGINAL && it.objective.isEmpty() })

        val measurement = observed.measurement!!
        assertEquals(0, measurement.dropped)
        assertEquals(0, measurement.incomplete)
        assertEquals(0, measurement.errors)
        val stages = measurement.records.map { it.stage }
        assertEquals(listOf(
            // Starting a session also invalidates a generation. Do not mistake
            // this earlier gate for the takeover gate after CONTROL_HANDLER.
            MeasureStage.DISPATCH_GATE,
            MeasureStage.CONTROL_HANDLER,
            MeasureStage.DISPATCH_GATE,
            MeasureStage.MANUAL_GRANTED,
            MeasureStage.RETURN_ACCEPTED,
            MeasureStage.RETURN_CAPTURE_OPEN,
            MeasureStage.RETURN_FRAME_READY,
            MeasureStage.DISPATCH_GATE,
        ), stages)
        assertTrue(measurement.records.zipWithNext().all { (a, b) ->
            a.seq < b.seq && a.endOffsetNs <= b.startOffsetNs
        })
        assertFalse(stages.contains(MeasureStage.CONTROL_INPUT))
        assertFalse(stages.contains(MeasureStage.NATIVE_TERMINAL))
        assertFalse(stages.contains(MeasureStage.FIRST_DISPATCH))
        assertNull(baseline.measurement)
    }

    private fun TestScope.exercise(harness: Boolean, measured: Boolean, deployment: DeploymentSink? = null): Outcome {
        val recorder = if (measured) MeasurementRecorder() else null
        if (recorder != null) assertTrue(PerformanceMarkers.install(recorder))
        if (deployment != null) assertTrue(DeploymentProbe.install(deployment))
        try {
            val phone = SyntheticPhone()
            val gateway = SyntheticGateway()
            val audit = SyntheticAudit(recorder)
            val coordinator = Coordinator(backgroundScope, gateway, phone, audit)
            coordinator.start(options(harness))
            runCurrent()
            assertEquals(RunState.AUTO, coordinator.snapshot.value.state)
            assertEquals(1, gateway.guiContexts.size)
            assertEquals(1, phone.observations)
            coordinator.takeover()
            runCurrent()
            assertEquals(RunState.MANUAL, coordinator.snapshot.value.state)
            assertFalse(phone.captureAllowed)
            val observationsAtManual = phone.observations
            val markersAtManual = recorder?.snapshot()?.records?.size
            // A real human is never simulated through capture or native input.
            // Advancing the scheduler verifies the idle manual interval itself.
            advanceTimeBy(750)
            runCurrent()
            assertEquals(observationsAtManual, phone.observations)
            assertEquals(markersAtManual, recorder?.snapshot()?.records?.size)
            assertEquals(0, phone.nativeInputs)
            coordinator.giveBack()
            runCurrent()
            assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
            assertFalse(phone.captureAllowed)
            assertEquals(0, phone.observationsDuringManual)
            assertNull(phone.configured)
            return Outcome(
                finalState = coordinator.snapshot.value.copy(sessionId = ""),
                guiContexts = gateway.guiContexts.map(::guiProjection),
                plannerContexts = gateway.plannerContexts.map(::plannerProjection),
                audit = audit.events.toList(), observations = phone.observations,
                nativeInputs = phone.nativeInputs, guiCancellations = gateway.guiCancellations,
                measurement = recorder?.snapshot(),
            )
        } finally {
            if (recorder != null) PerformanceMarkers.remove(recorder)
            if (deployment != null) DeploymentProbe.remove(deployment)
        }
    }

    private data class Outcome(
        val finalState: RunSnapshot,
        val guiContexts: List<GuiProjection>,
        val plannerContexts: List<PlannerProjection>,
        val audit: List<Pair<String, Map<String, Any?>>>,
        val observations: Int,
        val nativeInputs: Int,
        val guiCancellations: Int,
        val measurement: MeasurementSnapshot?,
    )

    private data class FrameProjection(val id: String, val png: List<Byte>, val width: Int, val height: Int)
    private data class GuiProjection(
        val options: SessionOptions, val phase: Phase, val objective: String,
        val conditions: List<String>, val history: List<Turn>, val frame: FrameProjection,
        val returnNoticeIndex: Int?,
    )
    private data class PlannerProjection(
        val options: SessionOptions, val callIndex: Int, val completedActions: List<Turn>,
        val frames: List<FrameProjection>, val currentFrameId: String, val preHandoffFrameId: String?,
        val checkObjective: String, val checkConditions: List<String>, val checkReport: String,
        val verificationFailed: Boolean,
    )

    private class SyntheticGateway : ModelGateway {
        val guiContexts = mutableListOf<GuiContext>()
        val plannerContexts = mutableListOf<PlannerContext>()
        private val initialReply = CompletableDeferred<GuiReply>()
        var guiCancellations = 0
        override suspend fun gui(context: GuiContext): GuiReply {
            guiContexts.add(context)
            if (guiContexts.size == 1) {
                try { return initialReply.await() }
                catch (cancelled: CancellationException) { guiCancellations++; throw cancelled }
            }
            return GuiReply("SYNTHETIC_FINISH", PhoneAction("finish", mapOf(
                "outcome" to "completed", "message" to "SYNTHETIC_REPORT")), "{}")
        }
        override suspend fun planner(context: PlannerContext): PlannerDecision {
            plannerContexts.add(context)
            return PlannerDecision("INCOMPLETE", "FALLBACK", "SYNTHETIC_ORIGINAL_OBJECTIVE", emptyList())
        }
        override fun cancelAll() = Unit
    }

    private class SyntheticPhone(private val onObserve: (() -> Unit)? = null) : PhonePort {
        override val connected = true
        var inputStateReads = 0
        override val inputInFlight: Boolean get() { inputStateReads++; return false }
        var captureAllowed = false
        var observations = 0
        var observationsDuringManual = 0
        var nativeInputs = 0
        var configured: SessionOptions? = null
        private var state = RunState.IDLE
        override fun configureSession(options: SessionOptions?) { configured = options }
        override suspend fun observe(): ScreenFrame {
            if (state == RunState.MANUAL) observationsDuringManual++
            check(captureAllowed && configured != null)
            observations++
            onObserve?.invoke()
            return ScreenFrame("SYNTHETIC_FRAME_$observations", byteArrayOf(observations.toByte()), 32, 64)
        }
        override suspend fun perform(action: PhoneAction, frame: ScreenFrame,
            allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult {
            nativeInputs++
            error("This synthetic fixture must never submit native input")
        }
        override fun setCaptureEnabled(enabled: Boolean) { captureAllowed = enabled }
        override fun showState(snapshot: RunSnapshot) { state = snapshot.state }
    }

    private class SyntheticAudit(private val recorder: MeasurementRecorder?) : AuditSink {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        override fun begin(sessionId: String, options: SessionOptions) = Unit
        override fun event(event: String, data: Map<String, Any?>) {
            // Existing wall-clock call duration is intentionally not compared;
            // all original control, budget and terminal metadata must agree.
            events.add(event to data.filterKeys { it != "duration_ms" })
            if (recorder == null || event != "control") return
            val expected = when (data["transition"]) {
                "takeover_requested" -> MeasureStage.CONTROL_HANDLER
                "manual_granted" -> MeasureStage.MANUAL_GRANTED
                "return_requested" -> MeasureStage.RETURN_ACCEPTED
                "return_committed" -> MeasureStage.RETURN_FRAME_READY
                else -> return
            }
            assertEquals(expected, recorder.snapshot().records.last().stage)
        }
    }

    private companion object {
        fun finishReply() = GuiReply("SYNTHETIC_FINISH", PhoneAction("finish", mapOf(
            "outcome" to "completed", "message" to "SYNTHETIC_REPORT")), "{}")
        fun waitReply() = GuiReply("SYNTHETIC_WAIT", PhoneAction("wait", mapOf("duration_ms" to 100)), "{}")
        fun options(harness: Boolean) = SessionOptions(
            task = "SYNTHETIC_TASK", initialPackage = "SYNTHETIC_PACKAGE",
            authorizedPackages = setOf("SYNTHETIC_PACKAGE"), harness = harness, budget = 6,
            gui = ModelProfile(id = "SYNTHETIC_GUI"), planner = ModelProfile(id = "SYNTHETIC_PLANNER"),
        )
        fun frameProjection(frame: ScreenFrame) = FrameProjection(frame.id, frame.png.toList(), frame.width, frame.height)
        fun guiProjection(context: GuiContext) = GuiProjection(context.options, context.phase, context.objective,
            context.conditions, context.history, frameProjection(context.frame), context.returnNoticeIndex)
        fun plannerProjection(context: PlannerContext) = PlannerProjection(context.options, context.callIndex,
            context.completedActions, context.frames.map(::frameProjection), context.currentFrameId, context.preHandoffFrameId,
            context.checkObjective, context.checkConditions, context.checkReport, context.verificationFailed)
    }
}
