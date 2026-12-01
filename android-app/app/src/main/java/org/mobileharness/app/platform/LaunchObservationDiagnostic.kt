package org.mobileharness.app.platform

/** Closed launch-handshake counters. No package, window, image or input data is retained. */
internal class LaunchObservationDiagnostic(private val startedMs: Long) {
    enum class PackageRelation { TARGET, SOURCE, UNAVAILABLE, OTHER_AUTHORIZED }
    enum class Outcome { READY, TIMEOUT, UNEXPECTED_AUTHORIZED_PACKAGE, UNAUTHORIZED_PACKAGE, INVALIDATED, CANCELLED, GUARD_FAILED }

    private var targetSamples = 0
    private var sourceSamples = 0
    private var unavailableSamples = 0
    private var otherAuthorizedSamples = 0
    private var matchingSinceMs: Long? = null
    private var matchingSamples = 0
    private var maxMatchingSamples = 0
    private var maxMatchingSpanMs = 0L
    private var frameWaitsRequested = 0
    private var frameWaitsCompleted = 0

    fun sample(relation: PackageRelation, nowMs: Long) {
        when (relation) {
            PackageRelation.TARGET -> {
                targetSamples++
                val since = matchingSinceMs
                if (since == null || nowMs < since) {
                    matchingSinceMs = nowMs
                    matchingSamples = 1
                } else matchingSamples++
                maxMatchingSamples = maxOf(maxMatchingSamples, matchingSamples)
                maxMatchingSpanMs = maxOf(maxMatchingSpanMs, nowMs - checkNotNull(matchingSinceMs))
            }
            PackageRelation.SOURCE -> sourceSamples++
            PackageRelation.UNAVAILABLE -> unavailableSamples++
            PackageRelation.OTHER_AUTHORIZED -> otherAuthorizedSamples++
        }
        if (relation != PackageRelation.TARGET) {
            matchingSinceMs = null
            matchingSamples = 0
        }
    }

    fun frameWaitStarted() { frameWaitsRequested++ }
    fun frameWaitCompleted() { frameWaitsCompleted++ }

    fun snapshot(outcome: Outcome, finishedMs: Long): Map<String, Any> = linkedMapOf(
        "schema" to "0.1.0-LAUNCH-OBSERVATION-DIAGNOSTIC",
        "scope" to "OWN_CONTENT_FREE_LAUNCH_HANDSHAKE",
        "outcome" to outcome.name,
        "elapsed_ms" to (finishedMs - startedMs).coerceAtLeast(0L),
        "samples" to targetSamples + sourceSamples + unavailableSamples + otherAuthorizedSamples,
        "target_samples" to targetSamples,
        "source_samples" to sourceSamples,
        "unavailable_samples" to unavailableSamples,
        "other_authorized_samples" to otherAuthorizedSamples,
        "max_target_streak_samples" to maxMatchingSamples,
        "max_target_observed_span_ms" to maxMatchingSpanMs,
        "frame_waits_requested" to frameWaitsRequested,
        "frame_waits_completed" to frameWaitsCompleted,
    )
}
