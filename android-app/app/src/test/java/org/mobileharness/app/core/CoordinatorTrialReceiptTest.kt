package org.mobileharness.app.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.measurement.*

/** Real Coordinator association with in-memory ports; no Android, historical scan or remote service. */
@OptIn(ExperimentalCoroutinesApi::class)
class CoordinatorTrialReceiptTest {
    private class ReceiptSink : DeploymentSink {
        lateinit var current: DeploymentSession
        private var time = 0L
        val leases = mutableListOf<DeploymentActionReceipt>()
        override fun onSignal(signal: DeploymentSignal) {
            if (!current.acceptsSignal(signal)) return
            val now = ++time
            current.accept(signal, now, now, now)
            if (signal.point == DeploymentPoint.TASK_TERMINAL) current.finish(++time, time, true, DeploymentEndReason.COMPLETED)
        }
        override fun beginAction(phase: Phase, index: Int): DeploymentActionReceipt? {
            val owner = current
            if (!owner.resourceOpen) return null
            return DeploymentActionReceipt(isCurrent = { current === owner && owner.resourceOpen && !owner.terminalSeen }) { kind, result ->
                onSignal(DeploymentSignal(DeploymentPoint.ACTION_RESULT, role = DeploymentRole.GUI, phase = phase,
                    index = index, actionKind = kind, actionResult = result))
            }.also { leases.add(it) }
        }
    }

    @Suppress("UNCHECKED_CAST") private fun count(receipt: Map<String, Any?>, field: String, key: String) =
        (receipt[field] as Map<String, Int>).getValue(key)

    @Test fun identicalTasksStillHaveIndependentReceiptsAt63_64_65RecordsWithHarnessOnAndOff() = runTest {
        val sink = ReceiptSink()
        val actions = mutableListOf<Pair<String, String>>()
        var begins = 0
        val audit = object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) { begins++ }
            override fun event(event: String, data: Map<String, Any?>) {
                if (event == "action") actions.add(data.getValue("action_type") as String to data.getValue("result") as String)
            }
        }
        val phone = object : PhonePort {
            override val connected = true
            override val inputInFlight = false
            var frames = 0
            override suspend fun observe() = ScreenFrame("FRAME_${++frames}", byteArrayOf(1), 32, 64)
            override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>,
                canDispatch: () -> Boolean): ActionResult {
                assertTrue(canDispatch())
                return ActionResult("completed")
            }
            override fun setCaptureEnabled(enabled: Boolean) = Unit
            override fun showState(snapshot: RunSnapshot) = Unit
        }
        val gateway = object : ModelGateway {
            override suspend fun gui(context: GuiContext): GuiReply = if (context.history.isEmpty())
                GuiReply("OPEN", PhoneAction("launch_app", mapOf("package_name" to "test.target")), "{}")
            else GuiReply("DONE", PhoneAction("finish", mapOf("outcome" to "completed", "message" to "Done")), "{}")
            override suspend fun planner(context: PlannerContext): PlannerDecision = error("No takeover in this fixture")
            override fun cancelAll() = Unit
        }
        val coordinator = Coordinator(backgroundScope, gateway, phone, audit)
        val receipts = mutableListOf<Map<String, Any?>>()
        assertTrue(DeploymentProbe.install(sink))
        try {
            repeat(65) { index ->
                sink.current = DeploymentSession("D1", "RESOURCE")
                coordinator.start(SessionOptions("Same task", "test.target", setOf("test.target"), index % 2 == 0, 2,
                    ModelProfile(id = "GUI"), ModelProfile(id = "PLANNER")))
                runCurrent()
                assertEquals(RunState.ENDED, coordinator.snapshot.value.state)
                assertEquals(2, coordinator.snapshot.value.guiUsed)
                assertEquals(0, coordinator.snapshot.value.plannerUsed)
                val receipt = checkNotNull(sink.current.trialReceipt())
                assertEquals("COMPLETE", receipt["coverage"])
                assertEquals(1, count(receipt, "action_counts", "launch_app"))
                assertEquals(1, count(receipt, "action_counts", "finish"))
                assertEquals(2, count(receipt, "action_result_counts", "completed"))
                receipts.add(receipt)
                // Old native-result callbacks cannot write into the next task or its final report.
                sink.leases.first().record(DeploymentActionKind.TAP, DeploymentActionResult.COMPLETED)
                assertEquals(receipt, sink.current.trialReceipt())
            }
            assertEquals(65, begins)
            assertEquals(List(65) { listOf("launch_app" to "completed", "finish" to "completed") }.flatten(), actions)
            assertEquals(receipts[62], receipts[63]); assertEquals(receipts[63], receipts[64])
        } finally { DeploymentProbe.remove(sink) }
    }
}
