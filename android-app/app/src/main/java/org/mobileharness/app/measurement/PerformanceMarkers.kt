package org.mobileharness.app.measurement

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

/** Fixed names only: the marker interface cannot accept tasks, pixels, keys or URLs. */
enum class MeasureStage {
    CONTROL_INPUT, CONTROL_HANDLER, DISPATCH_GATE, NATIVE_TERMINAL, MANUAL_GRANTED,
    RETURN_ACCEPTED, RETURN_CAPTURE_OPEN, RETURN_FRAME_READY, FIRST_DISPATCH,
    CAPTURE_REQUEST, CAPTURE_CALLBACK, PIXEL_COPY, PNG_ENCODE, PNG_OUTPUT_COPY,
    REQUEST_PREFLIGHT, KEY_RESOLVE, BASE64_ENCODE, JSON_ENCODE,
    HTTP_UPLOAD, HTTP_RESPONSE_READ, RESPONSE_PARSE, AUDIT_APPEND, TASK_PERSIST,
    HISTORY_RECOVERY, WORK_RETIRE, SYNTHETIC_WORK,
    // Parent of PNG_ENCODE/PNG_OUTPUT_COPY; never sum it with those child spans.
    PNG_COMPLETE,
}

enum class MeasureStatus { COMPLETE, FAILED, CANCELLED }

/** Android-specific bridges must use fixed stage names and an asynchronous cookie. */
interface MeasureTrace {
    fun begin(stage: MeasureStage, cookie: Int)
    fun end(stage: MeasureStage, cookie: Int)
}

/** Identifies a slot owned by one recorder; it never retains application content. */
class MeasureSpan internal constructor(
    internal val owner: MeasurementRecorder,
    internal val index: Int,
)

/**
 * Off unless the isolated synthetic entry point explicitly installs a recorder.
 * The disabled path performs no clock read, record allocation or file/network I/O.
 * Production callers cannot add fields or register callbacks accepting payloads.
 */
object PerformanceMarkers {
    private val active = AtomicReference<MeasurementRecorder?>(null)
    // Serialize activation with close; begin/end keep their existing fast path.
    private val activationLock = Any()

    fun begin(stage: MeasureStage): MeasureSpan? = active.get()?.begin(stage)

    fun end(span: MeasureSpan?, status: MeasureStatus = MeasureStatus.COMPLETE) {
        span?.owner?.end(span, status)
    }

    fun mark(stage: MeasureStage) {
        val recorder = active.get() ?: return
        recorder.mark(stage)
    }

    inline fun <T> measure(stage: MeasureStage, block: () -> T): T {
        val span = begin(stage) ?: return block()
        var status = MeasureStatus.COMPLETE
        try {
            return block()
        } catch (cancelled: CancellationException) {
            status = MeasureStatus.CANCELLED
            throw cancelled
        } catch (failure: Throwable) {
            status = MeasureStatus.FAILED
            throw failure
        } finally {
            end(span, status)
        }
    }

    internal fun install(recorder: MeasurementRecorder): Boolean = synchronized(activationLock) {
        !recorder.isClosed && active.compareAndSet(null, recorder)
    }

    /** A stale owner cannot uninstall or write into a newer trial. */
    internal fun remove(recorder: MeasurementRecorder) = synchronized(activationLock) {
        if (active.compareAndSet(recorder, null)) recorder.close()
    }
}
