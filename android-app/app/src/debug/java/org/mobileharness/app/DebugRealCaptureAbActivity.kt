package org.mobileharness.app

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import org.mobileharness.app.core.*
import org.mobileharness.app.platform.ForegroundStabilityGate
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.platform.PlatformDiagnosticObserver
import org.mobileharness.app.storage.AuthorizedAppsStore
import org.mobileharness.app.verification.DeviceVerification
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.ArrayDeque
import java.util.Locale

/** DUMP-only bridge. Binder transfers a capability FD; pixels remain in an on-device RAM channel. */
class DebugRealCaptureAbActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    @Volatile private var channel: ParcelFileDescriptor? = null
    private var selected: CaptureApp? = null
    private var deviceConfig: MeasurementDeviceConfig? = null
    @Volatile private var profileSourcesSeen = 0
    @Volatile private var profileSourceInvalid = false
    private val targetPackage: String get() = deviceConfig?.targetPackage ?: checkNotNull(selected).pkg
    private var controls: CaptureControls? = null
    private lateinit var label: TextView
    private var frames = 0
    private var inputBytes = 0L
    private var cleared = false
    private var restored = false
    private var cleanupUncertain = false
    private var contentReadiness = "NOT_CHECKED"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32)
            label = TextView(this@DebugRealCaptureAbActivity).apply { textSize = 18f; text = "Real screenshot A/B capture" }
            addView(label)
            addView(Button(this@DebugRealCaptureAbActivity).apply { text = "Stop measurement"; setOnClickListener { stop() } })
        })
        if (intent.getStringExtra("command") != "stop") start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        when (intent.getStringExtra("command")) {
            "stop" -> stop()
            "static" -> Unit
            else -> if (job?.isCompleted != false) start()
        }
    }

    private fun stop() {
        controls?.stop()
        closeChannel()
        job?.cancel()
    }

    private fun start() {
        if (job?.isCompleted == false || cleanupUncertain) return
        selected = CaptureApp.entries.firstOrNull { it.name == intent.getStringExtra("app") }
        val app = selected ?: return
        frames = 0; inputBytes = 0; cleared = false; restored = false; contentReadiness = "NOT_CHECKED"
        deviceConfig = null
        profileSourcesSeen = 0; profileSourceInvalid = false
        try { deviceConfig = MeasurementDeviceConfig.from(intent) }
        catch (_: Exception) { write("FAIL", "STOPPED", "INVALID_APP"); return }
        write("RUNNING", "STARTING", "PENDING")
        job = scope.launch(Dispatchers.Default) { capture(app) }
    }

    private suspend fun capture(app: CaptureApp) {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            write("BLOCKED", "STOPPED", "VERIFICATION_ALREADY_RUNNING"); return
        }
        val pngs = mutableListOf<ScreenFrame>()
        var real: HarnessAccessibilityService? = null
        var previous: RuntimeControls? = null
        var owned: CaptureControls? = null
        var acquired = false
        var profileObserver: PlatformDiagnosticObserver? = null
        var status = "FAIL"
        var code = "CAPTURE_FAILED"
        try {
            val application = application as HarnessApplication
            if (targetPackage !in withContext(Dispatchers.IO) { AuthorizedAppsStore(application).load() }) fail("APP_NOT_AUTHORIZED")
            val service = withContext(Dispatchers.Main.immediate) {
                val value = HarnessAccessibilityService.instance?.takeIf { it.connected } ?: fail("SERVICE_UNAVAILABLE")
                if (value.controls !== application.runtime || application.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || value.inputInFlight) fail("SERVICE_NOT_IDLE")
                if (!value.readiness.value.unlocked) fail("DEVICE_LOCKED")
                if (value.competingServiceEnabled) fail("COMPETING_SERVICE")
                if (value.diagnosticObserver != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
                if (!value.overlayStopAvailable && !value.notificationControlAvailable) fail("STOP_ENTRY_UNAVAILABLE")
                value
            }
            real = service
            val temporary = CaptureControls(service) { closeChannel(); job?.cancel() }
            owned = temporary
            withContext(Dispatchers.Main.immediate) {
                if (HarnessAccessibilityService.instance !== service || !service.connected || service.controls !== application.runtime ||
                    application.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || service.inputInFlight) fail("SERVICE_NOT_IDLE")
                previous = service.controls
                service.controls = temporary
                acquired = true
                controls = temporary
                service.setCaptureEnabled(false)
                deviceConfig?.let { config ->
                    val observer = object : PlatformDiagnosticObserver {
                        override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
                            if (service.diagnosticObserver !== this || !temporary.owns()) return
                            val color = when {
                                source.colorSpace?.isSrgb == true -> "SRGB"
                                source.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> "DISPLAY_P3"
                                else -> "OTHER"
                            }
                            profileSourcesSeen++
                            if (!config.acceptsSource(source.width, source.height, color)) profileSourceInvalid = true
                        }
                    }
                    profileObserver = observer
                    service.diagnosticObserver = observer
                }
                // Fixed diagnostic scope only; saved authorization is never changed.
                service.configureSession(SessionOptions("Read-only real capture diagnostic", targetPackage, setOf(targetPackage), false, 1,
                    ModelProfile(apiKey = "unused"), ModelProfile(apiKey = "unused")))
                service.showState(temporary.snapshot.value)
                val launch = app.launch(packageManager, targetPackage) ?: fail("APP_NOT_INSTALLED")
                startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            withContext(Dispatchers.Main.immediate) {
                val stable = ForegroundStabilityGate()
                withTimeoutOrNull(10_000) {
                    while (true) {
                        temporary.requireOwner()
                        if (!service.readiness.value.unlocked) fail("DEVICE_LOCKED")
                        if (stable.sample(service.isInitialAppForeground(targetPackage), SystemClock.uptimeMillis())) break
                        delay(100)
                    }
                    true
                } ?: fail("APP_NOT_READY")
            }
            // Planned settling, not a screenshot/model retry. Public pages may contain dynamic imagery.
            delay(if (app in setOf(CaptureApp.YOUTUBE, CaptureApp.WIKIPEDIA)) 5_000 else 800)
            contentReadiness = withContext(Dispatchers.Main.immediate) { contentState(temporary, app) }
            write("RUNNING", "CAPTURING", "PENDING")
            repeat(2) { index ->
                if (index > 0) delay(500)
                val frame = withContext(Dispatchers.Main.immediate) {
                    temporary.requireOwner()
                    service.setCaptureEnabled(true)
                    try { service.observe() }
                    finally { if (temporary.owns()) service.setCaptureEnabled(false) }
                }
                pngs.add(frame)
                frames = pngs.size
                inputBytes += frame.png.size
                if (frame.png.size !in 1..MAX_PNG || inputBytes > MAX_PNG * 2L || frame.width !in 1..4096 || frame.height !in 1..4096) fail("CAPTURE_FAILED")
                if (deviceConfig?.acceptsGeometry(frame.width, frame.height) == false) fail("CAPTURE_FAILED")
                if (deviceConfig != null && (profileSourceInvalid || profileSourcesSeen != index + 1)) fail("CAPTURE_FAILED")
                temporary.requireOwnerOnMain()
            }
            withContext(Dispatchers.Main.immediate) {
                temporary.requireOwner()
                service.setCaptureEnabled(false)
                service.configureSession(null)
                // Return to a static page before IPC; target Apps cease foreground animation.
                startActivity(Intent(this@DebugRealCaptureAbActivity, DebugRealCaptureAbActivity::class.java)
                    .putExtra("command", "static").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
            write("RUNNING", "CONNECTING", "PENDING")
            withContext(Dispatchers.IO) {
                val provider = packageManager.resolveContentProvider(AUTHORITY, 0) ?: fail("SOCKET_PEER_REJECTED")
                val expected = packageManager.getApplicationInfo(MEASUREMENT, 0).uid
                if (provider.packageName != MEASUREMENT || provider.applicationInfo.uid != expected ||
                    packageManager.checkSignatures(packageName, MEASUREMENT) != PackageManager.SIGNATURE_MATCH) fail("SOCKET_PEER_REJECTED")
                val bundle = contentResolver.call(Uri.parse("content://$AUTHORITY"), "open", app.name, null) ?: fail("SOCKET_FAILED")
                @Suppress("DEPRECATION")
                val client = bundle.getParcelable<ParcelFileDescriptor>("channel") ?: fail("SOCKET_FAILED")
                if (bundle.keySet() != setOf("channel")) { client.close(); fail("SOCKET_PEER_REJECTED") }
                channel = client
                var outputFd: ParcelFileDescriptor? = null
                try {
                    val writerFd = ParcelFileDescriptor.dup(client.fileDescriptor)
                    outputFd = writerFd
                    val output = DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(writerFd))
                    val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(client))
                    output.writeInt(MAGIC); output.writeUTF(app.name); output.writeInt(2)
                    for (frame in pngs) {
                        currentCoroutineContext().ensureActive()
                        output.writeInt(frame.width); output.writeInt(frame.height); output.writeInt(frame.png.size)
                        output.write(frame.png)
                    }
                    output.flush()
                    if (input.readInt() != 1) fail("INVALID_ACK")
                    // The server owns independent arrays. No producer PNG survives into the measurement window.
                    pngs.forEach { it.png.fill(0) }; pngs.clear(); cleared = true
                    output.writeInt(2); output.flush()
                    write("RUNNING", "INPUT_READY", "OK")
                    if (input.readInt() != 3) fail("SERVER_FAILED")
                } finally {
                    runCatching { Os.shutdown(client.fileDescriptor, OsConstants.SHUT_RDWR) }
                    runCatching { outputFd?.close() }; runCatching { client.close() }
                    if (channel === client) channel = null
                }
            }
            status = "PASS"; code = "OK"
        } catch (cancelled: CancellationException) {
            status = "CANCELLED"; code = "CANCELLED"
        } catch (failure: CaptureFailure) {
            code = failure.code
            status = if (code in BLOCKED) "BLOCKED" else "FAIL"
        } catch (_: RunFailure) { status = "FAIL"; code = "CAPTURE_FAILED" }
        catch (_: Exception) { status = "FAIL"; code = "SOCKET_FAILED" }
        finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                closeChannel()
                pngs.forEach { it.png.fill(0) }; pngs.clear(); cleared = true
                val service = real
                if (service != null && owned?.owns() == true) {
                    service.setCaptureEnabled(false)
                    service.configureSession(null)
                    if (!service.inputInFlight) {
                        if (profileObserver != null && service.diagnosticObserver === profileObserver) service.diagnosticObserver = null
                        service.controls = previous
                        previous?.let { service.showState(it.snapshot.value) }
                        restored = service.controls === previous && (profileObserver == null || service.diagnosticObserver == null)
                    }
                } else if (service != null && previous != null && service.controls === previous && !service.inputInFlight)
                    restored = profileObserver == null || service.diagnosticObserver == null
                if (acquired && !restored) { cleanupUncertain = true; status = "UNCERTAIN"; code = "CLEANUP_UNCONFIRMED" }
                controls = null
                if (restored || !acquired) DeviceVerification.RUNNING.set(false)
                write(status, if (status == "PASS") "DONE" else "STOPPED", code)
            }
        }
    }

    @Synchronized private fun write(status: String, stage: String, code: String) {
        val payload = JSONObject().put("version", "0.9.3-REAL").put("app", selected?.name ?: "YOUTUBE")
            .put("status", status).put("stage", stage).put("code", code).put("frames", frames)
            .put("input_png_bytes", inputBytes).put("source_cleared", cleared).put("controls_restored", restored)
            .put("content_readiness", contentReadiness)
        deviceConfig?.appendTo(payload)
        val file = AtomicFile(File(noBackupFilesDir, "real-capture-ab-capture.json"))
        val stream = file.startWrite()
        try { stream.write(payload.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (_: Exception) { file.failWrite(stream) }
        runOnUiThread { label.text = "Real screenshot A/B: ${selected?.name}\n$stage · $status" }
    }

    /** Closed local readiness evidence; no node/text is retained or exported, and no page is reselected. */
    private fun contentState(owner: CaptureControls, app: CaptureApp): String {
        owner.requireOwner()
        val root = owner.real.rootInActiveWindow ?: return "UNCONFIRMED"
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        var expected = false
        var longLabels = 0
        var digits = 0
        var blocked = false
        try {
            if (root.packageName?.toString() != targetPackage) return "UNCONFIRMED"
            pending.add(root)
            var count = 0
            while (pending.isNotEmpty()) {
                val node = pending.removeLast()
                try {
                    if (++count > 2048) break
                    if (!node.isVisibleToUser || node.packageName?.toString() != targetPackage) continue
                    for (label in listOf(node.text, node.contentDescription)) {
                        val text = label?.toString()?.lowercase(Locale.ROOT).orEmpty()
                        if (text.length > 35) longLabels++
                        if (text.length == 1 && text[0] in '0'..'9') digits++
                        if (listOf("you're offline", "connect to the internet", "no internet", "无法连接", "检查网络").any(text::contains)) blocked = true
                        expected = expected || when (app) {
                            CaptureApp.YOUTUBE -> "nature documentary" in text
                            CaptureApp.WIKIPEDIA -> "android" in text
                            CaptureApp.CLOCK -> "stopwatch" in text || "秒表" in text || "clock" == text || "时钟" == text
                            CaptureApp.CALCULATOR -> false
                        }
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
                } finally { if (node !== root) node.recycle() }
            }
            val loaded = when (app) {
                CaptureApp.YOUTUBE -> expected && longLabels >= 2
                CaptureApp.WIKIPEDIA -> expected && longLabels >= 1
                CaptureApp.CLOCK -> expected
                CaptureApp.CALCULATOR -> digits >= 8
            }
            return if (blocked) "BLOCKED_PAGE" else if (loaded) "EXPECTED_CONTENT" else "UNCONFIRMED"
        } finally {
            while (pending.isNotEmpty()) pending.removeLast().let { if (it !== root) it.recycle() }
            root.recycle()
        }
    }

    private class CaptureControls(val real: HarnessAccessibilityService, private val abort: () -> Unit) : RuntimeControls {
        private val state = MutableStateFlow(RunSnapshot(state = RunState.PREPARING, message = "Real screenshot A/B measurement"))
        override val snapshot: StateFlow<RunSnapshot> = state
        private val stopped = AtomicBoolean()
        fun owns() = HarnessAccessibilityService.instance === real && real.connected && real.controls === this
        fun requireOwner() { if (!owns() || stopped.get()) fail("OWNER_CHANGED") }
        suspend fun requireOwnerOnMain() = withContext(Dispatchers.Main.immediate) { requireOwner() }
        override fun start(options: SessionOptions) = stop()
        override fun takeover() = stop()
        override fun giveBack() = stop()
        override fun retry() = stop()
        override fun recheck() = Unit
        override fun environmentUnavailable(code: String) = stop()
        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            if (owns()) { real.setCaptureEnabled(false); state.value = state.value.copy(state = RunState.STOPPING); real.showState(state.value) }
            abort()
        }
    }

    private enum class CaptureApp(val pkg: String) {
        YOUTUBE("com.google.android.youtube"), WIKIPEDIA("org.wikipedia"), CLOCK("com.google.android.deskclock"), CALCULATOR("com.google.android.calculator");
        fun launch(pm: PackageManager, target: String = pkg): Intent? = when (this) {
            YOUTUBE -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=nature+documentary")).setPackage(target)
            WIKIPEDIA -> Intent(Intent.ACTION_VIEW, Uri.parse("https://en.wikipedia.org/wiki/Android_(operating_system)")).setPackage(target)
            else -> pm.getLaunchIntentForPackage(target)
        }?.takeIf { it.resolveActivity(pm) != null }
    }
    private class CaptureFailure(val code: String) : Exception()
    private companion object {
        const val AUTHORITY = "org.mobileharness.app.measurement.realab.input"
        const val MEASUREMENT = "org.mobileharness.app.measurement"
        const val MAGIC = 0x52414233
        const val MAX_PNG = 16 * 1024 * 1024
        val BLOCKED = setOf("SERVICE_UNAVAILABLE", "SERVICE_NOT_IDLE", "DEVICE_LOCKED", "COMPETING_SERVICE", "DIAGNOSTIC_OBSERVER_BUSY", "STOP_ENTRY_UNAVAILABLE", "APP_NOT_AUTHORIZED", "APP_NOT_INSTALLED", "APP_NOT_READY")
        fun fail(code: String): Nothing = throw CaptureFailure(code)
    }
    private fun closeChannel() {
        val value = channel ?: return
        runCatching { Os.shutdown(value.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { value.close() }
        if (channel === value) channel = null
    }
    override fun onDestroy() { stop(); scope.cancel(); super.onDestroy() }
}
