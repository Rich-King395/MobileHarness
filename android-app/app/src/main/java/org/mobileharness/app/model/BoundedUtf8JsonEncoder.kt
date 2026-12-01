package org.mobileharness.app.model

import com.google.gson.Gson
import com.google.gson.JsonElement
import kotlinx.coroutines.CancellationException
import org.mobileharness.app.core.RunFailure
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.io.Writer

/**
 * Keeps Gson's JSON contract while avoiding an additional full-body UTF-16 String.
 * This does not change image encoding, the request tree, or credential handling.
 */
internal object BoundedUtf8JsonEncoder {
    const val MAX_BODY_BYTES_EXCLUSIVE = 64_000_000
    private const val CHAR_CHUNK = 8_192
    private const val CAPACITY_RESERVE = 32_768L

    fun encode(gson: Gson, body: JsonElement, control: PreparationControl? = null): ByteArray {
        if (control != null && control.mode != PreparationMode.REFERENCE) return encodeCooperatively(gson, body, control)
        return encodeReference(gson, body, control)
    }

    /** The 0.6 algorithm remains the reference, including its completion/close order. */
    private fun encodeReference(gson: Gson, body: JsonElement, control: PreparationControl?): ByteArray {
        val initial = jsonCost(control, PreparationCostStage.JSON_CAPACITY) { initialCapacity(body) }
        val allocation = control?.costBegin(PreparationCostStage.JSON_ALLOCATE)
        var allocationStatus = PreparationCostStatus.COMPLETE
        var allocatedCapacity = -1L
        val output: ClearingRequestOutput
        val writer: ChunkedStringWriter
        try {
            output = ClearingRequestOutput(initial)
            writer = ChunkedStringWriter(OutputStreamWriter(output, Charsets.UTF_8), CHAR_CHUNK, control)
            allocatedCapacity = output.capacityBytes() + writer.capacityBytes()
        } catch (failure: Throwable) {
            allocationStatus = failure.costStatus()
            throw failure
        } finally {
            control?.costEnd(allocation, allocationStatus, capacityBytes = allocatedCapacity,
                writtenBytes = if (allocationStatus == PreparationCostStatus.COMPLETE) 0 else -1)
        }
        var copiedBytes = -1L
        try {
            jsonCost(control, PreparationCostStage.JSON_SERIALIZE,
                capacityBytes = { output.capacityBytes() + writer.capacityBytes() }, writtenBytes = { output.size().toLong() }) {
                gson.toJson(body, writer)
            }
            jsonCost(control, PreparationCostStage.JSON_FLUSH,
                capacityBytes = { output.capacityBytes() + writer.capacityBytes() }, writtenBytes = { output.size().toLong() }) {
                writer.flush()
            }
            return jsonCost(control, PreparationCostStage.BODY_COPY,
                capacityBytes = { copiedBytes }, writtenBytes = { copiedBytes }) {
                output.toByteArray().also { copiedBytes = it.size.toLong() }
            }
        } finally {
            // Cleanup must preserve the original failure, including the closed body-limit code.
            try {
                jsonCost(control, PreparationCostStage.JSON_FINISH,
                    capacityBytes = { output.capacityBytes() + writer.capacityBytes() }, writtenBytes = { output.size().toLong() },
                    // A failed serialization may make close flush/grow the sink; that wipe is unknown here.
                    clearedBytes = { if (copiedBytes >= 0) writer.capacityBytes() else -1 }) { writer.close() }
            } catch (_: Exception) { /* Memory-only cleanup. */ }
            finally {
                val capacity = writer.capacityBytes() + output.capacityBytes()
                val written = output.size().toLong()
                var cleared = -1L
                jsonCost(control, PreparationCostStage.JSON_CLEANUP,
                    capacityBytes = { capacity }, writtenBytes = { written }, clearedBytes = { cleared }) {
                    writer.clear()
                    output.clear()
                    cleared = capacity
                }
            }
        }
    }

