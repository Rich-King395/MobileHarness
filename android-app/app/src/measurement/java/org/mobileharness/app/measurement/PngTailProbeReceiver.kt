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
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Fixed synthetic PNG work only; this component exists solely in the measurement variant. */
class PngTailProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val selection = runCatching { PngTailSelection(
            PngTailProfile.valueOf(intent.getStringExtra("profile") ?: "FULL_PATTERN"),
            PngTailTiming.valueOf(intent.getStringExtra("timing") ?: "EARLY"),
            PngTailMode.valueOf(intent.getStringExtra("mode") ?: "CHECKPOINTS"),
        ) }.getOrNull()
        if (selection == null) { resultCode = 2; resultData = failure("INVALID_ARGUMENT"); return }
        if (!busy.compareAndSet(false, true)) { resultCode = 3; resultData = failure("BUSY"); return }
        val pending = goAsync()
        executor.execute {
            try {
                pending.resultData = PngTailProbe(selection).run().toString()
                pending.resultCode = 0
            } catch (_: OutOfMemoryError) {
                pending.resultCode = 1; pending.resultData = failure("PROBE_OOM")
            } catch (_: TimeoutCancellationException) {
                pending.resultCode = 1; pending.resultData = failure("TIMEOUT")
            } catch (_: Exception) {
                pending.resultCode = 1; pending.resultData = failure("PROBE_FAILED")
            } finally { busy.set(false); pending.finish() }
        }
    }

    private companion object {
        const val ACTION = "org.mobileharness.app.measurement.RUN_PNG_TAIL_PROBE"
        val executor = Executors.newSingleThreadExecutor()
        val busy = AtomicBoolean()
        fun failure(code: String) = "{\"measurement_version\":\"0.4.0\",\"status\":\"FAILED\",\"reason_code\":\"$code\"}"
    }
}

internal enum class PngTailProfile { FULL_FLAT, FULL_PATTERN, FULL_NOISE }
internal enum class PngTailTiming { EARLY, MID, LATE }
internal enum class PngTailMode { CHECKPOINTS, ENDPOINTS_ONLY }
internal data class PngTailSelection(val profile: PngTailProfile, val timing: PngTailTiming, val mode: PngTailMode) {
    val delayMs: Long get() = when (timing) {
        PngTailTiming.EARLY -> 5L
        PngTailTiming.MID -> if (profile == PngTailProfile.FULL_NOISE) 500L else 200L
        PngTailTiming.LATE -> if (profile == PngTailProfile.FULL_NOISE) 1100L else 450L
    }
}

/** Only synthetic bytes are written. The buffer is cleared after the worker has fully returned. */
private class PngTailOutput : ByteArrayOutputStream() {
    fun clear() { buf.fill(0); reset() }
}

private class PngTailEncoding(private val bitmap: Bitmap, private val mode: PngTailMode) {
    val samples = PngCpuCheckpoints()
    val firstWrite = CompletableDeferred<Unit>()
    val returned = CompletableDeferred<Unit>()
    private val output = PngTailOutput()
    private val firstWriteNs = AtomicLong()
    private val writes = AtomicLong()
    @Volatile var startNs = 0L
        private set
    @Volatile var returnNs = 0L
        private set
    @Volatile var success = false
        private set
    val firstWriteWallNs get() = firstWriteNs.get()
    val writeCount get() = writes.get()
    val outputBytes get() = output.size()

    private fun checkpoint() {
        val before = System.nanoTime()
        val cpu = Debug.threadCpuTimeNanos()
        val after = System.nanoTime()
        samples.add(before, cpu, after, Thread.currentThread().id)
    }

    private fun beforeWrite() {
        writes.incrementAndGet()
        samples.observeThread(Thread.currentThread().id)
        val now = System.nanoTime()
        if (firstWriteNs.compareAndSet(0L, now)) firstWrite.complete(Unit)
        if (mode == PngTailMode.CHECKPOINTS) checkpoint()
    }

