package org.mobileharness.app.verification

import android.graphics.Bitmap
import android.os.Debug
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.measurement.MeasureStage
import org.mobileharness.app.measurement.MeasurementRecorder
import org.mobileharness.app.measurement.PerformanceMarkers
import org.mobileharness.app.measurement.RoundStageTrace
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Endpoint-only calibration on fixed synthetic pixels. The caller owns the idle-service /
 * no-human diagnostic guard. Encoding, whole-trial CPU and empty-span work use one dedicated
 * thread; JSON, reference comparison, buffer erasure and recorder snapshots are outside timers.
 * This is instrumentation calibration, not an implementation optimization or an App workload.
 */
internal object RoundTimingCalibration {
    private const val VERSION = "0.11.0-ROUND"
    private const val WIDTH = 1080
    private const val HEIGHT = 2280
    private const val EMPTY_ITERATIONS = 10_000
    private enum class Mode { NONE, WALL, CPU }

    suspend fun run(): JSONObject {
        val worker = Executors.newSingleThreadExecutor { command ->
            Thread(command, "round-timing-calibration").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        try { return withContext(worker) { runOnWorker() } }
        finally { worker.close() }
    }

    private suspend fun runOnWorker(): JSONObject {
        val pngRows = JSONArray()
        val emptyRows = JSONArray()
        var bitmap: Bitmap? = null
        var reference: ByteArray? = null
        var pendingOutput: ByteArray? = null
        var recorderRestored = true
        var bitmapRecycled = false
        var outputsCleared = false
        var status = "FAIL"
        var code = "INTERNAL_ERROR"
        try {
            currentCoroutineContext().ensureActive()
            // Check availability outside every measured interval. Never remove another owner.
            val guard = MeasurementRecorder(capacity = 1)
            if (!PerformanceMarkers.install(guard)) throw CalibrationFailure("MEASUREMENT_BUSY")
            PerformanceMarkers.remove(guard)
            val source = fixedBitmap()
            bitmap = source
            val orders = listOf(
                listOf(Mode.NONE, Mode.WALL, Mode.CPU), // One warm-up of each mode.
                listOf(Mode.NONE, Mode.WALL, Mode.CPU),
                listOf(Mode.CPU, Mode.WALL, Mode.NONE),
                listOf(Mode.WALL, Mode.NONE, Mode.CPU),
                listOf(Mode.CPU, Mode.NONE, Mode.WALL),
            )
            var sequence = 0
            orders.forEachIndexed { block, modes ->
                for (mode in modes) {
                    currentCoroutineContext().ensureActive()
                    val trial = pngTrial(source, mode) { recorderRestored = it }
                    pendingOutput = trial.output
                    val expected = reference
                    val same = expected == null || expected.contentEquals(trial.output)
                    if (expected == null) {
                        reference = trial.output
                        pendingOutput = null
                    }
                    pngRows.put(trial.counts.json()
                        .put("seq", ++sequence).put("mode", mode.name)
                        .put("warmup", block == 0).put("block", block)
                        .put("wall_ns", trial.wallNs).put("cpu_ns", trial.cpuNs ?: JSONObject.NULL)
                        .put("png_bytes", trial.output.size).put("output_matches_reference", same))
                    if (pendingOutput != null) { pendingOutput?.fill(0); pendingOutput = null }
                    if (!same) throw CalibrationFailure("OUTPUT_MISMATCH")
                    requireCounts(mode, trial.counts, expected = 2)
                    if (trial.cpuNs == null) throw CalibrationFailure("CPU_UNAVAILABLE")
                }
            }
            for (mode in Mode.entries) {
                currentCoroutineContext().ensureActive()
                val trial = emptyTrial(mode) { recorderRestored = it }
                emptyRows.put(trial.counts.json().put("mode", mode.name)
                    .put("iterations", EMPTY_ITERATIONS)
                    .put("wall_ns", trial.wallNs).put("cpu_ns", trial.cpuNs ?: JSONObject.NULL))
                requireCounts(mode, trial.counts, expected = EMPTY_ITERATIONS)
                if (trial.cpuNs == null) throw CalibrationFailure("CPU_UNAVAILABLE")
            }
            status = "PASS"; code = "NONE"
        } catch (_: CancellationException) {
            status = "CANCELLED"; code = "CANCELLED"
        } catch (failure: CalibrationFailure) {
            code = failure.code
        } catch (_: OutOfMemoryError) {
            code = "INTERNAL_ERROR"
        } catch (_: Exception) {
            code = "INTERNAL_ERROR"
        } finally {
            pendingOutput?.fill(0); reference?.fill(0)
            pendingOutput = null; reference = null; outputsCleared = true
            bitmap?.let { if (!it.isRecycled) it.recycle(); bitmapRecycled = it.isRecycled }
        }
        return JSONObject().put("version", VERSION).put("kind", "CALIBRATION")
            .put("status", status).put("code", code).put("source_width", WIDTH).put("source_height", HEIGHT)
            .put("png_rows", pngRows).put("empty_rows", emptyRows)
            .put("recorder_restored", recorderRestored).put("bitmap_recycled", bitmapRecycled)
            .put("outputs_cleared", outputsCleared)
    }

    private data class Counts(val complete: Int = 0, val incomplete: Int = 0, val dropped: Int = 0,
        val errors: Int = 0, val cpuTraceErrors: Int = 0, val cpuTraceValid: Boolean = true) {
        fun json() = JSONObject().put("markers_complete", complete).put("markers_incomplete", incomplete)
            .put("markers_dropped", dropped).put("markers_errors", errors).put("cpu_trace_errors", cpuTraceErrors)
    }
    private data class PngTrial(val output: ByteArray, val wallNs: Long, val cpuNs: Long?, val counts: Counts)
    private data class EmptyTrial(val wallNs: Long, val cpuNs: Long?, val counts: Counts)

    private class Recording(mode: Mode, capacity: Int, private val ownership: (Boolean) -> Unit) {
        private val cpu = if (mode == Mode.CPU) RoundStageTrace(System.nanoTime(),
            cpuClock = ::cpuNow, threadIdentity = { Thread.currentThread().id }, capacity = capacity) else null
        private val recorder = if (mode == Mode.NONE) null else MeasurementRecorder(capacity = capacity, trace = cpu)
        private var installed = false
        init {
            recorder?.let {
                if (!PerformanceMarkers.install(it)) throw CalibrationFailure("MEASUREMENT_BUSY")
                installed = true; ownership(false)
            }
        }
        fun stop(): Counts {
            if (installed) {
                // All measured synchronous spans have returned before this call.
                PerformanceMarkers.remove(recorder!!); installed = false; ownership(true)
            }
            cpu?.close()
            val rows = recorder?.snapshot()
            val trace = cpu?.snapshot()
            return Counts(rows?.records?.size ?: 0, rows?.incomplete ?: 0, rows?.dropped ?: 0,
                rows?.errors ?: 0, trace?.errors ?: 0,
                trace == null || (trace.dropped == 0 && trace.incomplete == 0 &&
                    trace.records.size == rows?.records?.size && trace.records.all { it.cpuValid }))
        }
    }

    private fun pngTrial(source: Bitmap, mode: Mode, ownership: (Boolean) -> Unit): PngTrial {
        val buffer = ClearingBuffer()
        var output: ByteArray? = null
        val recording = Recording(mode, 64, ownership)
        var counts: Counts? = null
        try {
            val cpuStart = cpuNow()
            val start = System.nanoTime()
            val encoded = PerformanceMarkers.measure(MeasureStage.PNG_ENCODE) {
                source.compress(Bitmap.CompressFormat.PNG, 100, buffer)
            }
            if (!encoded) throw CalibrationFailure("ENCODING_FAILED")
            output = PerformanceMarkers.measure(MeasureStage.PNG_OUTPUT_COPY) { buffer.toByteArray() }
            val wall = System.nanoTime() - start
            val cpuEnd = cpuNow()
            counts = recording.stop()
            return PngTrial(output, wall, cpuDifference(cpuStart, cpuEnd), counts)
        } catch (failure: Throwable) {
            output?.fill(0)
            throw failure
        } finally {
            if (counts == null) recording.stop()
            buffer.close()
        }
    }

    private suspend fun emptyTrial(mode: Mode, ownership: (Boolean) -> Unit): EmptyTrial {
        val recording = Recording(mode, 65_536, ownership)
        var counts: Counts? = null
        try {
            val cpuStart = cpuNow()
            val start = System.nanoTime()
            repeat(EMPTY_ITERATIONS) { index ->
                if ((index and 255) == 0) currentCoroutineContext().ensureActive()
                // An approved CPU stage used as a sham, not an actual encoder invocation.
                PerformanceMarkers.measure(MeasureStage.PNG_ENCODE) { Unit }
            }
            val wall = System.nanoTime() - start
            val cpuEnd = cpuNow()
            counts = recording.stop()
            return EmptyTrial(wall, cpuDifference(cpuStart, cpuEnd), counts)
        } finally { if (counts == null) recording.stop() }
    }

    private fun requireCounts(mode: Mode, counts: Counts, expected: Int) {
        if (counts.complete != (if (mode == Mode.NONE) 0 else expected) || counts.incomplete != 0 ||
            counts.dropped != 0 || counts.errors != 0 || counts.cpuTraceErrors != 0 || !counts.cpuTraceValid)
            throw CalibrationFailure("MARKER_INVALID")
    }
    private fun cpuNow(): Long? = runCatching { Debug.threadCpuTimeNanos().takeIf { it >= 0 } }.getOrNull()
    private fun cpuDifference(begin: Long?, end: Long?): Long? =
        if (begin != null && end != null && end >= begin) end - begin else null

    private fun fixedBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val row = IntArray(WIDTH)
        try {
            for (y in 0 until HEIGHT) {
                for (x in 0 until WIDTH) {
                    val tile = ((x / 24) + (y / 32)) and 1
                    val red = if (tile == 0) 238 else 210
                    val green = (x / 12 + y / 24) and 255
                    val blue = if (tile == 0) 250 else 234
                    row[x] = (0xff shl 24) or (red shl 16) or (green shl 8) or blue
                }
                bitmap.setPixels(row, 0, WIDTH, 0, y, WIDTH, 1)
            }
            return bitmap
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
        finally { row.fill(0) }
    }
    private class ClearingBuffer : ByteArrayOutputStream() {
        override fun close() { buf.fill(0); reset(); super.close() }
    }
    private class CalibrationFailure(val code: String) : Exception()
}
