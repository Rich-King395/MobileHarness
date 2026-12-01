package org.mobileharness.app.core

/** Typed parameter rules only. Ownership, phase, authorization and geometry remain caller checks. */
internal object ActionContract {
    private val point = setOf("x", "y")
    private val longPress = setOf("x", "y", "duration_ms")
    private val swipe = setOf("from_x", "from_y", "to_x", "to_y", "duration_ms")
    private val swipeCoordinates = listOf("from_x", "from_y", "to_x", "to_y")
    private val text = setOf("text")
    private val key = setOf("key")
    private val launch = setOf("package_name")
    private val wait = setOf("duration_ms")
    private val finish = setOf("outcome", "message")
    private val navigationKeys = setOf("back", "home", "enter")
    private val outcomes = setOf("completed", "unable")

    fun validArguments(action: PhoneAction): Boolean {
        val args = action.arguments
        return when (action.name) {
            "tap" -> args.keys == point && integer(args["x"], 0, 999) && integer(args["y"], 0, 999)
            "long_press" -> args.keys == longPress && integer(args["x"], 0, 999) &&
                integer(args["y"], 0, 999) && integer(args["duration_ms"], 300, 2000)
            "swipe" -> args.keys == swipe && swipeCoordinates.all { integer(args[it], 0, 999) } &&
                integer(args["duration_ms"], 100, 2000)
            "input_text" -> args.keys == text && args["text"] is String
            "press_key" -> args.keys == key && args["key"] in navigationKeys
            "launch_app" -> args.keys == launch && args["package_name"] is String
            "wait" -> args.keys == wait && integer(args["duration_ms"], 100, 2000)
            "finish" -> args.keys == finish && args["outcome"] in outcomes &&
                (args["message"] as? String)?.isNotBlank() == true
            else -> false
        }
    }

    /** Preserve the executor's additional nonblank-package guard without changing Core acceptance. */
    fun validForExecution(action: PhoneAction): Boolean = validArguments(action) &&
        (action.name != "launch_app" || (action.arguments["package_name"] as? String)?.isNotBlank() == true)

    private fun integer(value: Any?, minimum: Long, maximum: Long): Boolean =
        (value is Byte || value is Short || value is Int || value is Long) &&
            (value as Number).toLong() in minimum..maximum
}
