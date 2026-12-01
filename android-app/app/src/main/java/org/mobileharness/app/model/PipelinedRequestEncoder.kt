package org.mobileharness.app.model

import com.google.gson.Gson
import com.google.gson.JsonElement
import java.io.OutputStreamWriter
import java.util.IdentityHashMap

/** A borrowed image bound to one exact JSON value object, never to a text marker. */
internal data class PipelineImage(val png: ByteArray, val ordinal: Int)

/** Internal resource seam for deterministic ownership tests; not a diagnostic callback. */
internal interface PipelineResourceFactory {
    fun output(initialCapacity: Int, control: PreparationControl): CooperativeRequestOutput
    fun base64Scratch(size: Int): CharArray
    fun copyResult(output: CooperativeRequestOutput): ByteArray = output.copyResult()
}

private object DefaultPipelineResources : PipelineResourceFactory {
    override fun output(initialCapacity: Int, control: PreparationControl) =
        CooperativeRequestOutput(initialCapacity, control)

    override fun base64Scratch(size: Int) = CharArray(size)
}

/**
 * Builds the same complete UTF-8 request without materializing image Base64/data URL Strings.
 * PNG arrays are borrowed. All mutable working storage belongs to this invocation; only a
 * successfully completed final body is transferred to the caller. No upload happens here.
 */
internal object PipelinedRequestEncoder {
    private const val CHAR_CHUNK = 8_192
    private const val INPUT_CHUNK = 49_152
    private const val BASE64_CHARS = 65_536
    private const val CAPACITY_RESERVE = 32_768L
    private const val IMAGE_PREFIX = "data:image/png;base64,"
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val ESCAPED_PADDING = "\\u003d"

    fun encode(
        gson: Gson,
        body: JsonElement,
        images: Map<JsonElement, PipelineImage>,
        control: PreparationControl,
        resources: PipelineResourceFactory = DefaultPipelineResources,
    ): ByteArray {
        // JsonPrimitive equality is based on its value. A normal Map could substitute an
        // unrelated empty user string for the image slot, so reject it rather than guess.
        require(images.isEmpty() || images is IdentityHashMap<*, *>)
        var output: CooperativeRequestOutput? = null
        var writer: CooperativeStringWriter? = null
        var emitter: Emitter? = null
        var result: ByteArray? = null
        var completed = false
        try {
            val initial = initialCapacity(body, images, control)
            val sink = resources.output(initial, control)
            output = sink
            val characters = CooperativeStringWriter(OutputStreamWriter(sink, Charsets.UTF_8), CHAR_CHUNK, control)
            writer = characters
            val current = Emitter(gson, characters, images, control, resources)
            emitter = current
            current.write(body)
            characters.flush()
            // Retain the reference path's complete, fixed-length body and copy-before-close order.
            control.cost(PreparationCostStage.BODY_COPY) {
                // Register ownership before a stage-exit callback or dispatcher unwinding can throw.
                control.stage(PreparationStage.COPY) { result = resources.copyResult(sink) }
            }
            characters.finish()
            control.checkpoint(PreparationStage.JSON)
            completed = true
            return checkNotNull(result)
        } finally {
            // Abort is non-productive: never close/flush an incomplete document or add padding.
            try {
                writer?.let { if (completed) it.clear() else it.abort() }
            } finally {
                try { output?.abort() }
                finally {
                    try { emitter?.clear() }
                    finally { if (!completed) result?.fill(0) }
                }
            }
        }
    }

    /** Equivalent size hint to the reference tree, including virtual image URL lengths. */
    private fun initialCapacity(
        body: JsonElement,
        images: Map<JsonElement, PipelineImage>,
        control: PreparationControl,
    ): Int {
        fun estimate(value: JsonElement): Long {
            control.checkpoint(PreparationStage.JSON)
            images[value]?.let { image ->
                return IMAGE_PREFIX.length + 4L * ((image.png.size.toLong() + 2L) / 3L) + 2L
            }
            if (value.isJsonNull) return 4L
            if (value.isJsonPrimitive) {
                val primitive = value.asJsonPrimitive
                return if (primitive.isString) primitive.asString.length.toLong() + 2L else 24L
            }
            var size = 2L
            if (value.isJsonArray) {
                for (entry in value.asJsonArray) {
                    size += estimate(entry) + 1L
                    if (size >= BoundedUtf8JsonEncoder.MAX_BODY_BYTES_EXCLUSIVE) return size
                }
            } else {
                for ((key, entry) in value.asJsonObject.entrySet()) {
                    size += key.length.toLong() + 4L + estimate(entry)
                    if (size >= BoundedUtf8JsonEncoder.MAX_BODY_BYTES_EXCLUSIVE) return size
                }
            }
            return size
        }
        return (estimate(body) + CAPACITY_RESERVE)
            .coerceIn(CHAR_CHUNK.toLong(), BoundedUtf8JsonEncoder.MAX_BODY_BYTES_EXCLUSIVE.toLong() - 1L).toInt()
    }

