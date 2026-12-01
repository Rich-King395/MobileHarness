package org.mobileharness.app.measurement

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Debug
import android.os.Process
import kotlinx.coroutines.*
import org.json.JSONObject
import org.mobileharness.app.platform.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.Executors
import java.util.zip.InflaterInputStream

internal enum class VisualCodecGroup { YOUTUBE, CLOCK, CALCULATOR, ENTROPY, CALIBRATION }
internal enum class VisualCodecPhase { SMOKE, WARMUP, MEASURED, CALIBRATION }
internal enum class VisualCodecMarker { NONE, WALL, CPU }
internal data class VisualCodecTrial(val seq: Int, val phase: VisualCodecPhase, val pair: Int,
    val block: Int, val mode: PngEncodingMode, val marker: VisualCodecMarker)

/** No input-dependent ordering, optional repeats or outcome-based refills. */
internal object VisualCodecAbPlan {
    fun trials(group: VisualCodecGroup): List<VisualCodecTrial> {
        val rows = ArrayList<VisualCodecTrial>()
        fun add(phase: VisualCodecPhase, pair: Int, block: Int, modes: List<PngEncodingMode>, marker: VisualCodecMarker) {
            modes.forEach { rows.add(VisualCodecTrial(rows.size + 1, phase, pair, block, it, marker)) }
        }
        val ab = PngEncodingMode.entries.toList()
        if (group == VisualCodecGroup.CALIBRATION) {
            // Four repetitions per route/marker. Latin rotation balances marker order.
            repeat(4) { repetition ->
                repeat(3) { index ->
                    val marker = VisualCodecMarker.entries[(repetition + index) % 3]
                    add(VisualCodecPhase.CALIBRATION, repetition + 1, repetition + 1,
                        if ((repetition + index) % 2 == 0) ab else ab.reversed(), marker)
                }
            }
        } else {
            add(VisualCodecPhase.SMOKE, 0, 0, ab, VisualCodecMarker.CPU)
            repeat(2) { add(VisualCodecPhase.WARMUP, 0, 0,
                if (it == 0) ab else ab.reversed(), VisualCodecMarker.CPU) }
            val random = Random(120120L)
            repeat(6) { block ->
                val order = if (random.nextBoolean()) listOf(ab, ab.reversed()) else listOf(ab.reversed(), ab)
                order.forEachIndexed { index, modes ->
                    add(VisualCodecPhase.MEASURED, block * 2 + index + 1, block + 1, modes, VisualCodecMarker.CPU)
                }
            }
        }
        return rows
    }
}

internal object VisualCodecInputLimits {
    const val MAX_RAW_BYTES = 40 * 1024 * 1024
    fun accepts(width: Int, height: Int, color: Int, alpha: Int, bytes: Int): Boolean =
        width in 1..4096 && height in 1..4096 && color in 0..1 && alpha in 0..1 &&
            bytes in 4..MAX_RAW_BYTES && bytes.toLong() == width.toLong() * height * 4L
}

internal object VisualCodecAbContract {
    const val VERSION = "0.12.2-VISUAL-AB"
    val topFields = setOf("version", "status", "stage", "group", "code", "rows")
    val rowFields = setOf("seq", "phase", "pair", "block", "mode", "marker", "status", "reason",
        "encode_cpu_ns", "encode_wall_ns", "calibration_cpu_ns", "calibration_wall_ns", "process_cpu_ms",
        "png_bytes", "route", "fallback_reason", "source_unchanged", "dimensions_equal", "pixels_equal", "colors_equal",
        "raw_equal", "source_raw_equal", "output_released", "native_load_before", "native_load_after", "cpu_reads", "wall_reads")
    val codes = setOf("NONE", "INVALID_ARGUMENT", "BUSY", "NOT_PREPARED", "UNAUTHORIZED_PEER", "INPUT_REJECTED",
        "INPUT_TIMEOUT", "SOCKET_EOF", "SOCKET_IO", "MEMORY_GUARD", "ENCODE_FAILED", "VERIFY_FAILED", "STOPPED",
        "TIMEOUT", "OWNER_RETIREMENT_UNCONFIRMED", "INTERNAL_ERROR")
}

internal class VisualCodecFailure(val code: String) : Exception()
internal data class VisualCodecOutcome(val rows: List<JSONObject>, val code: String = "NONE")

