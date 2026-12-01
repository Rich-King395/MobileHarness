package org.mobileharness.app.model

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.core.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import javax.imageio.ImageIO

/** Different valid lossless PNG streams may change only their typed image payload fields. */
class PngPayloadProtocolEquivalenceTest {
    private val root = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "prompts/v1.1.0/request-profiles.json").isFile }

    @Test fun guiAllPhasesAndBundlesPreserveEverythingExceptEquivalentImagePayload() {
        val a = png(1); val b = png(9)
        try {
            assertFalse("The fixture must exercise different compression streams", a.contentEquals(b))
            assertPixelsEqual(a, b)
            for (version in listOf("1.1.0", "1.2.0")) for (phase in Phase.entries) {
                val first = GuiContext(options(version), phase, "Synthetic recovery", listOf("Synthetic evidence"),
                    history(phase), ScreenFrame("same-current-id", a, WIDTH, HEIGHT), 0)
                val second = first.copy(frame = first.frame.copy(png = b))
                val codec = assembler(version)
                val before = codec.gui(first, PreparationControl(PreparationMode.PIPELINED))
                val after = codec.gui(second, PreparationControl(PreparationMode.PIPELINED))
                try { assertProtocol(before, after, listOf(a), listOf(b)) }
                finally { before.fill(0); after.fill(0) }
            }
        } finally { a.fill(0); b.fill(0) }
    }

    @Test fun plannerFirstHasTwoOrderedEvidenceImagesAndSecondOnlyItsFreshImage() {
        val a = png(1); val b = png(9)
        try {
            for (version in listOf("1.1.0", "1.2.0")) for (call in 1..2) {
                val frames = if (call == 1) listOf(ScreenFrame("same-before", a, WIDTH, HEIGHT),
                    ScreenFrame("same-current", a, WIDTH, HEIGHT))
                else listOf(ScreenFrame("same-current", a, WIDTH, HEIGHT))
                val first = PlannerContext(options(version), call, history(), frames, "same-current",
                    if (call == 1) "same-before" else null, "Synthetic check", listOf("Synthetic evidence"),
                    "Synthetic unverified report", call == 2)
                val second = first.copy(frames = frames.map { it.copy(png = b) })
                val codec = assembler(version)
                val before = codec.planner(first, PreparationControl(PreparationMode.PIPELINED))
                val after = codec.planner(second, PreparationControl(PreparationMode.PIPELINED))
                try { assertProtocol(before, after, List(frames.size) { a }, List(frames.size) { b }) }
                finally { before.fill(0); after.fill(0) }
            }
        } finally { a.fill(0); b.fill(0) }
    }

    @Test fun geometryMismatchIsRejectedRatherThanRenormalized() {
        val bytes = png(1)
        try {
            val codec = assembler("1.2.0")
            for ((width, height) in listOf(WIDTH + 1 to HEIGHT, WIDTH to HEIGHT + 1, HEIGHT to WIDTH)) {
                try {
                    codec.gui(GuiContext(options("1.2.0"), Phase.ORIGINAL,
                        frame = ScreenFrame("same-current-id", bytes, width, height)),
                        PreparationControl(PreparationMode.PIPELINED)).fill(0)
                    fail("Changed geometry must fail the existing observation contract")
                } catch (failure: RunFailure) { assertEquals("OBSERVATION_UNAVAILABLE", failure.code) }
            }
        } finally { bytes.fill(0) }
    }

    private fun assertProtocol(before: ByteArray, after: ByteArray, expectedA: List<ByteArray>, expectedB: List<ByteArray>) {
        val a = JsonParser.parseString(before.toString(Charsets.UTF_8))
        val b = JsonParser.parseString(after.toString(Charsets.UTF_8))
        val urlsA = mutableListOf<String>(); val urlsB = mutableListOf<String>()
        val extractedA = maskTypedImages(a, urlsA)
        val extractedB = maskTypedImages(b, urlsB)
        try {
            assertEquals(expectedA.size, extractedA.size)
            assertEquals(expectedB.size, extractedB.size)
            expectedA.indices.forEach { index ->
                assertArrayEquals(expectedA[index], extractedA[index])
                assertArrayEquals(expectedB[index], extractedB[index])
                assertPixelsEqual(extractedA[index], extractedB[index])
            }
            // Only image_url.url inside a type=image_url content part is masked. Model settings,
            // image order, frame IDs, dimensions, tools, histories and text remain strict.
            assertEquals(a, b)
            assertEquals(a.toString(), b.toString())
            val wireA = maskWireImageLiterals(before, urlsA)
            val wireB = maskWireImageLiterals(after, urlsB)
            try { assertArrayEquals("All non-image UTF-8 wire bytes remain identical", wireA, wireB) }
            finally { wireA.fill(0); wireB.fill(0) }
            assertTrue(a.toString().contains("literal data:image/png;base64, must stay text"))
        } finally { extractedA.forEach { it.fill(0) }; extractedB.forEach { it.fill(0) }; urlsA.clear(); urlsB.clear() }
    }

    private fun maskTypedImages(body: JsonElement, urls: MutableList<String>): List<ByteArray> {
        val images = mutableListOf<ByteArray>()
        for (message in body.asJsonObject.getAsJsonArray("messages")) {
            val content = message.asJsonObject.get("content")
            if (content?.isJsonArray != true) continue
            for (part in content.asJsonArray) {
                val objectPart = part.asJsonObject
                if (objectPart.get("type")?.asString != "image_url") continue
                assertEquals(setOf("type", "image_url", "max_pixels"), objectPart.keySet())
                assertEquals(2_621_440, objectPart.get("max_pixels").asInt)
                val field = objectPart.getAsJsonObject("image_url")
                assertEquals(setOf("url"), field.keySet())
                val value = field.get("url").asString
                assertTrue(value.startsWith(PREFIX))
                images.add(Base64.getDecoder().decode(value.substring(PREFIX.length)))
                urls.add(value)
                field.addProperty("url", "SYNTHETIC_IMAGE_PAYLOAD_ONLY")
            }
        }
        return images
    }

    /** Replace only an already validated typed image's complete JSON string token, never text. */
    private fun maskWireImageLiterals(body: ByteArray, urls: List<String>): ByteArray {
        val prefix = "{\"type\":\"image_url\",\"image_url\":{\"url\":".toByteArray(Charsets.US_ASCII)
        val replacement = "\"SYNTHETIC_IMAGE_PAYLOAD_ONLY\"".toByteArray(Charsets.US_ASCII)
        val output = ByteArrayOutputStream(body.size)
        var cursor = 0
        fun find(from: Int): Int {
            for (index in from..(body.size - prefix.size))
                if (prefix.indices.all { body[index + it] == prefix[it] }) return index
            return -1
        }
        try {
            for (url in urls) {
                val part = find(cursor)
                assertTrue("Validated image part must have its exact serialized wire prefix", part >= 0)
                val tokenStart = part + prefix.size
                val literal = Gson().toJson(url).toByteArray(Charsets.UTF_8)
                try {
                    assertTrue(tokenStart + literal.size <= body.size)
                    assertTrue("Match the complete JSON-escaped URL token", literal.indices.all { body[tokenStart + it] == literal[it] })
                    output.write(body, cursor, tokenStart - cursor)
                    output.write(replacement)
                    cursor = tokenStart + literal.size
                } finally { literal.fill(0) }
            }
            assertEquals("No extra typed image part may be masked", -1, find(cursor))
            output.write(body, cursor, body.size - cursor)
            return output.toByteArray()
        } finally { prefix.fill(0); replacement.fill(0); output.reset() }
    }

    private fun assertPixelsEqual(a: ByteArray, b: ByteArray) {
        val expected = ImageIO.read(ByteArrayInputStream(a))
        val actual = ImageIO.read(ByteArrayInputStream(b))
        assertNotNull(expected); assertNotNull(actual)
        assertEquals(WIDTH, expected.width); assertEquals(HEIGHT, expected.height)
        assertEquals(expected.width, actual.width); assertEquals(expected.height, actual.height)
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            assertEquals(pixel(x, y), expected.getRGB(x, y))
            assertEquals(expected.getRGB(x, y), actual.getRGB(x, y))
        }
        expected.flush(); actual.flush()
    }

    private fun assembler(version: String) = ModelRequestAssembler { name ->
        File(root, PromptBundles.assetPath(version, name)).readText(Charsets.UTF_8)
    }

    private fun options(version: String) = SessionOptions(
        "Synthetic task: literal data:image/png;base64, must stay text",
        if (version == "1.2.0") "org.synthetic.home" else "org.synthetic.app", setOf("org.synthetic.app"), true, 30,
        ModelProfile("https://example.invalid/v1", "fixed-gui", "test"),
        ModelProfile("https://example.invalid/v1", "fixed-planner", "test"),
        if (version == "1.2.0") StartMode.HOME_AUTO else StartMode.SELECTED_APP,
        if (version == "1.2.0") "org.synthetic.home" else "", mapOf("org.synthetic.app" to "Synthetic App"))

    private fun history(phase: Phase = Phase.ORIGINAL): List<Turn> {
        val observation = phase == Phase.VERIFY || phase == Phase.CONFIRM
        val action = if (observation) PhoneAction("wait", mapOf("duration_ms" to 100))
            else PhoneAction("tap", mapOf("x" to 0, "y" to 999))
        return listOf(Turn(GuiReply("same-own-action", action,
            if (observation) "{\"duration_ms\":100}" else "{\"x\":0,\"y\":999}"), ActionResult("completed")))
    }

    private fun png(level: Int): ByteArray {
        val scan = ByteArray(HEIGHT * (1 + WIDTH * 4))
        var cursor = 0
        for (y in 0 until HEIGHT) {
            scan[cursor++] = 0
            for (x in 0 until WIDTH) {
                val color = pixel(x, y)
                scan[cursor++] = (color ushr 16).toByte(); scan[cursor++] = (color ushr 8).toByte()
                scan[cursor++] = color.toByte(); scan[cursor++] = 255.toByte()
            }
        }
        val compressor = Deflater(level)
        val compressed = ByteArrayOutputStream()
        val scratch = ByteArray(256)
        val output = ByteArrayOutputStream()
        try {
            compressor.setInput(scan); compressor.finish()
            while (!compressor.finished()) { val n = compressor.deflate(scratch); check(n > 0); compressed.write(scratch, 0, n) }
            output.write(byteArrayOf(137.toByte(),80,78,71,13,10,26,10))
            chunk(output, "IHDR", ByteBuffer.allocate(13).putInt(WIDTH).putInt(HEIGHT).put(8).put(6).put(0).put(0).put(0).array())
            chunk(output, "sRGB", byteArrayOf(0))
            val content = compressed.toByteArray()
            try { chunk(output, "IDAT", content) } finally { content.fill(0) }
            chunk(output, "IEND", byteArrayOf())
            return output.toByteArray()
        } finally { scan.fill(0); scratch.fill(0); compressor.end(); compressed.reset(); output.reset() }
    }

    private fun chunk(output: ByteArrayOutputStream, name: String, bytes: ByteArray) {
        val type = name.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(type); update(bytes) }.value.toInt()
        output.write(ByteBuffer.allocate(4).putInt(bytes.size).array()); output.write(type); output.write(bytes)
        output.write(ByteBuffer.allocate(4).putInt(crc).array()); type.fill(0)
    }

    private fun pixel(x: Int, y: Int) = (0xff shl 24) or ((x * 13 and 255) shl 16) or
        ((y * 17 and 255) shl 8) or ((x xor y) and 255)

    private companion object { const val WIDTH=39; const val HEIGHT=23; const val PREFIX="data:image/png;base64," }
}
