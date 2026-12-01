package org.mobileharness.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.AtomicFile
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.gson.Gson
import kotlinx.coroutines.*
import org.json.JSONObject
import org.mobileharness.app.core.RunState
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PngEncodingDefaults
import org.mobileharness.app.verification.CaptureCancellationVerification
import org.mobileharness.app.verification.DeviceVerification
import org.mobileharness.app.verification.FastCaptureCancellationVerification
import org.mobileharness.app.verification.FastPngVerification
import org.mobileharness.app.verification.OverlayExclusionVerification
import org.mobileharness.app.verification.SyntheticP3BaselineVerification
import java.io.File

/** DUMP-only functional tests of synthetic pixels. Not a performance or real-model entry. */
class DebugFastPngVerificationActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var group = "CODEC"
    private var resumed = false
    private var reportFileName = "fast-png-verification.json"
    private var detail = JSONObject()
    private lateinit var label: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32)
            label = TextView(this@DebugFastPngVerificationActivity).apply { textSize = 18f; text = "PNG functional verification" }
            addView(label)
            addView(Button(this@DebugFastPngVerificationActivity).apply {
                text = "Stop verification"; setOnClickListener { job?.cancel() }
            })
        })
        if (intent.getStringExtra("command") != "stop") start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        if (intent.getStringExtra("command") == "stop") job?.cancel()
        else if (job?.isCompleted != false) start()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    private fun start() {
        // Cancellation may still own a native encoder or a NonCancellable cleanup block.
        // Keep group/detail and the stop handle stable until the previous job actually retires.
        if (job?.isCompleted == false) return
        group = intent.getStringExtra("group")?.takeIf { it in setOf("P3_BASELINE", "CODEC", "CAPTURE_A", "CAPTURE_B", "OVERLAY") } ?: "CODEC"
        reportFileName = if (group == "OVERLAY") "fast-png-overlay-diagnostic-v2.json" else "fast-png-verification.json"
        detail = JSONObject()
        write("RUNNING", "PENDING")
        job = scope.launch(Dispatchers.Default) {
            var codecGuard = false
            try {
                if (group == "CODEC" || group == "P3_BASELINE") {
                    if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
                        write("BLOCKED", "VERIFICATION_ALREADY_RUNNING"); return@launch
                    }
                    codecGuard = true
                    val ready = withContext(Dispatchers.Main.immediate) {
                        val application = application as HarnessApplication
                        val phone = HarnessAccessibilityService.instance
                        application.runtime.snapshot.value.state in setOf(RunState.IDLE, RunState.ENDED) &&
                            phone?.inputInFlight != true && phone?.captureEnabled != true
                    }
                    if (!ready) { write("BLOCKED", "SERVICE_NOT_IDLE"); return@launch }
                    detail = if (group == "P3_BASELINE") SyntheticP3BaselineVerification().run()
                        else FastPngVerification(applicationContext).run()
                    write(detail.getString("status"), detail.getString("code"))
                } else if (group == "CAPTURE_A") {
                    CaptureCancellationVerification(applicationContext).run { result ->
                        detail = JSONObject(Gson().toJson(result))
                        write(result.status, result.code)
                    }
                } else if (group == "OVERLAY") {
                    val foreground = withContext(Dispatchers.Main.immediate) {
                        withTimeoutOrNull(2_000) {
                            while (!resumed || !hasWindowFocus()) {
                                if (isFinishing || isDestroyed) return@withTimeoutOrNull false
                                delay(25)
                            }
                            true
                        } == true
                    }
                    if (!foreground) {
                        detail = JSONObject().put("stage", "OWN_FOREGROUND").put("exceptionType", "NONE")
                        write("BLOCKED", "ACTIVITY_NOT_FOREGROUND")
                        return@launch
                    }
                    OverlayExclusionVerification(applicationContext).run { result ->
                        detail = JSONObject(Gson().toJson(result))
                        write(result.status, result.code)
                    }
                } else {
                    FastCaptureCancellationVerification(applicationContext).run { result ->
                        detail = JSONObject(Gson().toJson(result))
                        write(result.status, result.code)
                    }
                }
            } catch (cancelled: CancellationException) {
                if (detail.optString("status") in setOf("PASS", "FAIL", "BLOCKED", "UNCERTAIN", "CANCELLED")) {
                    write(detail.getString("status"), detail.getString("code"))
                } else write("CANCELLED", "CANCELLED")
            } catch (_: Exception) { write("FAIL", "VERIFICATION_FAILURE") }
            finally { if (codecGuard) DeviceVerification.RUNNING.set(false) }
        }
    }

    @Synchronized private fun write(status: String, code: String) {
        val value = JSONObject().put("version", FastPngVerification.VERSION)
            .put("group", group).put("status", status).put("code", code)
            .put("default_encoder", PngEncodingDefaults.productionMode.name)
            .put("performance_trial", false).put("cloud_model_calls", 0)
            .put("pixels_persisted", false).put("detail", detail)
        val file = AtomicFile(File(noBackupFilesDir, reportFileName))
        val stream = file.startWrite()
        try { stream.write(value.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (_: Exception) { file.failWrite(stream) }
        runOnUiThread { label.text = "PNG functional · $group\n$status · $code" }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
