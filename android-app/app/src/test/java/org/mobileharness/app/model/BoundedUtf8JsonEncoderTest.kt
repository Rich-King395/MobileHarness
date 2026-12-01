package org.mobileharness.app.model

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.RunFailure
import java.util.Base64
import java.util.Random

/** Byte-for-byte reference is the previous Gson String -> UTF-8 implementation. */
class BoundedUtf8JsonEncoderTest {
    private val gson = GsonBuilder().serializeNulls().create()

    private fun assertLegacyBytes(value: JsonElement) {
        val expected = gson.toJson(value).toByteArray(Charsets.UTF_8)
        val actual = BoundedUtf8JsonEncoder.encode(gson, value)
        try { assertArrayEquals(expected, actual) }
        finally { expected.fill(0); actual.fill(0) }
    }

    @Test fun preservesEmptyNullNestedValuesNumberSpellingAndFieldOrder() {
        listOf(JsonNull.INSTANCE, JsonObject(), JsonArray(), JsonPrimitive(""), JsonPrimitive(false)).forEach(::assertLegacyBytes)
        assertLegacyBytes(JsonParser.parseString("""{"z":null,"a":[true,false,{},[],null,-0,1.0,1e-8,9.999999999999999999e20],"n":-9223372036854775808}"""))
    }

    @Test fun preservesHtmlEscapingUnicodeControlsAndMalformedSurrogateReplacement() {
        val value = JsonObject().apply {
            addProperty("<key>&='", "<script> & = ' \" / \\ \n\r\t\b\u0000\u001f")
            addProperty("中文", "界面操作 \uD83D\uDE80 \u2028 \u2029")
            addProperty("surrogates", "first\uD800middle\uDC00last\uD83D\uDE00")
            add("nothing", JsonNull.INSTANCE)
        }
        assertLegacyBytes(value)
    }

    @Test fun pairedAndUnpairedSurrogatesAtChunkBoundariesMatchLegacyUtf8() {
        for (padding in 8_189..8_194) {
            assertLegacyBytes(JsonPrimitive("x".repeat(padding) + "\uD83D\uDE80" + "y".repeat(8_192) + "\uD800"))
        }
    }

    @Test fun manySmallJsonFragmentsAndEscapesAcrossBufferFlushesMatchLegacyBytes() {
        val fragments = JsonArray()
        repeat(1_000) { index ->
            fragments.add(JsonObject().apply {
                addProperty("index", index)
                addProperty("value", "片段<$index>&='\n\uD83D\uDE80\uD800")
                add("empty", JsonNull.INSTANCE)
                add("flags", JsonArray().apply { add(true); add(false) })
            })
        }
        assertLegacyBytes(fragments)
    }

    @Test fun largeImageUrlsPreserveAllThreeBase64PaddingCasesAndDoNotMutateInput() {
        for (size in 1_048_575..1_048_577) {
            val bytes = ByteArray(size).also { Random(73129).nextBytes(it) }
            val before = bytes.copyOf()
            try {
                val value = JsonObject().apply {
                    addProperty("type", "image_url")
                    add("image_url", JsonObject().apply {
                        addProperty("url", "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes))
                    })
                    addProperty("max_pixels", 2_621_440)
                }
                assertLegacyBytes(value)
                assertArrayEquals(before, bytes)
            } finally { bytes.fill(0); before.fill(0) }
        }
    }

    private class InspectingOutput(initialCapacity: Int, maximumExclusive: Int) :
        ClearingRequestOutput(initialCapacity, maximumExclusive) {
        fun storage(): ByteArray = buf
    }

    @Test fun growingAndClearingOutputEraseThePreviousAndCurrentStorage() {
        val output = InspectingOutput(2, 33)
        output.write(byteArrayOf(7, 8))
        val previous = output.storage()
        output.write(byteArrayOf(9, 10, 11))
        val current = output.storage()
        assertNotSame(previous, current)
        assertTrue(previous.all { it == 0.toByte() })
        assertArrayEquals(byteArrayOf(7, 8, 9, 10, 11), output.toByteArray())
        output.clear()
        assertEquals(0, output.size())
        assertTrue(current.all { it == 0.toByte() })
    }

    @Test fun bodyLimitIsExclusiveAndOverflowClearsPartialOutputWithTheSameClosedCode() {
        assertEquals(64_000_000, BoundedUtf8JsonEncoder.MAX_BODY_BYTES_EXCLUSIVE)
        val output = InspectingOutput(0, 33)
        output.write(ByteArray(32) { 23 })
        assertEquals(32, output.size())
        val storage = output.storage()
        try {
            output.write(24)
            fail("Exact exclusive byte limit must fail")
        } catch (failure: RunFailure) {
            assertEquals("COORDINATOR", failure.category)
            assertEquals("OBSERVATION_UNAVAILABLE", failure.code)
            assertNull(failure.cause)
        }
        assertEquals(0, output.size())
        assertTrue(storage.all { it == 0.toByte() })
        assertTrue(storage.size < 33)
    }
}
