package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.RunState

class DeploymentSupplementObserverTest {
    @Test fun idleHasRealEndpointsAndNoGuiOrLocalDenominator() {
        val f = Fixture("IDLE")
        assertTrue(f.observer.startIdle())
        f.now += 30_000_000_000L; f.cpu += 12; f.rss = 150
        f.observer.finish("IDLE_TIMER")
        val m = f.session.snapshot()
        assertEquals("COMPLETE", m["status"])
        assertEquals(12L, m["cpu_ms"])
        assertEquals(0.4, m["cpu_ms_per_second"])
        assertEquals(2, f.cpuReads)
        assertEquals(2, m["rss_samples"])
        assertNull(m["gui_attempts"])
        assertNull(m["local_known_ns"])
        assertEquals(1, f.seals)
    }

    @Test fun armingAndManualControlNeverReadCpuOrRss() {
        val f = Fixture()
        f.toManual()
        assertEquals(0, f.cpuReads)
        assertEquals(0, f.rssReads)
        f.emit(DeploymentPoint.RETURN_ACCEPTED, control = DeploymentControl.RETURN)
        f.emit(DeploymentPoint.STATE, state = RunState.PREPARING)
        assertEquals(RunState.MANUAL, f.state)
        assertEquals(0, f.cpuReads)
        assertEquals(0, f.rssReads)
        f.observer.sample()
        assertEquals(0, f.cpuReads)
        assertEquals(0, f.rssReads)
    }

    @Test fun idleDeadlineUsesActualNanoWindowAndNeverSealsEarly() {
        val f = Fixture("IDLE")
        f.observer.startIdle()
        f.now += 29_999_999_999L
        assertFalse(f.observer.finishIdleIfDue())
        assertFalse(f.session.isFinal)
        assertEquals(1, f.cpuReads)
        f.now++
        assertTrue(f.observer.finishIdleIfDue())
        assertEquals("COMPLETE", f.session.snapshot()["status"])
    }

    @Test fun actualManualStateCannotBeBypassedByAForgedOpenEvent() {
        val f = Fixture()
        f.toManual()
        f.emit(DeploymentPoint.RETURN_ACCEPTED)
        f.emit(DeploymentPoint.STATE, state = RunState.PREPARING)
        f.emit(DeploymentPoint.RETURN_RESOURCE_BEGIN, index = 3)
        assertFalse(f.session.resourceOpen)
        assertFalse(f.session.started)
        assertEquals(0, f.cpuReads)
        assertEquals(0, f.rssReads)
    }

    @Test fun prefixStartsBeforeNewObservationAndEndsOnlyOnSuccessfulExecutionReady() {
        val f = Fixture()
        f.openRecovery()
        assertEquals(1, f.cpuReads)
        f.now += 5_000_000L; f.cpu += 3
        f.emit(DeploymentPoint.RETURN_FRAME_READY)
        f.emit(DeploymentPoint.GUI_PRE_BEGIN, role = DeploymentRole.GUI, phase = Phase.RECOVERY, index = 4)
        f.now += 7_000_000L; f.cpu += 5; f.rss = 180
        f.emit(DeploymentPoint.GUI_PRE_END, role = DeploymentRole.GUI, phase = Phase.RECOVERY, index = 4)
        assertFalse(f.session.isFinal)
        f.emit(DeploymentPoint.GUI_REQUEST_READY, role = DeploymentRole.GUI, phase = Phase.RECOVERY, index = 4)
        val m = f.session.snapshot()
        assertEquals("COMPLETE", m["status"])
        assertEquals("EXECUTION_REQUEST_READY", m["reason"])
        assertEquals(8L, m["cpu_ms"])
        assertEquals(12_000_000L, m["local_known_ns"])
        assertEquals(100L, m["rss_baseline_kb"])
        assertEquals(180L, m["rss_peak_kb"])
        assertEquals(0, m["gui_attempts"])
        assertEquals(2, f.cpuReads)
        val reads = f.cpuReads + f.rssReads
        f.observer.sample(); f.observer.finish()
        assertEquals(reads, f.cpuReads + f.rssReads)
    }

