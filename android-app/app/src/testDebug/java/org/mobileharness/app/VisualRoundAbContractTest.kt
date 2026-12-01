package org.mobileharness.app

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Frozen schedule and independent same-input oracle; never constructs an Android Activity. */
class VisualRoundAbContractTest {
    @Test fun exactlyTwelveBalancedFormalPairsAfterSeparateSmokeAndWarmup() {
        val rows = VisualRoundAbPlan.trials()
        assertEquals(30, rows.size)
        assertEquals((1..30).toList(), rows.map { it.seq })
        assertEquals(2, rows.count { it.phase == "SMOKE" })
        assertEquals(4, rows.count { it.phase == "WARMUP" })
        val formal = rows.filter { it.phase == "MEASURED" }
        assertEquals(24, formal.size)
        assertEquals((1..12).toSet(), formal.map { it.pair }.toSet())
        for ((_, block) in formal.groupBy { it.block }) {
            assertEquals(4, block.size)
            assertEquals(setOf(listOf("A", "B"), listOf("B", "A")), block.chunked(2).map { pair -> pair.map { it.mode } }.toSet())
        }
        assertEquals(VisualRoundAbPlan.trials(), rows)
    }

    @Test fun rgbAndOpaqueRgbaRepresentTheSameCaptureSamplesAcrossAllFilters() {
        for (a in 0..4) for (b in 0..4) {
            val left = png(3, a); val right = png(4, b)
            try { assertTrue(VisualRoundPairSamples.equal(left, right, "DISPLAY_P3", "DISPLAY_P3")) }
            finally { left.fill(0); right.fill(0) }
        }
    }

    @Test fun aSingleChangedChannelMakesThePairUnmatched() {
        val a = png(4, 1); val b = png(4, 4, changed = true)
        try { assertFalse(VisualRoundPairSamples.equal(a, b, "SRGB", "SRGB")) }
        finally { a.fill(0); b.fill(0) }
    }

    @Test fun equalNumbersInDifferentSourceColorSpacesAreNotTheSameInput() {
        val a = png(4, 0)
        try {
            assertFalse(VisualRoundPairSamples.equal(a, a, "SRGB", "DISPLAY_P3"))
            assertFalse(VisualRoundPairSamples.equal(a, a, "UNKNOWN", "UNKNOWN"))
        } finally { a.fill(0) }
    }

    @Test fun wrongCrcFailsClosedRatherThanPassingRawSampleEquality() {
        val a = png(4, 2); val b = a.copyOf().apply { this[32] = (this[32].toInt() xor 1).toByte() }
        try { assertThrows(IllegalArgumentException::class.java) { VisualRoundPairSamples.equal(a, b, "SRGB", "SRGB") } }
        finally { a.fill(0); b.fill(0) }
    }

    @Test fun differentDimensionsAreNotMatchedEvenForIdenticalColor() {
        val a = png(4, 0); val b = png(4, 0, width = 8)
        try { assertFalse(VisualRoundPairSamples.equal(a, b, "SRGB", "SRGB")) }
        finally { a.fill(0); b.fill(0) }
    }

    private fun png(channels: Int, filter: Int, changed: Boolean = false, width: Int = 7, height: Int = 5): ByteArray {
        val scan = ByteArrayOutputStream()
        var previous = ByteArray(width * channels)
        for (y in 0 until height) {
            val raw = ByteArray(width * channels)
            for (x in 0 until width) {
                raw[x * channels] = (x * 31 + y * 13).toByte()
                raw[x * channels + 1] = (x * 19 + y * 29 + if (changed && x == 3 && y == 2) 1 else 0).toByte()
                raw[x * channels + 2] = (x * 11 + y * 7).toByte()
                if (channels == 4) raw[x * channels + 3] = 255.toByte()
            }
            scan.write(filter)
            for (i in raw.indices) {
                val left = if (i >= channels) raw[i - channels].toInt() and 255 else 0
                val up = previous[i].toInt() and 255
                val upper = if (i >= channels) previous[i - channels].toInt() and 255 else 0
                val p = left + up - upper
                val pa = kotlin.math.abs(p - left); val pb = kotlin.math.abs(p - up); val pc = kotlin.math.abs(p - upper)
                val predictor = when (filter) { 0 -> 0; 1 -> left; 2 -> up; 3 -> (left + up) / 2; else -> if (pa <= pb && pa <= pc) left else if (pb <= pc) up else upper }
                scan.write(((raw[i].toInt() and 255) - predictor) and 255)
            }
            previous.fill(0); previous = raw
        }
        previous.fill(0)
        val input = scan.toByteArray(); scan.reset()
        val compressor = Deflater(3); val zipped = ByteArrayOutputStream(); val scratch = ByteArray(64)
        try {
            compressor.setInput(input); compressor.finish()
            while (!compressor.finished()) { val n = compressor.deflate(scratch); assertTrue(n > 0); zipped.write(scratch, 0, n) }
            val output = ByteArrayOutputStream()
            output.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            chunk(output, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put((if (channels == 4) 6 else 2).toByte()).put(0).put(0).put(0).array())
            val data = zipped.toByteArray()
            try { chunk(output, "IDAT", data) } finally { data.fill(0) }
            chunk(output, "IEND", ByteArray(0))
            return output.toByteArray()
        } finally { input.fill(0); scratch.fill(0); compressor.end(); zipped.reset() }
    }

    private fun chunk(output: ByteArrayOutputStream, type: String, bytes: ByteArray) {
        val name = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(name); update(bytes) }.value
        output.write(ByteBuffer.allocate(4).putInt(bytes.size).array()); output.write(name); output.write(bytes)
        output.write(ByteBuffer.allocate(4).putInt(crc.toInt()).array())
    }
}
