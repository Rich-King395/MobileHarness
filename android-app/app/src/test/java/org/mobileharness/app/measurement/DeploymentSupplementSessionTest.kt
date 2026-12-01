package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

class DeploymentSupplementSessionTest {
    private fun signal(
        point: DeploymentPoint,
        phase: Phase = Phase.ORIGINAL,
        role: DeploymentRole = DeploymentRole.NONE,
        index: Int = 0,
        harness: Boolean = true,
        state: RunState? = null,
        end: DeploymentRuntimeEndReason = DeploymentRuntimeEndReason.NONE,
    ) = DeploymentSignal(point, phase = phase, role = role, index = index,
        harness = harness, state = state, runtimeEndReason = end)

    private fun send(s: DeploymentSupplementSession, signal: DeploymentSignal, time: Long,
        cpu: Long? = null, old: Boolean = false) = s.onSignal(signal, time, time / 1_000_000, cpu, old)

    private fun readyReturn(harness: Boolean = true, cutoff: Int = 3, old: Boolean = false): DeploymentSupplementSession {
        val s = DeploymentSupplementSession("D1", "RECOVERY_PREFIX")
        send(s, signal(DeploymentPoint.SUBMIT, harness = harness), 100)
        send(s, signal(DeploymentPoint.TASK_START, harness = harness), 101)
        send(s, signal(DeploymentPoint.STATE, state = RunState.MANUAL), 200)
        send(s, signal(DeploymentPoint.MANUAL_GRANTED), 201)
        send(s, signal(DeploymentPoint.RETURN_ACCEPTED), 300)
        send(s, signal(DeploymentPoint.STATE, state = RunState.PREPARING), 301)
        send(s, signal(DeploymentPoint.RETURN_RESOURCE_BEGIN, index = cutoff), 302, 50, old)
        return s
    }

    private fun returned(s: DeploymentSupplementSession) {
        send(s, signal(DeploymentPoint.RETURN_FRAME_READY), 400)
    }

    private fun pre(s: DeploymentSupplementSession, phase: Phase, index: Int, begin: Long, end: Long) {
        send(s, signal(DeploymentPoint.GUI_PRE_BEGIN, phase, DeploymentRole.GUI, index), begin)
        send(s, signal(DeploymentPoint.GUI_PRE_END, phase, DeploymentRole.GUI, index), end)
    }

    private fun plannerCall(s: DeploymentSupplementSession, index: Int, begin: Long) {
        send(s, signal(DeploymentPoint.PLANNER_PRE_BEGIN, Phase.RECOVERY, DeploymentRole.PLANNER, index), begin)
        send(s, signal(DeploymentPoint.PLANNER_PRE_END, Phase.RECOVERY, DeploymentRole.PLANNER, index), begin + 10)
        send(s, signal(DeploymentPoint.PLANNER_CALL_BEGIN, Phase.RECOVERY, DeploymentRole.PLANNER, index), begin + 11)
        send(s, signal(DeploymentPoint.RESPONSE_BYTES_READY, role = DeploymentRole.PLANNER, index = index), begin + 100)
        send(s, signal(DeploymentPoint.RESPONSE_LOCAL_END, role = DeploymentRole.PLANNER, index = index), begin + 110)
        send(s, signal(DeploymentPoint.PLANNER_CALL_END, Phase.RECOVERY, DeploymentRole.PLANNER, index), begin + 111)
        send(s, signal(DeploymentPoint.PLANNER_LOCAL_END, Phase.RECOVERY, DeploymentRole.PLANNER, index), begin + 120)
    }

    @Test fun onlyAnonymousSlotsKnownModesAndBoundedIdleDurationsAreAccepted() {
        for ((slot, mode) in listOf("Pixel" to "IDLE", "D5" to "RECOVERY_PREFIX", "D1" to "RESOURCE")) {
            assertThrows(IllegalArgumentException::class.java) { DeploymentSupplementSession(slot, mode) }
        }
        assertThrows(IllegalArgumentException::class.java) { DeploymentSupplementSession("D1", "IDLE", 0) }
        assertThrows(IllegalArgumentException::class.java) {
            DeploymentSupplementSession("D1", "IDLE", DeploymentSupplementSession.MAX_IDLE_NS + 1)
        }
    }

