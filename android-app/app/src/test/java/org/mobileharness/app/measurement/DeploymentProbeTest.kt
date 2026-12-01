package org.mobileharness.app.measurement

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class DeploymentProbeTest {
    @Test fun disabledProbeCreatesNoObserverWorkAndDoesNotRequireAnyClock() {
        assertFalse(DeploymentProbe.isActive)
        DeploymentProbe.emit(DeploymentPoint.TASK_START)
        assertNull(DeploymentProbe.beginOwned(DeploymentWorkKind.CAPTURE))
        assertNull(DeploymentProbe.signalEpoch())
        DeploymentProbe.endOwned(null)
        assertFalse(DeploymentProbe.isActive)
    }

    @Test fun installRemoveUseExactOwnerAndObserverFailureCannotEscape() {
        val before = DeploymentProbe.failureCount
        val faultCallbacks = AtomicInteger()
        val owner = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) { throw IllegalStateException("unused") }
            override fun beginWork(kind: DeploymentWorkKind): DeploymentWork? { throw IllegalStateException("unused") }
            override fun onProbeFault() { faultCallbacks.incrementAndGet() }
        }
        val other = object : DeploymentSink { override fun onSignal(signal: DeploymentSignal) = Unit }
        assertTrue(DeploymentProbe.install(owner))
        try {
            assertFalse(DeploymentProbe.install(other))
            assertFalse(DeploymentProbe.remove(other))
            DeploymentProbe.emit(DeploymentPoint.TASK_START)
            assertNull(DeploymentProbe.beginOwned(DeploymentWorkKind.BODY))
            assertEquals(before + 2, DeploymentProbe.failureCount)
            assertEquals(2, faultCallbacks.get())
        } finally { assertTrue(DeploymentProbe.remove(owner)) }
    }

    @Test fun aFailClosedCallbackIsNotifiedOnceAndItsFailureCannotEscapeOrRecurse() {
        val before = DeploymentProbe.failureCount
        val faultCallbacks = AtomicInteger()
        val owner = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) { throw IllegalStateException("unused") }
            override fun onProbeFault() {
                faultCallbacks.incrementAndGet()
                throw IllegalStateException("unused")
            }
        }
        assertTrue(DeploymentProbe.install(owner))
        try {
            DeploymentProbe.emit(DeploymentPoint.TASK_START)
            assertEquals(1, faultCallbacks.get())
            assertEquals(before + 2, DeploymentProbe.failureCount)
        } finally { assertTrue(DeploymentProbe.remove(owner)) }
    }

    @Test fun oldWorkRetiresExactlyOnceWithoutWritingToNewOwner() {
        val first = AtomicInteger(); val second = AtomicInteger()
        val old = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) = Unit
            override fun beginWork(kind: DeploymentWorkKind) = DeploymentWork { first.incrementAndGet() }
        }
        val fresh = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) = Unit
            override fun beginWork(kind: DeploymentWorkKind) = DeploymentWork { second.incrementAndGet() }
        }
        assertTrue(DeploymentProbe.install(old))
        val work = checkNotNull(DeploymentProbe.beginOwned(DeploymentWorkKind.RUNTIME))
        assertTrue(DeploymentProbe.remove(old))
        assertTrue(DeploymentProbe.install(fresh))
        try {
            DeploymentProbe.endOwned(work); DeploymentProbe.endOwned(work)
            assertEquals(1, first.get()); assertEquals(0, second.get())
            DeploymentProbe.endOwned(DeploymentProbe.beginOwned(DeploymentWorkKind.RUNTIME))
            assertEquals(1, second.get())
        } finally { DeploymentProbe.remove(fresh) }
    }

    @Test fun numericSignalScopeIsCapturedWithoutChangingObserverOwnership() {
        val events = mutableListOf<DeploymentSignal>()
        val owner = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) { events.add(signal) }
            override fun signalEpoch() = 17L
        }
        assertTrue(DeploymentProbe.install(owner))
        try {
            val epoch = DeploymentProbe.signalEpoch()
            assertEquals(17L, epoch)
            DeploymentProbe.emit(DeploymentPoint.RESPONSE_UNAVAILABLE, signalEpoch = epoch)
            assertEquals(17L, events.single().signalEpoch)
        } finally { DeploymentProbe.remove(owner) }
    }

    @Test fun signalScopeFailureIsIsolatedAndNotifiedWithoutEscaping() {
        val failuresBefore = DeploymentProbe.failureCount
        var notified = 0
        val owner = object : DeploymentSink {
            override fun onSignal(signal: DeploymentSignal) = Unit
            override fun signalEpoch(): Long? = error("SYNTHETIC_SCOPE_FAILURE")
            override fun onProbeFault() { notified++ }
        }
        assertTrue(DeploymentProbe.install(owner))
        try {
            assertNull(DeploymentProbe.signalEpoch())
            assertEquals(failuresBefore + 1, DeploymentProbe.failureCount)
            assertEquals(1, notified)
        } finally { DeploymentProbe.remove(owner) }
    }
}
