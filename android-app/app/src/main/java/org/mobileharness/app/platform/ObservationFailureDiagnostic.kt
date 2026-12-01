package org.mobileharness.app.platform

/** Last failed observation only. Values describe our pipeline, with no target content or identity. */
internal class ObservationFailureDiagnostic(private val startedMs: Long) {
    enum class Stage {
        BEGIN, LAUNCH_HANDSHAKE, PACKAGE_CHECK, GEOMETRY_CHECK, OVERLAY_HIDE,
        FIRST_DISPLAY_FRAME, SECOND_DISPLAY_FRAME, OVERLAY_SETTLE, POST_HIDE_VALIDATION, CAPTURE,
    }
    enum class Failure { SCREENSHOT_FAILED, AUTHORIZATION_UNAVAILABLE, OTHER_FAILURE }

    private var stage = Stage.BEGIN
    private var stageStartedMs = startedMs
    private var timeout = false
    private var hideRequested = false
    private var hideReturned = false
    private var firstRequested = false
    private var firstCompleted = false
    private var secondRequested = false
    private var secondCompleted = false
    private var captureEntered = false

    fun enter(stage: Stage, nowMs: Long) {
        this.stage = stage
        stageStartedMs = nowMs
    }

    fun overlayHideStarted(nowMs: Long) {
        enter(Stage.OVERLAY_HIDE, nowMs)
        hideRequested = true
    }
    fun overlayHideReturned() { hideReturned = true }

    fun frameStarted(first: Boolean, nowMs: Long) {
        enter(if (first) Stage.FIRST_DISPLAY_FRAME else Stage.SECOND_DISPLAY_FRAME, nowMs)
        if (first) firstRequested = true else secondRequested = true
    }
    fun frameCompleted(first: Boolean) {
        if (first) firstCompleted = true else secondCompleted = true
    }
    fun captureStarted(nowMs: Long) {
        enter(Stage.CAPTURE, nowMs)
        captureEntered = true
    }
    fun timedOut() { timeout = true }

    fun snapshot(failure: Failure, finishedMs: Long): Map<String, Any> = linkedMapOf(
        "schema" to "0.1.0-OBSERVATION-FAILURE-DIAGNOSTIC",
        "scope" to "OWN_CONTENT_FREE_OBSERVATION_FAILURE",
        "failure" to failure.name,
        "stage" to stage.name,
        "timed_out" to timeout,
        "elapsed_ms" to (finishedMs - startedMs).coerceAtLeast(0L),
        "stage_elapsed_ms" to (finishedMs - stageStartedMs).coerceAtLeast(0L),
        "overlay_hide_requested" to hideRequested,
        "overlay_hide_returned" to hideReturned,
        "first_frame_requested" to firstRequested,
        "first_frame_completed" to firstCompleted,
        "second_frame_requested" to secondRequested,
        "second_frame_completed" to secondCompleted,
        "capture_entered" to captureEntered,
    )
}