    private fun encodeCooperatively(gson: Gson, body: JsonElement, control: PreparationControl): ByteArray {
        val initial = jsonCost(control, PreparationCostStage.JSON_CAPACITY) { initialCapacity(body, control) }
        val allocation = control.costBegin(PreparationCostStage.JSON_ALLOCATE)
        var allocationStatus = PreparationCostStatus.COMPLETE
        var allocatedCapacity = -1L
        val output: CooperativeRequestOutput
        val writer: CooperativeStringWriter
        try {
            output = CooperativeRequestOutput(initial, control)
            writer = CooperativeStringWriter(OutputStreamWriter(output, Charsets.UTF_8), CHAR_CHUNK, control)
            allocatedCapacity = output.capacityBytes() + writer.capacityBytes()
        } catch (failure: Throwable) {
            allocationStatus = failure.costStatus()
            throw failure
        } finally {
            control.costEnd(allocation, allocationStatus, capacityBytes = allocatedCapacity,
                writtenBytes = if (allocationStatus == PreparationCostStatus.COMPLETE) 0 else -1)
        }
        var result: ByteArray? = null
        var copiedBytes = -1L
        var finished = false
        var completed = false
        try {
            control.checkpoint(PreparationStage.JSON)
            jsonCost(control, PreparationCostStage.JSON_SERIALIZE,
                capacityBytes = { output.capacityBytes() + writer.capacityBytes() }, writtenBytes = { output.size().toLong() }) {
                gson.toJson(body, writer)
            }
            jsonCost(control, PreparationCostStage.JSON_FLUSH,
                capacityBytes = { output.capacityBytes() + writer.capacityBytes() }, writtenBytes = { output.size().toLong() }) {
                writer.flush()
            }
            // Keep the original copy-before-close order. Gson's complete JSON is already flushed.
            result = jsonCost(control, PreparationCostStage.BODY_COPY,
                capacityBytes = { copiedBytes }, writtenBytes = { copiedBytes }) {
                control.stage(PreparationStage.COPY) { output.copyResult() }.also { copiedBytes = it.size.toLong() }
            }
            jsonCost(control, PreparationCostStage.JSON_FINISH,
                capacityBytes = { output.capacityBytes() + writer.capacityBytes() }, writtenBytes = { output.size().toLong() },
                clearedBytes = { if (finished) writer.capacityBytes() else -1 }) {
                writer.finish()
                finished = true
            }
            control.checkpoint(PreparationStage.JSON)
            completed = true
            return result
        } finally {
            // Abort never calls Writer.close(): it must not flush pending JSON after cancellation.
            val capacity = writer.capacityBytes() + output.capacityBytes() + if (!completed) (result?.size?.toLong() ?: 0) else 0
            val written = output.size().toLong()
            var cleared = -1L
            jsonCost(control, PreparationCostStage.JSON_CLEANUP,
                capacityBytes = { capacity }, writtenBytes = { written }, clearedBytes = { cleared }) {
                if (!completed) writer.abort() else writer.clear()
                output.abort()
                if (!completed) result?.fill(0)
                cleared = capacity
            }
        }
    }

    /** A capacity hint only; the byte sink enforces the actual UTF-8/escaping limit. */
    private fun initialCapacity(body: JsonElement, control: PreparationControl? = null): Int {
        fun estimate(value: JsonElement): Long {
            control?.checkpoint(PreparationStage.JSON)
            if (value.isJsonNull) return 4L
            if (value.isJsonPrimitive) {
                val primitive = value.asJsonPrimitive
                return if (primitive.isString) primitive.asString.length.toLong() + 2L else 24L
            }
            var size = 2L
            if (value.isJsonArray) {
                for (entry in value.asJsonArray) {
                    size += estimate(entry) + 1L
                    if (size >= MAX_BODY_BYTES_EXCLUSIVE) return MAX_BODY_BYTES_EXCLUSIVE.toLong()
                }
            } else {
                for ((key, entry) in value.asJsonObject.entrySet()) {
                    size += key.length.toLong() + 4L + estimate(entry)
                    if (size >= MAX_BODY_BYTES_EXCLUSIVE) return MAX_BODY_BYTES_EXCLUSIVE.toLong()
                }
            }
            return size
        }
        return (estimate(body) + CAPACITY_RESERVE)
            .coerceIn(CHAR_CHUNK.toLong(), MAX_BODY_BYTES_EXCLUSIVE.toLong() - 1L).toInt()
    }
}

/** One fixed pair per coarse phase; disabled observers do not evaluate metric suppliers. */
private inline fun <T> jsonCost(
    control: PreparationControl?,
    stage: PreparationCostStage,
    capacityBytes: () -> Long = { -1L },
    writtenBytes: () -> Long = { -1L },
    clearedBytes: () -> Long = { -1L },
    block: () -> T,
): T {
    val token = control?.costBegin(stage) ?: return block()
    var status = PreparationCostStatus.COMPLETE
    try { return block() }
    catch (failure: Throwable) { status = failure.costStatus(); throw failure }
    finally { control.costEnd(token, status, capacityBytes(), writtenBytes(), clearedBytes()) }
}

