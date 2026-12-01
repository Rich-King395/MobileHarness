package org.mobileharness.app.model

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import java.util.Random

class ChunkedBase64EncoderTest {
    @Test fun allModesMatchBasicEncodingAcrossPaddingAndInputChunkBoundaries() {
        val sizes = listOf(0, 1, 2, 3, 4, 49_151, 49_152, 49_153, 98_303, 98_304, 98_305, 1_048_577)
        for (size in sizes) {
            val source = ByteArray(size).also { Random(73136L + size).nextBytes(it) }
            val original = source.copyOf()
            val expected = Base64.getEncoder().encodeToString(source)
            try {
                for (mode in PreparationMode.entries) {
                    val actual = ChunkedBase64Encoder.encode(source, PreparationControl(mode), imageOrdinal = 1)
                    assertEquals("$mode input=$size", expected, actual)
                    assertFalse(actual.contains('\n'))
                    assertFalse(actual.contains('\r'))
                    assertArrayEquals(original, source)
                }
            } finally { source.fill(0); original.fill(0) }
        }
    }

    @Test fun cancellationAfterFirstInputBlockReturnsNoStringAndDoesNotMutateBorrowedPng() {
        val source = ByteArray(3 * ChunkedBase64Encoder.INPUT_CHUNK_BYTES + 2) { (it * 17).toByte() }
        val original = source.copyOf()
        var observedOrdinal = -1
        var callsAtInvalidation = 0
        var calls = 0
        val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                calls++
                if (stage == PreparationStage.BASE64 && completed == ChunkedBase64Encoder.INPUT_CHUNK_BYTES.toLong() && total > 0) {
                    observedOrdinal = imageOrdinal
                    callsAtInvalidation = calls
                    control.invalidate()
                }
            }
        })
        try {
            cancelled { ChunkedBase64Encoder.encode(source, control, 7) }
            assertEquals(7, observedOrdinal)
            assertTrue(callsAtInvalidation > 0)
            assertEquals("Abort must not close/flush more encoded output", callsAtInvalidation, calls)
            assertArrayEquals(original, source)
        } finally { source.fill(0); original.fill(0) }
    }

    @Test fun cancellationBeforeFinishDoesNotWritePendingPadding() {
        for (size in listOf(1, 2)) {
            var sinkChecks = 0
            val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
                override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                    if (stage != PreparationStage.BASE64) return
                    if (total == 0L) sinkChecks++
                    if (completed == size.toLong() && total == size.toLong()) control.invalidate()
                }
            })
            cancelled { ChunkedBase64Encoder.encode(ByteArray(size) { 31 }, control) }
            assertEquals("Pending remainder must not be emitted by abort", 0, sinkChecks)
        }
    }

    @Test fun chunkedBridgeCompletesDespiteInnerInvalidationButOriginalBoundaryStillRejects() {
        val source = ByteArray(100_001) { (it * 11).toByte() }
        val control = PreparationControl(PreparationMode.CHUNKED, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                if (stage == PreparationStage.BASE64) control.invalidate()
            }
        })
        assertEquals(Base64.getEncoder().encodeToString(source), ChunkedBase64Encoder.encode(source, control))
        cancelled { control.boundary() }
        source.fill(0)
    }

    @Test fun cancelledOwnerCauseIsPreserved() {
        val cause = CancellationException("SYNTHETIC_CANCEL")
        val control = PreparationControl(PreparationMode.CANCELLABLE, checkOwner = { throw cause })
        assertSame(cause, cancelled { ChunkedBase64Encoder.encode(byteArrayOf(1, 2, 3), control) })
    }

    @Test fun ordinaryOwnerErrorIsNotReclassifiedAsCancellation() {
        val failure = IllegalStateException("SYNTHETIC_FAILURE")
        val control = PreparationControl(PreparationMode.CANCELLABLE, checkOwner = { throw failure })
        try {
            ChunkedBase64Encoder.encode(byteArrayOf(1), control)
            fail("Expected original failure")
        } catch (actual: IllegalStateException) { assertSame(failure, actual) }
    }

    @Test fun checkpointCountGrowsByBlocksRatherThanEncodedBytes() {
        val source = ByteArray(21 * ChunkedBase64Encoder.INPUT_CHUNK_BYTES + 2) { (it * 19).toByte() }
        val counts = mutableListOf<Int>()
        try {
            for (mode in listOf(PreparationMode.CHUNKED, PreparationMode.CANCELLABLE)) {
                var calls = 0
                val control = PreparationControl(mode, observer = object : PreparationObserver {
                    override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                        if (stage == PreparationStage.BASE64) calls++
                    }
                })
                assertEquals(Base64.getEncoder().encodeToString(source), ChunkedBase64Encoder.encode(source, control))
                val blocks = (source.size + ChunkedBase64Encoder.INPUT_CHUNK_BYTES - 1) / ChunkedBase64Encoder.INPUT_CHUNK_BYTES
                assertTrue("Hooks must be bounded per input/output block, got $calls", calls <= 8 * blocks + 4)
                counts.add(calls)
            }
            assertEquals("A and B must have identical checkpoint placement", counts[0], counts[1])
        } finally { source.fill(0) }
    }

    @Test fun cancellationAfterEncodedBlockWipesAllOwnedScratchAndPartialOutput() {
        val source = ByteArray(2 * ChunkedBase64Encoder.INPUT_CHUNK_BYTES + 2) { (it * 31 + 1).toByte() }
        val original = source.copyOf()
        lateinit var output: InspectingOutput
        var selected = false
        var hadEncodedData = false
        var calls = 0
        var callsAtCancellation = 0
        val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                calls++
                if (!selected && stage == PreparationStage.BASE64 && total == 0L && output.size() > 0) {
                    selected = true
                    hadEncodedData = output.storage().any { it != 0.toByte() } &&
                        output.inputStorage().any { it != 0.toByte() } && output.outputStorage().any { it != 0.toByte() }
                    callsAtCancellation = calls
                    control.invalidate()
                }
            }
        })
        output = InspectingOutput(encodedSize(source.size), control)
        val storage = output.storage()
        val input = output.inputStorage()
        val encoded = output.outputStorage()
        try {
            cancelled { output.encode(source) }
            assertTrue(selected)
            assertTrue("Cancellation must happen after scratch and partial output contain source data", hadEncodedData)
            assertEquals("Cleanup must not generate output/check cancellation again", callsAtCancellation, calls)
            assertEquals(0, output.size())
            for (owned in listOf(storage, input, encoded)) assertTrue(owned.all { it == 0.toByte() })
            assertNull(output.partialStorage())
            assertArrayEquals(original, source)
        } finally { source.fill(0); original.fill(0) }
    }

    @Test fun finalValidLengthScratchIsWipedOnCancellationAndNormalCompletion() {
        for (cancel in listOf(false, true)) {
            val source = ByteArray(ChunkedBase64Encoder.INPUT_CHUNK_BYTES + 2) { (it * 23 + 1).toByte() }
            val original = source.copyOf()
            lateinit var output: InspectingOutput
            var partial: ByteArray? = null
            var heldSourceBytes = false
            val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
                override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                    val scratch = output.partialStorage()
                    if (scratch != null && partial == null) {
                        partial = scratch
                        heldSourceBytes = scratch.contentEquals(source.copyOfRange(source.size - 2, source.size))
                        if (cancel) control.invalidate()
                    }
                }
            })
            output = InspectingOutput(encodedSize(source.size), control)
            try {
                if (cancel) cancelled { output.encode(source) }
                else assertEquals(Base64.getEncoder().encodeToString(source), output.encode(source))
                assertTrue("The final input array must contain exactly the valid remainder", heldSourceBytes)
                assertEquals(2, checkNotNull(partial).size)
                assertTrue(partial!!.all { it == 0.toByte() })
                assertNull(output.partialStorage())
                assertEquals(0, output.size())
                for (owned in listOf(output.storage(), output.inputStorage(), output.outputStorage())) {
                    assertTrue(owned.all { it == 0.toByte() })
                }
                assertArrayEquals(original, source)
            } finally { source.fill(0); original.fill(0) }
        }
    }

    @Test fun ordinaryErrorAfterEncodingKeepsItsIdentityAndWipesOwnedBuffers() {
        val source = ByteArray(ChunkedBase64Encoder.INPUT_CHUNK_BYTES + 1) { (it * 13 + 3).toByte() }
        val failure = IllegalArgumentException("SYNTHETIC_AFTER_ENCODE")
        lateinit var output: InspectingOutput
        val control = PreparationControl(PreparationMode.CANCELLABLE, checkOwner = {
            if (output.size() > 0) throw failure
        })
        output = InspectingOutput(encodedSize(source.size), control)
        val original = source.copyOf()
        try {
            try { output.encode(source); fail("Expected original failure after output write") }
            catch (actual: IllegalArgumentException) { assertSame(failure, actual) }
            assertEquals(0, output.size())
            for (owned in listOf(output.storage(), output.inputStorage(), output.outputStorage())) {
                assertTrue(owned.all { it == 0.toByte() })
            }
            assertArrayEquals(original, source)
        } finally { source.fill(0); original.fill(0) }
    }

    private class InspectingOutput(capacity: Int, control: PreparationControl) : Base64BlockOutput(capacity, control) {
        fun storage(): ByteArray = buf
        fun inputStorage(): ByteArray = inputScratch
        fun outputStorage(): ByteArray = outputScratch
        fun partialStorage(): ByteArray? = partialInput
    }

    private fun encodedSize(size: Int) = (4L * ((size + 2L) / 3L)).toInt()

    private fun cancelled(block: () -> Unit): CancellationException {
        try { block(); fail("Expected cancellation") }
        catch (failure: CancellationException) { return failure }
        throw AssertionError("Unreachable")
    }
}
