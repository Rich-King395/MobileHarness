package org.mobileharness.app.core

import java.math.BigDecimal
import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test

class ActionContractTest {
    private val allowed = setOf("test.target", "", " ", "\n")
    private fun core(action: PhoneAction) = ActionContract.validArguments(action) &&
        (action.name != "launch_app" || action.arguments["package_name"] in allowed)

    @Test fun sharedRulesMatchFrozenCoreAndExecutorPredicatesAcrossFieldAndTypeVariants() {
        val replacements = listOf<Any?>(null, true, false, "", " ", "\n", "0", "test.target", "other.target",
            "back", "home", "enter", "completed", "unable", 0.toByte(), 0.toShort(), 0, 0L,
            -1, 99, 100, 299, 300, 999, 1000, 2000, 2001, Int.MIN_VALUE, Int.MAX_VALUE,
            Long.MIN_VALUE, Long.MAX_VALUE, BigInteger.ZERO, BigDecimal.ZERO, 0f, 0.0, Double.NaN)
        val cases = mutableListOf<PhoneAction>()
        for (action in validActions()) {
            cases.add(action)
            cases.add(action.copy(arguments = action.arguments + ("extra" to 0)))
            for (key in action.arguments.keys) {
                cases.add(action.copy(arguments = action.arguments - key))
                for (value in replacements) cases.add(action.copy(arguments = action.arguments + (key to value)))
            }
        }
        cases.add(PhoneAction("unknown", emptyMap()))
        cases.add(PhoneAction("TAP", mapOf("x" to 0, "y" to 0)))
        cases.forEachIndexed { index, action ->
            assertEquals("Core case $index", Legacy.core(action, allowed), core(action))
            assertEquals("Executor case $index", Legacy.executor(action), ActionContract.validForExecution(action))
        }
    }

    @Test fun coordinatesAndDurationsKeepInclusiveBoundsAndIntegralJvmTypes() {
        for (value in listOf(0.toByte(), 999.toShort(), 0, 999, 0L, 999L))
            assertTrue(ActionContract.validArguments(PhoneAction("tap", mapOf("x" to value, "y" to value))))
        for (value in listOf<Any?>(-1, 1000, Long.MIN_VALUE, Long.MAX_VALUE, "0", null, false,
            0f, 0.0, BigInteger.ZERO, BigDecimal.ZERO))
            assertFalse(ActionContract.validArguments(PhoneAction("tap", mapOf("x" to value, "y" to 0))))
        for ((name, minimum) in listOf("wait" to 100, "swipe" to 100, "long_press" to 300)) {
            val base = validActions().single { it.name == name }
            for (value in listOf(minimum, 2000))
                assertTrue(ActionContract.validArguments(base.copy(arguments = base.arguments + ("duration_ms" to value))))
            for (value in listOf(minimum - 1, 2001, Int.MAX_VALUE, Long.MAX_VALUE))
                assertFalse(ActionContract.validArguments(base.copy(arguments = base.arguments + ("duration_ms" to value))))
        }
    }

    @Test fun emptyTextEnterAndFinishMeaningsAreUnchanged() {
        for (value in listOf("", " ", "\n"))
            assertTrue(ActionContract.validForExecution(PhoneAction("input_text", mapOf("text" to value))))
        for (value in listOf("back", "home", "enter"))
            assertTrue(ActionContract.validForExecution(PhoneAction("press_key", mapOf("key" to value))))
        for (outcome in listOf("completed", "unable")) {
            assertTrue(ActionContract.validForExecution(PhoneAction("finish", mapOf("outcome" to outcome, "message" to "Report"))))
            for (message in listOf("", " ", "\n"))
                assertFalse(ActionContract.validForExecution(PhoneAction("finish", mapOf("outcome" to outcome, "message" to message))))
        }
        assertFalse(ActionContract.validArguments(PhoneAction("finish", mapOf("outcome" to "success", "message" to "Report"))))
    }

    @Test fun executorNonblankLaunchGuardRemainsSeparateFromCoreAuthorization() {
        for (value in listOf("", " ", "\n")) {
            val action = PhoneAction("launch_app", mapOf("package_name" to value))
            assertTrue(ActionContract.validArguments(action))
            assertTrue(core(action)) // The deliberately unusual authorized set documents the old Core predicate.
            assertFalse(ActionContract.validForExecution(action))
        }
        val unauthorized = PhoneAction("launch_app", mapOf("package_name" to "other.target"))
        assertTrue(ActionContract.validArguments(unauthorized))
        assertTrue(ActionContract.validForExecution(unauthorized))
        assertFalse(core(unauthorized)) // Authorization is intentionally outside the pure parameter contract.
    }

