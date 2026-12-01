package org.mobileharness.app.platform

/** Home is a navigation surface, not an addition to the authorized App set. */
internal object ActionPackagePolicy {
    fun allowsHomeAction(action: String): Boolean = when (action) {
        "tap", "swipe", "launch_app", "press_key", "wait", "finish" -> true
        else -> false
    }

    fun allowsInput(
        current: String?, action: String, allowed: Set<String>, sessionAllowed: Set<String>, home: String?,
    ): Boolean {
        if (current == null) return false
        if (current == home) return action == "tap" || action == "swipe"
        return current in allowed && current in sessionAllowed
    }
}