    @Test fun idleUsesFixedWindowCpuAndRssWithoutGuiDenominatorOrLocalTime() {
        val s = DeploymentSupplementSession("D2", "IDLE")
        s.startIdle(1_000_000_000, 100)
        s.sampleRss(100, 2_000_000_000); s.sampleRss(200, 3_000_000_000)
        s.close(31_000_000_000, 160, "IDLE_TIMER")
        val v = s.snapshot()
        assertEquals("COMPLETE", s.status)
        assertEquals(30_000_000_000, v["duration_ns"])
        assertEquals(60L, v["cpu_ms"])
        assertEquals(2.0, v["cpu_ms_per_second"])
        assertEquals(300L, v["rss_sum_kb"])
        assertEquals(150.0, v["rss_mean_kb"])
        assertEquals(200L, v["rss_peak_kb"])
        assertNull(v["gui_attempts"]); assertNull(v["planner_attempts"])
        assertNull(v["harness_enabled"]); assertNull(v["local_known_ns"])
        assertEquals("NOT_APPLICABLE", v["local_availability"])
        assertEquals(emptyList<Any>(), v["controls"])
        assertFalse(v.containsKey("begin_ns")); assertFalse(v.containsKey("cpu_begin"))
    }

    @Test fun earlyIdleTimerIsCensoredAndMissingCpuIsNotZero() {
        val s = DeploymentSupplementSession("D1", "IDLE")
        s.startIdle(100, 10)
        s.close(200, null, "IDLE_TIMER")
        assertEquals("CENSORED", s.status)
        assertNull(s.snapshot()["cpu_ms"])
        assertEquals("UNAVAILABLE", s.snapshot()["cpu_availability"])
    }

    @Test fun idleDeadlineUsesActualWindowStartAndCannotFireBeforeOpeningOrAfterClose() {
        val idle = DeploymentSupplementSession("D1", "IDLE", 30)
        assertFalse(idle.idleDue(1000))
        idle.startIdle(100, 1)
        assertFalse(idle.idleDue(99)); assertFalse(idle.idleDue(129))
        assertTrue(idle.idleDue(130)); assertTrue(idle.idleDue(131))
        idle.close(130, 2, "IDLE_TIMER")
        assertFalse(idle.idleDue(131))
        assertFalse(readyReturn().idleDue(Long.MAX_VALUE))
    }

    @Test fun idleTaskSubmissionInterruptsWindowWithoutStartingAnyModelCounters() {
        val s = DeploymentSupplementSession("D1", "IDLE")
        s.startIdle(100, 10)
        send(s, signal(DeploymentPoint.SUBMIT), 200, 11)
        assertEquals("CENSORED", s.status)
        assertEquals("INTERRUPTED", s.snapshot()["reason"])
        assertEquals(1L, s.snapshot()["cpu_ms"])
        assertNull(s.snapshot()["gui_attempts"])
    }

    @Test fun zeroCpuRemainsAResolutionResultRatherThanInventedActivity() {
        val s = DeploymentSupplementSession("D1", "IDLE", 10)
        s.startIdle(10, 5); s.close(20, 5, "IDLE_TIMER")
        assertEquals("COMPLETE", s.status)
        assertEquals("BELOW_RESOLUTION", s.snapshot()["cpu_availability"])
    }

    @Test fun manualAndReturnAcceptedDoNotStartResourceWindowOrAcceptRss() {
        val s = DeploymentSupplementSession("D1", "RECOVERY_PREFIX")
        send(s, signal(DeploymentPoint.SUBMIT), 10)
        send(s, signal(DeploymentPoint.MANUAL_GRANTED), 20)
        s.sampleRss(99999, 21)
        send(s, signal(DeploymentPoint.RETURN_ACCEPTED), 30)
        s.sampleRss(99999, 31)
        assertFalse(s.started); assertFalse(s.resourceOpen)
        assertEquals(0, s.snapshot()["rss_samples"])
        assertNull(s.snapshot()["cpu_ms"])
        assertNull(s.snapshot()["duration_ns"])
    }