    fun encode() {
        // Same wrapper, counts and notification in both modes. Only per-write CPU reads differ.
        val stream = object : OutputStream() {
            override fun write(value: Int) { beforeWrite(); output.write(value) }
            override fun write(value: ByteArray, offset: Int, length: Int) {
                beforeWrite(); output.write(value, offset, length)
            }
        }
        try {
            PerformanceMarkers.measure(MeasureStage.PNG_ENCODE) {
                checkpoint()
                startNs = System.nanoTime()
                try {
                    success = bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                } finally {
                    // Inside the measured block: no recorder finishing work precedes this marker.
                    returnNs = System.nanoTime()
                    checkpoint()
                }
            }
            check(success)
        } finally {
            returned.complete(Unit)
        }
    }

    fun clear() { output.clear() }
}

/** No real screenshots, UI tree, native input, profile store or network is accessed. */
private class PngTailProbe(private val selection: PngTailSelection) {
    // Pixel generation matches ResourceProbe's index-0 software fixtures.
    private val bitmap = bitmap(selection.profile)
    private val encoding = PngTailEncoding(bitmap, selection.mode)

    fun run(): JSONObject = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stoppedObservation = AtomicBoolean()
        val manual = AtomicBoolean()
        var captureEnabled = false
        var captureDisabledAtManual = false
        var observations = 0
        var manualObservations = 0
        var nativeDispatches = 0
        var guiCalls = 0
        var plannerCalls = 0
        var worker: Job? = null
        val workerOutcome = CompletableDeferred<Throwable?>()
        var submitted = 0L
        var origin = 0L
        val recorder = MeasurementRecorder(clock = {
            System.nanoTime().also { if (origin == 0L) origin = it }
        }, capacity = 128)
        val phone = object : PhonePort {
            override val connected = true
            override val inputInFlight = false
            override suspend fun observe(): ScreenFrame {
                check(captureEnabled)
                observations++
                if (manual.get()) manualObservations++
                check(observations == 1)
                worker = workers.launch {
                    try {
                        encoding.encode()
                        workerOutcome.complete(null)
                    } catch (failure: Throwable) {
                        // Keep failures inside this privileged synthetic invocation; no uncaught
                        // Default-thread error or provider/source text is written to app logs.
                        encoding.firstWrite.completeExceptionally(failure)
                        workerOutcome.complete(failure)
                    }
                }
                // Even a missed late command must not proceed to a model. This is an
                // isolated encode-tail probe, so observe remains pending until takeover.
                try { return CompletableDeferred<ScreenFrame>().await() }
                catch (cancelled: CancellationException) { stoppedObservation.set(true); throw cancelled }
            }
            override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>,
                canDispatch: () -> Boolean): ActionResult {
                nativeDispatches++; error("Isolated PNG probe forbids native input")
            }
            override fun setCaptureEnabled(enabled: Boolean) { captureEnabled = enabled }
            override fun showState(snapshot: RunSnapshot) {
                manual.set(snapshot.state == RunState.MANUAL)
                if (snapshot.state == RunState.MANUAL) captureDisabledAtManual = !captureEnabled
            }
        }
        val gateway = object : ModelGateway {
            override suspend fun gui(context: GuiContext): GuiReply { guiCalls++; error("No model calls") }
            override suspend fun planner(context: PlannerContext): PlannerDecision { plannerCalls++; error("No model calls") }
            override fun cancelAll() = Unit
        }
        val audit = object : AuditSink {
            override fun begin(sessionId: String, options: SessionOptions) = Unit
            override fun event(event: String, data: Map<String, Any?>) = Unit
        }
        val options = SessionOptions("Synthetic PNG tail", "synthetic.fixture", setOf("synthetic.fixture"), true, 4,
            ModelProfile("https://example.invalid/v1", "synthetic", "test"),
            ModelProfile("https://example.invalid/v1", "synthetic", "test"))
        val coordinator = Coordinator(scope, gateway, phone, audit)
        var finished: RunSnapshot? = null
        var outputBytes = 0
        try {
            check(PerformanceMarkers.install(recorder))
            withTimeout(8_000) {
                coordinator.start(options)
                encoding.firstWrite.await()
                val target = encoding.startNs + selection.delayMs * 1_000_000L
                val remaining = target - System.nanoTime()
                if (remaining > 0) delay((remaining + 999_999L) / 1_000_000L)
                submitted = System.nanoTime()
                coordinator.takeover()
                coordinator.snapshot.first { it.state == RunState.MANUAL }
                // Synthetic MANUAL: only await already-running work; no input or new observe.
                encoding.returned.await()
                worker?.join()
                workerOutcome.await()?.let { throw it }
                check(encoding.success)
                outputBytes = encoding.outputBytes
                coordinator.stop()
                finished = coordinator.snapshot.first { it.state == RunState.ENDED }
            }
        } finally {
            withContext(NonCancellable) {
                scope.cancel(); workers.cancel()
                scope.coroutineContext.job.join(); workers.coroutineContext.job.join()
                PerformanceMarkers.remove(recorder)
                encoding.clear(); bitmap.recycle()
            }
        }
        val snapshot = recorder.snapshot()
        fun after(stage: MeasureStage, minimum: Long): Long? = snapshot.records.firstOrNull {
            it.stage == stage && origin + it.startOffsetNs >= minimum
        }?.let { origin + it.startOffsetNs }
        val handler = after(MeasureStage.CONTROL_HANDLER, submitted)
        val gate = handler?.let { after(MeasureStage.DISPATCH_GATE, it) }
        val granted = gate?.let { after(MeasureStage.MANUAL_GRANTED, it) }
        val samples = encoding.samples
        val firstWrite = encoding.firstWriteWallNs
        fun inside(point: Long?) = point != null && point >= firstWrite && point < encoding.returnNs
        val commandInside = inside(submitted)
        val gateInside = inside(gate)
        val manualInside = inside(granted)
        val enabled = selection.mode == PngTailMode.CHECKPOINTS
        val gateCpu = samples.remaining(gate, firstWrite, encoding.returnNs, enabled)
        val manualCpu = samples.remaining(granted, firstWrite, encoding.returnNs, enabled)
        val markersComplete = handler != null && gate != null && granted != null
        val totalCpu = samples.lastCpu()?.let { last -> samples.firstCpu()?.let { first -> last - first } }
            ?.takeIf { it > 0L }
        val endBracket = if (enabled && totalCpu != null && samples.threadMatch && samples.monotonic && samples.dropped == 0)
            samples.bracket(encoding.returnNs) else null
        val reason = when {
            !markersComplete -> "CONTROL_MARKER_MISSING"
            !commandInside || !gateInside || !manualInside -> "MISSED_ENCODING_WINDOW"
            !samples.threadMatch || !samples.monotonic || samples.dropped > 0 || totalCpu == null -> "CHECKPOINT_UNAVAILABLE"
            enabled && (gateCpu.availability != "BOUNDED" || manualCpu.availability != "BOUNDED") -> "CHECKPOINT_UNAVAILABLE"
            else -> "NONE"
        }
        fun difference(end: Long?, begin: Long?): Long? =
            if (end != null && begin != null && end >= begin) end - begin else null
        return@runBlocking JSONObject().apply {
            put("measurement_version", "0.4.0"); put("profile", selection.profile.name)
            put("timing", selection.timing.name); put("mode", selection.mode.name)
            put("status", if (reason == "NONE") "OK" else "INCONCLUSIVE"); put("reason_code", reason)
            put("scope", "ISOLATED_SYNTHETIC"); put("control_source", "WORKER_COMMAND")
            put("cpu_source", "WORKER_DEBUG_THREAD_CPU_CHECKPOINTS"); put("cpu_interval_endpoint", "COMPRESS_RETURN_WALL")
            put("gate_cpu_availability", gateCpu.availability); put("manual_cpu_availability", manualCpu.availability)
            put("command_during_encode", commandInside); put("gate_during_encode", gateInside); put("manual_during_encode", manualInside)
            put("worker_returned", encoding.returned.isCompleted); put("encoding_call_success", encoding.success)
            put("checkpoint_thread_match", samples.threadMatch); put("checkpoint_monotonic", samples.monotonic)
            put("observation_wait_cancelled", stoppedObservation.get()); put("capture_disabled_at_manual", captureDisabledAtManual)
            put("requested_delay_ms", selection.delayMs); put("encode_wall_ns", encoding.returnNs - encoding.startNs)
            put("output_bytes", outputBytes); put("write_callback_count", encoding.writeCount)
            put("checkpoint_count", samples.size); put("checkpoint_dropped", samples.dropped)
            put("max_checkpoint_read_wall_ns", samples.maxReadWallNs); put("max_checkpoint_gap_wall_ns", samples.maxGapWallNs)
            put("submit_from_encode_start_ns", submitted - encoding.startNs)
            number("first_write_from_encode_start_ns", difference(firstWrite, encoding.startNs))
            number("worker_cpu_ns", totalCpu)
            number("gate_from_encode_start_ns", difference(gate, encoding.startNs))
            number("manual_from_encode_start_ns", difference(granted, encoding.startNs))
            number("submitted_to_handler_ns", difference(handler, submitted)); number("handler_to_gate_ns", difference(gate, handler))
            number("submitted_to_manual_ns", difference(granted, submitted))
            number("gate_to_encode_return_ns", difference(encoding.returnNs, gate))
            number("manual_to_encode_return_ns", difference(encoding.returnNs, granted))
            number("gate_cpu_lower_ns", gateCpu.lowerNs); number("gate_cpu_upper_ns", gateCpu.upperNs)
            number("gate_cpu_width_ns", gateCpu.widthNs); number("gate_checkpoint_gap_wall_ns", gateCpu.gapWallNs)
            number("manual_cpu_lower_ns", manualCpu.lowerNs); number("manual_cpu_upper_ns", manualCpu.upperNs)
            number("manual_cpu_width_ns", manualCpu.widthNs); number("manual_checkpoint_gap_wall_ns", manualCpu.gapWallNs)
            number("return_cpu_bracket_width_ns", endBracket?.let { it.upperCpu - it.lowerCpu })
            number("return_checkpoint_gap_wall_ns", endBracket?.gapWallNs)
            put("observations", observations); put("manual_observations", manualObservations); put("native_dispatch_count", nativeDispatches)
            put("gui_steps_used", finished?.guiUsed ?: 0); put("planner_calls_used", finished?.plannerUsed ?: 0)
            put("gui_gateway_calls", guiCalls); put("planner_gateway_calls", plannerCalls)
            put("complete_spans", snapshot.records.count { it.status == MeasureStatus.COMPLETE })
            put("cancelled_spans", snapshot.records.count { it.status == MeasureStatus.CANCELLED })
            put("failed_spans", snapshot.records.count { it.status == MeasureStatus.FAILED })
            put("dropped", snapshot.dropped); put("incomplete", snapshot.incomplete); put("errors", snapshot.errors)
        }
    }

    private fun JSONObject.number(key: String, value: Long?) { put(key, value ?: JSONObject.NULL) }

    private fun bitmap(profile: PngTailProfile): Bitmap {
        val width = 1080; val height = 2280
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        result.eraseColor(Color.rgb(232, 239, 247))
        when (profile) {
            PngTailProfile.FULL_FLAT -> Unit
            PngTailProfile.FULL_PATTERN -> {
                val canvas = Canvas(result)
                val paint = Paint().apply { isAntiAlias = true }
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
                var seed = 0x1234567
                val row = IntArray(width)
                repeat(height) { y ->
                    repeat(width) { x ->
                        seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                        row[x] = 0xff000000.toInt() or (seed and 0x00ffffff)
                    }
                    result.setPixels(row, 0, width, 0, y, width, 1)
                }
                row.fill(0)
            }
        }
        return result
    }
}
