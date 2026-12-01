package org.mobileharness.app.model

import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import org.mobileharness.app.measurement.DeploymentProbe
import org.mobileharness.app.measurement.DeploymentWork
import org.mobileharness.app.measurement.DeploymentWorkKind

/** Internal measurement variants, never a user-facing setting or model input. */
internal enum class PreparationMode { REFERENCE, CHUNKED, CANCELLABLE, PIPELINED }
internal enum class PreparationRole { GUI, PLANNER }
internal enum class PreparationStage { BOUNDARY, KEY, CONTEXT, BASE64, JSON, COPY }

/** In-process lifecycle only. Implementations must not export identities or block under locks. */
internal interface PreparationObserver {
    fun started(control: PreparationControl, role: PreparationRole) = Unit
    fun stage(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, entering: Boolean) = Unit
    fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) = Unit
    fun invalidated(control: PreparationControl) = Unit
    fun cancellationObserved(control: PreparationControl, stage: PreparationStage, internalCheck: Boolean) = Unit
    fun workExited(control: PreparationControl) = Unit
    fun workerCleaned(control: PreparationControl) = Unit
    fun bodyCreated(control: PreparationControl) = Unit
    fun bodyCleared(control: PreparationControl) = Unit
}

/** One preparation owner, with sticky invalidation independent of a coroutine Job. */
internal class PreparationControl(
    val mode: PreparationMode = PreparationMode.REFERENCE,
    private val checkOwner: () -> Unit = {},
    private val observer: PreparationObserver? = null,
    private val lifecycleObserver: PreparationLifecycleObserver? = null,
    private val costObserver: PreparationCostObserver? = null,
) {
    private val invalid = AtomicBoolean()
    private val observed = AtomicBoolean()
    private val exited = AtomicBoolean()
    private val cleaned = AtomicBoolean()
    private val bodyWasCleared = AtomicBoolean()
    @Volatile private var deploymentPreparation: DeploymentWork? = null
    @Volatile private var deploymentBody: DeploymentWork? = null

    fun invalidate() {
        if (invalid.compareAndSet(false, true)) notify { it.invalidated(this) }
    }

    fun started(role: PreparationRole) {
        if (deploymentPreparation == null && !cleaned.get())
            deploymentPreparation = DeploymentProbe.beginOwned(DeploymentWorkKind.PREPARATION)
        notify { it.started(this, role) }
        notifyLifecycle { it.started(this, role) }
    }

    /** Original outer checks remain active in all three variants. */
    fun boundary() = check(PreparationStage.BOUNDARY, false)

    fun checkpoint(stage: PreparationStage, imageOrdinal: Int = -1, completed: Long = 0, total: Long = 0) {
        notify { it.checkpoint(this, stage, imageOrdinal, completed, total) }
        if (mode == PreparationMode.CANCELLABLE || mode == PreparationMode.PIPELINED) check(stage, true)
    }

    fun <T> stage(stage: PreparationStage, imageOrdinal: Int = -1, block: () -> T): T {
        notify { it.stage(this, stage, imageOrdinal, true) }
        try {
            checkpoint(stage, imageOrdinal)
            return block()
        } finally {
            notify { it.stage(this, stage, imageOrdinal, false) }
        }
    }

    fun workExited() {
        if (exited.compareAndSet(false, true)) {
            notify { it.workExited(this) }
            notifyLifecycle { it.workExited(this) }
        }
    }

    fun workerCleaned() {
        if (cleaned.compareAndSet(false, true)) {
            notify { it.workerCleaned(this) }
            notifyLifecycle { it.workerCleaned(this) }
            DeploymentProbe.endOwned(deploymentPreparation)
        }
    }

    fun bodyCreated() {
        if (deploymentBody == null && !bodyWasCleared.get())
            deploymentBody = DeploymentProbe.beginOwned(DeploymentWorkKind.BODY)
        notify { it.bodyCreated(this) }
        notifyLifecycle { it.bodyCreated(this) }
    }

    /** Called after an owned complete request body has actually been wiped. */
    fun bodyCleared() {
        if (bodyWasCleared.compareAndSet(false, true)) {
            notify { it.bodyCleared(this) }
            notifyLifecycle { it.bodyCleared(this) }
            DeploymentProbe.endOwned(deploymentBody)
        }
    }

    /** These observers never check cancellation, read a clock or change work on the disabled path. */
    fun costBegin(stage: PreparationCostStage, imageOrdinal: Int = -1): Any? {
        val current = costObserver ?: return null
        return try { current.begin(this, stage, imageOrdinal) } catch (_: Throwable) { null }
    }

    fun costEnd(token: Any?, status: PreparationCostStatus = PreparationCostStatus.COMPLETE,
        capacityBytes: Long = -1, writtenBytes: Long = -1, clearedBytes: Long = -1) {
        if (token == null) return
        val current = costObserver ?: return
        try { current.end(this, token, status, capacityBytes, writtenBytes, clearedBytes) }
        catch (_: Throwable) { /* The observer records its own invalid evidence. */ }
    }

    internal inline fun <T> cost(stage: PreparationCostStage, imageOrdinal: Int = -1,
        capacityBytes: Long = -1, writtenBytes: Long = -1, clearedBytes: Long = -1,
        block: () -> T): T {
        val token = costBegin(stage, imageOrdinal) ?: return block()
        var status = PreparationCostStatus.COMPLETE
        try { return block() }
        catch (cancelled: CancellationException) { status = PreparationCostStatus.CANCELLED; throw cancelled }
        catch (failure: Throwable) { status = PreparationCostStatus.FAILED; throw failure }
        finally { costEnd(token, status, capacityBytes, writtenBytes, clearedBytes) }
    }

    private fun check(stage: PreparationStage, internalCheck: Boolean) {
        try {
            checkOwner()
            if (invalid.get()) throw CancellationException("PREPARATION_RETIRED")
        } catch (cancelled: CancellationException) {
            // A preparation cannot become valid again after observing owner cancellation.
            invalidate()
            if (observed.compareAndSet(false, true)) {
                notify { it.cancellationObserved(this, stage, internalCheck) }
            }
            throw cancelled
        }
    }

    private inline fun notify(block: (PreparationObserver) -> Unit) {
        val current = observer ?: return
        // Diagnostic failures cannot change request bytes, exceptions or control ownership.
        try { block(current) } catch (_: Exception) { /* Observer records its own invalid evidence. */ }
    }

    private inline fun notifyLifecycle(block: (PreparationLifecycleObserver) -> Unit) {
        val current = lifecycleObserver ?: return
        try { block(current) } catch (_: Throwable) { /* Measurement-only evidence. */ }
    }
}
