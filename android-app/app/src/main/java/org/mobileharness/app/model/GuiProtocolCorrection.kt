package org.mobileharness.app.model

/** A closed reason is feedback about serialization, never a replacement phone action. */
internal object GuiProtocolCorrection {
    private val reasons = ProtocolReason.entries.filter {
        (it.name.startsWith("SCHEMA_") && it != ProtocolReason.SCHEMA_UNSUPPORTED) ||
            it.name.startsWith("ARGUMENTS_") || it in setOf(
                ProtocolReason.TOOL_CALLS_SHAPE, ProtocolReason.TOOL_CALL_COUNT,
                ProtocolReason.TOOL_CALL_SHAPE, ProtocolReason.TOOL_CALL_TYPE,
                ProtocolReason.FUNCTION_SHAPE, ProtocolReason.FUNCTION_FIELDS,
                ProtocolReason.TOOL_NOT_ALLOWED, ProtocolReason.GUI_STOP_WITHOUT_TOOL,
            )
    }.toSet()

    fun reason(value: String?): ProtocolReason? {
        if (value == null) return null
        val known = ProtocolReason.entries.singleOrNull { it.name == value }
            ?: throw IllegalArgumentException("Unknown local protocol reason")
        return known.takeIf { it in reasons }
    }
}