private fun Throwable.costStatus(): PreparationCostStatus =
    if (this is CancellationException) PreparationCostStatus.CANCELLED else PreparationCostStatus.FAILED

/**
 * Gson emits both tiny JSON fragments and entire image URLs. Batch the fragments
 * and chunk the URLs before OutputStreamWriter, using one erasable fixed buffer.
 */
private class ChunkedStringWriter(
    private val destination: Writer,
    size: Int,
    private val control: PreparationControl? = null,
) : Writer() {
    private val scratch = CharArray(size)
    private var buffered = 0

    override fun write(value: String, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > value.length - length) throw IndexOutOfBoundsException()
        var position = offset
        val end = offset + length
        while (position < end) {
            control?.checkpoint(PreparationStage.JSON)
            val count = minOf(scratch.size - buffered, end - position)
            value.toCharArray(scratch, buffered, position, position + count)
            buffered += count
            position += count
            if (buffered == scratch.size) flushCharacters()
        }
    }

    override fun write(value: CharArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > value.size - length) throw IndexOutOfBoundsException()
        var position = offset
        val end = offset + length
        while (position < end) {
            control?.checkpoint(PreparationStage.JSON)
            val count = minOf(scratch.size - buffered, end - position)
            value.copyInto(scratch, buffered, position, position + count)
            buffered += count
            position += count
            if (buffered == scratch.size) flushCharacters()
        }
    }

    override fun write(value: Int) {
        control?.checkpoint(PreparationStage.JSON)
        scratch[buffered++] = value.toChar()
        if (buffered == scratch.size) flushCharacters()
    }

    private fun flushCharacters() {
        control?.checkpoint(PreparationStage.JSON)
        val count = buffered
        buffered = 0
        if (count > 0) destination.write(scratch, 0, count)
    }

    override fun flush() {
        flushCharacters()
        destination.flush()
    }

    override fun close() {
        try { flushCharacters() }
        finally { try { destination.close() } finally { clear() } }
    }

    fun clear() { buffered = 0; scratch.fill('\u0000') }
    fun capacityBytes(): Long = scratch.size.toLong() * Char.SIZE_BYTES
}

/** Same JSON character batching, with an explicit non-flushing abort path. */
internal class CooperativeStringWriter(
    private val destination: Writer,
    size: Int,
    private val control: PreparationControl,
) : Writer() {
    private val scratch = CharArray(size)
    private var buffered = 0
    private var aborted = false
    private var finished = false

    private fun check() {
        if (aborted || finished) throw IllegalStateException("PREPARATION_WRITER_CLOSED")
        control.checkpoint(PreparationStage.JSON)
    }

    override fun write(value: String, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > value.length - length) throw IndexOutOfBoundsException()
        check()
        var position = offset
        val end = offset + length
        while (position < end) {
            check()
            val count = minOf(scratch.size - buffered, end - position)
            value.toCharArray(scratch, buffered, position, position + count)
            buffered += count
            position += count
            control.checkpoint(PreparationStage.JSON, completed = (position - offset).toLong(), total = length.toLong())
            if (buffered == scratch.size) flushCharacters()
        }
    }

    override fun write(value: CharArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > value.size - length) throw IndexOutOfBoundsException()
        check()
        var position = offset
        val end = offset + length
        while (position < end) {
            check()
            val count = minOf(scratch.size - buffered, end - position)
            value.copyInto(scratch, buffered, position, position + count)
            buffered += count
            position += count
            control.checkpoint(PreparationStage.JSON, completed = (position - offset).toLong(), total = length.toLong())
            if (buffered == scratch.size) flushCharacters()
        }
    }

    override fun write(value: Int) {
        check()
        scratch[buffered++] = value.toChar()
        if (buffered == scratch.size) flushCharacters()
    }

    private fun flushCharacters() {
        check()
        val count = buffered
        buffered = 0
        if (count > 0) destination.write(scratch, 0, count)
        control.checkpoint(PreparationStage.JSON)
    }

    override fun flush() {
        check()
        flushCharacters()
        destination.flush()
        control.checkpoint(PreparationStage.JSON)
    }

    fun finish() {
        check()
        flushCharacters()
        destination.close()
        control.checkpoint(PreparationStage.JSON)
        finished = true
        clear()
    }

    override fun close() { if (!aborted && !finished) finish() }
    fun abort() { aborted = true; clear() }
    fun clear() { buffered = 0; scratch.fill('\u0000') }
    fun capacityBytes(): Long = scratch.size.toLong() * Char.SIZE_BYTES
}

