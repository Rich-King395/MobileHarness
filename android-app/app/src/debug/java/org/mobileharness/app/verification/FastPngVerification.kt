package org.mobileharness.app.verification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.core.*
import org.mobileharness.app.model.ModelRequestAssembler
import org.mobileharness.app.model.PreparationControl
import org.mobileharness.app.model.PreparationMode
import org.mobileharness.app.model.PromptBundles
import org.mobileharness.app.platform.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.Executors

/**
 * Synthetic functional acceptance only. Never reads a service, real screen, task, profile or key.
 * No time/CPU performance claims: cancellation predicates deliberately inspect diagnostics.
 * The caller owns the idle-device guard and stops any actual screenshot collection separately.
 */
internal class FastPngVerification(context: Context) {
    private val app = context.applicationContext
    private var protocolCases = 0
    private var protocolImages = 0

    suspend fun run(): JSONObject {
        protocolCases = 0; protocolImages = 0
        val worker = Executors.newSingleThreadExecutor { command ->
            Thread(command, "fast-png-functional").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        val cases = JSONArray()
        var available = false
        var complete = false
        var status = "FAIL"
        var code = "INTERNAL_ERROR"
        try {
            withContext(worker) {
                val workerId = Thread.currentThread().id // Equality only; never retained in output.
                fun case(id: String, kind: String, test: (Case) -> Unit) {
                    val row = Case(id, kind)
                    try {
                        checkThat(Thread.currentThread().id == workerId)
                        test(row)
                        row.status = "PASS"; row.code = "OK"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: AssertionError) { row.status = "FAIL"; row.code = "ASSERTION_FAILED" }
                    catch (_: Exception) { row.status = "FAIL"; row.code = "UNEXPECTED_EXCEPTION" }
                    finally { cases.put(row.json()) }
                }
                currentCoroutineContext().ensureActive()
                case("DEFAULT_BASELINE", "EQUIVALENCE") { row ->
                    val loadAttemptedBefore = FastPngNative.loadAttempted
                    val source = bitmap(39, 23)
                    val reference = reference(source)
                    val actual = encode(source, null)
                    try {
                        row.record(actual)
                        checkThat(PngEncodingDefaults.productionMode == PngEncodingMode.SYSTEM_BASELINE)
                        checkThat(actual.result?.route == PngEncodingRoute.SYSTEM_BASELINE && actual.success())
                        compare(source, reference, actual.bytes, row)
                        row.byteIdentical = reference.contentEquals(actual.bytes)
                        checkThat(row.byteIdentical == true)
                        checkThat(actual.diagnostics.nativeStats.all { it == 0L })
                        row.checkpointReached = FastPngNative.loadAttempted == loadAttemptedBefore
                        checkThat(row.checkpointReached == true)
                    } finally { reference.fill(0); actual.clear(); source.recycle() }
                }
                available = FastPngNative.isAvailable()
                if (!available) {
                    status = "FAIL"; code = "NATIVE_UNAVAILABLE"
                    return@withContext
                }
                for ((id, width, height) in listOf(
                    Triple("OPAQUE_PATTERN", 65, 49), Triple("OPAQUE_FINE_GRID", 127, 65),
                    Triple("OPAQUE_NOISE", 193, 129), Triple("OPAQUE_ALPHA_FLAG", 63, 31),
                    Triple("ONE_PIXEL", 1, 1), Triple("ODD_DIMENSIONS", 39, 23),
                )) {
                    currentCoroutineContext().ensureActive()
                    case(id, "EQUIVALENCE") { row ->
                        val source = bitmap(width, height, noise = id == "OPAQUE_NOISE").apply {
                            if (id == "OPAQUE_PATTERN") setHasAlpha(false)
                        }
                        checkThat(source.hasAlpha() == (id != "OPAQUE_PATTERN"))
                        val reference = reference(source)
                        val actual = encode(source, PngEncodingMode.FAST_LOSSLESS)
                        try {
                            row.record(actual)
                            checkThat(actual.success() && actual.result?.route == PngEncodingRoute.FAST_LOSSLESS)
                            checkThat(PngColorContract.colorType(actual.bytes) == 2)
                            checkThat(actual.diagnostics.nativeStats[FastPngNativeStat.ROWS_WRITTEN] == height.toLong())
                            checkThat(actual.diagnostics.nativeStats[FastPngNativeStat.PNG_CREATE] > 0)
                            row.actualPaddedStride = source.rowBytes > source.width * 4
                            compare(source, reference, actual.bytes, row)
                            row.colorMetadataValid = PngColorContract.metadataValid(actual.bytes, source.colorSpace)
                            row.sourceRawPixelsEqual = PngColorContract.sourceRawPixelsEqual(actual.bytes, source)
                            checkThat(row.sourcePixelsEqual == true && row.sourceUnmodified == true && row.colorMetadataValid == true &&
                                row.sourceRawPixelsEqual == true)
                        } finally { reference.fill(0); actual.clear(); source.recycle() }
                    }
                }
                for (id in listOf("P3_PATTERN", "P3_SATURATED", "P3_GRADIENT", "P3_ODD_DIMENSIONS")) {
                    currentCoroutineContext().ensureActive()
                    case(id, "EQUIVALENCE") { row ->
                        val source = p3Bitmap(if (id == "P3_ODD_DIMENSIONS") 39 else 67,
                            if (id == "P3_ODD_DIMENSIONS") 23 else 35, id).apply {
                            if (id == "P3_PATTERN") setHasAlpha(false)
                        }
                        checkThat(source.hasAlpha() == (id != "P3_PATTERN"))
                        val reference = reference(source)
                        val actual = encode(source, PngEncodingMode.FAST_LOSSLESS)
                        try {
                            row.record(actual)
                            checkThat(actual.success() && actual.result?.route == PngEncodingRoute.FAST_LOSSLESS)
                            checkThat(PngColorContract.colorType(actual.bytes) == 2)
                            checkThat(actual.diagnostics.nativeStats[FastPngNativeStat.ROWS_WRITTEN] == source.height.toLong())
                            compare(source, reference, actual.bytes, row)
                            row.colorMetadataValid = PngColorContract.metadataValid(actual.bytes, source.colorSpace)
                            row.sourceRawPixelsEqual = PngColorContract.sourceRawPixelsEqual(actual.bytes, source)
                            checkThat(row.rawPixelsEqual == true && row.sourceUnmodified == true && row.colorMetadataValid == true &&
                                row.sourceRawPixelsEqual == true)
                            // Source getPixels values may differ from the reference decoder's color conversion.
                            // The A/B decoder comparison remains exact; this source flag is independent evidence.
                        } finally { reference.fill(0); actual.clear(); source.recycle() }
                    }
                }
                for (id in listOf("TRANSPARENCY_FALLBACK", "BT709_FALLBACK", "RGB565_FALLBACK")) {
                    currentCoroutineContext().ensureActive()
                    case(id, "EQUIVALENCE") { row ->
                        val source = when (id) {
                            "BT709_FALLBACK" -> bitmap(47, 29, space = ColorSpace.get(ColorSpace.Named.BT709))
                            "RGB565_FALLBACK" -> bitmap(31, 17, config = Bitmap.Config.RGB_565)
                            else -> bitmap(67, 35, transparent = true)
                        }
                        val reference = reference(source)
                        val actual = encode(source, PngEncodingMode.FAST_LOSSLESS)
                        try {
                            row.record(actual)
                            checkThat(actual.success() && actual.result?.route == PngEncodingRoute.SYSTEM_FALLBACK)
                            checkThat(actual.result?.fallbackReason == when (id) {
                                "BT709_FALLBACK" -> PngFallbackReason.COLOR_SPACE
                                "RGB565_FALLBACK" -> PngFallbackReason.PIXEL_FORMAT
                                else -> PngFallbackReason.NATIVE_INPUT
                            })
                            compare(source, reference, actual.bytes, row)
                            checkThat(row.byteIdentical == true)
                        } finally { reference.fill(0); actual.clear(); source.recycle() }
                    }
                }
                case("PADDED_STRIDE_NATIVE_CORE", "STRIDE") { row ->
                    row.actualPaddedStride = true // The fixed native core fixture uses width*4+13.
                    checkThat(FastPngNative.verifyPaddedStrideNative())
                    row.dimensionsEqual = true; row.pixelsEqual = true; row.coordinatesEqual = true
                    row.nativeResourcesBalanced = true
                }
                for (id in listOf("CANCEL_BEFORE", "CANCEL_ALPHA_SCAN", "CANCEL_ROWS", "CANCEL_OUTPUT_RACE", "CANCEL_AFTER_NATIVE_RETURN")) {
                    currentCoroutineContext().ensureActive()
                    case(id, "CANCELLATION") { row -> cancellation(id, row, workerId) }
                }
                for (id in listOf("P3_CANCEL_BEFORE", "P3_CANCEL_ALPHA_SCAN", "P3_CANCEL_ROWS", "P3_CANCEL_OUTPUT_RACE", "P3_CANCEL_AFTER_NATIVE_RETURN")) {
                    currentCoroutineContext().ensureActive()
                    case(id, "CANCELLATION") { row -> cancellation(id.removePrefix("P3_"), row, workerId, p3 = true) }
                }
                for (id in listOf("GUARD_FAILURE", "OUTPUT_FAILURE")) {
                    currentCoroutineContext().ensureActive()
                    case(id, "FAILURE") { row -> failurePropagation(id, row, workerId) }
                }
                for (id in listOf("P3_GUARD_FAILURE", "P3_OUTPUT_FAILURE")) {
                    currentCoroutineContext().ensureActive()
                    case(id, "FAILURE") { row -> failurePropagation(id.removePrefix("P3_"), row, workerId, p3 = true) }
                }
                case("GUI_AND_PLANNER_PROTOCOL", "PROTOCOL") { row ->
                    protocolEquivalence()
                    row.dimensionsEqual = true; row.pixelsEqual = true; row.colorsEqual = true
                    row.coordinatesEqual = true; row.sourceUnmodified = true
                }
                currentCoroutineContext().ensureActive()
                complete = true
                val failures = (0 until cases.length()).count { cases.getJSONObject(it).getString("status") != "PASS" }
                status = if (failures == 0) "PASS" else "FAIL"
                code = if (failures == 0) "OK" else "CASE_FAILED"
            }
        } catch (_: CancellationException) { status = "CANCELLED"; code = "CANCELLED" }
        catch (_: Exception) { status = "FAIL"; code = "INTERNAL_ERROR" }
        finally { worker.close() }
        val passed = (0 until cases.length()).count { cases.getJSONObject(it).getString("status") == "PASS" }
        return JSONObject().put("version", VERSION).put("status", status).put("code", code)
            .put("native_available", available).put("worker_complete", complete)
            .put("checks_total", cases.length()).put("passed", passed).put("failed", cases.length() - passed)
            .put("protocol_cases", protocolCases).put("protocol_images", protocolImages).put("cases", cases)
    }

    private fun cancellation(id: String, row: Case, workerId: Long, p3: Boolean = false) {
        val source = if (p3) p3Bitmap(193, 129, "NOISE") else bitmap(193, 129, noise = true)
        var reached = false
        var outputCount = -1L
        var callsAtWrite = 0
        val actual = encode(source, PngEncodingMode.FAST_LOSSLESS, predicate = { stats ->
            val cancel = when (id) {
                "CANCEL_BEFORE" -> true
                "CANCEL_ALPHA_SCAN" -> stats[FastPngNativeStat.ALPHA_ROWS_SCANNED] >= 16L && stats[FastPngNativeStat.PNG_CREATE] == 0L
                "CANCEL_ROWS" -> stats[FastPngNativeStat.ROWS_WRITTEN] >= 16L
                "CANCEL_AFTER_NATIVE_RETURN" -> stats[FastPngNativeStat.PNG_DESTROY] > 0L && stats[FastPngNativeStat.UNLOCKS] > 0L
                else -> {
                    val writes = stats[FastPngNativeStat.WRITE_CALLS]
                    if (writes != outputCount) { outputCount = writes; callsAtWrite = 0 }
                    if (writes >= 2L) ++callsAtWrite >= 2 else false
                }
            }
            if (cancel) reached = true
            cancel
        })
        try {
            row.record(actual); row.checkpointReached = reached
            checkThat(reached)
            checkThat(actual.cancelled())
            if (id == "CANCEL_BEFORE") checkThat(actual.bytes.isEmpty() && actual.diagnostics.nativeStats.all { it == 0L })
            if (id == "CANCEL_ROWS") checkThat(actual.diagnostics.nativeStats[FastPngNativeStat.ROWS_WRITTEN] >= 16L &&
                actual.diagnostics.nativeStats[FastPngNativeStat.ROWS_WRITTEN] < source.height.toLong())
            if (id == "CANCEL_OUTPUT_RACE") checkThat(actual.rejected && actual.rejectionSticky && actual.forwardedWrites > 0)
            if (id != "CANCEL_OUTPUT_RACE") checkThat(!actual.rejected)
            checkThat(actual.diagnostics.selectedRoute != PngEncodingRoute.SYSTEM_FALLBACK)
            checkThat(actual.balanced())
            row.sameWorkerRecovery = recoverOnSameWorker(source, workerId)
            checkThat(row.sameWorkerRecovery == true)
        } finally { actual.clear(); source.recycle() }
    }

    private fun failurePropagation(id: String, row: Case, workerId: Long, p3: Boolean = false) {
        val source = if (p3) p3Bitmap(193, 129, "NOISE") else bitmap(193, 129, noise = true)
        val sentinel = if (id == "GUARD_FAILURE") IllegalStateException("SYNTHETIC_GUARD_FAILURE") else IOException("SYNTHETIC_OUTPUT_FAILURE")
        var reached = false
        val actual = encode(source, PngEncodingMode.FAST_LOSSLESS,
            predicate = { stats ->
                if (id == "GUARD_FAILURE" && stats[FastPngNativeStat.ALPHA_ROWS_SCANNED] >= 16) { reached = true; throw sentinel }
                false
            }, outputFailure = if (id == "OUTPUT_FAILURE") sentinel else null)
        try {
            row.record(actual)
            row.checkpointReached = if (id == "OUTPUT_FAILURE") actual.thrown === sentinel else reached
            checkThat(actual.thrown === sentinel)
            checkThat(actual.diagnostics.selectedRoute == PngEncodingRoute.FAST_LOSSLESS)
            checkThat(actual.diagnostics.result == null && actual.balanced())
            row.sameWorkerRecovery = recoverOnSameWorker(source, workerId)
            checkThat(row.sameWorkerRecovery == true)
        } finally { actual.clear(); source.recycle() }
    }

    private fun recoverOnSameWorker(source: Bitmap, workerId: Long): Boolean {
        if (Thread.currentThread().id != workerId) return false
        val next = encode(source, PngEncodingMode.FAST_LOSSLESS)
        val reference = reference(source)
        return try {
            val row = Case("RECOVERY_INTERNAL", "EQUIVALENCE")
            compare(source, reference, next.bytes, row)
            next.success() && next.result?.route == PngEncodingRoute.FAST_LOSSLESS && next.balanced() && next.sourceUnmodified &&
                row.pixelsEqual == true && row.dimensionsEqual == true && row.colorsEqual == true && !next.rejected &&
                PngColorContract.colorType(next.bytes) == 2 &&
                PngColorContract.metadataValid(next.bytes, source.colorSpace) && PngColorContract.sourceRawPixelsEqual(next.bytes, source)
        } finally { reference.fill(0); next.clear() }
    }

    private class GuardProbe(private val stats: LongArray, private val predicate: (LongArray) -> Boolean) {
        var disabled = false
        fun invalid() = !disabled && predicate(stats)
    }

    private fun encode(source: Bitmap, mode: PngEncodingMode?, predicate: (LongArray) -> Boolean = { false }, outputFailure: Throwable? = null): Encoding {
        val sourceBefore = SourceSnapshot(source)
        val diagnostics = FastPngDiagnostics()
        val guard = GuardProbe(diagnostics.nativeStats, predicate)
        val destination = CountingOutput(outputFailure)
        val output = CapturePngOutputStream(destination, guard::invalid)
        var copiedOutput: ByteArray? = null
        var transferred = false
        try {
            var result: PngEncodingResult? = null
            var thrown: Throwable? = null
            try {
                result = if (mode == null) CapturePngEncoder.encode(source, output, guard::invalid, diagnostics = diagnostics)
                    else CapturePngEncoder.encode(source, output, guard::invalid, mode, diagnostics)
            } catch (failure: Throwable) { thrown = failure }
            val bytes = destination.toByteArray().also { copiedOutput = it }
            val rejected = output.hasRejected
            var sticky = false
            if (rejected) {
                guard.disabled = true
                val before = destination.forwardedWrites
                try { output.write(byteArrayOf(1)); checkThat(false) }
                catch (_: CapturePngCancelledIOException) { sticky = destination.forwardedWrites == before }
            }
            val writes = destination.forwardedWrites
            val unmodified = sourceBefore.matches(source)
            return Encoding(result, thrown, diagnostics, bytes, rejected, sticky, writes, unmodified).also { transferred = true }
        } finally {
            if (!transferred) copiedOutput?.fill(0)
            sourceBefore.clear(); output.close()
        }
    }

    private class Encoding(val result: PngEncodingResult?, val thrown: Throwable?, val diagnostics: FastPngDiagnostics,
        val bytes: ByteArray, val rejected: Boolean, val rejectionSticky: Boolean, val forwardedWrites: Int,
        val sourceUnmodified: Boolean) {
        fun success() = thrown == null && result?.status == PngEncodingStatus.ENCODED
        fun cancelled() = result?.status == PngEncodingStatus.CANCELLED || (thrown is CapturePngCancelledIOException && rejected)
        fun balanced() = diagnostics.nativeStats.let { it[FastPngNativeStat.LOCKS] == it[FastPngNativeStat.UNLOCKS] &&
            it[FastPngNativeStat.PNG_CREATE] == it[FastPngNativeStat.PNG_DESTROY] && it[FastPngNativeStat.ALLOCATIONS] == it[FastPngNativeStat.FREES] }
        fun clear() { bytes.fill(0) }
    }

    private fun reference(source: Bitmap): ByteArray {
        val sourceBefore = SourceSnapshot(source)
        val output = CountingOutput()
        return try {
            checkThat(source.compress(Bitmap.CompressFormat.PNG, 100, output))
            checkThat(sourceBefore.matches(source))
            output.toByteArray()
        } finally { sourceBefore.clear(); output.close() }
    }

    private fun compare(source: Bitmap, reference: ByteArray, candidate: ByteArray, row: Case) {
        val options = { BitmapFactory.Options().apply { inScaled = false; inPreferredConfig = Bitmap.Config.ARGB_8888 } }
        val a = BitmapFactory.decodeByteArray(reference, 0, reference.size, options())
        val b = BitmapFactory.decodeByteArray(candidate, 0, candidate.size, options())
        try {
            checkThat(a != null && b != null)
            val expected = checkNotNull(a); val actual = checkNotNull(b)
            row.dimensionsEqual = expected.width == source.width && expected.height == source.height &&
                actual.width == source.width && actual.height == source.height
            row.colorsEqual = expected.colorSpace == actual.colorSpace
            row.rawPixelsEqual = PngColorContract.rawPixelsEqual(expected, actual)
            row.byteIdentical = reference.contentEquals(candidate)
            checkThat(row.dimensionsEqual == true && row.colorsEqual == true && row.rawPixelsEqual == true)
            val sourceRow = IntArray(source.width); val aRow = IntArray(source.width); val bRow = IntArray(source.width)
            var equal = true; var sourceEqual = true
            try {
                for (y in 0 until source.height) {
                    source.getPixels(sourceRow, 0, source.width, 0, y, source.width, 1)
                    expected.getPixels(aRow, 0, source.width, 0, y, source.width, 1)
                    actual.getPixels(bRow, 0, source.width, 0, y, source.width, 1)
                    equal = equal && aRow.contentEquals(bRow)
                    sourceEqual = sourceEqual && sourceRow.contentEquals(aRow) && sourceRow.contentEquals(bRow)
                }
            } finally { sourceRow.fill(0); aRow.fill(0); bRow.fill(0) }
            row.pixelsEqual = equal; row.sourcePixelsEqual = sourceEqual
            row.coordinatesEqual = row.dimensionsEqual == true && equal
            checkThat(equal && row.coordinatesEqual == true)
        } finally { a?.recycle(); b?.recycle() }
    }

    /** Only fixed, small synthetic fixtures use this before/after oracle; never production pixels. */
    private class SourceSnapshot(source: Bitmap) {
        private val width = source.width
        private val height = source.height
        private val config = source.config
        private val space = source.colorSpace
        private val density = source.density
        private val alpha = source.hasAlpha()
        private val premultiplied = source.isPremultiplied
        private val mutable = source.isMutable
        private val stride = source.rowBytes
        private val raw = PngColorContract.rawPixels(source)
        private val pixels = IntArray(width * height).also {
            source.getPixels(it, 0, width, 0, 0, width, height)
        }

        fun matches(source: Bitmap): Boolean {
            if (source.isRecycled || source.width != width || source.height != height || source.config != config ||
                source.colorSpace != space || source.density != density || source.hasAlpha() != alpha ||
                source.isPremultiplied != premultiplied || source.isMutable != mutable || source.rowBytes != stride) return false
            val actualRaw = PngColorContract.rawPixels(source)
            try { if (!raw.contentEquals(actualRaw)) return false }
            finally { actualRaw.fill(0) }
            val actual = IntArray(width)
            return try {
                for (y in 0 until height) {
                    source.getPixels(actual, 0, width, 0, y, width, 1)
                    for (x in 0 until width) if (actual[x] != pixels[y * width + x]) return false
                }
                true
            } finally { actual.fill(0) }
        }

        fun clear() { pixels.fill(0); raw.fill(0) }
    }

    private fun protocolEquivalence() {
        protocolEquivalence(bitmap(65, 49))
        protocolEquivalence(p3Bitmap(65, 49, "P3_SATURATED"))
    }

    private fun protocolEquivalence(source: Bitmap) {
        val a = reference(source)
        val encoded = encode(source, PngEncodingMode.FAST_LOSSLESS)
        try {
            checkThat(encoded.success() && encoded.balanced())
            checkThat(PngColorContract.colorType(encoded.bytes) == 2)
            checkThat(PngColorContract.metadataValid(encoded.bytes, source.colorSpace) &&
                PngColorContract.sourceRawPixelsEqual(encoded.bytes, source))
            for (version in listOf("1.1.0", "1.2.0")) {
                val codec = ModelRequestAssembler { name -> app.assets.open(PromptBundles.assetPath(version, name))
                    .bufferedReader(Charsets.UTF_8).use { it.readText() } }
                for (phase in Phase.entries) {
                    val first = GuiContext(options(version), phase, "Synthetic recovery", listOf("Synthetic evidence"), history(phase),
                        ScreenFrame("same-current", a, source.width, source.height), 0)
                    val left = codec.gui(first, PreparationControl(PreparationMode.PIPELINED))
                    val right = codec.gui(first.copy(frame = first.frame.copy(png = encoded.bytes)), PreparationControl(PreparationMode.PIPELINED))
                    try { protocolPair(left, right, listOf(a), listOf(encoded.bytes), source) }
                    finally { left.fill(0); right.fill(0) }
                }
                for (call in 1..2) {
                    val frames = if (call == 1) listOf(ScreenFrame("same-before", a, source.width, source.height), ScreenFrame("same-current", a, source.width, source.height))
                        else listOf(ScreenFrame("same-current", a, source.width, source.height))
                    val first = PlannerContext(options(version), call, history(), frames, "same-current", if (call == 1) "same-before" else null,
                        "Synthetic check", listOf("Synthetic evidence"), "Synthetic unverified report", call == 2)
                    val left = codec.planner(first, PreparationControl(PreparationMode.PIPELINED))
                    val right = codec.planner(first.copy(frames = frames.map { it.copy(png = encoded.bytes) }), PreparationControl(PreparationMode.PIPELINED))
                    try { protocolPair(left, right, List(frames.size) { a }, List(frames.size) { encoded.bytes }, source) }
                    finally { left.fill(0); right.fill(0) }
                }
            }
        } finally { a.fill(0); encoded.clear(); source.recycle() }
    }

    private fun protocolPair(a: ByteArray, b: ByteArray, sourceA: List<ByteArray>, sourceB: List<ByteArray>, source: Bitmap) {
        val left = JsonParser.parseString(a.toString(Charsets.UTF_8))
        val right = JsonParser.parseString(b.toString(Charsets.UTF_8))
        val urlsA = mutableListOf<String>(); val urlsB = mutableListOf<String>()
        val imageA = maskImages(left, urlsA); val imageB = maskImages(right, urlsB)
        try {
            checkThat(imageA.size == sourceA.size && imageB.size == sourceB.size)
            sourceA.indices.forEach { index ->
                checkThat(imageA[index].contentEquals(sourceA[index]) && imageB[index].contentEquals(sourceB[index]))
                compare(source, imageA[index], imageB[index], Case("PROTOCOL_IMAGE_INTERNAL", "PROTOCOL"))
                protocolImages++
            }
            checkThat(left == right && left.toString() == right.toString())
            val wireA = maskWireImageLiterals(a, urlsA)
            val wireB = maskWireImageLiterals(b, urlsB)
            try { checkThat(wireA.contentEquals(wireB)) }
            finally { wireA.fill(0); wireB.fill(0) }
            checkThat(left.toString().contains("literal data:image/png;base64, must remain text"))
            protocolCases++
        } finally { imageA.forEach { it.fill(0) }; imageB.forEach { it.fill(0) }; urlsA.clear(); urlsB.clear() }
    }

    private fun maskImages(value: JsonElement, urls: MutableList<String>): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        for (message in value.asJsonObject.getAsJsonArray("messages")) {
            val content = message.asJsonObject.get("content")
            if (content?.isJsonArray != true) continue
            for (part in content.asJsonArray) {
                val objectPart = part.asJsonObject
                if (objectPart.get("type")?.asString != "image_url") continue
                checkThat(objectPart.keySet() == setOf("type", "image_url", "max_pixels"))
                checkThat(objectPart.get("max_pixels").asInt == 2_621_440)
                val image = objectPart.getAsJsonObject("image_url")
                checkThat(image.keySet() == setOf("url"))
                val url = image.get("url").asString
                checkThat(url.startsWith(PREFIX))
                result.add(Base64.getDecoder().decode(url.substring(PREFIX.length)))
                urls.add(url)
                image.addProperty("url", "SYNTHETIC_IMAGE_PAYLOAD_ONLY")
            }
        }
        return result
    }