    @Test fun successfulStartupDoesNotSealBeforeTheHandoff() {
        val f = Fixture()
        f.emit(DeploymentPoint.SUBMIT, harness = true)
        f.state = RunState.AUTO
        f.emit(DeploymentPoint.TASK_START, harness = true)
        f.emit(DeploymentPoint.STARTUP_END)
        assertFalse(f.session.isFinal)
        assertEquals(0, f.cpuReads)
    }

    @Test fun confirmationReadyCannotEndTheRecoveryPreparation() {
        val f = Fixture()
        f.openRecovery()
        f.emit(DeploymentPoint.RETURN_FRAME_READY)
        f.emit(DeploymentPoint.GUI_PRE_BEGIN, role = DeploymentRole.GUI, phase = Phase.CONFIRM, index = 4)
        f.emit(DeploymentPoint.GUI_PRE_END, role = DeploymentRole.GUI, phase = Phase.CONFIRM, index = 4)
        f.emit(DeploymentPoint.GUI_REQUEST_READY, role = DeploymentRole.GUI, phase = Phase.CONFIRM, index = 4)
        assertFalse(f.session.isFinal)
        assertEquals(1, f.cpuReads)
        assertEquals(true, f.session.snapshot()["check_used"])
    }

    @Test fun plannerFinishIntentDoesNotCloseUntilCoordinatorTerminal() {
        val f = Fixture()
        f.openRecovery()
        f.emit(DeploymentPoint.RETURN_FRAME_READY)
        f.emit(DeploymentPoint.PLANNER_FINISH, role = DeploymentRole.PLANNER, index = 2)
        assertFalse(f.session.isFinal)
        assertEquals(1, f.cpuReads)
        f.cpu += 9; f.now += 2_000_000L
        f.state = RunState.ENDED
        f.emit(DeploymentPoint.TASK_TERMINAL, runtimeEndReason = DeploymentRuntimeEndReason.MODEL_DECLARED_COMPLETE)
        assertEquals("DIRECT_FINISH", f.session.snapshot()["reason"])
        assertEquals(9L, f.session.snapshot()["cpu_ms"])
        assertEquals(false, f.session.snapshot()["execution_request_ready"])
    }

    @Test fun missedManualTransitionDiscardsFinalEndpointWithoutReading() {
        val f = Fixture()
        f.openRecovery()
        val cpuReads = f.cpuReads; val rssReads = f.rssReads
        f.state = RunState.MANUAL
        f.emit(DeploymentPoint.STATE, state = RunState.MANUAL)
        f.observer.sample()
        assertEquals(cpuReads, f.cpuReads)
        assertEquals(rssReads, f.rssReads)
        assertEquals("CENSORED", f.session.snapshot()["status"])
        assertNull(f.session.snapshot()["cpu_ms"])
    }

    @Test fun preTransitionInterruptClosesBeforePublishAndKeepsConservativeMissingEndpoint() {
        val f = Fixture()
        f.openRecovery(); f.cpu += 4
        f.emit(DeploymentPoint.STATE, state = RunState.MANUAL)
        f.state = RunState.MANUAL
        assertEquals(2, f.cpuReads)
        // The platform gate was still allowed to close, but the pure MANUAL ledger
        // conservatively refuses to treat an interrupt as a complete CPU window.
        assertNull(f.session.snapshot()["cpu_ms"])
        assertEquals("CENSORED", f.session.snapshot()["status"])
        val count = f.rssReads
        f.observer.sample()
        assertEquals(count, f.rssReads)
    }

    @Test fun lateOldTokensAndResponsesCannotMutateNewPrefixAccounting() {
        val f = Fixture()
        val oldToken = f.observer.beginWork(DeploymentWorkKind.PREPARATION)!!
        val oldEpoch = f.observer.signalEpoch()
        f.openRecovery()
        val wallReads = f.wallReads
        f.emit(DeploymentPoint.RESPONSE_BYTES_READY, role = DeploymentRole.GUI, signalEpoch = oldEpoch)
        assertEquals(wallReads, f.wallReads)
        f.emit(DeploymentPoint.GUI_CALL_END, role = DeploymentRole.GUI, index = 3)
        assertEquals(wallReads, f.wallReads)
        oldToken.end(); oldToken.end()
        f.observer.finish()
        assertEquals(true, f.session.snapshot()["old_work_in_flight_at_start"])
        val health = f.observer.health()!!
        assertEquals(1, health["outstanding_at_window_start"])
        assertEquals(0, health["manual_resource_reads"])
        assertEquals(1, (health["work_ended"] as Map<*, *>)["PREPARATION"])
    }

