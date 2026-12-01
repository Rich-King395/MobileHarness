package org.mobileharness.app.model

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.RunFailure

class CooperativeJsonEncoderTest {
    private val gson = GsonBuilder().serializeNulls().create()

    @Test fun modesPreserveFullLegacyBytesForOrderedNestedUnicodeAndEscapes() {
        val value = JsonObject().apply {
            addProperty("<key>&='", "<script>&='\"\\\n\r\t\b\u0000\u001f")
            addProperty("中文", "界面\uD83D\uDE80\u2028\u2029\uD800middle\uDC00")
            add("null", JsonNull.INSTANCE)
            add("numbers", JsonParser.parseString("[-0,1.0,1e-8,9.999999999999999999e20,-9223372036854775808]"))
            add("flags", JsonArray().apply { add(true); add(false); add(JsonArray()); add(JsonObject()) })
        }
        matchAllModes(value)
    }

    @Test fun modesPreserveUtf8SurrogatesAcrossCharacterBufferBoundaries() {
        for (padding in 8_185..8_197) {
            matchAllModes(JsonPrimitive("x".repeat(padding) + "\uD83D\uDE80" + "y".repeat(8_192) + "\uD800"))
        }
    }

    @Test fun modesPreserveManySmallFragmentsAndCopyChunkBoundaries() {
        val fragments = JsonArray()
        repeat(1_200) { index -> fragments.add(JsonObject().apply {
            addProperty("index", index)
            addProperty("value", "片段<$index>&='\n\uD83D\uDE80\uD800" + "z".repeat(80))
            add("empty", JsonNull.INSTANCE)
        }) }
        matchAllModes(fragments)
    }

    @Test fun cancellationDuringJsonDoesNotReturnBodyOrChangeInputTree() {
        val input = JsonObject().apply { addProperty("image", "A".repeat(200_001)); addProperty("end", "中文") }
        val before = input.deepCopy()
        var checks = 0
        var invalidatedAt = 0
        val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                if (stage == PreparationStage.JSON && ++checks == 25) {
                    invalidatedAt = checks
                    control.invalidate()
                }
            }
        })
        cancelled { BoundedUtf8JsonEncoder.encode(gson, input, control) }
        assertEquals(25, invalidatedAt)
        assertEquals("Abort must not attempt productive Writer.close/flush", invalidatedAt, checks)
        assertEquals(before, input)
    }

    @Test fun cancellationInFinalCopyIsPropagatedWithoutChangingSourceTree() {
        val input = JsonObject().apply { addProperty("image", "B".repeat(200_001)) }
        var copyChecks = 0
        val control = PreparationControl(PreparationMode.CANCELLABLE, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                if (stage == PreparationStage.COPY && ++copyChecks == 4) control.invalidate()
            }
        })
        cancelled { BoundedUtf8JsonEncoder.encode(gson, input, control) }
        assertEquals(4, copyChecks)
        assertEquals(200_001, input["image"].asString.length)
    }

    @Test fun bridgeIgnoresInnerCancellationAndProducesSameBytes() {
        val input = JsonPrimitive("C".repeat(80_001))
        val control = PreparationControl(PreparationMode.CHUNKED, observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                control.invalidate()
            }
        })
        val expected = BoundedUtf8JsonEncoder.encode(gson, input)
        val actual = BoundedUtf8JsonEncoder.encode(gson, input, control)
        try { assertArrayEquals(expected, actual); cancelled { control.boundary() } }
        finally { expected.fill(0); actual.fill(0) }
    }

    private class InspectingOutput(capacity: Int, control: PreparationControl, limit: Int) :
        CooperativeRequestOutput(capacity, control, limit) {
        fun storage(): ByteArray = buf
    }

    @Test fun cooperativeOutputWipesGrowthAndAbortStorageWithoutRecheckingCancellation() {
        val control = PreparationControl(PreparationMode.CANCELLABLE)
        val output = InspectingOutput(2, control, 33)
        output.write(byteArrayOf(7, 8))
        val previous = output.storage()
        output.write(byteArrayOf(9, 10, 11))
        val current = output.storage()
        assertNotSame(previous, current)
        assertTrue(previous.all { it == 0.toByte() })
        control.invalidate()
        output.abort()
        assertEquals(0, output.size())
        assertTrue(current.all { it == 0.toByte() })
        output.abort()
    }

    @Test fun cooperativeBodyLimitRetainsOriginalExclusiveBoundaryAndErrorCode() {
        for (mode in listOf(PreparationMode.CHUNKED, PreparationMode.CANCELLABLE)) {
            val output = InspectingOutput(0, PreparationControl(mode), 33)
            output.write(ByteArray(32) { 23 })
            val storage = output.storage()
            try {
                output.write(24)
                fail("Expected exclusive limit")
            } catch (failure: RunFailure) {
                assertEquals("COORDINATOR", failure.category)
                assertEquals("OBSERVATION_UNAVAILABLE", failure.code)
            }
            assertEquals(0, output.size())
            assertTrue(storage.all { it == 0.toByte() })
            assertTrue(storage.size < 33)
        }
    }

    @Test fun originalOrdinaryFailureIsPreserved() {
        val failure = IllegalArgumentException("SYNTHETIC_FAILURE")
        val control = PreparationControl(PreparationMode.CANCELLABLE, checkOwner = { throw failure })
        try { BoundedUtf8JsonEncoder.encode(gson, JsonObject(), control); fail("Expected failure") }
        catch (actual: IllegalArgumentException) { assertSame(failure, actual) }
    }

    private fun matchAllModes(input: JsonElement) {
        val expected = BoundedUtf8JsonEncoder.encode(gson, input)
        try {
            for (mode in PreparationMode.entries) {
                val actual = BoundedUtf8JsonEncoder.encode(gson, input, PreparationControl(mode))
                try { assertArrayEquals("Mode $mode", expected, actual) }
                finally { actual.fill(0) }
            }
        } finally { expected.fill(0) }
    }

    private fun cancelled(block: () -> Unit): CancellationException {
        try { block(); fail("Expected cancellation") }
        catch (failure: CancellationException) { return failure }
        throw AssertionError("Unreachable")
    }
}