    /** Preserve the original body bytes; mask only each validated typed URL's escaped token. */
    private fun maskWireImageLiterals(body: ByteArray, urls: List<String>): ByteArray {
        val prefix = "{\"type\":\"image_url\",\"image_url\":{\"url\":".toByteArray(Charsets.US_ASCII)
        val replacement = "\"SYNTHETIC_IMAGE_PAYLOAD_ONLY\"".toByteArray(Charsets.US_ASCII)
        val output = CountingOutput()
        var cursor = 0
        fun find(from: Int): Int {
            for (index in from..(body.size - prefix.size))
                if (prefix.indices.all { body[index + it] == prefix[it] }) return index
            return -1
        }
        try {
            for (url in urls) {
                val part = find(cursor)
                checkThat(part >= 0)
                val tokenStart = part + prefix.size
                val literal = Gson().toJson(url).toByteArray(Charsets.UTF_8)
                try {
                    checkThat(tokenStart + literal.size <= body.size)
                    checkThat(literal.indices.all { body[tokenStart + it] == literal[it] })
                    output.write(body, cursor, tokenStart - cursor)
                    output.write(replacement)
                    cursor = tokenStart + literal.size
                } finally { literal.fill(0) }
            }
            checkThat(find(cursor) == -1)
            output.write(body, cursor, body.size - cursor)
            return output.toByteArray()
        } finally { prefix.fill(0); replacement.fill(0); output.close() }
    }

