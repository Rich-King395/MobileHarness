package org.mobileharness.app.measurement

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.HarnessApplication
import org.mobileharness.app.R
import org.mobileharness.app.core.RunState
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PngEncodingMode
import org.mobileharness.app.ui.AppLanguage

/** Private, deployment-only setup surface. Real tasks continue through the ordinary task UI. */
class DeploymentMeasurementActivity : ComponentActivity() {
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private val controller get() = DeploymentMeasurementController.get(application as HarnessApplication)
    private val localized get() = AppLanguage.context(this)
    private lateinit var slot: Spinner
    private lateinit var encoder: Spinner
    private lateinit var mode: Spinner
    private lateinit var status: TextView
    private lateinit var arm: Button
    private lateinit var finishMeasurement: Button
    private lateinit var export: Button
    private lateinit var calibrate: Button
    private lateinit var calibrateSupplement: Button
    private lateinit var exportCalibration: Button
    private lateinit var calibrationStatus: TextView
    private var pendingExport: PendingExport? = null
    private var exportBusy = false
    private var calibrationJob: Job? = null
    private var calibrationRunning = false
    private var calibrationJson: String? = null
    private var calibrationFilename = "MobileHarness-calibration.json"
    private var calibrationStatusResource = R.string.deployment_calibration_note
    private var resumed = false

