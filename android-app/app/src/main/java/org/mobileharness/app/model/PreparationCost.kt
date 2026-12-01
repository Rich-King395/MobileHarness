package org.mobileharness.app.model

/** Fixed, content-free coarse boundaries. Nested records are inclusive, never additive. */
internal enum class PreparationCostStage {
    BASE64_TOTAL, BASE64_ALLOCATE, BASE64_BUILD, BASE64_CLEANUP,
    JSON_CAPACITY, JSON_ALLOCATE, JSON_SERIALIZE, JSON_FLUSH,
    BODY_COPY, JSON_FINISH, JSON_CLEANUP, BODY_CLEANUP,
}

internal enum class PreparationCostStatus { COMPLETE, CANCELLED, FAILED }

/** Separate from hot checkpoints so an endpoint-only observer has no per-block callbacks. */
internal interface PreparationLifecycleObserver {
    fun started(control: PreparationControl, role: PreparationRole) = Unit
    fun workExited(control: PreparationControl) = Unit
    fun workerCleaned(control: PreparationControl) = Unit
    fun bodyCreated(control: PreparationControl) = Unit
    fun bodyCleared(control: PreparationControl) = Unit
}

/** Tokens and control identities stay in process; negative byte counts mean not instrumented. */
internal interface PreparationCostObserver {
    fun begin(control: PreparationControl, stage: PreparationCostStage, imageOrdinal: Int): Any?
    fun end(control: PreparationControl, token: Any, status: PreparationCostStatus,
        capacityBytes: Long, writtenBytes: Long, clearedBytes: Long)
}
