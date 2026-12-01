package org.mobileharness.app.model

import com.google.gson.Gson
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
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Base64
import java.util.IdentityHashMap

/** Complete request bytes and real owned arrays; no device, content export or timing assertions. */
class PipelinedRequestEncoderTest {
    private val gson = GsonBuilder().serializeNulls().create()

    @Test fun nestedOrderNullBooleanAndOriginalNumberSpellingsMatchGson() {
        val body = JsonParser.parseString("""{"z":null,"a":[true,false,{},[],null,-0,1.0,1e-8,9.999999999999999999e20],"n":-9223372036854775808}""")
        body.asJsonObject.add("decimal", JsonPrimitive(BigDecimal("1.230000000000000000001E-19")))
        body.asJsonObject.add("integer", JsonPrimitive(BigInteger("100000000000000000000000000000000001")))
        for (value in listOf(body, JsonObject(), JsonArray(), JsonNull.INSTANCE, JsonPrimitive(""))) {
            matches(value)
        }
    }

    @Test fun htmlEscapingControlsQuotesAndEveryUtf16CodeUnitMatchTheUtf8Oracle() {
        val body = JsonObject().apply {
            addProperty("<key>&='\"\\\n\u0000", "<script>&='\"\\/\b\t\n\r\u000c\u0000\u001f\u2028\u2029")
            addProperty("中文", "界面\uD83D\uDE80 / first\uD800middle\uDC00last")
            addProperty("allUtf16", CharArray(65_536) { it.toChar() }.concatToString())
        }
        matches(body)
    }

    @Test fun longKeysAndValuesPreserveSurrogatePairsAndUnpairedReplacementAcrossBlocks() {
        for (padding in 8_187..8_195) {
            val key = "k".repeat(padding) + "\uD83D\uDE80\uD800<>&='"
            val value = "x".repeat(padding) + "\uD83D\uDE80" + "y".repeat(16_384) + "\uD800middle\uDC00"
            matches(JsonObject().apply { addProperty(key, value); addProperty("tail", "结束") })
        }
    }

    @Test fun customHtmlSafeAndNullPoliciesStillMatchTheSuppliedGson() {
        for (htmlSafe in listOf(true, false)) for (serializeNulls in listOf(true, false)) {
            val builder = GsonBuilder()
            if (!htmlSafe) builder.disableHtmlEscaping()
            if (serializeNulls) builder.serializeNulls()
            val codec = builder.create()
            val image = imageBody(byteArrayOf(1, 2))
            image.body.asJsonObject.add("nothing", JsonNull.INSTANCE)
            image.expected.asJsonObject.add("nothing", JsonNull.INSTANCE)
            image.body.asJsonObject.addProperty("text<>&='", "=<&'>\u2028\u2029")
            image.expected.asJsonObject.addProperty("text<>&='", "=<&'>\u2028\u2029")
            matches(image.body, image.expected, image.images, codec)
        }
    }

    @Test fun base64AllPaddingAndMultipleInputBlockBoundariesMatchBasicEncoding() {
        val lengths = listOf(0, 1, 2, 3, 4, 49_150, 49_151, 49_152, 49_153, 49_154,
            98_302, 98_303, 98_304, 98_305, 98_306, 196_609)
        for (size in lengths) {
            val source = ByteArray(size) { (it * 31 + 193).toByte() }
            val before = source.copyOf()
            try {
                val image = imageBody(source)
                matches(image.body, image.expected, image.images)
                assertArrayEquals("Borrowed input size=$size", before, source)
            } finally { before.fill(0); source.fill(0) }
        }
    }

    @Test fun onlyBoundObjectIdentityIsReplacedWhenOtherStringsHaveTheSameValue() {
        val source = byteArrayOf(0, 127, -1, 17)
        val marker = JsonPrimitive("same synthetic string")
        val ordinary = JsonPrimitive("same synthetic string")
        assertEquals(marker, ordinary)
        assertNotSame(marker, ordinary)
        val body = JsonArray().apply {
            add(ordinary)
            add(JsonObject().apply { add("url", marker); addProperty("literal", "data:image/png;base64,") })
        }
        val expected = JsonArray().apply {
            add("same synthetic string")
            add(JsonObject().apply { addProperty("url", dataUrl(source)); addProperty("literal", "data:image/png;base64,") })
        }
        val images = IdentityHashMap<JsonElement, PipelineImage>().apply { put(marker, PipelineImage(source, 0)) }
        matches(body, expected, images)
        assertEquals("same synthetic string", marker.asString)
        assertEquals("same synthetic string", ordinary.asString)
        source.fill(0)
    }