/** Owner-thread-only output. Abort never flushes and final copies can stop between fixed chunks. */
internal open class CooperativeRequestOutput(
    initialCapacity: Int,
    private val control: PreparationControl,
    private val maxBytesExclusive: Int = BoundedUtf8JsonEncoder.MAX_BODY_BYTES_EXCLUSIVE,
) : ByteArrayOutputStream(initialCapacity.coerceAtMost(maxBytesExclusive - 1)) {
    private var aborted = false
    init { require(initialCapacity >= 0 && maxBytesExclusive > 0) }

    private fun check(stage: PreparationStage = PreparationStage.JSON) {
        if (aborted) throw IllegalStateException("PREPARATION_OUTPUT_ABORTED")
        control.checkpoint(stage)
    }

    override fun write(value: Int) {
        check()
        val required = reserve(1)
        buf[count] = value.toByte()
        count = required
        check()
    }

    override fun write(value: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > value.size - length) throw IndexOutOfBoundsException()
        check()
        val required = reserve(length)
        value.copyInto(buf, count, offset, offset + length)
        count = required
        check()
    }

    private fun reserve(additional: Int): Int {
        val required = count.toLong() + additional.toLong()
        if (required >= maxBytesExclusive) {
            clear()
            throw RunFailure("COORDINATOR", "OBSERVATION_UNAVAILABLE")
        }
        if (required > buf.size) {
            check()
            val capacity = maxOf(required, maxOf(1L, buf.size.toLong() * 2L))
                .coerceAtMost(maxBytesExclusive.toLong() - 1L).toInt()
            val previous = buf
            buf = previous.copyOf(capacity)
            previous.fill(0)
            check()
        }
        return required.toInt()
    }

    fun copyResult(): ByteArray {
        check(PreparationStage.COPY)
        val result = ByteArray(count)
        var complete = false
        try {
            var offset = 0
            while (offset < count) {
                check(PreparationStage.COPY)
                val next = minOf(count, offset + 65_536)
                buf.copyInto(result, offset, offset, next)
                offset = next
                check(PreparationStage.COPY)
            }
            check(PreparationStage.COPY)
            complete = true
            return result
        } finally {
            if (!complete) result.fill(0)
        }
    }

    fun abort() { aborted = true; clear() }
    fun clear() { buf.fill(0); reset() }
    fun capacityBytes(): Long = buf.size.toLong()
}

/** No user-configurable limit. The optional smaller bound supports deterministic sink tests. */
internal open class ClearingRequestOutput(
    initialCapacity: Int,
    private val maxBytesExclusive: Int = BoundedUtf8JsonEncoder.MAX_BODY_BYTES_EXCLUSIVE,
) : ByteArrayOutputStream(initialCapacity.coerceAtMost(maxBytesExclusive - 1)) {
    init { require(initialCapacity >= 0 && maxBytesExclusive > 0) }

    override fun write(value: Int) {
        val required = reserve(1)
        buf[count] = value.toByte()
        count = required
    }

    override fun write(value: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > value.size - length) throw IndexOutOfBoundsException()
        val required = reserve(length)
        value.copyInto(buf, count, offset, offset + length)
        count = required
    }

    private fun reserve(additional: Int): Int {
        val required = count.toLong() + additional.toLong()
        if (required >= maxBytesExclusive) {
            clear()
            throw RunFailure("COORDINATOR", "OBSERVATION_UNAVAILABLE")
        }
        if (required > buf.size) {
            val capacity = maxOf(required, maxOf(1L, buf.size.toLong() * 2L))
                .coerceAtMost(maxBytesExclusive.toLong() - 1L).toInt()
            val previous = buf
            buf = previous.copyOf(capacity)
            previous.fill(0)
        }
        return required.toInt()
    }

    fun clear() { buf.fill(0); reset() }
    fun capacityBytes(): Long = buf.size.toLong()
}
