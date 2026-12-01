package org.mobileharness.app.verification

import android.graphics.Bitmap
import android.graphics.ColorSpace
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

/** In-memory functional oracles. No image, profile bytes, positions or hashes leave this helper. */
internal object PngColorContract {
    fun rawPixels(bitmap: Bitmap): ByteArray = ByteArray(bitmap.byteCount).also {
        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(it))
    }

    fun rawPixelsEqual(a: Bitmap, b: Bitmap): Boolean {
        if (a.config != b.config || a.width != b.width || a.height != b.height) return false
        val first = rawPixels(a); val second = rawPixels(b)
        return try {
            // Ignore allocation padding, but compare all actual channel bytes without getPixels' color conversion.
            val channels = when (a.config) {
                Bitmap.Config.ARGB_8888 -> 4
                Bitmap.Config.RGBA_F16 -> 8
                Bitmap.Config.RGB_565 -> 2
                Bitmap.Config.ALPHA_8 -> 1
                else -> return false
            }
            (0 until a.height).all { y -> (0 until a.width * channels).all { x ->
                first[y * a.rowBytes + x] == second[y * b.rowBytes + x]
            } }
        } finally { first.fill(0); second.fill(0) }
    }

    fun metadataValid(png: ByteArray, space: ColorSpace?): Boolean {
        if (space == null || png.size < 45 || !SIGNATURE.indices.all { png[it] == SIGNATURE[it] }) return false
        val p3 = space == ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        if (!p3 && !space.isSrgb) return false
        var offset = 8
        var srgbCount = 0; var iccCount = 0; var iccValid = false; var ended = false
        while (offset <= png.size - 12) {
            val size = u32(png, offset)
            if (size > Int.MAX_VALUE || size > png.size - offset - 12L) return false
            val length = size.toInt(); val data = offset + 8
            val crc = CRC32().apply { update(png, offset + 4, length + 4) }.value
            if (crc != u32(png, data + length)) return false
            when (String(png, offset + 4, 4, Charsets.US_ASCII)) {
                "sRGB" -> {
                    srgbCount++
                    if (length != 1 || (png[data].toInt() and 255) > 3) return false
                }
                "iCCP" -> { iccCount++; iccValid = validIcc(png, data, length) }
                "IEND" -> { ended = length == 0 && data + 4 == png.size; break }
            }
            offset = data + length + 4
        }
        return ended && if (p3) srgbCount == 0 && iccCount == 1 && iccValid
            else srgbCount == 1 && iccCount == 0
    }

    /** Read only a valid IHDR; candidate routing must not infer the type from source alpha flags. */
    fun colorType(png: ByteArray): Int? {
        if (png.size < 45 || !SIGNATURE.indices.all { png[it] == SIGNATURE[it] } ||
            u32(png, 8) != 13L || !ascii(png, 12, "IHDR")) return null
        val crc = CRC32().apply { update(png, 12, 17) }.value
        return if (crc == u32(png, 29)) png[25].toInt() and 255 else null
    }

    /** Candidate IDAT samples must equal source RGBA, including implicit opaque alpha in RGB PNG. */
    fun sourceRawPixelsEqual(png: ByteArray, source: Bitmap): Boolean {
        if (source.config != Bitmap.Config.ARGB_8888) return false
        val sourceRaw = rawPixels(source)
        return try { sourceRawSamplesEqual(png, source.width, source.height, source.rowBytes, sourceRaw) }
        finally { sourceRaw.fill(0) }
    }

    /** Pure window-outside oracle, also exercised on the host without Android color conversion. */
    fun sourceRawSamplesEqual(png: ByteArray, width: Int, height: Int, sourceStride: Int, sourceRaw: ByteArray): Boolean {
        val type = colorType(png) ?: return false
        val channels = when (type) { 2 -> 3; 6 -> 4; else -> return false }
        if (width <= 0 || height <= 0 || width > Int.MAX_VALUE / 4 || sourceStride < width * 4 ||
            (height - 1L) * sourceStride + width * 4L > sourceRaw.size ||
            u32(png, 16) != width.toLong() || u32(png, 20) != height.toLong() ||
            png[24] != 8.toByte() || png[26] != 0.toByte() || png[27] != 0.toByte() || png[28] != 0.toByte()) return false
        val compressed = ClearingOutput()
        var compressedBytes: ByteArray? = null
        val previous = ByteArray(width * channels)
        val row = ByteArray(previous.size)
        try {
            var offset = 8
            var imageData = false; var ended = false
            while (offset <= png.size - 12) {
                val length = u32(png, offset)
                if (length > png.size - offset - 12L) return false
                val crc = CRC32().apply { update(png, offset + 4, length.toInt() + 4) }.value
                if (crc != u32(png, offset + 8 + length.toInt())) return false
                when {
                    ascii(png, offset + 4, "IHDR") -> if (offset != 8) return false
                    // RGB without an alpha channel is only equivalent if no transparency key exists.
                    ascii(png, offset + 4, "tRNS") -> return false
                    ascii(png, offset + 4, "IDAT") -> {
                        imageData = true
                        compressed.write(png, offset + 8, length.toInt())
                    }
                    ascii(png, offset + 4, "IEND") -> {
                        ended = length == 0L && offset + 12 == png.size
                        break
                    }
                }
                offset += length.toInt() + 12
            }
            if (!imageData || !ended) return false
            val bytes = compressed.toByteArray().also { compressedBytes = it }
            InflaterInputStream(ByteArrayInputStream(bytes)).use { input ->
                for (y in 0 until height) {
                    val filter = input.read()
                    if (filter !in 0..4) return false
                    var filled = 0
                    while (filled < row.size) {
                        val read = input.read(row, filled, row.size - filled)
                        if (read <= 0) return false
                        filled += read
                    }
                    for (x in row.indices) {
                        val left = if (x >= channels) row[x - channels].toInt() and 255 else 0
                        val above = previous[x].toInt() and 255
                        val upperLeft = if (x >= channels) previous[x - channels].toInt() and 255 else 0
                        val predictor = when (filter) {
                            0 -> 0
                            1 -> left
                            2 -> above
                            3 -> (left + above) / 2
                            else -> paeth(left, above, upperLeft)
                        }
                        row[x] = ((row[x].toInt() and 255) + predictor).toByte()
                    }
                    for (x in 0 until width) {
                        val encoded = x * channels
                        val original = y * sourceStride + x * 4
                        for (channel in 0..2) if (row[encoded + channel] != sourceRaw[original + channel]) return false
                        val alpha = if (channels == 4) row[encoded + 3] else 255.toByte()
                        if (alpha != sourceRaw[original + 3]) return false
                    }
                    row.copyInto(previous)
                }
                return input.read() == -1
            }
        } catch (_: Exception) { return false }
        finally {
            previous.fill(0); row.fill(0)
            compressedBytes?.fill(0); compressed.close()
        }
    }

    private fun paeth(left: Int, above: Int, upperLeft: Int): Int {
        val p = left + above - upperLeft
        val a = kotlin.math.abs(p - left); val b = kotlin.math.abs(p - above); val c = kotlin.math.abs(p - upperLeft)
        return if (a <= b && a <= c) left else if (b <= c) above else upperLeft
    }

    private fun validIcc(bytes: ByteArray, start: Int, length: Int): Boolean {
        val end = start + length
        var separator = start
        while (separator < end && bytes[separator] != 0.toByte()) separator++
        if (separator - start !in 1..79 || separator + 2 >= end || bytes[separator + 1] != 0.toByte()) return false
        val profile = ByteArray(65_537)
        return try {
            var count = 0
            InflaterInputStream(ByteArrayInputStream(bytes, separator + 2, end - separator - 2)).use { input ->
                while (count < profile.size) {
                    val read = input.read(profile, count, profile.size - count)
                    if (read < 0) break
                    if (read == 0) return false
                    count += read
                }
            }
            count in 132..65_536 && u32(profile, 0) == count.toLong() &&
                ascii(profile, 16, "RGB ") && ascii(profile, 20, "XYZ ") && ascii(profile, 36, "acsp") &&
                u32(profile, 64) <= 3 && validTagTable(profile, count)
        } catch (_: Exception) { false }
        finally { profile.fill(0) }
    }

    private fun validTagTable(profile: ByteArray, size: Int): Boolean {
        val count = u32(profile, 128)
        if (count > (size - 132L) / 12) return false
        val required = mutableSetOf("rXYZ", "gXYZ", "bXYZ", "rTRC", "gTRC", "bTRC", "wtpt")
        for (index in 0 until count.toInt()) {
            val entry = 132 + index * 12
            val start = u32(profile, entry + 4); val length = u32(profile, entry + 8)
            if (start < 128 || length < 8 || start > size || length > size - start) return false
            required.remove(String(profile, entry, 4, Charsets.US_ASCII))
        }
        return required.isEmpty()
    }

    private fun ascii(bytes: ByteArray, offset: Int, value: String) = value.indices.all { bytes[offset + it].toInt() == value[it].code }
    private fun u32(bytes: ByteArray, offset: Int): Long = (0..3).fold(0L) { value, index ->
        (value shl 8) or (bytes[offset + index].toLong() and 255)
    }
    private class ClearingOutput : ByteArrayOutputStream() {
        override fun close() { buf.fill(0); reset(); super.close() }
    }
    private val SIGNATURE = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
}
