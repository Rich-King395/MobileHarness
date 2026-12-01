package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

class DeploymentSessionTest {
    private fun accept(session: DeploymentSession, point: DeploymentPoint, time: Long, cpu: Long? = time,
        role: DeploymentRole = DeploymentRole.NONE, phase: Phase = Phase.ORIGINAL, index: Int = 0,
        control: DeploymentControl = DeploymentControl.NONE, source: DeploymentSource = DeploymentSource.INTERNAL,
        input: Long? = null, pending: Boolean = false, native: Boolean = false, state: RunState? = null,
    ) = session.accept(DeploymentSignal(point, role, phase, index, control, source, input, pending, native,
        harness = true, state = state), time, time, cpu)

    @Suppress("UNCHECKED_CAST")
    private fun rows(value: Map<String, Any?>, name: String) = value[name] as List<Map<String, Any?>>

    @Test fun configurationUsesOnlyNonidentifyingSlotsAndKnownModes() {
        for ((slot, mode) in listOf("Pixel4" to "RESOURCE", "D5" to "HANDOFF", "D1" to "OTHER")) {
            assertThrows(IllegalArgumentException::class.java) { DeploymentSession(slot, mode) }
        }
    }

    @Test fun normalCpuCountsWholeEpisodeWhileKnownLocalIntervalsExcludeExchangeWait() {
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.SUBMIT, 100, 10)
        accept(s, DeploymentPoint.TASK_START, 110, 11)
        accept(s, DeploymentPoint.GUI_PRE_BEGIN, 120, 12, index = 1)
        accept(s, DeploymentPoint.GUI_PRE_END, 220, 20, index = 1)
        accept(s, DeploymentPoint.GUI_CALL_BEGIN, 230, 21, index = 1)
        s.sampleRss(1000, 240); s.sampleRss(1500, 300); s.sampleRss(1200, 400)
        accept(s, DeploymentPoint.RESPONSE_BYTES_READY, 1000, 30, role = DeploymentRole.GUI)
        accept(s, DeploymentPoint.RESPONSE_LOCAL_END, 1100, 35, role = DeploymentRole.GUI)
        accept(s, DeploymentPoint.GUI_CALL_END, 1200, 36, index = 1)
        accept(s, DeploymentPoint.GUI_LOCAL_END, 1250, 37, index = 1)
        s.addLocalInterval(130, 200) // Child inside the pre span must not double count.
        accept(s, DeploymentPoint.TASK_TERMINAL, 1300, 38)
        assertFalse(s.isFinal); assertTrue(s.terminalSeen)
        s.finish(1400, 40, true, DeploymentEndReason.COMPLETED)
        val value = s.snapshot()
        assertEquals("COMPLETE", value["status"])
        assertEquals(30L, value["cpu_ms"])
        assertEquals(30.0, value["cpu_ms_per_gui"])
        assertEquals(260L, value["local_known_ns"])
        assertEquals(1500L, value["rss_peak_kb"])
        assertEquals(3, value["rss_samples"])
        val row = rows(value, "steps").single()
        assertEquals(100L, row["pre_ns"])
        assertEquals(100L, row["response_ns"])
        assertEquals(50L, row["validation_ns"])
        assertFalse(value.containsKey("start_ns")); assertFalse(value.containsKey("cpu_begin"))
    }

    @Test fun plannerResponseBindsToActualCallPhaseAndNeverDividesByGuiCount() {
        val s = DeploymentSession("D2", "RESOURCE")
        accept(s, DeploymentPoint.TASK_START, 10, 1)
        accept(s, DeploymentPoint.PLANNER_PRE_BEGIN, 20, 2, phase = Phase.RECOVERY, index = 2)
        accept(s, DeploymentPoint.PLANNER_PRE_END, 30, 3, phase = Phase.RECOVERY, index = 2)
        accept(s, DeploymentPoint.PLANNER_CALL_BEGIN, 40, 4, phase = Phase.RECOVERY, index = 2)
        accept(s, DeploymentPoint.RESPONSE_BYTES_READY, 60, 6, role = DeploymentRole.PLANNER, index = 2)
        accept(s, DeploymentPoint.RESPONSE_LOCAL_END, 70, 7, role = DeploymentRole.PLANNER, index = 2)
        accept(s, DeploymentPoint.PLANNER_CALL_END, 80, 8, phase = Phase.RECOVERY, index = 2)
        accept(s, DeploymentPoint.PLANNER_LOCAL_END, 90, 9, phase = Phase.RECOVERY, index = 2)
        accept(s, DeploymentPoint.TASK_TERMINAL, 100, 10)
        s.finish(110, 11, true, DeploymentEndReason.COMPLETED)
        val value = s.snapshot()
        assertEquals("COMPLETE", value["status"])
        assertEquals(1, value["planner_attempts"])
        assertNull(value["cpu_ms_per_gui"]); assertNull(value["local_ns_per_gui"])
        assertEquals("RECOVERY", rows(value, "steps").single()["phase"])
        assertEquals(10L, rows(value, "steps").single()["response_ns"])
    }

    @Test fun localKnownCostUnionsParentChildrenAndParallelRegions() {
        assertEquals(50L, DeploymentSession.unionDuration(listOf(10L to 30L, 20L to 40L,
            40L to 50L, 100L to 110L, 20L to 25L)))
        assertEquals(0L, DeploymentSession.unionDuration(emptyList()))
    }

    @Test fun handoffMeasuresSafeGrantIncludingPendingCoordinatorAfterNativeAlreadyEnded() {
        val s = DeploymentSession("D3", "HANDOFF")
        accept(s, DeploymentPoint.TASK_START, 1000, 500)
        accept(s, DeploymentPoint.NATIVE_TERMINAL, 1100, 600)
        accept(s, DeploymentPoint.CONTROL_INPUT, 1202, 700, control = DeploymentControl.TAKEOVER,
            source = DeploymentSource.OVERLAY, input = 1200)
        accept(s, DeploymentPoint.CONTROL_HANDLER, 1203, 800, control = DeploymentControl.TAKEOVER,
            pending = true, native = false)
        accept(s, DeploymentPoint.DISPATCH_GATE, 1205, 900, pending = true, native = false)
        accept(s, DeploymentPoint.STATE, 1210, 1000, state = RunState.MANUAL)
        accept(s, DeploymentPoint.MANUAL_GRANTED, 1211, 1100)
        val row = rows(s.snapshot(), "controls").single()
        assertEquals("GRANTED", row["status"])
        assertEquals(11L, row["entry_to_manual_ms"])
        assertEquals(3L, row["entry_to_handler_ms"])
        assertEquals(2L, row["handler_to_gate_ms"])
        assertEquals(6L, row["gate_to_manual_ms"])
        assertEquals(111L, row["native_to_manual_ms"])
        assertEquals(true, row["pending_input_at_gate"])
        assertEquals(false, row["native_input_at_gate"])
        assertNull(s.snapshot()["cpu_ms"])
        assertNull(s.snapshot()["rss_peak_kb"])
        assertNull(s.snapshot()["local_known_ns"])
    }

    @Test fun handoffModeIgnoresAllBusinessAndManualResourcesEvenOnReturn() {
        val s = DeploymentSession("D4", "HANDOFF")
        accept(s, DeploymentPoint.TASK_START, 10)
        accept(s, DeploymentPoint.GUI_CALL_BEGIN, 100, index = 1)
        s.sampleRss(99999, 101)
        accept(s, DeploymentPoint.CONTROL_HANDLER, 110, control = DeploymentControl.TAKEOVER)
        accept(s, DeploymentPoint.DISPATCH_GATE, 120)
        accept(s, DeploymentPoint.MANUAL_GRANTED, 130)
        assertFalse(s.acceptsSignal(DeploymentSignal(DeploymentPoint.GUI_PRE_BEGIN)))
        accept(s, DeploymentPoint.GUI_PRE_BEGIN, -99, 100000) // No clock validity work for forbidden data.
        accept(s, DeploymentPoint.NATIVE_TERMINAL, -999, 100000)
        s.sampleRss(999999, 200)
        accept(s, DeploymentPoint.CONTROL_INPUT, 1000, control = DeploymentControl.RETURN,
            source = DeploymentSource.OVERLAY, input = 999)
        accept(s, DeploymentPoint.CONTROL_HANDLER, 1001, control = DeploymentControl.RETURN)
        accept(s, DeploymentPoint.RETURN_ACCEPTED, 1002)
        accept(s, DeploymentPoint.RETURN_FRAME_READY, 1100)
        accept(s, DeploymentPoint.GUI_PRE_BEGIN, 1200, index = 2)
        accept(s, DeploymentPoint.TASK_TERMINAL, 1300)
        s.finish(1400, 999999, true, DeploymentEndReason.COMPLETED)
        val value = s.snapshot()
        assertEquals("COMPLETE", value["status"])
        assertEquals(0, value["errors"])
        assertNull(value["gui_attempts"])
        assertNull(value["planner_attempts"])
        assertNull(value["owners_retired"])
        assertEquals("OWN_CONTROL_EVENTS_ONLY", value["scope"])
        assertEquals(0, value["rss_samples"])
        assertEquals(98L, rows(value, "controls").last()["return_to_frame_ms"])
        assertNull(value["cpu_ms"]); assertNull(value["local_known_ns"])
    }

    @Test fun priorNativeTerminalCannotBeBorrowedForNewPredispatchOutstandingInput() {
        val s = DeploymentSession("D1", "HANDOFF")
        accept(s, DeploymentPoint.TASK_START, 10)
        accept(s, DeploymentPoint.INPUT_BEGIN, 20, index = 1)
        accept(s, DeploymentPoint.NATIVE_TERMINAL, 30)
        accept(s, DeploymentPoint.INPUT_BEGIN, 40, index = 2)
        accept(s, DeploymentPoint.CONTROL_INPUT, 50, control = DeploymentControl.TAKEOVER,
            source = DeploymentSource.OVERLAY, input = 49)
        accept(s, DeploymentPoint.CONTROL_HANDLER, 51, control = DeploymentControl.TAKEOVER,
            pending = true, native = false)
        accept(s, DeploymentPoint.DISPATCH_GATE, 52, pending = true, native = false)
        accept(s, DeploymentPoint.MANUAL_GRANTED, 60)
        val row = rows(s.snapshot(), "controls").single()
        assertEquals(true, row["pending_input_at_gate"])
        assertEquals(11L, row["entry_to_manual_ms"])
        assertNull(row["native_to_manual_ms"])
    }

    @Test fun resourceInterruptSealsBeforeManualAndCannotBackfillCpuOrRss() {
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.TASK_START, 10, 100)
        accept(s, DeploymentPoint.GUI_PRE_BEGIN, 20, 101, index = 1)
        s.sampleRss(1234, 25)
        accept(s, DeploymentPoint.CONTROL_INPUT, 30, 105, control = DeploymentControl.TAKEOVER,
            source = DeploymentSource.OVERLAY, input = 29)
        assertTrue(s.isFinal); assertFalse(s.resourceOpen)
        val frozen = s.snapshot()
        accept(s, DeploymentPoint.STATE, 10000, 50000, state = RunState.MANUAL)
        accept(s, DeploymentPoint.RETURN_ACCEPTED, 20000, 90000)
        s.sampleRss(99999, 30000)
        s.finish(40000, 1000000, true, DeploymentEndReason.COMPLETED)
        assertEquals(frozen, s.snapshot())
        assertEquals(5L, frozen["cpu_ms"])
        assertEquals("CENSORED", frozen["status"])
        assertEquals(1, frozen["incomplete_local_spans"])
    }

    @Test fun internalAndNotificationEntrypointsDoNotInventRawTouchTimes() {
        val s = DeploymentSession("D1", "HANDOFF")
        accept(s, DeploymentPoint.TASK_START, 10)
        accept(s, DeploymentPoint.CONTROL_HANDLER, 20, control = DeploymentControl.TAKEOVER)
        accept(s, DeploymentPoint.DISPATCH_GATE, 21)
        accept(s, DeploymentPoint.MANUAL_GRANTED, 23)
        val row = rows(s.snapshot(), "controls").single()
        assertEquals("INTERNAL", row["source"])
        assertNull(row["entry_to_manual_ms"])
        assertEquals(3L, row["handler_to_manual_ms"])
        assertNull(row["native_to_manual_ms"])
    }

    @Test fun terminalStateAloneOrUnretiredOwnersCannotClaimCompleteCpu() {
        for ((terminal, retired) in listOf(false to true, true to false)) {
            val s = DeploymentSession("D1", "RESOURCE")
            accept(s, DeploymentPoint.TASK_START, 10, 1)
            accept(s, DeploymentPoint.STATE, 20, 2, state = RunState.ENDED)
            if (terminal) accept(s, DeploymentPoint.TASK_TERMINAL, 30, 3)
            s.finish(40, 4, retired, DeploymentEndReason.COMPLETED)
            assertEquals("CENSORED", s.snapshot()["status"])
            assertNull(s.snapshot()["cpu_ms_per_gui"])
        }
    }

    @Test fun normalStoppingStateDoesNotPretendToBeUserInterruption() {
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.TASK_START, 10, 1)
        accept(s, DeploymentPoint.STATE, 20, 2, state = RunState.STOPPING)
        assertTrue(s.resourceOpen)
        accept(s, DeploymentPoint.TASK_TERMINAL, 30, 3)
        s.finish(40, 4, true, DeploymentEndReason.COMPLETED)
        assertEquals("COMPLETE", s.snapshot()["status"])
        assertEquals(3L, s.snapshot()["cpu_ms"])
    }

    @Test fun startupFailureHasExplicitPartialEpisodeAndNoFakeGuiDenominator() {
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.SUBMIT, 10, 100)
        accept(s, DeploymentPoint.STARTUP_END, 20, 110)
        val value = s.snapshot()
        assertEquals("CENSORED", value["status"])
        assertEquals("STARTUP_FAILED", value["reason"])
        assertEquals(10L, value["cpu_ms"])
        assertNull(value["cpu_ms_per_gui"])
    }

    @Test fun preparationRetryBeforeChargeCensorsOldSpanWithoutTimingThroughBackoff() {
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.TASK_START, 10, 1)
        accept(s, DeploymentPoint.GUI_PRE_BEGIN, 20, 2, index = 1)
        accept(s, DeploymentPoint.GUI_PRE_BEGIN, 1000, 3, index = 1)
        accept(s, DeploymentPoint.GUI_PRE_END, 1100, 4, index = 1)
        accept(s, DeploymentPoint.GUI_CALL_BEGIN, 1200, 5, index = 1)
        accept(s, DeploymentPoint.RESPONSE_UNAVAILABLE, 1250, 5, role = DeploymentRole.GUI)
        accept(s, DeploymentPoint.TASK_TERMINAL, 1300, 6)
        s.finish(1400, 7, true, DeploymentEndReason.COMPLETED)
        val result = s.snapshot()
        assertEquals("COMPLETE", result["status"])
        assertEquals(6L, result["cpu_ms"])
        assertEquals(100L, result["local_known_ns"])
        assertEquals("PARTIAL", result["local_availability"])
        assertEquals(1, result["incomplete_local_spans"])
        assertNull(result["local_ns_per_gui"])
        assertEquals(100L, rows(result, "steps").single()["pre_ns"])
    }

    @Test fun closedPreparationFailuresAccumulateActualWorkAndExcludeRecoveryBackoff() {
        for (role in listOf(DeploymentRole.GUI, DeploymentRole.PLANNER)) {
            val s = DeploymentSession("D1", "RESOURCE")
            val preBegin = if (role == DeploymentRole.GUI) DeploymentPoint.GUI_PRE_BEGIN else DeploymentPoint.PLANNER_PRE_BEGIN
            val preEnd = if (role == DeploymentRole.GUI) DeploymentPoint.GUI_PRE_END else DeploymentPoint.PLANNER_PRE_END
            val callBegin = if (role == DeploymentRole.GUI) DeploymentPoint.GUI_CALL_BEGIN else DeploymentPoint.PLANNER_CALL_BEGIN
            accept(s, DeploymentPoint.TASK_START, 10, 1)
            accept(s, preBegin, 20, 2, role = role, index = 1)
            accept(s, preEnd, 70, 3, role = role, index = 1)
            accept(s, preBegin, 1070, 4, role = role, index = 1)
            accept(s, preEnd, 1170, 5, role = role, index = 1)
            accept(s, callBegin, 1200, 6, role = role, index = 1)
            accept(s, DeploymentPoint.RESPONSE_UNAVAILABLE, 1250, 6, role = role)
            accept(s, DeploymentPoint.TASK_TERMINAL, 1300, 7)
            s.finish(1400, 8, true, DeploymentEndReason.COMPLETED)
            val value = s.snapshot()
            assertEquals("COMPLETE", value["status"])
            assertEquals("MEASURED_KNOWN_SEGMENTS", value["local_availability"])
            assertEquals(0, value["incomplete_local_spans"])
            assertEquals(150L, value["local_known_ns"])
            assertEquals(150L, rows(value, "steps").single()["pre_ns"])
            assertEquals(if (role == DeploymentRole.GUI) 150.0 else null, value["local_ns_per_gui"])
        }
    }

    @Test fun duplicatePreparationEndCannotCountTheSameWorkTwice() {
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.TASK_START, 10, 1)
        accept(s, DeploymentPoint.GUI_PRE_BEGIN, 20, 2, index = 1)
        accept(s, DeploymentPoint.GUI_PRE_END, 70, 3, index = 1)
        accept(s, DeploymentPoint.GUI_PRE_END, 80, 4, index = 1)
        accept(s, DeploymentPoint.TASK_TERMINAL, 100, 5)
        s.finish(110, 6, true, DeploymentEndReason.COMPLETED)
        val value = s.snapshot()
        assertEquals("INVALID", value["status"])
        assertEquals(1, value["errors"])
        assertEquals(50L, value["local_known_ns"])
        assertEquals(50L, rows(value, "steps").single()["pre_ns"])
    }

    @Test fun environmentLossSealsAllowedWindowEvenWhenNormalEndWouldUseStopping() {
        for (mode in listOf("RESOURCE", "HANDOFF")) {
            val s = DeploymentSession("D1", mode)
            accept(s, DeploymentPoint.TASK_START, 10, 1)
            accept(s, DeploymentPoint.ENVIRONMENT_UNAVAILABLE, 20, 2)
            accept(s, DeploymentPoint.TASK_TERMINAL, 1000, 5000)
            assertEquals("CENSORED", s.snapshot()["status"])
            assertEquals("STATE_INTERRUPTED", s.snapshot()["reason"])
            assertEquals(if (mode == "RESOURCE") 1L else null, s.snapshot()["cpu_ms"])
        }
    }

    @Test fun unavailableDecreasingAndBelowResolutionCpuRemainDistinct() {
        fun result(begin: Long?, end: Long?): Map<String, Any?> {
            val s = DeploymentSession("D1", "RESOURCE")
            accept(s, DeploymentPoint.TASK_START, 10, begin)
            accept(s, DeploymentPoint.TASK_TERMINAL, 20, end)
            s.finish(30, end, true, DeploymentEndReason.COMPLETED)
            return s.snapshot()
        }
        assertEquals("UNAVAILABLE", result(null, null)["cpu_availability"])
        assertNull(result(null, null)["cpu_ms"])
        assertEquals("INVALID", result(20, 10)["cpu_availability"])
        assertNull(result(20, 10)["cpu_ms"])
        assertEquals("BELOW_RESOLUTION", result(10, 10)["cpu_availability"])
        assertEquals(0L, result(10, 10)["cpu_ms"])
    }

    @Test fun wrongCallIdentityAndCounterOverflowStayVisible() {
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.TASK_START, 1)
        accept(s, DeploymentPoint.GUI_CALL_BEGIN, 2, index = 1)
        accept(s, DeploymentPoint.RESPONSE_BYTES_READY, 3, role = DeploymentRole.GUI, index = 2)
        accept(s, DeploymentPoint.TASK_TERMINAL, 4)
        s.finish(5, 5, true, DeploymentEndReason.COMPLETED)
        assertEquals("INVALID", s.snapshot()["status"])
        val capped = DeploymentSession("D1", "RESOURCE")
        accept(capped, DeploymentPoint.TASK_START, 1)
        for (index in 1..DeploymentSession.MAX_STEPS + 1) accept(capped, DeploymentPoint.GUI_CALL_BEGIN, index + 1L, index = index)
        accept(capped, DeploymentPoint.TASK_TERMINAL, 1000)
        capped.finish(1001, 1001, true, DeploymentEndReason.COMPLETED)
        assertEquals(DeploymentSession.MAX_STEPS, rows(capped.snapshot(), "steps").size)
        assertEquals(1, capped.snapshot()["dropped"])
        assertEquals("INVALID", capped.snapshot()["status"])
    }

    @Test fun rejectedOrSupersededControlAttemptsAreNotFilledWithZeroLatency() {
        val s = DeploymentSession("D1", "HANDOFF")
        accept(s, DeploymentPoint.TASK_START, 10)
        accept(s, DeploymentPoint.CONTROL_INPUT, 20, control = DeploymentControl.TAKEOVER,
            source = DeploymentSource.OVERLAY, input = 19)
        accept(s, DeploymentPoint.CONTROL_INPUT, 30, control = DeploymentControl.TAKEOVER,
            source = DeploymentSource.NOTIFICATION, input = 29)
        accept(s, DeploymentPoint.TASK_TERMINAL, 40)
        s.finish(50, null, true, DeploymentEndReason.COMPLETED)
        val rows = rows(s.snapshot(), "controls")
        assertEquals(listOf("SUPERSEDED", "CENSORED"), rows.map { it["status"] })
        assertTrue(rows.all { it["entry_to_manual_ms"] == null })
        assertEquals(listOf("OVERLAY", "NOTIFICATION"), rows.map { it["source"] })
    }

    @Test fun missingResponseOutcomeAndUnclosedReceivedBufferCensorLocalCoverageWithoutInventingZeroParseTime() {
        for (received in listOf(false, true)) {
            val s = DeploymentSession("D1", "RESOURCE")
            accept(s, DeploymentPoint.TASK_START, 1)
            accept(s, DeploymentPoint.GUI_CALL_BEGIN, 2, index = 8)
            if (received) accept(s, DeploymentPoint.RESPONSE_BYTES_READY, 3, role = DeploymentRole.GUI)
            accept(s, DeploymentPoint.GUI_CALL_END, 4, index = 8)
            accept(s, DeploymentPoint.GUI_LOCAL_END, 5, index = 8)
            accept(s, DeploymentPoint.TASK_TERMINAL, 6)
            s.finish(7, 7, true, DeploymentEndReason.COMPLETED)
            val value = s.snapshot()
            assertEquals("COMPLETE", value["status"])
            assertEquals("PARTIAL", value["local_availability"])
            assertEquals(1, value["incomplete_local_spans"])
            assertNull(value["local_ns_per_gui"])
            val row = rows(value, "steps").single()
            assertEquals(if (received) "BUFFER_RECEIVED" else "UNKNOWN", row["response_outcome"])
            assertNull(row["response_ns"])
        }
    }

    @Test fun explicitNoBufferFailureIsNotMissingParseCoverageOrASuccessfulCall() {
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.TASK_START, 1)
        accept(s, DeploymentPoint.GUI_CALL_BEGIN, 2, index = 8)
        accept(s, DeploymentPoint.RESPONSE_UNAVAILABLE, 3, role = DeploymentRole.GUI)
        s.accept(DeploymentSignal(DeploymentPoint.CALL_STATUS, DeploymentRole.GUI, index = 8,
            callStatus = DeploymentCallStatus.API_ERROR), 4, 4, 4)
        accept(s, DeploymentPoint.GUI_CALL_END, 5, index = 8)
        accept(s, DeploymentPoint.GUI_LOCAL_END, 6, index = 8)
        s.accept(DeploymentSignal(DeploymentPoint.TASK_TERMINAL,
            runtimeEndReason = DeploymentRuntimeEndReason.RUNTIME_FAILURE), 7, 7, 7)
        s.finish(8, 8, true, DeploymentEndReason.COMPLETED)
        val value = s.snapshot()
        assertEquals("COMPLETE", value["status"])
        assertEquals("RUNTIME_FAILURE", value["runtime_end_reason"])
        assertEquals("MEASURED_KNOWN_SEGMENTS", value["local_availability"])
        assertEquals(0, value["incomplete_local_spans"])
        val row = rows(value, "steps").single()
        assertEquals("NO_BUFFER_ERROR", row["response_outcome"])
        assertEquals("API_ERROR", row["call_status"])
        assertNull(row["response_ns"])
    }

    @Test fun duplicateOrConflictingBufferOutcomesAndCallTerminalsFailClosed() {
        for (conflict in listOf(false, true)) {
            val s = DeploymentSession("D1", "RESOURCE")
            accept(s, DeploymentPoint.TASK_START, 1)
            accept(s, DeploymentPoint.GUI_CALL_BEGIN, 2, index = 1)
            accept(s, DeploymentPoint.RESPONSE_UNAVAILABLE, 3, role = DeploymentRole.GUI)
            accept(s, if (conflict) DeploymentPoint.RESPONSE_BYTES_READY else DeploymentPoint.RESPONSE_UNAVAILABLE,
                4, role = DeploymentRole.GUI)
            accept(s, DeploymentPoint.TASK_TERMINAL, 5)
            s.finish(6, 6, true, DeploymentEndReason.COMPLETED)
            assertEquals("INVALID", s.snapshot()["status"])
        }
        val s = DeploymentSession("D1", "RESOURCE")
        accept(s, DeploymentPoint.TASK_START, 1)
        accept(s, DeploymentPoint.GUI_CALL_BEGIN, 2, index = 1)
        val terminal = DeploymentSignal(DeploymentPoint.CALL_STATUS, DeploymentRole.GUI, index = 1,
            callStatus = DeploymentCallStatus.API_ERROR)
        s.accept(terminal, 3, 3, 3)
        s.accept(terminal, 4, 4, 4)
        accept(s, DeploymentPoint.TASK_TERMINAL, 5)
        s.finish(6, 6, true, DeploymentEndReason.COMPLETED)
        assertEquals("INVALID", s.snapshot()["status"])
    }

    @Test fun handoffRejectsNewBusinessOutcomesBeforeAnyClockValidationIncludingManual() {
        val s = DeploymentSession("D1", "HANDOFF")
        accept(s, DeploymentPoint.TASK_START, 1)
        accept(s, DeploymentPoint.CONTROL_HANDLER, 2, control = DeploymentControl.TAKEOVER)
        accept(s, DeploymentPoint.DISPATCH_GATE, 3)
        accept(s, DeploymentPoint.MANUAL_GRANTED, 4)
        for (point in listOf(DeploymentPoint.RESPONSE_UNAVAILABLE, DeploymentPoint.CALL_STATUS)) {
            val signal = DeploymentSignal(point, DeploymentRole.GUI, index = 99,
                callStatus = DeploymentCallStatus.API_ERROR)
            assertFalse(s.acceptsSignal(signal))
            s.accept(signal, -1, -1, 9999)
        }
        assertEquals(0, s.snapshot()["errors"])
        assertTrue(rows(s.snapshot(), "steps").isEmpty())
        assertNull(s.snapshot()["cpu_ms"])
    }
}
