package org.mobileharness.app.model

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class EncoderPreparationCostTest {
    private val gson = GsonBuilder().serializeNulls().create()
    private val jsonPhases = listOf(
        PreparationCostStage.JSON_CAPACITY, PreparationCostStage.JSON_ALLOCATE,
        PreparationCostStage.JSON_SERIALIZE, PreparationCostStage.JSON_FLUSH,
        PreparationCostStage.BODY_COPY, PreparationCostStage.JSON_FINISH, PreparationCostStage.JSON_CLEANUP,
    )

    @Test fun jsonCostsHaveFixedBoundariesPreserveBytesAndKeepCopyBeforeFinishInEveryMode() {
        for (size in listOf(0, 8_193, 200_001)) {
            val body = JsonObject().apply {
                addProperty("image", "A".repeat(size))
                addProperty("unicode", "中文\uD83D\uDE80\uD800<>&='\n")
            }
            val expected = BoundedUtf8JsonEncoder.encode(gson, body)
            try {
                for (mode in PreparationMode.entries) {
                    val costs = RecordingCosts()
                    val actual = BoundedUtf8JsonEncoder.encode(gson, body, PreparationControl(mode, costObserver = costs))
                    try {
                        assertArrayEquals("mode=$mode size=$size", expected, actual)
                        assertEquals(jsonPhases, costs.started.map { it.stage })
                        assertEquals(jsonPhases, costs.ended.map { it.stage })
                        assertTrue(costs.ended.all { it.status == PreparationCostStatus.COMPLETE })
                        val copy = costs.record(PreparationCostStage.BODY_COPY)
                        assertEquals(actual.size.toLong(), copy.capacityBytes)
                        assertEquals(actual.size.toLong(), copy.writtenBytes)
                        assertEquals(-1L, copy.clearedBytes)
                        val finish = costs.record(PreparationCostStage.JSON_FINISH)
                        assertEquals(16_384L, finish.clearedBytes)
                        val cleanup = costs.record(PreparationCostStage.JSON_CLEANUP)
                        assertEquals(actual.size.toLong(), cleanup.writtenBytes)
                        assertEquals(cleanup.capacityBytes, cleanup.clearedBytes)
                        assertTrue(cleanup.clearedBytes >= actual.size + 16_384L)
                        assertEquals(-1L, costs.record(PreparationCostStage.JSON_SERIALIZE).clearedBytes)
                        assertEquals(-1L, costs.record(PreparationCostStage.JSON_FLUSH).clearedBytes)
                    } finally { actual.fill(0) }
                }
            } finally { expected.fill(0) }
        }
    }

    @Test fun base64CostsAreFixedAndOnlyCountOwnedBuffersIncludingTheActualTail() {
        for (size in listOf(0, 1, 2, 49_152, 49_154, 196_609)) {
            val source = ByteArray(size) { (it * 31 + 7).toByte() }
            val original = source.copyOf()
            val expected = Base64.getEncoder().encodeToString(source)
            try {
                for (mode in PreparationMode.entries) {
                    val costs = RecordingCosts()
                    assertEquals(expected, ChunkedBase64Encoder.encode(source, PreparationControl(mode, costObserver = costs), 3))
                    assertArrayEquals(original, source)
                    val phases = if (mode == PreparationMode.REFERENCE) listOf(PreparationCostStage.BASE64_BUILD)
                    else listOf(PreparationCostStage.BASE64_ALLOCATE, PreparationCostStage.BASE64_BUILD, PreparationCostStage.BASE64_CLEANUP)
                    assertEquals(phases, costs.started.map { it.stage })
                    assertEquals(phases, costs.ended.map { it.stage })
                    assertTrue(costs.ended.all { it.status == PreparationCostStatus.COMPLETE && it.imageOrdinal == 3 })
                    if (mode == PreparationMode.REFERENCE) {
                        val build = costs.record(PreparationCostStage.BASE64_BUILD)
                        assertEquals(-1L, build.capacityBytes)
                        assertEquals(-1L, build.writtenBytes)
                        assertEquals(-1L, build.clearedBytes)
                    } else {
                        val allocationCapacity = expected.length.toLong() +
                            ChunkedBase64Encoder.INPUT_CHUNK_BYTES + ChunkedBase64Encoder.OUTPUT_CHUNK_BYTES
                        assertEquals(allocationCapacity, costs.record(PreparationCostStage.BASE64_ALLOCATE).capacityBytes)
                        val cleanup = costs.record(PreparationCostStage.BASE64_CLEANUP)
                        assertEquals(allocationCapacity + size % ChunkedBase64Encoder.INPUT_CHUNK_BYTES, cleanup.capacityBytes)
                        assertEquals(cleanup.capacityBytes, cleanup.clearedBytes)
                        assertEquals(expected.length.toLong(), cleanup.writtenBytes)
                    }
                }
            } finally { source.fill(0); original.fill(0) }
        }
    }

    @Test fun base64CancellationClosesBuildEvidenceAndCleansWithoutTouchingBorrowedSource() {
        val source = ByteArray(2 * ChunkedBase64Encoder.INPUT_CHUNK_BYTES + 2) { (it * 17 + 1).toByte() }
        val original = source.copyOf()
        val costs = RecordingCosts()
        var checks = 0
        var cancelledAt = -1
        val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                checks++
                if (stage == PreparationStage.BASE64 && completed == ChunkedBase64Encoder.INPUT_CHUNK_BYTES.toLong() && total > 0) {
                    cancelledAt = checks
                    control.invalidate()
                }
            }
        }, costObserver = costs)
        try {
            cancelled { ChunkedBase64Encoder.encode(source, control, 4) }
            assertEquals(cancelledAt, checks)
            assertEquals(PreparationCostStatus.CANCELLED, costs.record(PreparationCostStage.BASE64_BUILD).status)
            val cleanup = costs.record(PreparationCostStage.BASE64_CLEANUP)
            assertEquals(PreparationCostStatus.COMPLETE, cleanup.status)
            assertEquals(ChunkedBase64Encoder.OUTPUT_CHUNK_BYTES.toLong(), cleanup.writtenBytes)
            assertEquals(cleanup.capacityBytes, cleanup.clearedBytes)
            assertArrayEquals(original, source)
        } finally { source.fill(0); original.fill(0) }
    }

    @Test fun cancelledCopyKeepsItsOriginalCheckpointAndNeverRunsProductiveFinish() {
        val body = JsonPrimitive("B".repeat(200_001))
        val before = body.deepCopy()
        var checks = 0
        var checksAtInvalidation = -1
        val costs = RecordingCosts(onBegin = { control, stage ->
            if (stage == PreparationCostStage.BODY_COPY) {
                checksAtInvalidation = checks
                control.invalidate()
            }
        })
        val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                checks++
            }
        }, costObserver = costs)
        cancelled { BoundedUtf8JsonEncoder.encode(gson, body, control) }
        assertEquals(checksAtInvalidation + 1, checks)
        assertEquals(PreparationCostStatus.CANCELLED, costs.record(PreparationCostStage.BODY_COPY).status)
        assertFalse(costs.started.any { it.stage == PreparationCostStage.JSON_FINISH })
        val cleanup = costs.record(PreparationCostStage.JSON_CLEANUP)
        assertEquals(PreparationCostStatus.COMPLETE, cleanup.status)
        assertEquals(cleanup.capacityBytes, cleanup.clearedBytes)
        assertEquals(before, body)
    }

    @Test fun costHooksCannotAddACancellationCheckAfterTheLastProductiveCheckpoint() {
        val costs = RecordingCosts(onBegin = { control, stage ->
            if (stage == PreparationCostStage.JSON_CLEANUP || stage == PreparationCostStage.BASE64_CLEANUP) control.invalidate()
        })
        val body = JsonPrimitive("已完成\uD83D\uDE80")
        val expected = BoundedUtf8JsonEncoder.encode(gson, body)
        val jsonControl = PreparationControl(PreparationMode.CANCELLABLE, costObserver = costs)
        val actual = BoundedUtf8JsonEncoder.encode(gson, body, jsonControl)
        try { assertArrayEquals(expected, actual); cancelled { jsonControl.boundary() } }
        finally { expected.fill(0); actual.fill(0) }

        val source = byteArrayOf(1, 2, 3, 4)
        val base64Control = PreparationControl(PreparationMode.CANCELLABLE, costObserver = costs)
        assertEquals("AQIDBA==", ChunkedBase64Encoder.encode(source, base64Control))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), source)
        cancelled { base64Control.boundary() }
        source.fill(0)
    }

    @Test fun throwingCostObserversCannotReplaceTheOriginalOrdinaryOrCancellationFailure() {
        for (failure in listOf(IllegalArgumentException("SYNTHETIC_FAILURE"), CancellationException("SYNTHETIC_CANCEL"))) {
            var inBuild = false
            val costs = RecordingCosts(onBegin = { _, stage ->
                if (stage == PreparationCostStage.BASE64_BUILD) inBuild = true
            }, onEnd = { throw IllegalStateException("SYNTHETIC_DIAGNOSTIC_FAILURE") })
            val control = PreparationControl(PreparationMode.CANCELLABLE, checkOwner = {
                if (inBuild) throw failure
            }, costObserver = costs)
            val source = byteArrayOf(11, 22, 33)
            try {
                try { ChunkedBase64Encoder.encode(source, control); fail("Expected original failure") }
                catch (actual: Throwable) { assertSame(failure, actual) }
                assertArrayEquals(byteArrayOf(11, 22, 33), source)
                val expectedStatus = if (failure is CancellationException) PreparationCostStatus.CANCELLED else PreparationCostStatus.FAILED
                assertEquals(expectedStatus, costs.record(PreparationCostStage.BASE64_BUILD).status)
                assertEquals(PreparationCostStatus.COMPLETE, costs.record(PreparationCostStage.BASE64_CLEANUP).status)
            } finally { source.fill(0) }
        }
    }

    private data class Started(val stage: PreparationCostStage, val imageOrdinal: Int)
    private data class Ended(val stage: PreparationCostStage, val imageOrdinal: Int, val status: PreparationCostStatus,
        val capacityBytes: Long, val writtenBytes: Long, val clearedBytes: Long)

    private class RecordingCosts(
        private val onBegin: (PreparationControl, PreparationCostStage) -> Unit = { _, _ -> },
        private val onEnd: () -> Unit = {},
    ) : PreparationCostObserver {
        val started = mutableListOf<Started>()
        val ended = mutableListOf<Ended>()
        override fun begin(control: PreparationControl, stage: PreparationCostStage, imageOrdinal: Int): Any {
            val token = Started(stage, imageOrdinal)
            started.add(token)
            onBegin(control, stage)
            return token
        }
        override fun end(control: PreparationControl, token: Any, status: PreparationCostStatus,
            capacityBytes: Long, writtenBytes: Long, clearedBytes: Long) {
            val start = token as Started
            ended.add(Ended(start.stage, start.imageOrdinal, status, capacityBytes, writtenBytes, clearedBytes))
            onEnd()
        }
        fun record(stage: PreparationCostStage): Ended = ended.single { it.stage == stage }
    }

    private fun cancelled(block: () -> Unit): CancellationException {
        try { block(); fail("Expected cancellation") }
        catch (failure: CancellationException) { return failure }
        throw AssertionError("Unreachable")
    }
}
