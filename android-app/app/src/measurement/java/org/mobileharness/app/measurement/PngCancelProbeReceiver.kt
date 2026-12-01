package org.mobileharness.app.measurement

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.core.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Fixed synthetic work, privileged shell entry only. No production image path is replaced. */
class PngCancelProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val selection = runCatching { PngCancelSelection(
            PngTailProfile.valueOf(intent.getStringExtra("profile") ?: "FULL_PATTERN"),
            PngCancelTiming.valueOf(intent.getStringExtra("timing") ?: "EARLY"),
            PngCancelStrategy.valueOf(intent.getStringExtra("strategy") ?: "BASELINE"),
        ) }.getOrNull()
        if (selection == null) { resultCode = 2; resultData = failure("INVALID_ARGUMENT"); return }
        if (!busy.compareAndSet(false, true)) { resultCode = 3; resultData = failure("BUSY"); return }
        val pending = goAsync()
        executor.execute {
            try {
                pending.resultData = PngCancelProbe(selection).run().toString(); pending.resultCode = 0
            } catch (_: OutOfMemoryError) {
                pending.resultData = failure("PROBE_OOM"); pending.resultCode = 1
            } catch (_: TimeoutCancellationException) {
                pending.resultData = failure("TIMEOUT"); pending.resultCode = 1
            } catch (_: Exception) {
                pending.resultData = failure("PROBE_FAILED"); pending.resultCode = 1
            } finally { busy.set(false); pending.finish() }
        }
    }

    private companion object {
        const val ACTION = "org.mobileharness.app.measurement.RUN_PNG_CANCEL_PROBE"
        val executor = Executors.newSingleThreadExecutor()
        val busy = AtomicBoolean()
        fun failure(code: String) = "{\"measurement_version\":\"0.5.0\",\"status\":\"FAILED\",\"reason_code\":\"$code\"}"
    }
}

internal enum class PngCancelStrategy { BASELINE, CALLBACK_CANCEL }
internal enum class PngCancelTiming { EARLY, MID, LATE, NO_CANCEL }
internal data class PngCancelSelection(
    val profile: PngTailProfile, val timing: PngCancelTiming, val strategy: PngCancelStrategy,
) {
    val delayMs: Long get() = when (timing) {
        PngCancelTiming.EARLY -> 5L
        PngCancelTiming.MID -> if (profile == PngTailProfile.FULL_NOISE) 500L else 200L
        PngCancelTiming.LATE -> if (profile == PngTailProfile.FULL_NOISE) 1100L else 450L
        PngCancelTiming.NO_CANCEL -> 0L
    }
}

private class PngCancelOutput : ByteArrayOutputStream() {
    fun clear() { buf.fill(0); reset() }
    fun isCleared() = count == 0 && buf.all { it == 0.toByte() }
}

/** All timed state is owned by the synchronous encoder thread. CPU arrays never leave this process. */
private class CancelEncoding(
    private val bitmap: Bitmap,
    private val strategy: PngCancelStrategy,
    private val cancellation: AtomicBoolean,
) {
    val samples = PngCpuCheckpoints()
    val firstWrite = CompletableDeferred<Unit>()
    val returned = CompletableDeferred<Unit>()
    private val output = PngCancelOutput()
    private val firstWriteNs = AtomicLong()
    private var owner = 0L
    val stream = PngCancellationStream(output, strategy == PngCancelStrategy.CALLBACK_CANCEL,
        cancellation::get, beforeWrite = {
            samples.observeThread(Thread.currentThread().id)
            val now = System.nanoTime()
            if (firstWriteNs.compareAndSet(0L, now)) firstWrite.complete(Unit)
            checkpoint()
        })
    @Volatile var startNs = 0L
        private set
    @Volatile var returnNs = 0L
        private set
    @Volatile var nativeExit = "OTHER_EXCEPTION"
        private set
    var recoveryAttempted = false
        private set
    var recoverySuccess = false
        private set
    var recoverySameWorker = false
        private set
    var recoveryWallNs: Long? = null
        private set
    val firstWriteWallNs get() = firstWriteNs.get()
    val outputBytes get() = output.size()

    private fun checkpoint() {
        val before = System.nanoTime()
        val cpu = Debug.threadCpuTimeNanos()
        val after = System.nanoTime()
        samples.add(before, cpu, after, Thread.currentThread().id)
    }

    fun encode() {
        owner = Thread.currentThread().id
        try {
            PerformanceMarkers.measure(MeasureStage.PNG_ENCODE) {
                checkpoint(); startNs = System.nanoTime()
                try {
                    nativeExit = if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                        "BOOLEAN_TRUE" else "BOOLEAN_FALSE"
                } catch (_: PngWriteCancelledIOException) {
                    nativeExit = "CONTROLLED_IO_EXCEPTION"
                } catch (_: Exception) {
                    nativeExit = "OTHER_EXCEPTION"
                } finally {
                    // This marker is before recorder finishing, recovery, verification and clearing.
                    returnNs = System.nanoTime(); checkpoint()
                }
            }
        } finally { returned.complete(Unit) }
    }

    fun copyBytes() = output.toByteArray()
    fun clear(): Boolean { output.clear(); return output.isCleared() }

    /** Same physical worker, but outside the measured compress interval. */
    fun recover() {
        recoveryAttempted = true
        recoverySameWorker = owner == Thread.currentThread().id
        val started = System.nanoTime()
        val small = Bitmap.createBitmap(128, 256, Bitmap.Config.ARGB_8888)
        var bytes: ByteArray? = null
        val destination = PngCancelOutput()
        try {
            small.eraseColor(Color.rgb(232, 239, 247))
            val fresh = PngCancellationStream(destination, true, { false })
            if (!small.compress(Bitmap.CompressFormat.PNG, 100, fresh)) return
            bytes = destination.toByteArray()
            val check = PngEncodingEquivalence.verify(small, bytes)
            recoverySuccess = recoverySameWorker && check.referenceEncodeSucceeded && check.referenceDecoded &&
                check.actualDecoded && check.byteIdentical && check.dimensionsEqual &&
                check.pixelsEqualToReference && check.pixelsEqualToSource && !fresh.hasRejected
        } finally {
            bytes?.fill(0); destination.clear(); small.recycle()
            recoveryWallNs = System.nanoTime() - started
        }
    }
}

