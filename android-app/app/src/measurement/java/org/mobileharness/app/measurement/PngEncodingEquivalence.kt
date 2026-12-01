package org.mobileharness.app.measurement

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

/** Only closed booleans and byte counts may be exported by the caller. */
internal data class PngEncodingEquivalenceResult(
    val referenceEncodeSucceeded: Boolean,
    val referenceDecoded: Boolean,
    val actualDecoded: Boolean,
    val byteIdentical: Boolean,
    val dimensionsEqual: Boolean,
    val pixelsEqualToReference: Boolean,
    val pixelsEqualToSource: Boolean,
    val referenceBytes: Int,
    val actualBytes: Int,
)

/**
 * Outside measured encoding intervals. Only fixed synthetic inputs are permitted by the probe.
 * Caller-owned arrays are not consumed or wiped here; internally-created arrays and Bitmaps are.
 */
internal object PngEncodingEquivalence {
    fun verify(
        source: Bitmap,
        actualBytes: ByteArray,
        referenceBytes: ByteArray? = null,
    ): PngEncodingEquivalenceResult {
        val referenceOutput = ClearingReferenceOutput()
        var ownedReference: ByteArray? = null
        var referenceBitmap: Bitmap? = null
        var actualBitmap: Bitmap? = null
        var referenceSucceeded = referenceBytes != null
        var referenceSize = referenceBytes?.size ?: 0
        var bytesEqual = false
        var dimensions = false
        var referencePixels = false
        var sourcePixels = false
        try {
            val reference = referenceBytes ?: run {
                referenceSucceeded = source.compress(Bitmap.CompressFormat.PNG, 100, referenceOutput)
                if (!referenceSucceeded) return result(false, false, false, false, false, false, false, 0, actualBytes.size)
                referenceOutput.toByteArray().also { ownedReference = it }
            }
            referenceSize = reference.size
            bytesEqual = reference.contentEquals(actualBytes)
            referenceBitmap = decode(reference)
            actualBitmap = decode(actualBytes)
            val expected = referenceBitmap
            val actual = actualBitmap
            if (expected != null && actual != null) {
                dimensions = expected.width == source.width && expected.height == source.height &&
                    actual.width == source.width && actual.height == source.height
                if (dimensions) {
                    val equality = pixels(source, expected, actual)
                    referencePixels = equality.first
                    sourcePixels = equality.second
                }
            }
            return result(referenceSucceeded, expected != null, actual != null, bytesEqual, dimensions,
                referencePixels, sourcePixels, referenceSize, actualBytes.size)
        } catch (_: Exception) {
            // No decoder error text, source metadata, pixels, or hashes leave this helper.
            return result(referenceSucceeded, referenceBitmap != null, actualBitmap != null, bytesEqual,
                dimensions, false, false, referenceSize, actualBytes.size)
        } finally {
            actualBitmap?.recycle()
            referenceBitmap?.recycle()
            ownedReference?.fill(0)
            referenceOutput.clear()
        }
    }

    private fun decode(bytes: ByteArray): Bitmap? = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inScaled = false; inPreferredConfig = Bitmap.Config.ARGB_8888 })

    /** Read every ARGB pixel using row buffers, without allocating full-image IntArrays. */
    private fun pixels(source: Bitmap, reference: Bitmap, actual: Bitmap): Pair<Boolean, Boolean> {
        val sourceRow = IntArray(source.width)
        val referenceRow = IntArray(source.width)
        val actualRow = IntArray(source.width)
        var referenceEqual = true
        var sourceEqual = true
        try {
            for (row in 0 until source.height) {
                source.getPixels(sourceRow, 0, source.width, 0, row, source.width, 1)
                reference.getPixels(referenceRow, 0, source.width, 0, row, source.width, 1)
                actual.getPixels(actualRow, 0, source.width, 0, row, source.width, 1)
                referenceEqual = referenceEqual && referenceRow.contentEquals(actualRow)
                sourceEqual = sourceEqual && sourceRow.contentEquals(actualRow) && sourceRow.contentEquals(referenceRow)
            }
            return referenceEqual to sourceEqual
        } finally {
            sourceRow.fill(0); referenceRow.fill(0); actualRow.fill(0)
        }
    }

    private fun result(reference: Boolean, referenceDecoded: Boolean, actualDecoded: Boolean,
        bytes: Boolean, dimensions: Boolean, referencePixels: Boolean, sourcePixels: Boolean,
        referenceSize: Int, actualSize: Int) = PngEncodingEquivalenceResult(reference, referenceDecoded,
        actualDecoded, bytes, dimensions, referencePixels, sourcePixels, referenceSize, actualSize)

    private class ClearingReferenceOutput : ByteArrayOutputStream() {
        fun clear() { buf.fill(0); reset() }
    }
}