    private class Emitter(
        private val gson: Gson,
        private val writer: CooperativeStringWriter,
        private val images: Map<JsonElement, PipelineImage>,
        private val control: PreparationControl,
        private val resources: PipelineResourceFactory,
    ) {
        private val replacements = if (gson.htmlSafe()) HTML_REPLACEMENTS else REPLACEMENTS
        private var base64Scratch: CharArray? = null

        fun write(value: JsonElement) {
            control.checkpoint(PreparationStage.JSON)
            images[value]?.let { image ->
                require(value.isJsonPrimitive && value.asJsonPrimitive.isString)
                image(image)
                return
            }
            when {
                value.isJsonNull -> writer.write("null")
                value.isJsonArray -> {
                    writer.write('['.code)
                    var first = true
                    for (entry in value.asJsonArray) {
                        control.checkpoint(PreparationStage.JSON)
                        if (!first) writer.write(','.code)
                        first = false
                        write(entry)
                    }
                    writer.write(']'.code)
                }
                value.isJsonObject -> {
                    writer.write('{'.code)
                    var first = true
                    for ((key, entry) in value.asJsonObject.entrySet()) {
                        control.checkpoint(PreparationStage.JSON)
                        if (entry.isJsonNull && !gson.serializeNulls()) continue
                        if (!first) writer.write(','.code)
                        first = false
                        quoted(key)
                        writer.write(':'.code)
                        write(entry)
                    }
                    writer.write('}'.code)
                }
                value.isJsonPrimitive && value.asJsonPrimitive.isString -> quoted(value.asString)
                // Keep Gson's number handling, strictness and exact lexical representation.
                // The static JsonElement type selects the same tree overload as the reference.
                else -> gson.toJson(value, writer as Appendable)
            }
        }

        /** Gson's string escaping, with a cancellation bound on scanning as well as writes. */
        private fun quoted(value: String) {
            writer.write('"'.code)
            var position = 0
            while (position < value.length) {
                control.checkpoint(PreparationStage.JSON, completed = position.toLong(), total = value.length.toLong())
                val end = minOf(value.length, position + CHAR_CHUNK)
                var run = position
                while (position < end) {
                    val character = value[position]
                    val replacement = when {
                        character.code < replacements.size -> replacements[character.code]
                        character == '\u2028' -> "\\u2028"
                        character == '\u2029' -> "\\u2029"
                        else -> null
                    }
                    if (replacement != null) {
                        if (position > run) writer.write(value, run, position - run)
                        writer.write(replacement)
                        run = position + 1
                    }
                    position++
                }
                if (position > run) writer.write(value, run, position - run)
            }
            control.checkpoint(PreparationStage.JSON, completed = value.length.toLong(), total = value.length.toLong())
            writer.write('"'.code)
        }

        private fun image(image: PipelineImage) {
            writer.write('"'.code)
            writer.write(IMAGE_PREFIX)
            control.cost(PreparationCostStage.BASE64_TOTAL, image.ordinal) {
                control.stage(PreparationStage.BASE64, image.ordinal) {
                    base64(image)
                }
            }
            writer.write('"'.code)
        }

        private fun base64(image: PipelineImage) {
            val scratch = base64Scratch ?: resources.base64Scratch(BASE64_CHARS).also {
                // Own the array before a check/write can throw; it never contains source PNG.
                base64Scratch = it
                require(it.size == BASE64_CHARS)
            }
            val source = image.png
            val total = source.size.toLong()
            var offset = 0
            while (offset < source.size) {
                control.checkpoint(PreparationStage.BASE64, image.ordinal, offset.toLong(), total)
                val end = minOf(source.size, offset + INPUT_CHUNK)
                var input = offset
                var output = 0
                while (end - input >= 3) {
                    val word = ((source[input].toInt() and 255) shl 16) or
                        ((source[input + 1].toInt() and 255) shl 8) or (source[input + 2].toInt() and 255)
                    scratch[output++] = ALPHABET[word ushr 18]
                    scratch[output++] = ALPHABET[(word ushr 12) and 63]
                    scratch[output++] = ALPHABET[(word ushr 6) and 63]
                    scratch[output++] = ALPHABET[word and 63]
                    input += 3
                }
                val remainder = end - input
                if (remainder > 0) {
                    val first = source[input].toInt() and 255
                    scratch[output++] = ALPHABET[first ushr 2]
                    if (remainder == 2) {
                        val second = source[input + 1].toInt() and 255
                        scratch[output++] = ALPHABET[((first and 3) shl 4) or (second ushr 4)]
                        scratch[output++] = ALPHABET[(second and 15) shl 2]
                    } else scratch[output++] = ALPHABET[(first and 3) shl 4]
                }
                control.checkpoint(PreparationStage.BASE64, image.ordinal, offset.toLong(), total)
                writer.write(scratch, 0, output)
                if (remainder > 0) {
                    repeat(3 - remainder) {
                        if (gson.htmlSafe()) writer.write(ESCAPED_PADDING) else writer.write('='.code)
                    }
                }
                offset = end
                control.checkpoint(PreparationStage.BASE64, image.ordinal, offset.toLong(), total)
            }
            control.checkpoint(PreparationStage.BASE64, image.ordinal, total, total)
        }

        fun clear() {
            base64Scratch?.fill('\u0000')
            base64Scratch = null
        }
    }

    private val REPLACEMENTS = arrayOfNulls<String>(128).apply {
        val digits = "0123456789abcdef"
        for (code in 0..31) this[code] = "\\u00${digits[code ushr 4]}${digits[code and 15]}"
        this['"'.code] = "\\\""
        this['\\'.code] = "\\\\"
        this['\t'.code] = "\\t"
        this['\b'.code] = "\\b"
        this['\n'.code] = "\\n"
        this['\r'.code] = "\\r"
        this['\u000c'.code] = "\\f"
    }
    private val HTML_REPLACEMENTS = REPLACEMENTS.copyOf().apply {
        this['<'.code] = "\\u003c"
        this['>'.code] = "\\u003e"
        this['&'.code] = "\\u0026"
        this['='.code] = ESCAPED_PADDING
        this['\''.code] = "\\u0027"
    }
}
