package org.mobileharness.app.verification

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.zip.CRC32
import java.util.zip.Inflater

/** Fixed synthetic system-encoder diagnosis. No service, screen, profile, network or task access. */
internal class SyntheticP3BaselineVerification {
    suspend fun run(): JSONObject {
        val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "p3-baseline-functional").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        val cases = JSONArray()
        var status = "FAIL"
        var code = "INTERNAL_ERROR"
        try {
            withContext(worker) {
                for (id in IDS) {
                    currentCoroutineContext().ensureActive()
                    val row = Case(id)
                    try { diagnose(id, row); row.status = "PASS"; row.code = "OK" }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: AssertionError) { row.code = "ASSERTION_FAILED" }
                    catch (_: Exception) { row.code = "UNEXPECTED_EXCEPTION" }
                    finally { cases.put(row.json()) }
                }
                status = if ((0 until cases.length()).all { cases.getJSONObject(it).getString("status") == "PASS" }) "PASS" else "FAIL"
                code = if (status == "PASS") "OK" else "CASE_FAILED"
            }
        } catch (_: CancellationException) { status = "CANCELLED"; code = "CANCELLED" }
        catch (_: Exception) { status = "FAIL"; code = "INTERNAL_ERROR" }
        finally { worker.close() }
        val passed = (0 until cases.length()).count { cases.getJSONObject(it).getString("status") == "PASS" }
        return JSONObject().put("version", VERSION).put("status", status).put("code", code)
            .put("checks_total", cases.length()).put("passed", passed).put("failed", cases.length() - passed)
            .put("cases", cases)
    }

    private fun diagnose(id: String, row: Case) {
        val space = ColorSpace.get(if (id.startsWith("P3_")) ColorSpace.Named.DISPLAY_P3 else ColorSpace.Named.SRGB)
        val source = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888, true, space)
        val output = ClearingOutput()
        var sourceBefore: ByteArray? = null
        var sourceAfter: ByteArray? = null
        var png: ByteArray? = null
        var raw: ByteArray? = null
        var decodedDefault: Bitmap? = null
        var decodedP3: Bitmap? = null
        val initial = ByteArray(source.rowBytes * HEIGHT)
        try {
            // Populate actual P3 component values, including colors outside sRGB. setPixels(Int)
            // would instead convert an sRGB Int into the bitmap's color space before this test.
            for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
                val at = y * source.rowBytes + x * 4
                val kind = x % 8
                initial[at] = when (kind) { 0, 3, 6 -> 255.toByte(); 7 -> (x * 13 + y * 7).toByte(); else -> 0 }
                initial[at + 1] = when (kind) { 1, 3, 4, 6 -> 255.toByte(); 7 -> (x * 7 + y * 19).toByte(); else -> 0 }
                initial[at + 2] = when (kind) { 2, 4, 6 -> 255.toByte(); 7 -> (x xor (y * 11)).toByte(); else -> 0 }
                initial[at + 3] = 255.toByte()
            }
            source.copyPixelsFromBuffer(ByteBuffer.wrap(initial))
            source.setHasAlpha(id.endsWith("ALPHA_FLAG"))
            val alpha = source.hasAlpha()
            val premultiplied = source.isPremultiplied
            val density = source.density
            val stride = source.rowBytes
            val before = snapshot(source).also { sourceBefore = it }
            row.sourceColor = classify(source.colorSpace)
            requireThat(source.compress(Bitmap.CompressFormat.PNG, 100, output))
            val after = snapshot(source).also { sourceAfter = it }
            row.sourceUnmodified = before.contentEquals(after) && source.width == WIDTH && source.height == HEIGHT &&
                source.config == Bitmap.Config.ARGB_8888 && source.colorSpace == space && source.hasAlpha() == alpha &&
                source.isPremultiplied == premultiplied && source.density == density && source.rowBytes == stride
            requireThat(row.sourceUnmodified)
            val bytes = output.toByteArray().also { png = it }
            row.pngBytes = bytes.size
            val metadata = readPng(bytes)
            try {
                row.width = metadata.width; row.height = metadata.height; row.bitDepth = metadata.bitDepth; row.colorType = metadata.colorType
                row.hasIccp = metadata.hasIccp; row.hasSrgb = metadata.hasSrgb; row.hasGama = metadata.hasGama; row.hasChrm = metadata.hasChrm
                row.iccBytes = metadata.iccBytes; row.iccTags = metadata.iccTags
                row.iccRgb = metadata.iccRgb; row.iccXyzPcs = metadata.iccXyzPcs
                row.iccHasRxyz = metadata.tags.contains("rXYZ"); row.iccHasGxyz = metadata.tags.contains("gXYZ"); row.iccHasBxyz = metadata.tags.contains("bXYZ")
                row.iccHasRtrc = metadata.tags.contains("rTRC"); row.iccHasGtrc = metadata.tags.contains("gTRC"); row.iccHasBtrc = metadata.tags.contains("bTRC")
                row.iccXyzFixed = metadata.xyzFixed.copyOf(); row.iccTrcType = metadata.trcType
                row.iccTrcFixed = metadata.trcFixed.copyOf(); row.iccTrcsEqual = metadata.trcsEqual
                requireThat(metadata.width == WIDTH && metadata.height == HEIGHT)
                val rawPixels = unfilter(metadata).also { raw = it }
                row.rawPngMatchesSource = rawMatches(before, stride, rawPixels)
            } finally { metadata.clear() }
            decodedDefault = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                inScaled = false; inPreferredConfig = Bitmap.Config.ARGB_8888
            })
            decodedP3 = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                inScaled = false; inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
            })
            val normal = checkNotNull(decodedDefault)
            val preferred = checkNotNull(decodedP3)
            row.defaultColor = classify(normal.colorSpace)
            row.preferredP3Color = classify(preferred.colorSpace)
            row.defaultDimensionsEqual = normal.width == WIDTH && normal.height == HEIGHT
            row.preferredP3DimensionsEqual = preferred.width == WIDTH && preferred.height == HEIGHT
            requireThat(row.defaultDimensionsEqual && row.preferredP3DimensionsEqual)
            row.defaultGetPixelsMatchesSource = getPixelsEqual(source, normal)
            row.preferredP3GetPixelsMatchesSource = getPixelsEqual(source, preferred)
            // These comparison values are observations about A, not permission to weaken a
            // candidate's A/B oracle. PASS means diagnosis completed with an unmodified source.
        } finally {
            initial.fill(0); sourceBefore?.fill(0); sourceAfter?.fill(0); png?.fill(0); raw?.fill(0)
            output.close(); decodedDefault?.recycle(); decodedP3?.recycle(); source.recycle()
        }
    }

    private fun snapshot(source: Bitmap) = ByteArray(source.rowBytes * source.height).also { source.copyPixelsToBuffer(ByteBuffer.wrap(it)) }

    private fun rawMatches(source: ByteArray, stride: Int, rgba: ByteArray): Boolean {
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH * 4)
            if (source[y * stride + x] != rgba[y * WIDTH * 4 + x]) return false
        return true
    }

    private fun getPixelsEqual(a: Bitmap, b: Bitmap): Boolean {
        val left = IntArray(WIDTH); val right = IntArray(WIDTH)
        return try {
            for (y in 0 until HEIGHT) {
                a.getPixels(left, 0, WIDTH, 0, y, WIDTH, 1)
                b.getPixels(right, 0, WIDTH, 0, y, WIDTH, 1)
                if (!left.contentEquals(right)) return false
            }
            true
        } finally { left.fill(0); right.fill(0) }
    }

    private class Metadata {
        var width = 0; var height = 0; var bitDepth = 0; var colorType = 0
        var hasIccp = false; var hasSrgb = false; var hasGama = false; var hasChrm = false
        var iccBytes = 0; var iccTags = 0; var iccRgb = false; var iccXyzPcs = false
        var xyzFixed = IntArray(0); var trcType = -1; var trcFixed = IntArray(0); var trcsEqual = false
        val tags = mutableSetOf<String>()
        val data = ClearingOutput()
        fun clear() { data.close(); tags.clear(); xyzFixed.fill(0); trcFixed.fill(0) }
    }

    /** Restricted decoder for our own tiny noninterlaced RGB/RGBA8 fixtures. No color conversion. */
    private fun readPng(bytes: ByteArray): Metadata {
        requireThat(bytes.size >= 33 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)))
        val result = Metadata()
        var at = 8; var ended = false
        try {
            while (at < bytes.size) {
                requireThat(at <= bytes.size - 12)
                val length = uint(bytes, at)
                requireThat(length <= bytes.size - at - 12)
                val type = String(bytes, at + 4, 4, Charsets.US_ASCII)
                val payload = at + 8
                val expectedCrc = uintLong(bytes, payload + length)
                requireThat(CRC32().apply { update(bytes, at + 4, length + 4) }.value == expectedCrc)
                when (type) {
                    "IHDR" -> {
                        requireThat(at == 8 && length == 13)
                        result.width = uint(bytes, payload); result.height = uint(bytes, payload + 4)
                        result.bitDepth = bytes[payload + 8].toInt() and 255; result.colorType = bytes[payload + 9].toInt() and 255
                        requireThat(result.width == WIDTH && result.height == HEIGHT && result.bitDepth == 8 && result.colorType in setOf(2, 6))
                        requireThat(bytes[payload + 10] == 0.toByte() && bytes[payload + 11] == 0.toByte() && bytes[payload + 12] == 0.toByte())
                    }
                    "iCCP" -> {
                        requireThat(!result.hasIccp)
                        result.hasIccp = true
                        var zero = payload
                        while (zero < payload + length && bytes[zero] != 0.toByte()) zero++
                        requireThat(zero in (payload + 1)..(payload + 79) && zero + 2 <= payload + length && bytes[zero + 1] == 0.toByte())
                        val compressed = bytes.copyOfRange(zero + 2, payload + length)
                        val icc = try { inflateBounded(compressed, 1_048_576, exact = false) } finally { compressed.fill(0) }
                        try {
                            requireThat(icc.size >= 132 && uint(icc, 0) == icc.size && text(icc, 36) == "acsp")
                            result.iccBytes = icc.size; result.iccRgb = text(icc, 16) == "RGB "; result.iccXyzPcs = text(icc, 20) == "XYZ "
                            val count = uint(icc, 128)
                            requireThat(count <= (icc.size - 132) / 12)
                            result.iccTags = count
                            val entries = mutableMapOf<String, Pair<Int, Int>>()
                            for (index in 0 until count) {
                                val entry = 132 + index * 12
                                val offset = uint(icc, entry + 4); val size = uint(icc, entry + 8)
                                requireThat(offset <= icc.size && size <= icc.size - offset)
                                val tag = text(icc, entry)
                                if (tag in setOf("rXYZ", "gXYZ", "bXYZ", "rTRC", "gTRC", "bTRC")) {
                                    requireThat(tag !in entries)
                                    result.tags.add(tag); entries[tag] = offset to size
                                }
                            }
                            val xyz = listOf("rXYZ", "gXYZ", "bXYZ")
                            if (xyz.all { entries.containsKey(it) }) {
                                result.xyzFixed = IntArray(9)
                                xyz.forEachIndexed { channel, tag ->
                                    val entry = checkNotNull(entries[tag])
                                    requireThat(entry.second >= 20 && text(icc, entry.first) == "XYZ ")
                                    repeat(3) { component -> result.xyzFixed[channel * 3 + component] = uintLong(icc, entry.first + 8 + component * 4).toInt() }
                                }
                            }
                            val trcs = listOf("rTRC", "gTRC", "bTRC")
                            if (trcs.all { entries.containsKey(it) }) {
                                val red = checkNotNull(entries["rTRC"])
                                result.trcsEqual = trcs.drop(1).all { tag ->
                                    val other = checkNotNull(entries[tag])
                                    red.second == other.second && (0 until red.second).all { index -> icc[red.first + index] == icc[other.first + index] }
                                }
                                if (red.second >= 12 && text(icc, red.first) == "para") {
                                    val kind = ((icc[red.first + 8].toInt() and 255) shl 8) or (icc[red.first + 9].toInt() and 255)
                                    requireThat(kind in 0..4)
                                    result.trcType = kind
                                    val parameters = listOf(1, 3, 4, 5, 7)[kind]
                                    requireThat(red.second >= 12 + parameters * 4)
                                    if (kind == 4) result.trcFixed = IntArray(7) { index -> uintLong(icc, red.first + 12 + index * 4).toInt() }
                                }
                            }
                        } finally { icc.fill(0) }
                    }
                    "sRGB" -> { requireThat(length == 1); result.hasSrgb = true }
                    "gAMA" -> { requireThat(length == 4); result.hasGama = true }
                    "cHRM" -> { requireThat(length == 32); result.hasChrm = true }
                    "IDAT" -> result.data.write(bytes, payload, length)
                    "IEND" -> { requireThat(length == 0 && payload + 4 == bytes.size); ended = true }
                }
                at = payload + length + 4
            }
            requireThat(ended && result.data.size() > 0 && !(result.hasIccp && result.hasSrgb))
            return result
        } catch (failure: Throwable) { result.clear(); throw failure }
    }

    private fun unfilter(metadata: Metadata): ByteArray {
        val channels = if (metadata.colorType == 6) 4 else 3
        val rowBytes = WIDTH * channels
        val packed = metadata.data.toByteArray()
        val filtered = try { inflateBounded(packed, HEIGHT * (rowBytes + 1), exact = true) } finally { packed.fill(0) }
        val previous = ByteArray(rowBytes); val current = ByteArray(rowBytes)
        val output = ByteArray(WIDTH * HEIGHT * 4)
        var success = false
        try {
            for (y in 0 until HEIGHT) {
                val start = y * (rowBytes + 1)
                val filter = filtered[start].toInt() and 255
                requireThat(filter in 0..4)
                for (x in 0 until rowBytes) {
                    val a = if (x >= channels) current[x - channels].toInt() and 255 else 0
                    val b = previous[x].toInt() and 255
                    val c = if (x >= channels) previous[x - channels].toInt() and 255 else 0
                    val predict = when (filter) { 0 -> 0; 1 -> a; 2 -> b; 3 -> (a + b) / 2; else -> paeth(a, b, c) }
                    current[x] = ((filtered[start + 1 + x].toInt() and 255) + predict).toByte()
                }
                for (x in 0 until WIDTH) {
                    val dst = (y * WIDTH + x) * 4; val src = x * channels
                    output[dst] = current[src]; output[dst + 1] = current[src + 1]; output[dst + 2] = current[src + 2]
                    output[dst + 3] = if (channels == 4) current[src + 3] else 255.toByte()
                }
                current.copyInto(previous)
            }
            success = true; return output
        } finally { filtered.fill(0); previous.fill(0); current.fill(0); if (!success) output.fill(0) }
    }

    private fun inflateBounded(compressed: ByteArray, limit: Int, exact: Boolean): ByteArray {
        val inflater = Inflater()
        val output = ClearingOutput()
        val scratch = ByteArray(4096)
        try {
            inflater.setInput(compressed)
            while (!inflater.finished()) {
                val n = inflater.inflate(scratch)
                if (n == 0 && inflater.finished()) break
                requireThat(n > 0 && output.size() <= limit - n)
                output.write(scratch, 0, n)
            }
            requireThat(inflater.remaining == 0 && (!exact || output.size() == limit))
            return output.toByteArray()
        } finally { inflater.end(); scratch.fill(0); output.close() }
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c; val pa = kotlin.math.abs(p - a); val pb = kotlin.math.abs(p - b); val pc = kotlin.math.abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    private fun uintLong(bytes: ByteArray, at: Int): Long = ((bytes[at].toLong() and 255) shl 24) or
        ((bytes[at + 1].toLong() and 255) shl 16) or ((bytes[at + 2].toLong() and 255) shl 8) or (bytes[at + 3].toLong() and 255)
    private fun uint(bytes: ByteArray, at: Int): Int = uintLong(bytes, at).also { requireThat(it <= Int.MAX_VALUE) }.toInt()
    private fun text(bytes: ByteArray, at: Int) = String(bytes, at, 4, Charsets.US_ASCII)
    private fun classify(space: ColorSpace?): String = when {
        space == null -> "UNKNOWN"
        space == ColorSpace.get(ColorSpace.Named.SRGB) -> "SRGB"
        space == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> "DISPLAY_P3"
        else -> "OTHER"
    }

    private class ClearingOutput : ByteArrayOutputStream() {
        override fun close() { buf.fill(0); reset(); super.close() }
    }

    private class Case(val id: String) {
        var status = "FAIL"; var code = "ASSERTION_FAILED"
        var sourceColor = "UNKNOWN"; var defaultColor = "UNKNOWN"; var preferredP3Color = "UNKNOWN"
        var pngBytes = 0; var width = 0; var height = 0; var bitDepth = 0; var colorType = 0; var iccBytes = 0; var iccTags = 0
        var sourceUnmodified = false; var rawPngMatchesSource = false; var defaultGetPixelsMatchesSource = false; var preferredP3GetPixelsMatchesSource = false
        var defaultDimensionsEqual = false; var preferredP3DimensionsEqual = false
        var hasIccp = false; var hasSrgb = false; var hasGama = false; var hasChrm = false
        var iccRgb = false; var iccXyzPcs = false; var iccHasRxyz = false; var iccHasGxyz = false; var iccHasBxyz = false
        var iccHasRtrc = false; var iccHasGtrc = false; var iccHasBtrc = false
        var iccXyzFixed = IntArray(0); var iccTrcType = -1; var iccTrcFixed = IntArray(0); var iccTrcsEqual = false
        fun json() = JSONObject().put("id", id).put("status", status).put("code", code)
            .put("source_color", sourceColor).put("default_color", defaultColor).put("preferred_p3_color", preferredP3Color)
            .put("png_bytes", pngBytes).put("width", width).put("height", height).put("bit_depth", bitDepth).put("color_type", colorType)
            .put("icc_bytes", iccBytes).put("icc_tags", iccTags).put("source_unmodified", sourceUnmodified)
            .put("raw_png_matches_source", rawPngMatchesSource).put("default_getpixels_matches_source", defaultGetPixelsMatchesSource)
            .put("preferred_p3_getpixels_matches_source", preferredP3GetPixelsMatchesSource)
            .put("default_dimensions_equal", defaultDimensionsEqual).put("preferred_p3_dimensions_equal", preferredP3DimensionsEqual)
            .put("has_iccp", hasIccp).put("has_srgb", hasSrgb).put("has_gama", hasGama).put("has_chrm", hasChrm)
            .put("icc_rgb", iccRgb).put("icc_xyz_pcs", iccXyzPcs)
            .put("icc_has_rxyz", iccHasRxyz).put("icc_has_gxyz", iccHasGxyz).put("icc_has_bxyz", iccHasBxyz)
            .put("icc_has_rtrc", iccHasRtrc).put("icc_has_gtrc", iccHasGtrc).put("icc_has_btrc", iccHasBtrc)
            .put("icc_xyz_fixed", JSONArray(iccXyzFixed.toList())).put("icc_trc_type", iccTrcType)
            .put("icc_trc_fixed", JSONArray(iccTrcFixed.toList())).put("icc_trcs_equal", iccTrcsEqual)
    }

    private companion object {
        const val VERSION = "0.12.1-P3-BASELINE"
        const val WIDTH = 39
        const val HEIGHT = 23
        val IDS = listOf("SRGB_ALPHA_FLAG", "SRGB_OPAQUE_FLAG", "P3_ALPHA_FLAG", "P3_OPAQUE_FLAG")
        fun requireThat(value: Boolean) { if (!value) throw AssertionError("SYNTHETIC_BASELINE_ASSERTION") }
    }
}
