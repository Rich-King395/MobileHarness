package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

class DeploymentTrialReceiptTest {
    private class Driver(mode: String = "RESOURCE") {
        val session = DeploymentSession("D1", mode)
        private var time = 0L
        fun emit(point: DeploymentPoint, index: Int = 0, kind: DeploymentActionKind = DeploymentActionKind.NONE,
            result: DeploymentActionResult = DeploymentActionResult.NONE,
            status: DeploymentCallStatus = DeploymentCallStatus.NONE, state: RunState? = null) {
            val now = ++time
            session.accept(DeploymentSignal(point, role = DeploymentRole.GUI, index = index, harness = true,
                actionKind = kind, actionResult = result, callStatus = status, state = state), now, now, now)
        }
        init { emit(DeploymentPoint.TASK_START) }
        fun call(index: Int, status: DeploymentCallStatus = DeploymentCallStatus.SUCCEEDED) {
            emit(DeploymentPoint.GUI_CALL_BEGIN, index)
            emit(DeploymentPoint.CALL_STATUS, index, status = status)
        }
        fun action(index: Int, kind: DeploymentActionKind, result: DeploymentActionResult = DeploymentActionResult.COMPLETED) =
            emit(DeploymentPoint.ACTION_RESULT, index, kind, result)
        fun seal() {
            emit(DeploymentPoint.TASK_TERMINAL)
            val now = ++time
            session.finish(now, now, true, DeploymentEndReason.COMPLETED)
        }
    }

    @Suppress("UNCHECKED_CAST") private fun counts(receipt: Map<String, Any?>, field: String) = receipt[field] as Map<String, Int>

    @Test fun onlySealedCurrentResourceTrialHasDetachedReceipt() {
        val d = Driver()
        assertNull(d.session.trialReceipt())
        d.call(1); d.action(1, DeploymentActionKind.LAUNCH_APP)
        d.call(2); d.action(2, DeploymentActionKind.FINISH)
        assertNull(d.session.trialReceipt())
        d.seal()
        val receipt = checkNotNull(d.session.trialReceipt())
        assertEquals("0.17.0-TRIAL-RECEIPT", receipt["schema"])
        assertEquals("COMPLETE", receipt["coverage"])
        assertEquals(1, counts(receipt, "action_counts")["launch_app"])
        assertEquals(1, counts(receipt, "action_counts")["finish"])
        assertEquals(2, counts(receipt, "action_result_counts")["completed"])
        assertEquals(2, counts(receipt, "action_counts").values.sum())
        (counts(receipt, "action_counts") as MutableMap)["launch_app"] = 99
        assertEquals(1, counts(checkNotNull(d.session.trialReceipt()), "action_counts")["launch_app"])
    }

    @Test fun failedExchangeMayHaveCompleteKnownEmptyActionWorkload() {
        val d = Driver()
        d.call(1, DeploymentCallStatus.TRANSPORT_ERROR)
        d.emit(DeploymentPoint.RESPONSE_UNAVAILABLE, 1)
        d.seal()
        val receipt = checkNotNull(d.session.trialReceipt())
        assertEquals("COMPLETE", receipt["coverage"])
        assertEquals(0, counts(receipt, "action_counts").values.sum())
        assertEquals(0, counts(receipt, "action_result_counts").values.sum())
    }

    @Test fun missingUnknownOrDuplicateActionDoesNotInventCompleteWorkloadOrAlterRuntimeAccounting() {
        for (variant in listOf("missing", "unknown_kind", "unrepresented_result", "duplicate", "wrong_step")) {
            val d = Driver(); d.call(1)
            when (variant) {
                "unknown_kind" -> d.action(1, DeploymentActionKind.NONE)
                "unrepresented_result" -> d.action(1, DeploymentActionKind.TAP, DeploymentActionResult.NONE)
                "duplicate" -> { d.action(1, DeploymentActionKind.TAP); d.action(1, DeploymentActionKind.FINISH) }
                "wrong_step" -> d.action(99, DeploymentActionKind.TAP)
            }
            d.seal()
            assertEquals(variant, "PARTIAL", d.session.trialReceipt()?.get("coverage"))
            assertEquals(variant, "COMPLETE", d.session.snapshot()["status"])
            assertEquals(variant, 0, d.session.snapshot()["errors"])
            assertEquals(variant, if (variant == "duplicate") 1 else 0,
                counts(checkNotNull(d.session.trialReceipt()), "action_counts").values.sum())
        }
    }

    @Test fun interruptedResourceIsPartialAndLateActionsCannotReopenItOrContaminateNextTrial() {
        val old = Driver(); old.call(1)
        old.emit(DeploymentPoint.STATE, state = RunState.PAUSING)
        val before = old.session.trialReceipt()
        old.action(1, DeploymentActionKind.TAP)
        assertEquals(before, old.session.trialReceipt())
        assertEquals("PARTIAL", before?.get("coverage"))
        val fresh = Driver(); fresh.call(1); fresh.action(1, DeploymentActionKind.FINISH); fresh.seal()
        old.action(1, DeploymentActionKind.LAUNCH_APP)
        assertEquals(0, counts(checkNotNull(fresh.session.trialReceipt()), "action_counts")["launch_app"])
        assertEquals(1, counts(checkNotNull(fresh.session.trialReceipt()), "action_counts")["finish"])
    }

    @Test fun handoffRejectsActionSignalsBeforeAnyExtraClockReadAndHasNoReceipt() {
        val d = Driver("HANDOFF")
        for (state in listOf(null, RunState.MANUAL)) {
            if (state != null) d.emit(DeploymentPoint.STATE, state = state)
            val signal = DeploymentSignal(DeploymentPoint.ACTION_RESULT, role = DeploymentRole.GUI, index = 1,
                actionKind = DeploymentActionKind.TAP, actionResult = DeploymentActionResult.COMPLETED)
            assertFalse(d.session.acceptsSignal(signal))
            d.session.accept(signal, -1, -1, null)
        }
        d.seal()
        assertNull(d.session.trialReceipt())
        assertEquals(0, d.session.snapshot()["errors"])
        assertEquals(emptyList<Any>(), d.session.snapshot()["steps"])
    }

    @Test fun ownerBoundOneShotLeaseRejectsLateOrRepeatedDelivery() {
        val first = Driver(); first.call(1)
        var current = first.session
        val oldLease = DeploymentActionReceipt(isCurrent = { current === first.session && first.session.resourceOpen }) {
                kind, result -> first.action(1, kind, result)
        }
        val fresh = Driver(); fresh.call(1)
        current = fresh.session
        oldLease.record(DeploymentActionKind.TAP, DeploymentActionResult.COMPLETED)
        oldLease.record(DeploymentActionKind.LAUNCH_APP, DeploymentActionResult.COMPLETED)
        val lease = DeploymentActionReceipt { kind, result -> fresh.action(1, kind, result) }
        lease.record(DeploymentActionKind.FINISH, DeploymentActionResult.COMPLETED)
        lease.record(DeploymentActionKind.FINISH, DeploymentActionResult.COMPLETED)
        first.seal(); fresh.seal()
        assertEquals(0, counts(checkNotNull(first.session.trialReceipt()), "action_counts").values.sum())
        assertEquals(1, counts(checkNotNull(fresh.session.trialReceipt()), "action_counts").values.sum())
        assertEquals("COMPLETE", fresh.session.trialReceipt()?.get("coverage"))
    }
}