/** Full software-Bitmap-ready -> deliverable PNG + codec-private cleanup on one owner thread. */
internal class VisualCodecAbEngine(private val invalid: () -> Boolean) {
    val completedRows = ArrayList<JSONObject>(30)

    suspend fun run(group: VisualCodecGroup, source: Bitmap): VisualCodecOutcome {
        val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "visual-codec-ab") }.asCoroutineDispatcher()
        var original: ByteArray? = null
        val sourceWidth = source.width; val sourceHeight = source.height; val sourceConfig = source.config
        val sourceSpace = source.colorSpace; val sourceAlpha = source.hasAlpha(); val sourcePremultiplied = source.isPremultiplied
        try {
            val runtime = Runtime.getRuntime()
            val needed = source.byteCount.toLong() * 8L + 32L * 1024L * 1024L
            if (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory()) < needed)
                return VisualCodecOutcome(emptyList(), "MEMORY_GUARD")
            val initial = raw(source).also { original = it }
            return withContext(dispatcher) {
                val plan = VisualCodecAbPlan.trials(group)
                for (pair in plan.chunked(2)) {
                    currentCoroutineContext().ensureActive()
                    if (invalid()) throw VisualCodecFailure("STOPPED")
                    // Source, UI, raw oracle and JSON setup are outside the counted encoding window.
                    delay(150)
                    val results = ArrayList<Encoding>(2)
                    try {
                        for (trial in pair) {
                            currentCoroutineContext().ensureActive()
                            results.add(encode(trial, source))
                            if (!results.last().succeeded) break
                        }
                        val complete = results.size == 2 && results.all { it.succeeded }
                        val unchanged = source.width == sourceWidth && source.height == sourceHeight && source.config == sourceConfig &&
                            source.colorSpace == sourceSpace && source.hasAlpha() == sourceAlpha && source.isPremultiplied == sourcePremultiplied &&
                            sourceUnchanged(source, initial)
                        val equality = if (complete) equivalent(source, initial, results[0].bytes, results[1].bytes)
                            else Fidelity(false, false, false, false, false)
                        val eligible = results.all { value -> value.route == if (value.trial.mode == PngEncodingMode.SYSTEM_BASELINE)
                            "SYSTEM_BASELINE" else "FAST_LOSSLESS" }
                        val cancelled = invalid()
                        val verified = complete && unchanged && equality.all && eligible && !cancelled
                        results.forEach { it.bytes.fill(0) }
                        results.forEach { value -> completedRows.add(value.json(verified, unchanged, equality,
                            if (cancelled) "CANCELLED" else if (!value.succeeded) "ENCODE_FAILED" else if (!verified) "VERIFY_FAILED" else "NONE")) }
                        if (cancelled) return@withContext VisualCodecOutcome(completedRows.toList(), "STOPPED")
                        if (!complete) return@withContext VisualCodecOutcome(completedRows.toList(), "ENCODE_FAILED")
                        if (!verified) return@withContext VisualCodecOutcome(completedRows.toList(), "VERIFY_FAILED")
                    } finally { results.forEach { it.bytes.fill(0) } }
                }
                VisualCodecOutcome(completedRows.toList())
            }
        } finally {
            // A cancelled withContext does not release its synchronous native owner early.
            original?.fill(0); dispatcher.close()
        }
    }

    private class Encoding(val trial: VisualCodecTrial, val bytes: ByteArray, val succeeded: Boolean,
        val route: String, val fallback: String, val cpu: Long?, val wall: Long?, val outerCpu: Long?,
        val outerWall: Long?, val processCpu: Long?, val loadBefore: Boolean, val loadAfter: Boolean) {
        fun json(verified: Boolean, unchanged: Boolean, f: Fidelity, reason: String): JSONObject {
            val calibration = trial.phase == VisualCodecPhase.CALIBRATION
            return JSONObject().put("seq", trial.seq).put("phase", trial.phase.name).put("pair", trial.pair)
                .put("block", trial.block).put("mode", trial.mode.name).put("marker", trial.marker.name)
                .put("status", if (verified) "OK" else "FAILED").put("reason", reason)
                .put("encode_cpu_ns", cpu ?: JSONObject.NULL).put("encode_wall_ns", wall ?: JSONObject.NULL)
                .put("calibration_cpu_ns", outerCpu ?: JSONObject.NULL).put("calibration_wall_ns", outerWall ?: JSONObject.NULL)
                .put("process_cpu_ms", processCpu ?: JSONObject.NULL).put("png_bytes", bytes.size)
                .put("route", route).put("fallback_reason", fallback).put("source_unchanged", unchanged)
                .put("dimensions_equal", f.dimensions).put("pixels_equal", f.pixels).put("colors_equal", f.colors)
                .put("raw_equal", f.raw).put("source_raw_equal", f.sourceRaw).put("output_released", true)
                .put("native_load_before", loadBefore).put("native_load_after", loadAfter)
                .put("cpu_reads", (if (trial.marker == VisualCodecMarker.CPU) 2 else 0) + if (calibration) 2 else 0)
                .put("wall_reads", (if (trial.marker != VisualCodecMarker.NONE) 2 else 0) + if (calibration) 2 else 0)
        }
    }

    private fun encode(trial: VisualCodecTrial, source: Bitmap): Encoding {
        val calibration = trial.phase == VisualCodecPhase.CALIBRATION
        val beforeLoad = FastPngNative.loadAttempted
        val processStart = Process.getElapsedCpuTime()
        val outerCpuStart = if (calibration) Debug.threadCpuTimeNanos() else null
        val outerStart = if (calibration) System.nanoTime() else null
        val cpuStart = if (trial.marker == VisualCodecMarker.CPU) Debug.threadCpuTimeNanos() else null
        val start = if (trial.marker != VisualCodecMarker.NONE) System.nanoTime() else null
        var bytes = ByteArray(0)
        var route = "NONE"; var fallback = "NONE"; var success = false
        try {
            ClearingOutput().use { output ->
                val stream = CapturePngOutputStream(output, invalid)
                if (!invalid()) {
                    if (trial.mode == PngEncodingMode.SYSTEM_BASELINE) {
                        route = "SYSTEM_BASELINE"
                        success = source.compress(Bitmap.CompressFormat.PNG, 100, stream)
                    } else {
                        val result = CapturePngEncoder.encode(source, stream, invalid, PngEncodingMode.FAST_LOSSLESS)
                        route = result.route.name; fallback = result.fallbackReason?.name ?: "NONE"
                        success = result.status == PngEncodingStatus.ENCODED
                    }
                    if (success && !invalid() && !stream.hasRejected) bytes = output.toByteArray()
                    else success = false
                }
            }
        } catch (_: Exception) { success = false }
        val end = if (start != null) System.nanoTime() else null
        val cpuEnd = if (cpuStart != null) Debug.threadCpuTimeNanos() else null
        val outerEnd = if (outerStart != null) System.nanoTime() else null
        val outerCpuEnd = if (outerCpuStart != null) Debug.threadCpuTimeNanos() else null
        val processEnd = Process.getElapsedCpuTime()
        if (!success) { bytes.fill(0); bytes = ByteArray(0) }
        return Encoding(trial, bytes, success, route, fallback,
            cpuStart?.let { checkNotNull(cpuEnd) - it }, start?.let { checkNotNull(end) - it },
            outerCpuStart?.let { checkNotNull(outerCpuEnd) - it }, outerStart?.let { checkNotNull(outerEnd) - it },
            (processEnd - processStart).takeIf { it >= 0 }, beforeLoad, FastPngNative.loadAttempted)
    }

    private data class Fidelity(val dimensions: Boolean, val pixels: Boolean, val colors: Boolean,
        val raw: Boolean, val sourceRaw: Boolean) {
        val all get() = dimensions && pixels && colors && raw && sourceRaw
    }

    private fun equivalent(source: Bitmap, original: ByteArray, one: ByteArray, two: ByteArray): Fidelity {
        var a: Bitmap? = null; var b: Bitmap? = null
        try {
            val options = { BitmapFactory.Options().apply { inScaled = false; inPreferredConfig = Bitmap.Config.ARGB_8888 } }
            a = BitmapFactory.decodeByteArray(one, 0, one.size, options())
            b = BitmapFactory.decodeByteArray(two, 0, two.size, options())
            if (a == null || b == null) return Fidelity(false, false, false, false, false)
            if (a.config != Bitmap.Config.ARGB_8888 || b.config != Bitmap.Config.ARGB_8888)
                return Fidelity(false, false, false, false, false)
            val dims = a.width == source.width && a.height == source.height && b.width == source.width && b.height == source.height
            val colors = a.colorSpace == b.colorSpace
            if (!dims) return Fidelity(false, false, colors, false, false)
            val ar = raw(a); val br = raw(b)
            val rawEqual = try { equalRows(ar, a.rowBytes, br, b.rowBytes, source.width * 4, source.height) }
                finally { ar.fill(0); br.fill(0) }
            val first = IntArray(source.width); val second = IntArray(source.width)
            var equal = true
            try {
                for (y in 0 until source.height) {
                    a.getPixels(first, 0, source.width, 0, y, source.width, 1)
                    b.getPixels(second, 0, source.width, 0, y, source.width, 1)
                    if (!first.contentEquals(second)) equal = false
                }
            } finally { first.fill(0); second.fill(0) }
            // Locate the candidate by actual source samples, independent of AB/BA order.
            val sourceEqual = sourceSamples(one, original, source) && sourceSamples(two, original, source)
            return Fidelity(true, equal, colors, rawEqual, sourceEqual)
        } catch (_: Exception) { return Fidelity(false, false, false, false, false) }
        finally { a?.recycle(); b?.recycle() }
    }

    private fun sourceUnchanged(source: Bitmap, original: ByteArray): Boolean {
        val current = raw(source)
        return try { original.contentEquals(current) } finally { current.fill(0) }
    }

    /** Only our own 8-bit, noninterlaced RGB/RGBA outputs. This applies no color transform. */
    private fun sourceSamples(png: ByteArray, original: ByteArray, source: Bitmap): Boolean {
        if (png.size < 45 || u32(png, 16) != source.width.toLong() || u32(png, 20) != source.height.toLong() ||
            png[24] != 8.toByte() || png[28] != 0.toByte()) return false
        val channels = when (png[25].toInt()) { 2 -> 3; 6 -> 4; else -> return false }
        val idat = ClearingOutput()
        var compressed: ByteArray? = null
        val previous = ByteArray(source.width * channels); val row = ByteArray(previous.size)
        try {
            var at = 8
            while (at <= png.size - 12) {
                val size = u32(png, at)
                if (size > png.size - at - 12L) return false
                if (String(png, at + 4, 4, Charsets.US_ASCII) == "IDAT") idat.write(png, at + 8, size.toInt())
                at += size.toInt() + 12
            }
            val bytes = idat.toByteArray().also { compressed = it }
            InflaterInputStream(ByteArrayInputStream(bytes)).use { input ->
                repeat(source.height) { y ->
                    val filter = input.read(); if (filter !in 0..4) return false
                    var count = 0
                    while (count < row.size) { val n = input.read(row, count, row.size - count); if (n <= 0) return false; count += n }
                    for (x in row.indices) {
                        val left = if (x >= channels) row[x - channels].toInt() and 255 else 0
                        val above = previous[x].toInt() and 255
                        val upperLeft = if (x >= channels) previous[x - channels].toInt() and 255 else 0
                        val predictor = when (filter) { 0 -> 0; 1 -> left; 2 -> above; 3 -> (left + above) / 2; else -> paeth(left, above, upperLeft) }
                        row[x] = ((row[x].toInt() and 255) + predictor).toByte()
                    }
                    for (x in 0 until source.width) {
                        val src = y * source.rowBytes + x * 4; val image = x * channels
                        if (row[image] != original[src] || row[image + 1] != original[src + 1] || row[image + 2] != original[src + 2] ||
                            (if (channels == 4) row[image + 3] else 255.toByte()) != original[src + 3]) return false
                    }
                    row.copyInto(previous)
                }
                return input.read() == -1
            }
        } catch (_: Exception) { return false }
        finally { compressed?.fill(0); previous.fill(0); row.fill(0); idat.close() }
    }

    private fun equalRows(a: ByteArray, strideA: Int, b: ByteArray, strideB: Int, width: Int, height: Int): Boolean =
        (0 until height).all { y -> (0 until width).all { x -> a[y * strideA + x] == b[y * strideB + x] } }
    private fun raw(value: Bitmap) = ByteArray(value.byteCount).also { value.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
    private fun u32(b: ByteArray, at: Int): Long = ((b[at].toLong() and 255) shl 24) or ((b[at + 1].toLong() and 255) shl 16) or
        ((b[at + 2].toLong() and 255) shl 8) or (b[at + 3].toLong() and 255)
    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c; val pa = kotlin.math.abs(p - a); val pb = kotlin.math.abs(p - b); val pc = kotlin.math.abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }
    private class ClearingOutput : ByteArrayOutputStream() {
        override fun close() { buf.fill(0); reset(); super.close() }
    }
}