/** No real screen, UI tree, model/profile store, input dispatch or network is involved. */
private class PngCancelProbe(private val selection: PngCancelSelection) {
    private val bitmap = fixture(selection.profile)
    private val cancellation = AtomicBoolean()
    private val cancellationWall = AtomicLong()
    private val cancellationArmed = AtomicBoolean()
    private val encoding = CancelEncoding(bitmap, selection.strategy, cancellation)
    private var equivalence: PngEncodingEquivalenceResult? = null
    private var verificationStatus = "NOT_PERFORMED"

    fun run(): JSONObject = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var captureEnabled = false
        var captureDisabledAtManual = false
        val manual = AtomicBoolean()
        val observationCancelled = AtomicBoolean()
        var observations = 0
        var manualObservations = 0
        var nativeDispatches = 0
        var guiCalls = 0
        var plannerCalls = 0
        var submitted = 0L
        var origin = 0L
        var worker: Job? = null
        val workerOutcome = CompletableDeferred<Throwable?>()
        val trace = object : MeasureTrace {
            override fun begin(stage: MeasureStage, cookie: Int) {
                // Initial start and final stop also close the gate. Arm only this takeover.
                if (stage == MeasureStage.DISPATCH_GATE && cancellationArmed.get() &&
                    cancellationWall.compareAndSet(0L, System.nanoTime())) cancellation.set(true)
            }
            override fun end(stage: MeasureStage, cookie: Int) = Unit
        }
        val recorder = MeasurementRecorder(clock = {
            System.nanoTime().also { if (origin == 0L) origin = it }
        }, capacity = 128, trace = trace)
        fun launchEncoding(verify: Boolean) {
            worker = workers.launch {
                var reference: ByteArray? = null
                var actual: ByteArray? = null
                try {
                    if (verify) {
                        val output = PngCancelOutput()
                        try {
                            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                            reference = output.toByteArray()
                        } finally { output.clear() }
                    }
                    encoding.encode()
                    if (verify && encoding.nativeExit == "BOOLEAN_TRUE") {
                        actual = encoding.copyBytes()
                        equivalence = PngEncodingEquivalence.verify(bitmap, actual, reference)
                        val checked = equivalence!!
                        verificationStatus = if (checked.referenceEncodeSucceeded && checked.referenceDecoded &&
                            checked.actualDecoded && checked.byteIdentical && checked.dimensionsEqual &&
                            checked.pixelsEqualToReference && checked.pixelsEqualToSource) "PASS" else "FAIL"
                    } else if (verify) verificationStatus = "FAIL"
                    encoding.recover()
                    workerOutcome.complete(null)
                } catch (failure: Throwable) {
                    encoding.firstWrite.completeExceptionally(failure)
                    workerOutcome.complete(failure)
                } finally { actual?.fill(0); reference?.fill(0) }
            }
        }
        val phone = object : PhonePort {
            override val connected = true
            override val inputInFlight = false
            override suspend fun observe(): ScreenFrame {
                check(captureEnabled); observations++
                if (manual.get()) manualObservations++
                check(observations == 1)
                launchEncoding(false)
                try { return CompletableDeferred<ScreenFrame>().await() }
                catch (cancelled: CancellationException) { observationCancelled.set(true); throw cancelled }
            }
            override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>,
                canDispatch: () -> Boolean): ActionResult { nativeDispatches++; error("No native input") }
            override fun setCaptureEnabled(enabled: Boolean) { captureEnabled = enabled }
            override fun showState(snapshot: RunSnapshot) {
                manual.set(snapshot.state == RunState.MANUAL)
                if (snapshot.state == RunState.MANUAL) captureDisabledAtManual = !captureEnabled
            }
        }
        val gateway = object : ModelGateway {
            override suspend fun gui(context: GuiContext): GuiReply { guiCalls++; error("No model") }
            override suspend fun planner(context: PlannerContext): PlannerDecision { plannerCalls++; error("No model") }
            override fun cancelAll() = Unit
        }
        val audit = object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) = Unit
            override fun event(event: String, data: Map<String, Any?>) = Unit
        }
        val coordinator = Coordinator(scope, gateway, phone, audit)
        var finalSnapshot: RunSnapshot? = null
        var outputBytes = 0
        var cleanupComplete = false
        try {
            check(PerformanceMarkers.install(recorder))
            withTimeout(9_000) {
                if (selection.timing == PngCancelTiming.NO_CANCEL) {
                    launchEncoding(true)
                } else {
                    val options = SessionOptions("Synthetic PNG cancellation", "synthetic.fixture", setOf("synthetic.fixture"),
                        true, 4, ModelProfile("https://example.invalid/v1", "synthetic", "test"),
                        ModelProfile("https://example.invalid/v1", "synthetic", "test"))
                    coordinator.start(options)
                    encoding.firstWrite.await()
                    cancellationArmed.set(true)
                    val deadline = encoding.startNs + selection.delayMs * 1_000_000L
                    val remaining = deadline - System.nanoTime()
                    if (remaining > 0) delay((remaining + 999_999L) / 1_000_000L)
                    submitted = System.nanoTime(); coordinator.takeover()
                    coordinator.snapshot.first { it.state == RunState.MANUAL }
                }
                encoding.returned.await(); worker?.join()
                workerOutcome.await()?.let { throw it }
                outputBytes = encoding.outputBytes
                if (selection.timing != PngCancelTiming.NO_CANCEL) {
                    coordinator.stop(); finalSnapshot = coordinator.snapshot.first { it.state == RunState.ENDED }
                }
            }
        } finally {
            withContext(NonCancellable) {
                scope.cancel(); workers.cancel()
                scope.coroutineContext.job.join(); workers.coroutineContext.job.join()
                PerformanceMarkers.remove(recorder)
                cleanupComplete = encoding.clear(); bitmap.recycle()
                cleanupComplete = cleanupComplete && bitmap.isRecycled
            }
        }
        val snapshot = recorder.snapshot()
        fun marker(stage: MeasureStage, after: Long): Long? = snapshot.records.firstOrNull {
            it.stage == stage && origin + it.startOffsetNs >= after
        }?.let { origin + it.startOffsetNs }
        val noCancel = selection.timing == PngCancelTiming.NO_CANCEL
        val handler = if (noCancel) null else marker(MeasureStage.CONTROL_HANDLER, submitted)
        val gate = handler?.let { marker(MeasureStage.DISPATCH_GATE, it) }
        val granted = gate?.let { marker(MeasureStage.MANUAL_GRANTED, it) }
        val first = encoding.firstWriteWallNs
        val returned = encoding.returnNs
        val samples = encoding.samples
        fun inside(t: Long?) = t != null && t >= first && t < returned
        fun cpu(t: Long?): PngCpuRemaining = when {
            noCancel || t == null -> PngCpuRemaining("NO_BOUNDARY")
            t >= returned -> PngCpuRemaining("EMPTY_CALL_ALREADY_RETURNED")
            else -> samples.remaining(t, first, returned, true)
        }
        val gateCpu = cpu(gate); val manualCpu = cpu(granted)
        val totalCpu = samples.lastCpu()?.let { last -> samples.firstCpu()?.let { last - it } }?.takeIf { it > 0 }
        val end = if (totalCpu != null && samples.threadMatch && samples.monotonic && samples.dropped == 0)
            samples.bracket(returned) else null
        val stream = encoding.stream
        val reject = stream.firstRejectionNs
        val signal = cancellationWall.get().takeIf { it > 0 }
        val expectedNative = if (selection.strategy == PngCancelStrategy.CALLBACK_CANCEL && !noCancel)
            stream.hasRejected && encoding.nativeExit in setOf("BOOLEAN_FALSE", "CONTROLLED_IO_EXCEPTION")
            else !stream.hasRejected && encoding.nativeExit == "BOOLEAN_TRUE"
        val markerComplete = noCancel || handler != null && gate != null && granted != null && signal != null
        val reason = when {
            !cleanupComplete -> "CLEANUP_FAILED"
            !encoding.recoverySuccess || !encoding.recoverySameWorker -> "RECOVERY_FAILED"
            stream.delegatedBytesAfterRejection != 0L -> "POST_REJECTION_FORWARD"
            noCancel && verificationStatus != "PASS" -> "OUTPUT_MISMATCH"
            !markerComplete -> "CONTROL_MARKER_MISSING"
            !noCancel && (!inside(submitted) || !inside(gate)) -> "MISSED_ENCODING_WINDOW"
            !noCancel && selection.strategy == PngCancelStrategy.CALLBACK_CANCEL && !stream.hasRejected &&
                encoding.nativeExit == "BOOLEAN_TRUE" -> "CANCEL_NOT_OBSERVED"
            !expectedNative -> "UNEXPECTED_NATIVE_RESULT"
            totalCpu == null || !samples.threadMatch || !samples.monotonic || samples.dropped > 0 -> "CHECKPOINT_UNAVAILABLE"
            !noCancel && gateCpu.availability != "BOUNDED" -> "CHECKPOINT_UNAVAILABLE"
            !noCancel && manualCpu.availability !in setOf("BOUNDED", "EMPTY_CALL_ALREADY_RETURNED") -> "CHECKPOINT_UNAVAILABLE"
            else -> "NONE"
        }
        val status = when (reason) {
            "NONE" -> "OK"
            "CONTROL_MARKER_MISSING", "MISSED_ENCODING_WINDOW", "CHECKPOINT_UNAVAILABLE", "CANCEL_NOT_OBSERVED" -> "INCONCLUSIVE"
            else -> "FAILED"
        }
        fun difference(end: Long?, start: Long?): Long? =
            if (end != null && start != null && end >= start) end - start else null
        return@runBlocking JSONObject().apply {
            put("measurement_version", "0.5.0"); put("profile", selection.profile.name)
            put("timing", selection.timing.name); put("strategy", selection.strategy.name)
            put("status", status); put("reason_code", reason); put("scope", "ISOLATED_SYNTHETIC")
            put("control_source", if (noCancel) "NONE" else "WORKER_COMMAND")
            put("cpu_source", "WORKER_DEBUG_THREAD_CPU_CHECKPOINTS"); put("cpu_interval_endpoint", "COMPRESS_CALL_EXIT_WALL")
            put("native_exit", encoding.nativeExit); put("gate_cpu_availability", gateCpu.availability)
            put("manual_cpu_availability", manualCpu.availability); put("verification_status", verificationStatus)
            put("takeover_requested", !noCancel); put("cancel_signal_set", cancellation.get())
            put("first_rejection_observed", stream.hasRejected); put("command_during_encode", !noCancel && inside(submitted))
            put("gate_during_encode", inside(gate)); put("manual_during_encode", inside(granted))
            put("worker_returned", worker?.isCompleted == true); put("checkpoint_thread_match", samples.threadMatch)
            put("checkpoint_monotonic", samples.monotonic); put("observation_wait_cancelled", observationCancelled.get())
            put("capture_disabled_at_manual", captureDisabledAtManual); put("partial_output_published", false)
            put("cleanup_complete", cleanupComplete); put("recovery_attempted", encoding.recoveryAttempted)
            put("recovery_success", encoding.recoverySuccess); put("recovery_same_worker", encoding.recoverySameWorker)
            value("normal_bytes_equal", equivalence?.byteIdentical); value("normal_dimensions_equal", equivalence?.dimensionsEqual)
            value("normal_pixels_equal", equivalence?.pixelsEqualToReference); value("normal_source_pixels_equal", equivalence?.pixelsEqualToSource)
            put("requested_delay_ms", selection.delayMs); put("encode_wall_ns", returned - encoding.startNs)
            put("output_bytes", outputBytes); put("write_callback_count", stream.writeCallbacks)
            put("forwarded_bytes", stream.forwardedBytes); put("rejected_write_count", stream.rejectedCount)
            put("callbacks_after_first_rejection", stream.callbacksAfterRejection)
            put("delegated_bytes_after_first_rejection", stream.delegatedBytesAfterRejection)
            put("checkpoint_count", samples.size); put("checkpoint_dropped", samples.dropped)
            put("max_checkpoint_read_wall_ns", samples.maxReadWallNs); put("max_checkpoint_gap_wall_ns", samples.maxGapWallNs)
            value("worker_cpu_ns", totalCpu); value("first_write_from_encode_start_ns", difference(first, encoding.startNs))
            value("submit_from_encode_start_ns", if (noCancel) null else difference(submitted, encoding.startNs))
            value("gate_from_encode_start_ns", difference(gate, encoding.startNs))
            value("manual_from_encode_start_ns", difference(granted, encoding.startNs))
            value("cancel_signal_from_encode_start_ns", difference(signal, encoding.startNs))
            value("first_rejection_from_encode_start_ns", difference(reject, encoding.startNs))
            value("submitted_to_handler_ns", if (noCancel) null else difference(handler, submitted))
            value("handler_to_gate_ns", difference(gate, handler))
            value("submitted_to_manual_ns", if (noCancel) null else difference(granted, submitted))
            value("gate_to_call_return_ns", difference(returned, gate)); value("manual_to_call_return_ns", difference(returned, granted))
            value("cancel_signal_to_first_rejection_ns", difference(reject, signal))
            value("cancel_signal_to_call_return_ns", difference(returned, signal))
            value("first_rejection_to_call_return_ns", difference(returned, reject))
            value("call_return_before_manual_ns", difference(granted, returned))
            value("gate_cpu_lower_ns", gateCpu.lowerNs); value("gate_cpu_upper_ns", gateCpu.upperNs)
            value("gate_cpu_width_ns", gateCpu.widthNs); value("gate_checkpoint_gap_wall_ns", gateCpu.gapWallNs)
            value("manual_cpu_lower_ns", manualCpu.lowerNs); value("manual_cpu_upper_ns", manualCpu.upperNs)
            value("manual_cpu_width_ns", manualCpu.widthNs); value("manual_checkpoint_gap_wall_ns", manualCpu.gapWallNs)
            value("return_cpu_bracket_width_ns", end?.let { it.upperCpu - it.lowerCpu })
            value("return_checkpoint_gap_wall_ns", end?.gapWallNs); value("recovery_wall_ns", encoding.recoveryWallNs)
            put("observations", observations); put("manual_observations", manualObservations); put("native_dispatch_count", nativeDispatches)
            put("gui_steps_used", finalSnapshot?.guiUsed ?: 0); put("planner_calls_used", finalSnapshot?.plannerUsed ?: 0)
            put("gui_gateway_calls", guiCalls); put("planner_gateway_calls", plannerCalls)
            put("complete_spans", snapshot.records.count { it.status == MeasureStatus.COMPLETE })
            put("cancelled_spans", snapshot.records.count { it.status == MeasureStatus.CANCELLED })
            put("failed_spans", snapshot.records.count { it.status == MeasureStatus.FAILED })
            put("dropped", snapshot.dropped); put("incomplete", snapshot.incomplete); put("errors", snapshot.errors)
        }
    }

    private fun JSONObject.value(key: String, value: Any?) { put(key, value ?: JSONObject.NULL) }

    private fun fixture(profile: PngTailProfile): Bitmap {
        val width = 1080; val height = 2280
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.rgb(232, 239, 247))
        when (profile) {
            PngTailProfile.FULL_FLAT -> Unit
            PngTailProfile.FULL_PATTERN -> {
                val canvas = Canvas(image); val paint = Paint().apply { isAntiAlias = true }
                paint.color = Color.rgb(47, 108, 173); canvas.drawRect(0f, 0f, width.toFloat(), 170f, paint)
                repeat(18) { row ->
                    val y = 210f + row * 110f
                    paint.color = if (row % 2 == 0) Color.WHITE else Color.rgb(218, 232, 246)
                    canvas.drawRect(28f, y, width - 28f, y + 90f, paint)
                    paint.color = Color.rgb(25, 38, 58); paint.textSize = 31f
                    canvas.drawText("Synthetic row $row fixture 0", 48f, y + 55f, paint)
                }
            }
            PngTailProfile.FULL_NOISE -> {
                var seed = 0x1234567; val row = IntArray(width)
                repeat(height) { y ->
                    repeat(width) { x ->
                        seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                        row[x] = 0xff000000.toInt() or (seed and 0x00ffffff)
                    }
                    image.setPixels(row, 0, width, 0, y, width, 1)
                }; row.fill(0)
            }
        }
        return image
    }
}
