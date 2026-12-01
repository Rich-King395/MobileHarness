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
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.core.RunState
import org.mobileharness.app.model.PreparationDefaults
import org.mobileharness.app.model.PreparationMode
import org.mobileharness.app.model.QwenGateway
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.verification.PipelineClockVerification
import org.mobileharness.app.verification.PipelineScreenVerification
import org.mobileharness.app.verification.RemoteModelVerification
import java.io.File

/** Shell/DUMP-only integration checks. The only export is closed classifications and counts. */
class DebugPipelineRegressionActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var group = "STATE"
    private var detail = JSONObject()
    private lateinit var progress: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32)
            progress = TextView(this@DebugPipelineRegressionActivity).apply { textSize = 18f }
            addView(progress)
            addView(Button(this@DebugPipelineRegressionActivity).apply {
                text = "Stop verification"
                setOnClickListener { stop() }
            })
        })
        if (intent.getStringExtra("command") != "stop") start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        if (intent.getStringExtra("command") == "stop") stop() else start()
    }

    private fun stop() {
        if (job?.isActive == true) {
            HarnessAccessibilityService.instance?.controls?.stop()
            job?.cancel()
        }
    }

    private fun start() {
        if (job?.isActive == true) return
        group = intent.getStringExtra("group")?.takeIf { it in setOf("STATE", "SCREEN", "REMOTE", "CLOCK") } ?: "STATE"
        detail = JSONObject()
        write("RUNNING", "PENDING")
        job = scope.launch(Dispatchers.Default) {
            try {
                // MainActivity's onPause clears its capture guard before any verifier starts.
                withContext(Dispatchers.Main.immediate) { }
                delay(350)
                when (group) {
                    "STATE" -> {
                        val app = application as HarnessApplication
                        detail = withContext(Dispatchers.Main.immediate) {
                            val service = HarnessAccessibilityService.instance
                            val runtime = app.runtime
                            val field = runtime.javaClass.getDeclaredField("gateway").apply { isAccessible = true }
                            val actual = field.get(runtime) as QwenGateway
                            JSONObject().put("serviceConnected", service?.connected == true)
                                .put("controlsRestored", service?.controls === runtime)
                                .put("idle", runtime.snapshot.value.state in setOf(RunState.IDLE, RunState.ENDED))
                                .put("unlocked", service?.readiness?.value?.unlocked == true)
                                .put("captureDisabled", service?.captureEnabled == false)
                                .put("nativeInputIdle", service?.inputInFlight == false)
                                .put("runtimePreparationMode", actual.requestPreparationMode.name)
                                .put("contextPreparationMode", QwenGateway(applicationContext, app.profiles::keyFor).requestPreparationMode.name)
                                .put("guiConfigured", app.profiles.hasKey("gui"))
                                .put("plannerConfigured", app.profiles.hasKey("planner"))
                                .put("profileCount", app.profiles.list().size)
                        }
                        write("PASS", "STATE_SAMPLED")
                    }
                    "SCREEN" -> {
                        var final = PipelineScreenVerification.Result()
                        PipelineScreenVerification(applicationContext).run {
                            final = it; detail = closed(it); write("RUNNING", "SCREEN_IN_PROGRESS")
                        }
                        detail = closed(final)
                        write(final.status, final.code)
                    }
                    "REMOTE" -> {
                        // After rollout this same check exercises the ordinary Context constructor.
                        val verifier = RemoteModelVerification(applicationContext,
                            if (PreparationDefaults.productionMode == PreparationMode.PIPELINED) null else PreparationMode.PIPELINED)
                        val roles = linkedMapOf<String, JSONObject>()
                        verifier.runAll { role, accepted, code, _ ->
                            require(role in setOf("GUI", "PLANNER") && code.matches(Regex("[A-Z0-9_]{1,80}")))
                            roles[role] = JSONObject().put("role", role).put("accepted", accepted).put("code", code)
                            detail = JSONObject().put("roles", JSONArray(roles.values.toList()))
                            write("RUNNING", "REMOTE_IN_PROGRESS")
                        }
                        val service = HarnessAccessibilityService.instance
                        val app = application as HarnessApplication
                        val restored = withContext(Dispatchers.Main.immediate) {
                            service?.connected == true && service.controls === app.runtime && !service.captureEnabled && !service.inputInFlight
                        }
                        detail = JSONObject().put("roles", JSONArray(roles.values.toList()))
                            .put("guiAttempts", verifier.attemptCounts["GUI"] ?: 0)
                            .put("plannerAttempts", verifier.attemptCounts["PLANNER"] ?: 0)
                            .put("actions", 0).put("controlsRestored", restored).put("taskSuccessEvaluated", false)
                        val passed = roles.size == 2 && roles.values.all { it.getBoolean("accepted") } &&
                            verifier.attemptCounts["GUI"] == 1 && verifier.attemptCounts["PLANNER"] == 1 && restored
                        write(if (passed) "PASS" else "FAIL", "REMOTE_FINISHED")
                    }
                    "CLOCK" -> {
                        val verifier = PipelineClockVerification(applicationContext)
                        verifier.run { detail = closed(it); write("RUNNING", "CLOCK_IN_PROGRESS") }
                        detail = closed(verifier.latest)
                        val value = verifier.latest
                        val status = if (value.status == "PASS" && (!value.controlsRestored || !value.nativeTerminalConfirmed)) "FAIL" else value.status
                        write(status, value.code)
                    }
                }
            } catch (cancelled: CancellationException) {
                write("CANCELLED", "CANCELLED"); throw cancelled
            } catch (_: Exception) { write("FAIL", "REGRESSION_FAILURE") }
        }
    }

    private fun closed(value: Any): JSONObject = JSONObject(Gson().toJson(value))

    @Synchronized private fun write(status: String, code: String) {
        val payload = JSONObject().put("schemaVersion", "0.9.2").put("group", group)
            .put("status", status).put("code", code).put("testedMode", "PIPELINED")
            .put("productionMode", PreparationDefaults.productionMode.name).put("detail", detail)
        val file = AtomicFile(File(noBackupFilesDir, "pipeline-regression-verification.json"))
        val stream = file.startWrite()
        try { stream.write(payload.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (failure: Exception) { file.failWrite(stream); throw failure }
        runOnUiThread { progress.text = "$group: $status ($code)" }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