    @Test fun unavailableEnvironmentAndWorkerFaultNeverTakeAFinalRead() {
        val f = Fixture("IDLE")
        f.observer.startIdle()
        f.ready = false
        f.observer.sample()
        assertEquals(1, f.cpuReads)
        assertNull(f.session.snapshot()["cpu_ms"])
        val g = Fixture("IDLE")
        g.observer.startIdle(); g.main = false
        g.emit(DeploymentPoint.STATE, state = RunState.IDLE)
        assertEquals(1, g.cpuReads)
        g.main = true; g.pending.toList().forEach { it() }
        assertEquals("INVALID", g.session.snapshot()["status"])
        assertEquals(1, g.cpuReads)
    }

    @Test fun independentArmsHaveDifferentResponseEpochs() {
        var serial = 0L
        val first = Fixture(epoch = { ++serial })
        first.openRecovery()
        val old = first.observer.signalEpoch()
        first.observer.finish()
        val second = Fixture(epoch = { ++serial })
        second.openRecovery()
        assertNotEquals(old, second.observer.signalEpoch())
        val reads = second.wallReads
        second.emit(DeploymentPoint.RESPONSE_LOCAL_END, role = DeploymentRole.GUI, signalEpoch = old)
        assertEquals(reads, second.wallReads)
    }

    private class Fixture(mode: String = "RECOVERY_PREFIX", epoch: (() -> Long)? = null) {
        var state = RunState.IDLE
        var ready = true
        var main = true
        var now = 1_000_000_000L
        var cpu = 100L
        var rss = 100L
        var cpuReads = 0
        var rssReads = 0
        var wallReads = 0
        var seals = 0
        var serial = 0L
        val pending = mutableListOf<() -> Unit>()
        val session = DeploymentSupplementSession("D1", mode)
        val observer = DeploymentSupplementObserver(session, { state }, { ready }, { main },
            { wallReads++; now }, { now / 1_000_000 }, { cpuReads++; cpu }, { rssReads++; rss },
            epoch ?: { ++serial }, { pending.add(it) }, { seals++ })

        fun emit(point: DeploymentPoint, role: DeploymentRole = DeploymentRole.NONE,
                 phase: Phase = Phase.ORIGINAL, index: Int = 0, control: DeploymentControl = DeploymentControl.NONE,
                 harness: Boolean = true, state: RunState? = null,
                 runtimeEndReason: DeploymentRuntimeEndReason = DeploymentRuntimeEndReason.NONE,
                 signalEpoch: Long? = null) {
            observer.onSignal(DeploymentSignal(point, role = role, phase = phase, index = index,
                control = control, harness = harness, state = state, runtimeEndReason = runtimeEndReason,
                signalEpoch = signalEpoch))
        }

        fun toManual() {
            emit(DeploymentPoint.SUBMIT, harness = true)
            state = RunState.AUTO
            emit(DeploymentPoint.TASK_START, harness = true)
            emit(DeploymentPoint.CONTROL_INPUT, control = DeploymentControl.TAKEOVER)
            emit(DeploymentPoint.CONTROL_HANDLER, control = DeploymentControl.TAKEOVER)
            emit(DeploymentPoint.DISPATCH_GATE)
            emit(DeploymentPoint.STATE, state = RunState.MANUAL)
            state = RunState.MANUAL
            emit(DeploymentPoint.MANUAL_GRANTED)
        }

        fun openRecovery() {
            toManual()
            emit(DeploymentPoint.RETURN_ACCEPTED, control = DeploymentControl.RETURN)
            emit(DeploymentPoint.STATE, state = RunState.PREPARING)
            state = RunState.PREPARING
            emit(DeploymentPoint.RETURN_RESOURCE_BEGIN, index = 3)
            assertTrue(session.resourceOpen)
        }
    }
}
