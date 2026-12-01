package org.mobileharness.app

import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/** Opt-in diagnostic input only. Neither package names nor device serials enter result projections. */
internal class MeasurementDeviceConfig private constructor(
    val slot: String,
    val width: Int,
    val height: Int,
    val colors: List<String>,
    val profileSha256: String,
    val targetPackage: String,
) {
    fun acceptsGeometry(actualWidth: Int, actualHeight: Int) = actualWidth == width && actualHeight == height
    fun acceptsSource(actualWidth: Int, actualHeight: Int, color: String) = acceptsGeometry(actualWidth, actualHeight) && color in colors

    fun projection(): Map<String, Any> = linkedMapOf("version" to VERSION, "slot" to slot,
        "width" to width, "height" to height, "colors" to colors, "profile_sha256" to profileSha256)

    fun appendTo(output: JSONObject) {
        output.put("_device_config", JSONObject().put("version", VERSION).put("slot", slot)
            .put("width", width).put("height", height).put("colors", JSONArray(colors)).put("profile_sha256", profileSha256))
    }

    companion object {
        const val VERSION = "0.13.0-DEVICE-PROFILE"
        private val KEYS = setOf("measure_profile", "measure_slot", "measure_width", "measure_height",
            "measure_colors", "measure_digest", "measure_package")
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        private val DIGEST = Regex("[0-9a-f]{64}")

        /** Unknown measure_* values and partial/type-confused configurations fail before ownership. */
        fun parse(values: Map<String, Any?>): MeasurementDeviceConfig? {
            if (values.isEmpty()) return null
            require(values.keys == KEYS)
            require(values["measure_profile"] == VERSION)
            val slot = values["measure_slot"] as? String ?: throw IllegalArgumentException()
            require(slot in setOf("D1", "D2", "D3", "D4"))
            val width = values["measure_width"] as? Int ?: throw IllegalArgumentException()
            val height = values["measure_height"] as? Int ?: throw IllegalArgumentException()
            require(width in 1..4096 && height in 1..4096 && width.toLong() * height * 4L <= 40L * 1024 * 1024)
            val colors = when (values["measure_colors"]) {
                "SRGB" -> listOf("SRGB")
                "DISPLAY_P3" -> listOf("DISPLAY_P3")
                "SRGB,DISPLAY_P3" -> listOf("SRGB", "DISPLAY_P3")
                else -> throw IllegalArgumentException()
            }
            val digest = values["measure_digest"] as? String ?: throw IllegalArgumentException()
            require(DIGEST.matches(digest))
            val pkg = values["measure_package"] as? String ?: throw IllegalArgumentException()
            require(pkg.length <= 255 && PACKAGE.matches(pkg))
            require(pkg != "org.mobileharness.app" && !pkg.startsWith("org.mobileharness.app.") && pkg != "org.mobileharness.fixture")
            return MeasurementDeviceConfig(slot, width, height, colors, digest, pkg)
        }

        @Suppress("DEPRECATION")
        fun from(intent: Intent): MeasurementDeviceConfig? {
            val extras = intent.extras ?: return null
            val values = extras.keySet().filter { it.startsWith("measure_") }.associateWith { extras.get(it) }
            return parse(values)
        }
    }
}