    @Test fun multipleBoundImagesAndSharedPngRemainDistinctOrderedFields() {
        val source = ByteArray(98_305) { (it * 17).toByte() }
        val before = source.copyOf()
        val markers = List(3) { JsonPrimitive("equal value") }
        val body = JsonObject().apply {
            add("images", JsonArray().apply { markers.forEach(::add) })
            addProperty("after", "原文")
        }
        val expected = JsonObject().apply {
            add("images", JsonArray().apply { repeat(3) { add(dataUrl(source)) } })
            addProperty("after", "原文")
        }
        val images = IdentityHashMap<JsonElement, PipelineImage>().apply {
            markers.forEachIndexed { index, marker -> put(marker, PipelineImage(source, index)) }
        }
        try { matches(body, expected, images); assertArrayEquals(before, source) }
        finally { before.fill(0); source.fill(0) }
    }

    @Test fun successClearsAllOwnedStorageButKeepsReturnedBodyAndBorrowedPng() {
        val source = ByteArray(100_003) { (it * 29 + 7).toByte() }
        val before = source.copyOf()
        val image = imageBody(source)
        val resources = InspectingResources()
        val expected = gson.toJson(image.expected).toByteArray(Charsets.UTF_8)
        val actual = PipelinedRequestEncoder.encode(gson, image.body, image.images, control(), resources)
        try {
            assertArrayEquals(expected, actual)
            assertTrue(actual.any { it != 0.toByte() })
            resources.assertCleared()
            assertArrayEquals(before, source)
        } finally { expected.fill(0); actual.fill(0); before.fill(0); source.fill(0) }
    }

