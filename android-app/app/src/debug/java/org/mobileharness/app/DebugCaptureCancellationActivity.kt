package org.mobileharness.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.verification.CaptureCancellationVerification
import java.io.File

/** DUMP-only in-process regression entry; persists closed booleans/counts, never pixels. */
class DebugCaptureCancellationActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private lateinit var progress: TextView
    private var started = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 100, 40, 50) }
        progress = TextView(this).apply { textSize = 18f; text = "Capture regression · synthetic fixture only" }
        column.addView(progress)
        column.addView(Button(this).apply {
            text = "Stop verification"
            setOnClickListener {
                job?.cancel()
            }
        })
        setContentView(column)
        if (intent.getStringExtra("command") == "stop") {
            started = SystemClock.elapsedRealtime()
            write(CaptureCancellationVerification.Result(status = "CANCELLED", code = "NO_ACTIVE_VERIFICATION"))
        } else runVerification()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getStringExtra("command") == "stop") {
            job?.cancel()
            return
        }
        if (job?.isActive != true) runVerification()
    }

    private fun runVerification() {
        if (job?.isActive == true) return
        started = SystemClock.elapsedRealtime()
        job = scope.launch(Dispatchers.Default) {
            CaptureCancellationVerification(applicationContext).run(::write)
        }
    }

    @Synchronized private fun write(value: CaptureCancellationVerification.Result) {
        val payload = JSONObject().put("schema_version", "0.6.0").put("status", value.status).put("code", value.code)
            .put("elapsed_ms", SystemClock.elapsedRealtime() - started)
            .put("scope", "REAL_CAPTURE_SYNTHETIC_FIXTURE_FUNCTIONAL_ONLY")
            .put("cloud_model_calls", 0).put("native_input_calls", 0).put("pixels_persisted", false)
            .put("callback_barrier_is_performance_measurement", false)
            .put("cases", JSONArray().apply { value.cases.forEach { c ->
                put(JSONObject().put("id", c.id).put("status", c.status).put("code", c.code)
                    .put("captures_started", c.capturesStarted).put("capture_calls_returned", c.captureCallsReturned)
                    .put("controlled_cancellations", c.controlledCancellations).put("captures_released", c.capturesReleased)
                    .put("rejected_encodings", c.rejectedEncodings).put("native_false_cancellations", c.nativeFalseCancellations)
                    .put("controlled_exception_cancellations", c.controlledExceptionCancellations)
                    .put("normal_frames_verified", c.normalFramesVerified).put("png_bytes_equal", c.pngBytesEqual)
                    .put("png_dimensions_equal", c.pngDimensionsEqual).put("png_pixels_equal", c.pngPixelsEqual)
                    .put("png_source_pixels_equal", c.pngSourcePixelsEqual).put("callback_barrier_reached", c.callbackBarrierReached)
                    .put("callback_barrier_timed_out", c.callbackBarrierTimedOut).put("manual_reached", c.manualReached)
                    .put("manual_no_observation", c.manualNoObservation).put("stale_not_delivered", c.staleNotDelivered)
                    .put("fresh_frame_after_return", c.freshFrameAfterReturn).put("budget_preserved", c.budgetPreserved)
                    .put("overlapping_return_verified", c.overlappingReturnVerified)
                    .put("planner_bounded", c.plannerBounded).put("no_native_input", c.noNativeInput)
                    .put("controls_restored", c.controlsRestored))
            } })
        val file = AtomicFile(File(noBackupFilesDir, "capture-cancellation-verification.json"))
        val stream = file.startWrite()
        try { stream.write(payload.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (_: Exception) { file.failWrite(stream) }
        runOnUiThread { progress.text = "Capture regression · ${value.status} · ${value.code}" }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
