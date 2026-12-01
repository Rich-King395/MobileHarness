package org.mobileharness.app.model

import com.google.gson.JsonArray

/** Wire names only. Argument schemas, values, history and executor coordinates stay exact. */
internal object FlashToolProtocol {
    const val VERSION = "1.7.0"
    private val names = mapOf(
        "tap" to "mh_tap_xy",
        "long_press" to "mh_long_press_xy",
        "swipe" to "mh_swipe_xy",
        "input_text" to "mh_input_text",
        "press_key" to "mh_press_key",
        "launch_app" to "mh_launch_app",
        "wait" to "mh_wait",
        "finish" to "mh_finish",
    )

    fun wireName(canonical: String): String = names[canonical] ?: error("Unknown phone tool")

    fun canonicalName(wire: String): String = names.entries.singleOrNull { it.value == wire }?.key
        ?: throw ProtocolViolation(ProtocolReason.TOOL_NOT_ALLOWED)

    fun tools(source: JsonArray): JsonArray = source.deepCopy().apply {
        forEach { entry ->
            val function = entry.asJsonObject.required("function").objectValue()
            val canonical = function.required("name").stringValue()
            function.addProperty("name", wireName(canonical))
            val fields = function.required("parameters").objectValue().required("required").asJsonArray
                .joinToString(", ") { it.stringValue() }
            function.addProperty("description", function.required("description").stringValue() +
                " Serialization: use exactly these argument fields: $fields. Match the supplied schema. " +
                "Each coordinate and duration_ms is a separate primitive JSON integer; never a coordinate array.")
        }
    }
}