    @Test fun successfulTaskStartupRemainsArmedUntilReturnButActualStartupFailureSeals() {
        val running = DeploymentSupplementSession("D1", "RECOVERY_PREFIX")
        send(running, signal(DeploymentPoint.SUBMIT), 10)
        send(running, signal(DeploymentPoint.TASK_START), 20)
        send(running, signal(DeploymentPoint.STARTUP_END), 30)
        assertEquals("ARMED", running.status)
        assertFalse(running.started); assertFalse(running.isFinal)
        val failed = DeploymentSupplementSession("D1", "RECOVERY_PREFIX")
        send(failed, signal(DeploymentPoint.SUBMIT), 10)
        send(failed, signal(DeploymentPoint.STARTUP_END), 20)
        assertEquals("CENSORED", failed.status)
        assertEquals("STARTUP_FAILED", failed.snapshot()["reason"])
    }

    @Test fun beginWhileStillManualCannotOpenResourceWindow() {
        val s = DeploymentSupplementSession("D1", "RECOVERY_PREFIX")
        send(s, signal(DeploymentPoint.SUBMIT), 10)
        send(s, signal(DeploymentPoint.MANUAL_GRANTED), 20)
        send(s, signal(DeploymentPoint.RETURN_ACCEPTED), 30)
        send(s, signal(DeploymentPoint.RETURN_RESOURCE_BEGIN, index = 3), 40, 100)
        assertEquals("INVALID", s.status)
        assertFalse(s.started); assertNull(s.snapshot()["cpu_ms"])
    }