    private val exportLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val report = pendingExport
        pendingExport = null
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) {
            refresh()
            return@registerForActivityResult
        }
        if (report == null || uri.scheme != "content") {
            toast(R.string.deployment_export_failed)
            refresh()
            return@registerForActivityResult
        }
        exportBusy = true
        refresh()
        activityScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = report.json.toByteArray(Charsets.UTF_8)
                    try {
                        check(bytes.size <= MAX_EXPORT_BYTES)
                        applicationContext.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                            ?: error("EXPORT_UNAVAILABLE")
                    } finally { bytes.fill(0) }
                }.isSuccess
            }
            exportBusy = false
            if (saved && report.kind == ExportKind.MEASUREMENT) controller.exportCompleted()
            toast(if (saved) R.string.deployment_export_saved else R.string.deployment_export_failed)
            refresh()
        }
    }

    private val refreshTask = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED) { finish(); return }
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            setBackgroundColor(Color.WHITE)
        }
        fun label(resource: Int, size: Float = 14f) = TextView(this).apply {
            text = localized.getString(resource); textSize = size; setTextColor(Color.BLACK)
        }
        content.addView(label(R.string.deployment_title, 22f))
        val note = label(R.string.deployment_note).apply { setPadding(0, dp(12), 0, dp(20)) }
        content.addView(note)
        content.addView(label(R.string.deployment_slot))
        slot = Spinner(this).apply {
            adapter = ArrayAdapter(this@DeploymentMeasurementActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("D1", "D2", "D3", "D4"))
        }
        content.addView(slot, LinearLayout.LayoutParams(-1, dp(52)))
        content.addView(label(R.string.deployment_encoder))
        encoder = Spinner(this).apply {
            adapter = ArrayAdapter(this@DeploymentMeasurementActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf(localized.getString(R.string.deployment_encoder_system), localized.getString(R.string.deployment_encoder_fast)))
            setSelection(if (DeploymentRuntimeSelection.currentPngMode == PngEncodingMode.FAST_LOSSLESS) 1 else 0)
        }
        content.addView(encoder, LinearLayout.LayoutParams(-1, dp(52)))
        content.addView(label(R.string.deployment_mode))
        mode = Spinner(this).apply {
            adapter = ArrayAdapter(this@DeploymentMeasurementActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf(localized.getString(R.string.deployment_resource_mode), localized.getString(R.string.deployment_handoff_mode),
                    localized.getString(R.string.deployment_idle_mode), localized.getString(R.string.deployment_recovery_mode)))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    note.text = localized.getString(if (position == 2) R.string.deployment_idle_note else R.string.deployment_note)
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        content.addView(mode, LinearLayout.LayoutParams(-1, dp(52)))
        status = TextView(this).apply { textSize = 14f; setTextColor(Color.DKGRAY); setPadding(0, dp(16), 0, dp(16)) }
        content.addView(status)
        fun button(resource: Int, action: () -> Unit) = Button(this).apply {
            text = localized.getString(resource)
            setTextColor(Color.rgb(22, 89, 147))
            setOnClickListener { action() }
        }.also { content.addView(it, LinearLayout.LayoutParams(-1, dp(52))) }
        arm = button(R.string.deployment_arm) { armMeasurement() }
        finishMeasurement = button(R.string.deployment_finish) { controller.finish(); refresh() }
        export = button(R.string.deployment_export) { exportReport() }
        calibrationStatus = label(R.string.deployment_calibration_note).apply { setPadding(0, dp(20), 0, dp(8)) }
        content.addView(calibrationStatus)
        calibrate = button(R.string.deployment_calibration_run) { runCalibration() }
        calibrateSupplement = button(R.string.deployment_supplement_calibration_run) { runSupplementCalibration() }
        exportCalibration = button(R.string.deployment_calibration_export) {
            calibrationJson?.let { exportJson(it, ExportKind.CALIBRATION) }
        }
        button(R.string.deployment_back) { finish() }
        val scroll = ScrollView(this).apply { addView(content); isFillViewport = true }
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
        scroll.requestApplyInsets()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (!BuildConfig.DEPLOYMENT_MEASUREMENT_ENABLED) return
        resumed = true
        HarnessAccessibilityService.sensitivePageVisible = true
        val app = application as HarnessApplication
        val state = app.runtime.snapshot.value
        if (state.state in setOf(RunState.AUTO, RunState.PREPARING, RunState.CHECKING)) {
            if (!state.handoffUsed) app.runtime.takeover() else app.runtime.stop()
        }
        handler.post(refreshTask)
    }

    override fun onPause() {
        resumed = false
        calibrationJob?.cancel()
        handler.removeCallbacks(refreshTask)
        HarnessAccessibilityService.sensitivePageVisible = false
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshTask)
        calibrationJob?.cancel()
        pendingExport = null
        calibrationJson = null
        activityScope.cancel()
        super.onDestroy()
    }

    private fun refresh() {
        if (!::status.isInitialized || isFinishing) return
        val busy = exportBusy || pendingExport != null || calibrationRunning
        val ready = controller.canArm() && !busy
        slot.isEnabled = ready
        encoder.isEnabled = ready
        mode.isEnabled = ready
        arm.isEnabled = ready
        finishMeasurement.isEnabled = !controller.canArm() && !busy
        export.isEnabled = !busy && controller.summaryJson() != null
        calibrate.isEnabled = resumed && ready && DeploymentObserverCalibration(application as HarnessApplication).canRun()
        calibrateSupplement.isEnabled = resumed && ready && DeploymentSupplementCalibration(application as HarnessApplication).canRun()
        exportCalibration.isEnabled = !busy && calibrationJson != null
        calibrationStatus.text = localized.getString(calibrationStatusResource)
        status.text = controller.statusText()
    }

    private fun armMeasurement() {
        if (!resumed || calibrationRunning || exportBusy || pendingExport != null || !controller.canArm()) {
            toast(R.string.deployment_unavailable)
            refresh()
            return
        }
        val app = application as HarnessApplication
        val selectedPng = if (encoder.selectedItemPosition == 1) PngEncodingMode.FAST_LOSSLESS else PngEncodingMode.SYSTEM_BASELINE
        val selectedMode = when (mode.selectedItemPosition) {
            0 -> "RESOURCE"
            1 -> "HANDOFF"
            2 -> "IDLE"
            3 -> "RECOVERY_PREFIX"
            else -> return
        }
        val previousPng = DeploymentRuntimeSelection.currentPngMode
        if (!DeploymentRuntimeSelection.install(app, selectedPng)) {
            toast(R.string.deployment_unavailable)
            refresh()
            return
        }
        if (controller.arm(slot.selectedItem.toString(), selectedMode)) {
            if (selectedMode == "IDLE") {
                // Preparation only: the controller's settling interval starts after this page leaves.
                val opened = runCatching {
                    startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess
                if (!opened) {
                    controller.finish()
                    toast(R.string.deployment_unavailable)
                }
            }
            finish()
        } else {
            // A rejected arm must not leave a different encoder selected for an ordinary task.
            DeploymentRuntimeSelection.install(app, previousPng)
            toast(R.string.deployment_unavailable)
            refresh()
        }
    }

    private fun exportReport() {
        val report = controller.summaryJson() ?: return
        exportJson(report, ExportKind.MEASUREMENT)
    }

    private fun exportJson(report: String, kind: ExportKind) {
        if (exportBusy || pendingExport != null || calibrationRunning) return
        if (report.toByteArray(Charsets.UTF_8).size > MAX_EXPORT_BYTES) { toast(R.string.deployment_export_failed); return }
        pendingExport = PendingExport(report, kind)
        refresh()
        try {
            exportLauncher.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, if (kind == ExportKind.CALIBRATION) calibrationFilename else "MobileHarness-deployment.json")
            })
        } catch (_: Exception) {
            pendingExport = null
            toast(R.string.deployment_export_failed)
            refresh()
        }
    }

    /** Component-only calibration never submits a task or arms a real-task measurement. */
    private fun runCalibration() {
        val calibration = DeploymentObserverCalibration(application as HarnessApplication)
        if (!resumed || calibrationRunning || exportBusy || pendingExport != null || !controller.canArm() || !calibration.canRun()) return
        calibrationRunning = true
        calibrationStatusResource = R.string.deployment_calibration_running
        refresh()
        calibrationJob = activityScope.launch {
            try {
                val report = calibration.run()
                val json = report.toJson()
                check(json.toByteArray(Charsets.UTF_8).size <= MAX_EXPORT_BYTES)
                calibrationJson = json
                calibrationFilename = "MobileHarness-calibration.json"
                calibrationStatusResource = R.string.deployment_calibration_ready
            } catch (cancelled: CancellationException) {
                calibrationStatusResource = R.string.deployment_calibration_cancelled
                throw cancelled
            } catch (_: Exception) {
                calibrationStatusResource = R.string.deployment_calibration_failed
            } finally {
                calibrationRunning = false
                refresh()
            }
        }
    }

    /** Only closed numerical streams; neither tasks nor model calls are submitted. */
    private fun runSupplementCalibration() {
        val calibration = DeploymentSupplementCalibration(application as HarnessApplication)
        if (!resumed || calibrationRunning || exportBusy || pendingExport != null || !controller.canArm() || !calibration.canRun()) return
        calibrationRunning = true
        calibrationStatusResource = R.string.deployment_calibration_running
        refresh()
        calibrationJob = activityScope.launch {
            try {
                val json = calibration.run().toJson()
                check(json.toByteArray(Charsets.UTF_8).size <= MAX_EXPORT_BYTES)
                calibrationJson = json
                calibrationFilename = "MobileHarness-supplement-calibration.json"
                calibrationStatusResource = R.string.deployment_calibration_ready
            } catch (cancelled: CancellationException) {
                calibrationStatusResource = R.string.deployment_calibration_cancelled
                throw cancelled
            } catch (_: Exception) {
                calibrationStatusResource = R.string.deployment_calibration_failed
            } finally {
                calibrationRunning = false
                refresh()
            }
        }
    }

    private fun toast(resource: Int) = Toast.makeText(this, localized.getString(resource), Toast.LENGTH_SHORT).show()
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    private enum class ExportKind { MEASUREMENT, CALIBRATION }
    private data class PendingExport(val json: String, val kind: ExportKind)

    companion object { private const val MAX_EXPORT_BYTES = DeploymentReportCodec.MAX_BYTES }
}
