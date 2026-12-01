package org.mobileharness.app.model

import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Produces the same complete Basic Base64 String; source pixels/PNG are borrowed and untouched.
 * Progress denotes consumed source input at block/tail boundaries, never encoded output bytes.
 */
internal object ChunkedBase64Encoder {
    const val INPUT_CHUNK_BYTES = 49_152
    const val OUTPUT_CHUNK_BYTES = 65_536

    fun encode(source: ByteArray, control: PreparationControl, imageOrdinal: Int = 0): String {
        val total = source.size.toLong()
        control.checkpoint(PreparationStage.BASE64, imageOrdinal, 0, total)
        if (control.mode == PreparationMode.REFERENCE) {
            return control.cost(PreparationCostStage.BASE64_BUILD, imageOrdinal) {
                Base64.getEncoder().encodeToString(source).also {
                    control.checkpoint(PreparationStage.BASE64, imageOrdinal, total, total)
                }
            }
        }
        val encodedSize = 4L * ((total + 2L) / 3L)
        require(encodedSize <= Int.MAX_VALUE)
        val allocation = control.costBegin(PreparationCostStage.BASE64_ALLOCATE, imageOrdinal)
        var allocationStatus = PreparationCostStatus.COMPLETE
        val output: Base64BlockOutput
        try {
            output = Base64BlockOutput(encodedSize.toInt(), control, imageOrdinal)
        } catch (failure: Throwable) {
            allocationStatus = if (failure is CancellationException) PreparationCostStatus.CANCELLED else PreparationCostStatus.FAILED
            throw failure
        } finally {
            control.costEnd(allocation, allocationStatus,
                capacityBytes = if (allocationStatus == PreparationCostStatus.COMPLETE)
                    encodedSize + INPUT_CHUNK_BYTES + OUTPUT_CHUNK_BYTES else -1,
                writtenBytes = if (allocationStatus == PreparationCostStatus.COMPLETE) 0 else -1)
        }
        return output.encode(source)
    }
}

/** Owns every mutable encoding/output buffer; the caller's source is always borrowed. */
internal open class Base64BlockOutput(
    initialCapacity: Int,
    private val control: PreparationControl,
    private val imageOrdinal: Int = 0,
) : ByteArrayOutputStream(initialCapacity) {
    protected val inputScratch = ByteArray(ChunkedBase64Encoder.INPUT_CHUNK_BYTES)
    protected val outputScratch = ByteArray(ChunkedBase64Encoder.OUTPUT_CHUNK_BYTES)
    protected var partialInput: ByteArray? = null

    fun encode(source: ByteArray): String {
        val total = source.size.toLong()
        val encoder = Base64.getEncoder()
        try {
            return control.cost(PreparationCostStage.BASE64_BUILD, imageOrdinal) {
                var offset = 0
                while (source.size - offset >= inputScratch.size) {
                    control.checkpoint(PreparationStage.BASE64, imageOrdinal, offset.toLong(), total)
                    source.copyInto(inputScratch, 0, offset, offset + inputScratch.size)
                    control.checkpoint(PreparationStage.BASE64, imageOrdinal, offset.toLong(), total)
                    // The fixed input is divisible by three, so full chunks never emit padding.
                    val count = encoder.encode(inputScratch, outputScratch)
                    control.checkpoint(PreparationStage.BASE64, imageOrdinal, offset.toLong(), total)
                    appendEncoded(count)
                    offset += inputScratch.size
                    control.checkpoint(PreparationStage.BASE64, imageOrdinal, offset.toLong(), total)
                }
                if (offset < source.size) {
                    control.checkpoint(PreparationStage.BASE64, imageOrdinal, offset.toLong(), total)
                    // encode(src,dst) consumes a whole array: use only the valid final bytes.
                    val last = source.copyOfRange(offset, source.size)
                    partialInput = last
                    control.checkpoint(PreparationStage.BASE64, imageOrdinal, total, total)
                    val count = encoder.encode(last, outputScratch)
                    control.checkpoint(PreparationStage.BASE64, imageOrdinal, total, total)
                    appendEncoded(count)
                }
                control.checkpoint(PreparationStage.BASE64, imageOrdinal, total, total)
                val result = toString("ISO-8859-1")
                control.checkpoint(PreparationStage.BASE64, imageOrdinal, total, total)
                result
            }
        } finally {
            // Abort never calls a productive close/flush/padding path or cancellation guard.
            // The immutable returned String and library-private temporaries cannot be wiped.
            val cleanup = control.costBegin(PreparationCostStage.BASE64_CLEANUP, imageOrdinal)
            val capacity = inputScratch.size.toLong() + outputScratch.size + (partialInput?.size ?: 0) + buf.size
            val written = count.toLong()
            var cleanupStatus = PreparationCostStatus.COMPLETE
            var cleared = -1L
            try {
                inputScratch.fill(0)
                outputScratch.fill(0)
                partialInput?.fill(0)
                partialInput = null
                buf.fill(0)
                reset()
                cleared = capacity
            } catch (failure: Throwable) {
                cleanupStatus = if (failure is CancellationException) PreparationCostStatus.CANCELLED else PreparationCostStatus.FAILED
                throw failure
            } finally {
                control.costEnd(cleanup, cleanupStatus, capacity, written, cleared)
            }
        }
    }

    private fun appendEncoded(length: Int) {
        control.checkpoint(PreparationStage.BASE64, imageOrdinal)
        // Do not wrap an OutputStream: Android may route its encoder through write(Int).
        super.write(outputScratch, 0, length)
        control.checkpoint(PreparationStage.BASE64, imageOrdinal)
    }
}
