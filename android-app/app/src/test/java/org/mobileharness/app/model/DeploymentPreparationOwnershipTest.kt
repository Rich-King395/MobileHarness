package org.mobileharness.app.model

import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.measurement.DeploymentProbe
import org.mobileharness.app.measurement.DeploymentSignal
import org.mobileharness.app.measurement.DeploymentSink
import org.mobileharness.app.measurement.DeploymentWork
import org.mobileharness.app.measurement.DeploymentWorkKind

class DeploymentPreparationOwnershipTest {
    @Test fun invalidationDoesNotRetireAnExecutingWorkerOrAnUnclearedBody() {
        val sink = Owners()
        assertTrue(DeploymentProbe.install(sink))
        try {
            val control = PreparationControl()
            control.started(PreparationRole.GUI)
            control.bodyCreated()
            assertEquals(listOf(DeploymentWorkKind.PREPARATION, DeploymentWorkKind.BODY), sink.started)
            control.invalidate()
            control.workExited()
            assertTrue(sink.ended.isEmpty())
            control.workerCleaned()
            assertEquals(listOf(DeploymentWorkKind.PREPARATION), sink.ended)
            control.bodyCleared()
            control.bodyCleared()
            control.workerCleaned()
            assertEquals(sink.started, sink.ended)
        } finally { DeploymentProbe.remove(sink) }
    }

    @Test fun lateOldPreparationCleanupCannotRetireANewRecorderOwner() {
        val old = Owners()
        val fresh = Owners()
        assertTrue(DeploymentProbe.install(old))
        val control = PreparationControl()
        try {
            control.started(PreparationRole.PLANNER)
            control.bodyCreated()
        } finally { DeploymentProbe.remove(old) }
        assertTrue(DeploymentProbe.install(fresh))
        try {
            control.workerCleaned()
            control.bodyCleared()
            assertEquals(old.started, old.ended)
            assertTrue(fresh.started.isEmpty())
            assertTrue(fresh.ended.isEmpty())
        } finally { DeploymentProbe.remove(fresh) }
    }

    private class Owners : DeploymentSink {
        val started = mutableListOf<DeploymentWorkKind>()
        val ended = mutableListOf<DeploymentWorkKind>()
        override fun onSignal(signal: DeploymentSignal) = Unit
        override fun beginWork(kind: DeploymentWorkKind): DeploymentWork {
            started.add(kind)
            return DeploymentWork { ended.add(kind) }
        }
    }
}
