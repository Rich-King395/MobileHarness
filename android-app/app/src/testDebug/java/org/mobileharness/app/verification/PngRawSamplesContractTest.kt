package org.mobileharness.app.verification

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Independent raw-sample oracle: no Android decoder, color conversion or device is involved. */
class PngRawSamplesContractTest {
    @Test fun opaqueRgbAndRgbaMatchPaddedSourceAcrossAllFiveFilters() {
        val source = source()
        val before = source.copyOf()
        try {
            for (channels in 3..4) for (filter in 0..4) {
                val png = png(source, channels, filter)
                try {
                    assertEquals(if (channels == 3) 2 else 6, PngColorContract.colorType(png))
                    assertTrue(PngColorContract.sourceRawSamplesEqual(png, WIDTH, HEIGHT, STRIDE, source))
                    assertArrayEquals(before, source)
                } finally { png.fill(0) }
            }
        } finally { source.fill(0); before.fill(0) }
    }

    @Test fun aChangedRgbChannelIsRejectedEvenWithValidPngAndCrc() {
        val source = source()
        val other = source.copyOf().apply { this[2 * STRIDE + 3 * 4 + 1] = (this[2 * STRIDE + 3 * 4 + 1].toInt() xor 1).toByte() }
        try {
            for (channels in 3..4) {
                val png = png(other, channels, 4)
                try { assertFalse(PngColorContract.sourceRawSamplesEqual(png, WIDTH, HEIGHT, STRIDE, source)) }
                finally { png.fill(0) }
            }
        } finally { source.fill(0); other.fill(0) }
    }

    @Test fun rgbImplicitAlphaCannotHideSourceTransparency() {
        val source = source().apply { this[STRIDE + 4 + 3] = 128.toByte() }
        val rgb = png(source, 3, 1)
        val rgba = png(source, 4, 2)
        try {
            assertFalse(PngColorContract.sourceRawSamplesEqual(rgb, WIDTH, HEIGHT, STRIDE, source))
            assertTrue(PngColorContract.sourceRawSamplesEqual(rgba, WIDTH, HEIGHT, STRIDE, source))
        } finally { source.fill(0); rgb.fill(0); rgba.fill(0) }
    }

    @Test fun transparencyKeyCannotMakeRgbAppearOpaque() {
        val source = source()
        val png = png(source, 3, 0, transparencyKey = true)
        try { assertFalse(PngColorContract.sourceRawSamplesEqual(png, WIDTH, HEIGHT, STRIDE, source)) }
        finally { source.fill(0); png.fill(0) }
    }

    @Test fun wrongHeaderOrImageCrcAndTruncatedPngFailClosed() {
        val source = source()
        val png = png(source, 3, 3)
        val headerCrc = png.copyOf().apply { this[32] = (this[32].toInt() xor 1).toByte() }
        val imageCrc = png.copyOf().apply { this[this.size - 13] = (this[this.size - 13].toInt() xor 1).toByte() }
        val truncated = png.copyOf(png.size - 1)
        try {
            assertNull(PngColorContract.colorType(headerCrc))
            for (bad in listOf(headerCrc, imageCrc, truncated))
                assertFalse(PngColorContract.sourceRawSamplesEqual(bad, WIDTH, HEIGHT, STRIDE, source))
        } finally { source.fill(0); png.fill(0); headerCrc.fill(0); imageCrc.fill(0); truncated.fill(0) }
    }

    @Test fun invalidGeometryAndMissingSourceBytesCannotPass() {
        val source = source()
        val png = png(source, 4, 0)
        val short = source.copyOf((HEIGHT - 1) * STRIDE + WIDTH * 4 - 1)
        try {
            assertFalse(PngColorContract.sourceRawSamplesEqual(png, WIDTH - 1, HEIGHT, STRIDE, source))
            assertFalse(PngColorContract.sourceRawSamplesEqual(png, WIDTH, HEIGHT, WIDTH * 4 - 1, source))
            assertFalse(PngColorContract.sourceRawSamplesEqual(png, WIDTH, HEIGHT, STRIDE, short))
            assertFalse(PngColorContract.sourceRawSamplesEqual(png, Int.MAX_VALUE, HEIGHT, STRIDE, source))
        } finally { source.fill(0); png.fill(0); short.fill(0) }
    }

    private fun source() = ByteArray(STRIDE * HEIGHT) { 0x5a.toByte() }.apply {
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            val p = y * STRIDE + x * 4
            this[p] = (x * 31 + y * 13).toByte()
            this[p + 1] = (x * 19 + y * 29).toByte()
            this[p + 2] = (x * 11 + y * 7).toByte()
            this[p + 3] = 255.toByte()
        }
    }

    private fun png(source: ByteArray, channels: Int, filter: Int, transparencyKey: Boolean = false): ByteArray {
        val scan = ByteArrayOutputStream()
        var previous = ByteArray(WIDTH * channels)
        for (y in 0 until HEIGHT) {
            val row = ByteArray(WIDTH * channels)
            for (x in 0 until WIDTH) for (channel in 0 until channels)
                row[x * channels + channel] = source[y * STRIDE + x * 4 + channel]
            scan.write(filter)
            for (i in row.indices) {
                val left = if (i >= channels) row[i - channels].toInt() and 255 else 0
                val above = previous[i].toInt() and 255
                val upper = if (i >= channels) previous[i - channels].toInt() and 255 else 0
                val p = left + above - upper
                val a = kotlin.math.abs(p - left); val b = kotlin.math.abs(p - above); val c = kotlin.math.abs(p - upper)
                val predictor = when (filter) {
                    0 -> 0; 1 -> left; 2 -> above; 3 -> (left + above) / 2
                    else -> if (a <= b && a <= c) left else if (b <= c) above else upper
                }
                scan.write(((row[i].toInt() and 255) - predictor) and 255)
            }
            previous.fill(0); previous = row
        }
        previous.fill(0)
        val raw = scan.toByteArray(); scan.reset()
        val compressor = Deflater(3)
        val zipped = ByteArrayOutputStream()
        val scratch = ByteArray(64)
        try {
            compressor.setInput(raw); compressor.finish()
            while (!compressor.finished()) {
                val count = compressor.deflate(scratch)
                check(count > 0)
                zipped.write(scratch, 0, count)
            }
            val output = ByteArrayOutputStream()
            output.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            chunk(output, "IHDR", ByteBuffer.allocate(13).putInt(WIDTH).putInt(HEIGHT).put(8)
                .put((if (channels == 3) 2 else 6).toByte()).put(0).put(0).put(0).array())
            if (transparencyKey) chunk(output, "tRNS", byteArrayOf(0, source[0], 0, source[1], 0, source[2]))
            val bytes = zipped.toByteArray()
            try { chunk(output, "IDAT", bytes) } finally { bytes.fill(0) }
            chunk(output, "IEND", ByteArray(0))
            return output.toByteArray()
        } finally { raw.fill(0); scratch.fill(0); compressor.end(); zipped.reset() }
    }

    private fun chunk(output: ByteArrayOutputStream, type: String, bytes: ByteArray) {
        val name = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(name); update(bytes) }.value
        output.write(ByteBuffer.allocate(4).putInt(bytes.size).array())
        output.write(name); output.write(bytes)
        output.write(ByteBuffer.allocate(4).putInt(crc.toInt()).array())
    }

    private companion object {
        const val WIDTH = 7
        const val HEIGHT = 5
        const val STRIDE = WIDTH * 4 + 3
    }
}