    @Test fun cancellationAfterEncodedBlockClearsScratchAndPartialOutputWithoutPaddingOrFlush() {
        val source = ByteArray(98_305) { (it * 19 + 37).toByte() }
        val before = source.copyOf()
        val resources = InspectingResources()
        var checkpoints = 0
        var invalidatedAt = -1
        var heldEncodedData = false
        var internalObserved = false
        val observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                checkpoints++
                if (stage == PreparationStage.BASE64 && completed >= 49_152 && total == source.size.toLong()) {
                    heldEncodedData = resources.scratch.any { chars -> chars.any { it != '\u0000' } }
                    invalidatedAt = checkpoints
                    control.invalidate()
                }
            }
            override fun cancellationObserved(control: PreparationControl, stage: PreparationStage, internalCheck: Boolean) {
                internalObserved = internalCheck && stage == PreparationStage.BASE64
            }
        }
        val image = imageBody(source)
        try {
            cancelled { PipelinedRequestEncoder.encode(gson, image.body, image.images, control(observer), resources) }
            assertTrue("A real encoded block must exist before cancellation", heldEncodedData)
            assertTrue(internalObserved)
            assertEquals("Abort must not keep producing/checking", invalidatedAt, checkpoints)
            resources.assertCleared()
            assertArrayEquals(before, source)
        } finally { before.fill(0); source.fill(0) }
    }

    @Test fun cancellationInsideLongEscapingScanStopsBeforeCopyAndPreservesSourceTree() {
        val value = "x".repeat(50_003) + "<>&='\uD800\uD83D\uDE80"
        val body = JsonObject().apply { addProperty("text", value); addProperty("tail", "untouched") }
        val before = body.deepCopy()
        val resources = InspectingResources()
        var scanObserved = false
        var copyObserved = false
        val observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                if (stage == PreparationStage.COPY) copyObserved = true
                if (stage == PreparationStage.JSON && completed > 0 && total == value.length.toLong()) {
                    scanObserved = true
                    control.invalidate()
                }
            }
        }
        cancelled { PipelinedRequestEncoder.encode(gson, body, emptyMap(), control(observer), resources) }
        assertTrue("String escaping must expose an internal cancellation boundary", scanObserved)
        assertFalse(copyObserved)
        assertEquals(before, body)
        resources.assertCleared()
    }

    @Test fun cancellationDuringFinalCopyDoesNotPublishBodyAndClearsItsSourceOutput() {
        val resources = InspectingResources()
        var copyChecks = 0
        val observer = object : PreparationObserver {
            override fun checkpoint(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, completed: Long, total: Long) {
                if (stage == PreparationStage.COPY && ++copyChecks == 4) control.invalidate()
            }
        }
        val body = JsonPrimitive("B".repeat(200_001))
        cancelled { PipelinedRequestEncoder.encode(gson, body, emptyMap(), control(observer), resources) }
        assertEquals(4, copyChecks)
        assertEquals(200_001, body.asString.length)
        resources.assertCleared()
    }

    @Test fun exactExclusiveUtf8BodyLimitKeepsTheOriginalClosedFailureAndCleansStorage() {
        for (body in listOf<JsonElement>(JsonPrimitive("中文<&='\uD83D\uDE80"), JsonPrimitive("x".repeat(20_001)))) {
            val expected = gson.toJson(body).toByteArray(Charsets.UTF_8)
            val passing = InspectingResources(limit = expected.size + 1)
            val actual = PipelinedRequestEncoder.encode(gson, body, emptyMap(), control(), passing)
            try { assertArrayEquals(expected, actual); passing.assertCleared() }
            finally { actual.fill(0) }
            val failing = InspectingResources(limit = expected.size)
            try {
                PipelinedRequestEncoder.encode(gson, body, emptyMap(), control(), failing)
                fail("The UTF-8 size limit must stay exclusive")
            } catch (failure: RunFailure) {
                assertEquals("COORDINATOR", failure.category)
                assertEquals("OBSERVATION_UNAVAILABLE", failure.code)
                assertNull(failure.cause)
            } finally { expected.fill(0) }
            failing.assertCleared()
        }
    }

    @Test fun ordinaryFailureAfterOutputWriteKeepsIdentityAndClearsEveryOwnedArray() {
        val failure = IllegalArgumentException("SYNTHETIC_AFTER_WRITE")
        val resources = InspectingResources(writeFailure = failure)
        val source = ByteArray(100_001) { 27 }
        val before = source.copyOf()
        val image = imageBody(source)
        try {
            try {
                PipelinedRequestEncoder.encode(gson, image.body, image.images, control(), resources)
                fail("Expected injected failure")
            } catch (actual: IllegalArgumentException) { assertSame(failure, actual) }
            assertTrue(resources.outputWriteSeen)
            resources.assertCleared()
            assertArrayEquals(before, source)
        } finally { before.fill(0); source.fill(0) }
    }

    @Test fun copyStageExitErrorClearsTheUnpublishedFinalBodyWithoutTouchingBorrowedPng() {
        val failure = AssertionError("SYNTHETIC_COPY_STAGE_EXIT")
        val resources = InspectingResources()
        val source = ByteArray(100_001) { (it * 23 + 11).toByte() }
        val before = source.copyOf()
        val image = imageBody(source)
        var stageExitReached = false
        var copyHeldData = false
        val observer = object : PreparationObserver {
            override fun stage(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, entering: Boolean) {
                if (stage == PreparationStage.COPY && !entering) {
                    stageExitReached = true
                    copyHeldData = resources.copiedBody?.any { it != 0.toByte() } == true
                    throw failure
                }
            }
        }
        try {
            try {
                PipelinedRequestEncoder.encode(gson, image.body, image.images, control(observer), resources)
                fail("The copied body must not escape after stage-exit failure")
            } catch (actual: AssertionError) { assertSame(failure, actual) }
            assertTrue(stageExitReached)
            assertTrue("The final copied body must contain data before the injected error", copyHeldData)
            val unpublishedBody = checkNotNull(resources.copiedBody)
            assertTrue("The already allocated final body must be erased", unpublishedBody.all { it == 0.toByte() })
            resources.assertCleared()
            assertArrayEquals(before, source)
        } finally { before.fill(0); source.fill(0) }
    }

    @Test fun outerJsonStageExitErrorClearsCompletedEncoderBodyBeforeAssemblerDelivery() {
        val failure = AssertionError("SYNTHETIC_OUTER_JSON_STAGE_EXIT")
        val resources = InspectingResources()
        val source = ByteArray(100_003) { (it * 13 + 5).toByte() }
        val before = source.copyOf()
        val image = imageBody(source)
        var stageExitReached = false
        var completedBodyHeldData = false
        val observer = object : PreparationObserver {
            override fun stage(control: PreparationControl, stage: PreparationStage, imageOrdinal: Int, entering: Boolean) {
                if (stage == PreparationStage.JSON && !entering) {
                    stageExitReached = true
                    completedBodyHeldData = resources.copiedBody?.any { it != 0.toByte() } == true
                    throw failure
                }
            }
        }
        val control = control(observer)
        try {
            try {
                encodePipelineBody(control) {
                    PipelinedRequestEncoder.encode(gson, image.body, image.images, control, resources)
                }
                fail("Assembler-stage failure must not deliver a completed request body")
            } catch (actual: AssertionError) { assertSame(failure, actual) }
            assertTrue(stageExitReached)
            assertTrue("The encoder must have completed before the outer-stage error", completedBodyHeldData)
            val unpublishedBody = checkNotNull(resources.copiedBody)
            assertTrue("Outer owner must erase the completed body", unpublishedBody.all { it == 0.toByte() })
            resources.assertCleared()
            assertArrayEquals(before, source)
        } finally { before.fill(0); source.fill(0) }
    }

    @Test fun invalidatedBeforeEncodingDoesNotMutateBorrowedInput() {
        val source = byteArrayOf(1, 2, 3)
        val image = imageBody(source)
        val control = control().apply { invalidate() }
        cancelled { PipelinedRequestEncoder.encode(gson, image.body, image.images, control) }
        assertArrayEquals(byteArrayOf(1, 2, 3), source)
    }

    private data class ImageBody(val body: JsonElement, val expected: JsonElement, val images: Map<JsonElement, PipelineImage>)

    private fun imageBody(source: ByteArray): ImageBody {
        val marker = JsonPrimitive("synthetic image reference")
        val body = JsonObject().apply {
            addProperty("type", "image_url")
            add("image_url", JsonObject().apply { add("url", marker) })
            addProperty("max_pixels", 2_621_440)
        }
        val expected = JsonObject().apply {
            addProperty("type", "image_url")
            add("image_url", JsonObject().apply { addProperty("url", dataUrl(source)) })
            addProperty("max_pixels", 2_621_440)
        }
        return ImageBody(body, expected,
            IdentityHashMap<JsonElement, PipelineImage>().apply { put(marker, PipelineImage(source, 0)) })
    }

    private fun dataUrl(source: ByteArray) = "data:image/png;base64," + Base64.getEncoder().encodeToString(source)

    private fun matches(body: JsonElement, expectedBody: JsonElement = body,
        images: Map<JsonElement, PipelineImage> = emptyMap(), codec: Gson = gson) {
        val expected = codec.toJson(expectedBody).toByteArray(Charsets.UTF_8)
        val actual = PipelinedRequestEncoder.encode(codec, body, images, control())
        try { assertArrayEquals(expected, actual) }
        finally { expected.fill(0); actual.fill(0) }
    }

    private fun control(observer: PreparationObserver? = null) = PreparationControl(PreparationMode.PIPELINED, observer = observer)

    private class InspectingResources(
        private val limit: Int = BoundedUtf8JsonEncoder.MAX_BODY_BYTES_EXCLUSIVE,
        private val writeFailure: Throwable? = null,
    ) : PipelineResourceFactory {
        val outputs = mutableListOf<ByteArray>()
        val scratch = mutableListOf<CharArray>()
        var outputWriteSeen = false
            private set
        var copiedBody: ByteArray? = null
            private set

        override fun output(initialCapacity: Int, control: PreparationControl): CooperativeRequestOutput =
            object : CooperativeRequestOutput(minOf(initialCapacity, limit - 1), control, limit) {
                init { remember() }
                private fun remember() { if (outputs.none { it === buf }) outputs.add(buf) }
                override fun write(value: Int) {
                    try { super.write(value); afterWrite() } finally { remember() }
                }
                override fun write(value: ByteArray, offset: Int, length: Int) {
                    try { super.write(value, offset, length); afterWrite() } finally { remember() }
                }
                private fun afterWrite() {
                    if (size() > 0) { outputWriteSeen = true; writeFailure?.let { throw it } }
                }
            }

        override fun base64Scratch(size: Int): CharArray = CharArray(size).also { scratch.add(it) }

        override fun copyResult(output: CooperativeRequestOutput): ByteArray =
            output.copyResult().also { copiedBody = it }

        fun assertCleared() {
            assertTrue("An actual output owner must have been observed", outputs.isNotEmpty())
            outputs.forEach { assertTrue("Owned output must be fully zero", it.all { value -> value == 0.toByte() }) }
            scratch.forEach { assertTrue("Owned Base64 scratch must be fully zero", it.all { value -> value == '\u0000' }) }
        }
    }

    private fun cancelled(block: () -> Unit): CancellationException {
        try { block(); fail("Expected cancellation") }
        catch (failure: CancellationException) { return failure }
        throw AssertionError("Unreachable")
    }
}