    @Test fun offPrefixCompletesAtActualReadyAndIncludesFreshObservationWithoutAChargedGuiCall() {
        val s = readyReturn(harness = false)
        returned(s)
        pre(s, Phase.ORIGINAL, 4, 410, 430)
        assertFalse(s.isFinal) // PRE_END can also appear on a preparation failure.
        s.sampleRss(1500, 435)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.ORIGINAL, DeploymentRole.GUI, 4), 440, 65)
        val v = s.snapshot()
        assertEquals("COMPLETE", s.status)
        assertEquals("EXECUTION_REQUEST_READY", v["reason"])
        assertEquals(15L, v["cpu_ms"])
        assertEquals(118L, v["local_known_ns"])
        assertEquals("MEASURED_KNOWN_SEGMENTS", v["local_availability"])
        assertEquals(0, v["gui_attempts"])
        assertEquals(0, v["planner_attempts"])
        assertEquals("ORIGINAL", v["execution_phase"])
        assertNull(v["cpu_ms_per_second"])
    }

    @Test fun failedPreparationEndDoesNotPrematurelyEndPrefix() {
        val s = readyReturn()
        returned(s)
        pre(s, Phase.RECOVERY, 4, 410, 420)
        assertTrue(s.resourceOpen)
        pre(s, Phase.RECOVERY, 4, 430, 440)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.RECOVERY, DeploymentRole.GUI, 4), 450, 60)
        assertEquals("COMPLETE", s.status)
        assertEquals(118L, s.snapshot()["local_known_ns"])
    }

    @Test fun verificationPreparationIsIncludedButIsNeverTheExecutionReadyEndpoint() {
        val s = readyReturn()
        returned(s)
        plannerCall(s, 1, 410)
        pre(s, Phase.VERIFY, 4, 540, 550)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.VERIFY, DeploymentRole.GUI, 4), 551, 60)
        assertFalse(s.isFinal)
        plannerCall(s, 2, 560)
        pre(s, Phase.RECOVERY, 5, 690, 710)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.RECOVERY, DeploymentRole.GUI, 5), 720, 80)
        assertEquals("COMPLETE", s.status)
        assertEquals(true, s.snapshot()["check_used"])
        assertEquals(2, s.snapshot()["planner_attempts"])
        assertEquals(186L, s.snapshot()["local_known_ns"])
    }

    @Test fun fallbackOriginalConversationCanCompletePrefixAfterPlanner() {
        val s = readyReturn()
        returned(s)
        plannerCall(s, 1, 410)
        pre(s, Phase.ORIGINAL, 4, 540, 560)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.ORIGINAL, DeploymentRole.GUI, 4), 570, 77)
        assertEquals("COMPLETE", s.status)
        assertEquals("ORIGINAL", s.snapshot()["execution_phase"])
        assertEquals(1, s.snapshot()["planner_attempts"])
    }

    @Test fun directFinishWaitsForCoordinatorTerminalWithoutAnExtraGuiRequest() {
        val s = readyReturn()
        returned(s)
        plannerCall(s, 1, 410)
        plannerCall(s, 2, 540)
        send(s, signal(DeploymentPoint.PLANNER_FINISH, role = DeploymentRole.PLANNER, index = 2), 670)
        assertTrue(s.directFinishPending); assertFalse(s.isFinal)
        send(s, signal(DeploymentPoint.TASK_TERMINAL,
            end = DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE), 700, 90)
        val v = s.snapshot()
        assertEquals("COMPLETE", s.status)
        assertEquals("DIRECT_FINISH", v["reason"])
        assertEquals(true, v["direct_finish"])
        assertEquals(false, v["execution_request_ready"])
        assertNull(v["execution_phase"])
        assertEquals(40L, v["cpu_ms"])
        assertEquals(0, v["gui_attempts"])
    }

    @Test fun firstPlannerCannotInventADirectFinish() {
        val s = readyReturn()
        returned(s)
        send(s, signal(DeploymentPoint.PLANNER_FINISH, role = DeploymentRole.PLANNER, index = 1), 410)
        assertEquals("INVALID", s.status)
        assertEquals(false, s.snapshot()["direct_finish"])
    }

    @Test fun completedConfirmationEndsAtCoordinatorTerminalWithoutSecondPlannerOrExecutionRequest() {
        val s = readyReturn()
        returned(s)
        plannerCall(s, 1, 410)
        pre(s, Phase.CONFIRM, 4, 540, 550)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.CONFIRM, DeploymentRole.GUI, 4), 551)
        assertFalse(s.isFinal)
        send(s, signal(DeploymentPoint.GUI_CALL_BEGIN, Phase.CONFIRM, DeploymentRole.GUI, 4), 552)
        send(s, signal(DeploymentPoint.RESPONSE_BYTES_READY, role = DeploymentRole.GUI), 560)
        send(s, signal(DeploymentPoint.RESPONSE_LOCAL_END, role = DeploymentRole.GUI), 570)
        send(s, signal(DeploymentPoint.GUI_CALL_END, Phase.CONFIRM, DeploymentRole.GUI, 4), 571)
        send(s, signal(DeploymentPoint.GUI_LOCAL_END, Phase.CONFIRM, DeploymentRole.GUI, 4), 580)
        send(s, signal(DeploymentPoint.TASK_TERMINAL,
            end = DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE), 590, 80)
        val v = s.snapshot()
        assertEquals("COMPLETE", s.status)
        assertEquals("CONFIRMATION_FINISH", v["reason"])
        assertEquals(true, v["confirmation_finish"])
        assertEquals(false, v["direct_finish"])
        assertEquals(false, v["execution_request_ready"])
        assertEquals(1, v["planner_attempts"])
        assertEquals(1, v["gui_attempts"])
        assertEquals(156L, v["local_known_ns"])
        assertEquals(30L, v["cpu_ms"])
    }

    @Test fun ordinaryVerificationCompletionDoesNotBecomeConfirmationFinish() {
        val s = readyReturn()
        returned(s)
        pre(s, Phase.VERIFY, 4, 410, 420)
        send(s, signal(DeploymentPoint.GUI_CALL_BEGIN, Phase.VERIFY, DeploymentRole.GUI, 4), 430)
        send(s, signal(DeploymentPoint.TASK_TERMINAL,
            end = DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE), 440, 60)
        assertEquals("CENSORED", s.status)
        assertEquals(false, s.snapshot()["confirmation_finish"])
    }

    @Test fun budgetExhaustionIsNotReportedAsSuccessfulReadyOrForcedPlanner() {
        val s = readyReturn()
        returned(s)
        send(s, signal(DeploymentPoint.TASK_TERMINAL,
            end = DeploymentRuntimeEndReason.BUDGET_EXHAUSTED), 410, 55)
        assertEquals("CENSORED", s.status)
        assertEquals("TASK_TERMINAL_OTHER", s.snapshot()["reason"])
        assertEquals("BUDGET_EXHAUSTED", s.snapshot()["runtime_end_reason"])
        assertEquals(0, s.snapshot()["planner_attempts"])
        assertEquals(false, s.snapshot()["direct_finish"])
    }

    @Test fun oldGuiSignalsCannotPolluteTheNewIndexOrItsClock() {
        val s = readyReturn(cutoff = 3, old = true)
        returned(s)
        send(s, signal(DeploymentPoint.GUI_PRE_BEGIN, Phase.ORIGINAL, DeploymentRole.GUI, 3), -100)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.ORIGINAL, DeploymentRole.GUI, 3), -99, 9999)
        assertTrue(s.resourceOpen)
        pre(s, Phase.RECOVERY, 4, 410, 420)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.RECOVERY, DeploymentRole.GUI, 4), 430, 60)
        assertEquals("COMPLETE", s.status)
        assertEquals(true, s.snapshot()["old_work_in_flight_at_start"])
        assertEquals(10L, s.snapshot()["cpu_ms"])
        assertEquals(0, s.snapshot()["errors"])
    }

    @Test fun alreadyCommittedManualStateClosesWithoutUsingProvidedCpuEndpoint() {
        val s = readyReturn()
        returned(s)
        send(s, signal(DeploymentPoint.STATE, state = RunState.MANUAL), 410, 999999)
        assertEquals("CENSORED", s.status)
        assertNull(s.snapshot()["cpu_ms"])
        s.sampleRss(99999999, 420)
        assertEquals(0, s.snapshot()["rss_samples"])
    }

    @Test fun absoluteRssIncludesMemoryAlreadyPresentAtTheReturnBoundary() {
        val s = readyReturn()
        s.sampleRss(10000, 303)
        returned(s)
        s.sampleRss(10000, 405)
        pre(s, Phase.RECOVERY, 4, 410, 420)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.RECOVERY, DeploymentRole.GUI, 4), 430, 60)
        assertEquals(10000L, s.snapshot()["rss_baseline_kb"])
        assertEquals(10000L, s.snapshot()["rss_peak_kb"])
        assertEquals(10000.0, s.snapshot()["rss_mean_kb"])
    }

    @Test fun missingFreshFrameOrUnclosedLocalSpanIsExplicitlyPartial() {
        val s = readyReturn()
        send(s, signal(DeploymentPoint.GUI_PRE_BEGIN, Phase.RECOVERY, DeploymentRole.GUI, 4), 410)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.RECOVERY, DeploymentRole.GUI, 4), 420, 60)
        assertEquals("COMPLETE", s.status) // The boundary is known; local coverage is not.
        assertEquals("PARTIAL", s.snapshot()["local_availability"])
        assertEquals(2, s.snapshot()["incomplete_local_spans"])
    }

    @Test fun countersThatGoBackwardsInvalidateInsteadOfProducingNegativeCpu() {
        val s = readyReturn()
        returned(s)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.RECOVERY, DeploymentRole.GUI, 4), 410, 49)
        assertEquals("INVALID", s.status)
        assertNull(s.snapshot()["cpu_ms"])
        assertEquals("INVALID", s.snapshot()["cpu_availability"])
    }

    @Test fun rssOverflowAndSampleLimitFailClosedWithBoundedStorage() {
        val overflow = DeploymentSupplementSession("D1", "IDLE", 10)
        overflow.startIdle(10, 1)
        overflow.sampleRss(Long.MAX_VALUE, 11)
        overflow.sampleRss(1, 12)
        assertEquals("INVALID", overflow.status)
        assertEquals(1, overflow.snapshot()["rss_samples"])
        val bounded = DeploymentSupplementSession("D1", "IDLE", 10)
        bounded.startIdle(0, 0)
        repeat(DeploymentSession.MAX_SAMPLES + 1) { bounded.sampleRss(1, it.toLong()) }
        assertEquals("INVALID", bounded.status)
        assertEquals(DeploymentSession.MAX_SAMPLES, bounded.snapshot()["rss_samples"])
        assertEquals(1, bounded.snapshot()["dropped"])
    }

    @Test fun snapshotAndLateCallbacksCannotReopenAFinalWindow() {
        val s = readyReturn(harness = false)
        returned(s)
        pre(s, Phase.ORIGINAL, 4, 410, 420)
        send(s, signal(DeploymentPoint.GUI_REQUEST_READY, Phase.ORIGINAL, DeploymentRole.GUI, 4), 430, 60)
        val expected = s.snapshot()
        send(s, signal(DeploymentPoint.RETURN_RESOURCE_BEGIN, index = 99), 440, 1000)
        s.sampleRss(999999, 450)
        s.close(460, 1000, "USER_FINISH")
        assertEquals(expected, s.snapshot())
    }
}