    private fun options(version: String) = SessionOptions("Synthetic literal data:image/png;base64, must remain text",
        if (version == "1.2.0") "org.synthetic.home" else "org.synthetic.app", setOf("org.synthetic.app"), true, 30,
        ModelProfile("https://example.invalid/v1", "fixed-gui", "test"), ModelProfile("https://example.invalid/v1", "fixed-planner", "test"),
        if (version == "1.2.0") StartMode.HOME_AUTO else StartMode.SELECTED_APP,
        if (version == "1.2.0") "org.synthetic.home" else "", mapOf("org.synthetic.app" to "Synthetic App"))

    private fun history(phase: Phase = Phase.ORIGINAL): List<Turn> {
        val observation = phase == Phase.VERIFY || phase == Phase.CONFIRM
        val action = if (observation) PhoneAction("wait", mapOf("duration_ms" to 100))
            else PhoneAction("tap", mapOf("x" to 0, "y" to 999))
        return listOf(Turn(GuiReply("same-own", action,
            if (observation) "{\"duration_ms\":100}" else "{\"x\":0,\"y\":999}"), ActionResult("completed")))
    }

    private fun bitmap(width: Int, height: Int, noise: Boolean = false, transparent: Boolean = false,
        config: Bitmap.Config = Bitmap.Config.ARGB_8888, space: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)): Bitmap {
        val source = Bitmap.createBitmap(width, height, config, true, space)
        val row = IntArray(width)
        try {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val value = pixel(x, y, noise)
                    row[x] = if (transparent && x == 2 && y == 3) (value and 0x00ffffff) or (0x80 shl 24) else value
                }
                source.setPixels(row, 0, width, 0, y, width, 1)
            }
            return source
        } catch (failure: Throwable) { source.recycle(); throw failure }
        finally { row.fill(0) }
    }

    private fun pixel(x: Int, y: Int, noise: Boolean): Int {
        val value = if (noise) {
            var v = x * 0x45d9f3b + y * 0x119de1f3
            v = (v xor (v ushr 16)) * 0x45d9f3b
            v xor (v ushr 16)
        } else ((x * 13 and 255) shl 16) or ((y * 17 and 255) shl 8) or ((x xor y) and 255)
        return (0xff shl 24) or (value and 0x00ffffff)
    }

    /** Set actual P3 samples directly: setPixels(IntArray) would first convert from sRGB. */
    private fun p3Bitmap(width: Int, height: Int, pattern: String): Bitmap {
        val source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, true,
            ColorSpace.get(ColorSpace.Named.DISPLAY_P3))
        val bytes = ByteArray(source.byteCount)
        try {
            for (y in 0 until height) for (x in 0 until width) {
                val value = when (pattern) {
                    "P3_SATURATED" -> intArrayOf(0xffff0000.toInt(), 0xff00ff00.toInt(), 0xff0000ff.toInt(),
                        0xffffff00.toInt(), 0xffff00ff.toInt(), 0xff00ffff.toInt(), 0xffffffff.toInt(), 0xff000000.toInt())[(x + y) % 8]
                    "P3_GRADIENT" -> (0xff shl 24) or ((x * 255 / (width - 1)) shl 16) or
                        ((y * 255 / (height - 1)) shl 8) or ((x + y) * 255 / (width + height - 2))
                    else -> pixel(x, y, pattern == "NOISE")
                }
                val offset = y * source.rowBytes + x * 4
                bytes[offset] = (value ushr 16).toByte(); bytes[offset + 1] = (value ushr 8).toByte()
                bytes[offset + 2] = value.toByte(); bytes[offset + 3] = 255.toByte()
            }
            source.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
            return source
        } catch (failure: Throwable) { source.recycle(); throw failure }
        finally { bytes.fill(0) }
    }

    private class CountingOutput(private val failure: Throwable? = null) : ByteArrayOutputStream() {
        var forwardedWrites = 0
            private set
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            failure?.let { throw it }
            forwardedWrites++; super.write(bytes, offset, length)
        }
        override fun write(value: Int) { failure?.let { throw it }; forwardedWrites++; super.write(value) }
        override fun close() { buf.fill(0); reset(); super.close() }
    }

    private class Case(val id: String, val kind: String) {
        var status = "FAIL"; var code = "ASSERTION_FAILED"
        var route = "NONE"; var encodingStatus = "NONE"; var fallbackReason = "NONE"; var pngBytes = 0
        var dimensionsEqual: Boolean? = null; var pixelsEqual: Boolean? = null; var sourcePixelsEqual: Boolean? = null
        var colorsEqual: Boolean? = null; var coordinatesEqual: Boolean? = null; var sourceUnmodified: Boolean? = null
        var byteIdentical: Boolean? = null; var outputRejected: Boolean? = null; var rejectionSticky: Boolean? = null
        var nativeResourcesBalanced: Boolean? = null; var checkpointReached: Boolean? = null; var sameWorkerRecovery: Boolean? = null
        var actualPaddedStride: Boolean? = null
        var rawPixelsEqual: Boolean? = null; var sourceRawPixelsEqual: Boolean? = null; var colorMetadataValid: Boolean? = null
        var stats = LongArray(FastPngNativeStat.SIZE)
        fun record(value: Encoding) {
            route = value.result?.route?.name ?: value.diagnostics.selectedRoute?.name ?: "NONE"
            encodingStatus = value.result?.status?.name ?: if (value.thrown != null) "THREW" else "NONE"
            fallbackReason = value.result?.fallbackReason?.name ?: "NONE"; pngBytes = value.bytes.size
            outputRejected = value.rejected; rejectionSticky = if (value.rejected) value.rejectionSticky else null
            sourceUnmodified = value.sourceUnmodified
            nativeResourcesBalanced = value.balanced(); stats = value.diagnostics.nativeStats.copyOf()
            checkThat(nativeResourcesBalanced == true && sourceUnmodified == true)
        }
        fun json(): JSONObject {
            val native = JSONObject()
            STAT_NAMES.forEachIndexed { index, name -> native.put(name, stats[index]) }
            return JSONObject().put("id", id).put("kind", kind).put("status", status).put("code", code)
                .put("route", route).put("encoding_status", encodingStatus).put("fallback_reason", fallbackReason).put("png_bytes", pngBytes)
                .put("dimensions_equal", dimensionsEqual ?: JSONObject.NULL).put("pixels_equal", pixelsEqual ?: JSONObject.NULL)
                .put("source_pixels_equal", sourcePixelsEqual ?: JSONObject.NULL).put("colors_equal", colorsEqual ?: JSONObject.NULL)
                .put("raw_pixels_equal", rawPixelsEqual ?: JSONObject.NULL).put("source_raw_pixels_equal", sourceRawPixelsEqual ?: JSONObject.NULL)
                .put("color_metadata_valid", colorMetadataValid ?: JSONObject.NULL)
                .put("coordinates_equal", coordinatesEqual ?: JSONObject.NULL).put("source_unmodified", sourceUnmodified ?: JSONObject.NULL)
                .put("byte_identical", byteIdentical ?: JSONObject.NULL).put("output_rejected", outputRejected ?: JSONObject.NULL)
                .put("rejection_sticky", rejectionSticky ?: JSONObject.NULL).put("native_resources_balanced", nativeResourcesBalanced ?: JSONObject.NULL)
                .put("checkpoint_reached", checkpointReached ?: JSONObject.NULL).put("same_worker_recovery", sameWorkerRecovery ?: JSONObject.NULL)
                .put("actual_padded_stride", actualPaddedStride ?: JSONObject.NULL).put("stats", native)
        }
    }

    companion object {
        const val VERSION = "0.12.3-FAST-PNG-RGB-FUNCTIONAL"
        const val PREFIX = "data:image/png;base64,"
        val STAT_NAMES = listOf("locks", "unlocks", "png_create", "png_destroy", "rows_written", "write_calls", "forwarded_bytes", "rejected_writes", "guard_checks", "alpha_rows_scanned", "allocations", "frees")
        fun checkThat(value: Boolean) { if (!value) throw AssertionError("SYNTHETIC_ASSERTION_FAILED") }
    }
}