    @Test fun validationDoesNotRewriteArgumentsOrCoordinates() {
        val args = mutableMapOf<String, Any?>("x" to 999L, "y" to 0.toShort())
        val before = args.toMap()
        val action = PhoneAction("tap", args)
        assertTrue(ActionContract.validArguments(action))
        assertTrue(ActionContract.validForExecution(action))
        assertEquals(before, args)
        assertTrue(args["x"] is Long)
        assertTrue(args["y"] is Short)
    }

    private fun validActions() = listOf(
        PhoneAction("tap", mapOf("x" to 0, "y" to 999)),
        PhoneAction("long_press", mapOf("x" to 0, "y" to 999, "duration_ms" to 300)),
        PhoneAction("swipe", mapOf("from_x" to 0, "from_y" to 999, "to_x" to 999, "to_y" to 0, "duration_ms" to 100)),
        PhoneAction("input_text", mapOf("text" to "")),
        PhoneAction("press_key", mapOf("key" to "enter")),
        PhoneAction("launch_app", mapOf("package_name" to "test.target")),
        PhoneAction("wait", mapOf("duration_ms" to 100)),
        PhoneAction("finish", mapOf("outcome" to "completed", "message" to "Report")),
    )

    /** Pre-refactor predicates frozen as test-only compatibility oracles; never used by production. */
    private object Legacy {
        fun core(action: PhoneAction, allowed: Set<String>): Boolean {
            val args = action.arguments
            fun keys(vararg names: String) = args.keys == names.toSet()
            fun number(name: String, min: Long, max: Long): Boolean {
                val n = args[name]
                return (n is Byte || n is Short || n is Int || n is Long) && (n as Number).toLong() in min..max
            }
            return when (action.name) {
                "tap" -> keys("x", "y") && number("x", 0, 999) && number("y", 0, 999)
                "long_press" -> keys("x", "y", "duration_ms") && number("x", 0, 999) && number("y", 0, 999) && number("duration_ms", 300, 2000)
                "swipe" -> keys("from_x", "from_y", "to_x", "to_y", "duration_ms") &&
                    listOf("from_x", "from_y", "to_x", "to_y").all { number(it, 0, 999) } && number("duration_ms", 100, 2000)
                "input_text" -> keys("text") && args["text"] is String
                "press_key" -> keys("key") && args["key"] in setOf("back", "home", "enter")
                "launch_app" -> keys("package_name") && args["package_name"] is String && args["package_name"] in allowed
                "wait" -> keys("duration_ms") && number("duration_ms", 100, 2000)
                "finish" -> keys("outcome", "message") && args["outcome"] in setOf("completed", "unable") && (args["message"] as? String)?.isNotBlank() == true
                else -> false
            }
        }

        fun executor(action: PhoneAction): Boolean {
            val required = when (action.name) {
                "tap" -> setOf("x", "y")
                "long_press" -> setOf("x", "y", "duration_ms")
                "swipe" -> setOf("from_x", "from_y", "to_x", "to_y", "duration_ms")
                "input_text" -> setOf("text")
                "press_key" -> setOf("key")
                "launch_app" -> setOf("package_name")
                "wait" -> setOf("duration_ms")
                "finish" -> setOf("outcome", "message")
                else -> return false
            }
            if (action.arguments.keys != required) return false
            fun integer(key: String): Int? {
                val long = when (val value = action.arguments[key]) {
                    is Byte -> value.toLong()
                    is Short -> value.toLong()
                    is Int -> value.toLong()
                    is Long -> value
                    else -> return null
                }
                return long.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
            }
            for (key in required.filter { it == "x" || it == "y" || it.endsWith("_x") || it.endsWith("_y") })
                if ((integer(key) ?: return false) !in 0..999) return false
            if ("duration_ms" in required && (integer("duration_ms") ?: return false) !in
                (if (action.name == "long_press") 300 else 100)..2000) return false
            if (action.name == "input_text" && action.arguments["text"] !is String) return false
            if (action.name == "press_key" && action.arguments["key"] !in setOf("back", "home", "enter")) return false
            if (action.name == "launch_app" && (action.arguments["package_name"] as? String).isNullOrBlank()) return false
            if (action.name == "finish" && (action.arguments["outcome"] !in setOf("completed", "unable") ||
                (action.arguments["message"] as? String).isNullOrBlank())) return false
            return true
        }
    }
}
