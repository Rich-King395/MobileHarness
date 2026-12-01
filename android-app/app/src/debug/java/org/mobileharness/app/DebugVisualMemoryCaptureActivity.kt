package org.mobileharness.app

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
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
import org.mobileharness.app.measurement.VisualMemoryStats
import org.mobileharness.app.measurement.VisualMemoryStage
import org.mobileharness.app.measurement.VisualMemoryRssSampler
import org.mobileharness.app.platform.PlatformDiagnosticObserver
import android.graphics.Bitmap
import org.json.JSONArray
import org.mobileharness.app.platform.ForegroundStabilityGate
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.storage.AuthorizedAppsStore
import org.mobileharness.app.verification.DeviceVerification
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.ArrayDeque
import java.util.Locale

/** DUMP-only bridge. Binder transfers a capability FD; pixels remain in an on-device RAM channel. */
class DebugVisualMemoryCaptureActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    @Volatile private var channel: ParcelFileDescriptor? = null
    private var selected: CaptureApp? = null
    private var controls: CaptureControls? = null
    private lateinit var label: TextView
    private var frames = 0
    private var inputBytes = 0L
    private var cleared = false
    private var restored = false
    private var contentReadiness = "NOT_CHECKED"
    private var role = "GUI"
    private var stats = VisualMemoryStats()
    private val snapshots = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    @Volatile private var sampling = false
    private var sampler: VisualMemoryRssSampler? = null
    private val pngStarted = java.util.concurrent.atomic.AtomicInteger()
    private val pngReleased = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var samplerResult = JSONObject().put("observed_peak_kb", JSONObject.NULL).put("samples", 0).put("errors", 0).put("interval_ms", 10).put("terminated", true)
    @Synchronized private fun sample(stage: VisualMemoryStage, bitmap: Long? = null) {
        if (!sampling) return
        val value = stats.snapshot(stage, bitmap)
        if (sampling) snapshots.add(value)
    }
    private fun stopSampling() {
        sampling = false
        sampler?.let { samplerResult = it.finish() }; sampler = null
    }
    private val observer = object : PlatformDiagnosticObserver {
        override fun pngEncodingStarted() { pngStarted.incrementAndGet(); sample(VisualMemoryStage.PIXELS_READY) }
        override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
            if (sampling) sample(VisualMemoryStage.PNG_READY, source.allocationByteCount.toLong())
        }
        override fun screenshotResourcesReleased() { pngReleased.incrementAndGet(); sample(VisualMemoryStage.CAPTURE_RELEASED) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32)
            label = TextView(this@DebugVisualMemoryCaptureActivity).apply { textSize = 18f; text = "Real screenshot A/B capture" }
            addView(label)
            addView(Button(this@DebugVisualMemoryCaptureActivity).apply { text = "Stop measurement"; setOnClickListener { stop() } })
        })
        if (intent.getStringExtra("command") != "stop") start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        when (intent.getStringExtra("command")) {
            "stop" -> stop()
            "static" -> Unit
            else -> if (job?.isActive != true) start()
        }
    }

    private fun stop() {
        stopSampling()
        controls?.stop()
        closeChannel()
        job?.cancel()
    }

    private fun start() {
        if (job?.isActive == true) return
        role = intent.getStringExtra("role")?.takeIf { it in setOf("GUI", "PLANNER") } ?: "GUI"
        selected = CaptureApp.entries.firstOrNull { it.name == intent.getStringExtra("app") }
        val app = selected ?: return
        frames = 0; inputBytes = 0; cleared = false; restored = false; contentReadiness = "NOT_CHECKED"
        pngStarted.set(0); pngReleased.set(0)
        stats = VisualMemoryStats(); snapshots.clear(); samplerResult = JSONObject().put("observed_peak_kb", JSONObject.NULL).put("samples", 0).put("errors", 0).put("interval_ms", 10).put("terminated", true)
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
        var originalObserver: PlatformDiagnosticObserver? = null
        var status = "FAIL"
        var code = "CAPTURE_FAILED"
        try {
            val application = application as HarnessApplication
            if (app.pkg !in withContext(Dispatchers.IO) { AuthorizedAppsStore(application).load() }) fail("APP_NOT_AUTHORIZED")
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
                originalObserver = service.diagnosticObserver
                service.diagnosticObserver = observer
                controls = temporary
                service.setCaptureEnabled(false)
                // Fixed diagnostic scope only; saved authorization is never changed.
                service.configureSession(SessionOptions("Read-only real capture diagnostic", app.pkg, setOf(app.pkg), false, 1,
                    ModelProfile(apiKey = "unused"), ModelProfile(apiKey = "unused")))
                service.showState(temporary.snapshot.value)
                val launch = app.launch(packageManager) ?: fail("APP_NOT_INSTALLED")
                startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            withContext(Dispatchers.Main.immediate) {
                val stable = ForegroundStabilityGate()
                withTimeoutOrNull(10_000) {
                    while (true) {
                        temporary.requireOwner()
                        if (!service.readiness.value.unlocked) fail("DEVICE_LOCKED")
                        if (stable.sample(service.isInitialAppForeground(app.pkg), SystemClock.uptimeMillis())) break
                        delay(100)
                    }
                    true
                } ?: fail("APP_NOT_READY")
            }
            // Planned settling, not a screenshot/model retry. Public pages may contain dynamic imagery.
            delay(if (app == CaptureApp.YOUTUBE) 5_000 else 800)
            contentReadiness = withContext(Dispatchers.Main.immediate) { contentState(temporary, app) }
            sampler = VisualMemoryRssSampler(10).also { it.start() }; sampling = true
            sample(VisualMemoryStage.BASELINE)
            write("RUNNING", "CAPTURING", "PENDING")
            repeat(if (role == "GUI") 1 else 2) { index ->
                if (index > 0) delay(500)
                sample(VisualMemoryStage.CAPTURE_BEGIN)
                val frame = withContext(Dispatchers.Main.immediate) {
                    temporary.requireOwner()
                    service.setCaptureEnabled(true)
                    try { service.observe() }
                    finally { if (temporary.owns()) service.setCaptureEnabled(false) }
                }
                pngs.add(frame)
                frames = pngs.size
                inputBytes += frame.png.size
                if (withTimeoutOrNull(5_000) { while (pngReleased.get() < pngStarted.get()) delay(10); true } != true) fail("CLEANUP_UNCONFIRMED")
                if (frame.png.size !in 1..MAX_PNG || inputBytes > MAX_PNG * 2L || frame.width !in 1..4096 || frame.height !in 1..4096) fail("CAPTURE_FAILED")
                temporary.requireOwnerOnMain()
            }
            withContext(Dispatchers.Main.immediate) {
                temporary.requireOwner()
                service.setCaptureEnabled(false)
                service.configureSession(null)
                // Return to a static page before IPC; target Apps cease foreground animation.
                startActivity(Intent(this@DebugVisualMemoryCaptureActivity, DebugVisualMemoryCaptureActivity::class.java)
                    .putExtra("command", "static").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
            write("RUNNING", "CONNECTING", "PENDING")
            withContext(Dispatchers.IO) {
                val provider = packageManager.resolveContentProvider(AUTHORITY, 0) ?: fail("SOCKET_PEER_REJECTED")
                val expected = packageManager.getApplicationInfo(MEASUREMENT, 0).uid
                if (provider.packageName != MEASUREMENT || provider.applicationInfo.uid != expected ||
                    packageManager.checkSignatures(packageName, MEASUREMENT) != PackageManager.SIGNATURE_MATCH) fail("SOCKET_PEER_REJECTED")
                val bundle = contentResolver.call(Uri.parse("content://$AUTHORITY"), "open", "${app.name}:$role", null) ?: fail("SOCKET_FAILED")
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
                    output.writeInt(MAGIC); output.writeUTF(app.name); output.writeUTF(role); output.writeInt(pngs.size)
                    for (frame in pngs) {
                        currentCoroutineContext().ensureActive()
                        output.writeInt(frame.width); output.writeInt(frame.height); output.writeInt(frame.png.size)
                        output.write(frame.png)
                    }
                    output.flush()
                    if (input.readInt() != 1) fail("INVALID_ACK")
                    // The server owns independent arrays. No producer PNG survives into the measurement window.
                    pngs.forEach { it.png.fill(0) }; pngs.clear(); cleared = true
                    sample(VisualMemoryStage.INPUT_READY); stopSampling()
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
            val retired = withContext(NonCancellable) {
                withTimeoutOrNull(5_000) { while (pngReleased.get() < pngStarted.get()) delay(10); true } == true
            }
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                stopSampling()
                closeChannel()
                pngs.forEach { it.png.fill(0) }; pngs.clear(); cleared = true
                val service = real
                if (service != null && retired && owned?.owns() == true) {
                    service.setCaptureEnabled(false)
                    service.configureSession(null)
                    if (service.diagnosticObserver === observer) service.diagnosticObserver = originalObserver
                    if (!service.inputInFlight) {
                        service.controls = previous
                        previous?.let { service.showState(it.snapshot.value) }
                        restored = service.controls === previous
                    }
                } else if (service != null && previous != null && service.controls === previous && !service.inputInFlight) restored = true
                if (acquired && !restored) { status = "UNCERTAIN"; code = "CLEANUP_UNCONFIRMED" }
                controls = null
                if (restored || !acquired) DeviceVerification.RUNNING.set(false)
                write(status, if (status == "PASS") "DONE" else "STOPPED", code)
            }
        }
    }

    @Synchronized private fun write(status: String, stage: String, code: String) {
        val payload = JSONObject().put("version", "0.10.0-VM").put("app", selected?.name ?: "YOUTUBE")
            .put("status", status).put("stage", stage).put("code", code).put("frames", frames)
            .put("input_png_bytes", inputBytes).put("source_cleared", cleared).put("controls_restored", restored)
            .put("content_readiness", contentReadiness).put("role", role)
            .put("snapshots", JSONArray(snapshots.toList())).put("sampler", samplerResult)
        val file = AtomicFile(File(noBackupFilesDir, "visual-memory-capture.json"))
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
            if (root.packageName?.toString() != app.pkg) return "UNCONFIRMED"
            pending.add(root)
            var count = 0
            while (pending.isNotEmpty()) {
                val node = pending.removeLast()
                try {
                    if (++count > 2048) break
                    if (!node.isVisibleToUser || node.packageName?.toString() != app.pkg) continue
                    for (label in listOf(node.text, node.contentDescription)) {
                        val text = label?.toString()?.lowercase(Locale.ROOT).orEmpty()
                        if (text.length > 35) longLabels++
                        if (text.length == 1 && text[0] in '0'..'9') digits++
                        if (listOf("you're offline", "connect to the internet", "no internet", "无法连接", "检查网络").any(text::contains)) blocked = true
                        expected = expected || when (app) {
                            CaptureApp.YOUTUBE -> "nature documentary" in text
                            CaptureApp.CLOCK -> "stopwatch" in text || "秒表" in text || "clock" == text || "时钟" == text
                        }
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
                } finally { if (node !== root) node.recycle() }
            }
            val loaded = when (app) {
                CaptureApp.YOUTUBE -> expected && longLabels >= 2
                CaptureApp.CLOCK -> expected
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
        YOUTUBE("com.google.android.youtube"), CLOCK("com.google.android.deskclock");
        fun launch(pm: PackageManager): Intent? = when (this) {
            YOUTUBE -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=nature+documentary")).setPackage(pkg)
            else -> pm.getLaunchIntentForPackage(pkg)
        }?.takeIf { it.resolveActivity(pm) != null }
    }
    private class CaptureFailure(val code: String) : Exception()
    private companion object {
        const val AUTHORITY = "org.mobileharness.app.measurement.visualmemory.input"
        const val MEASUREMENT = "org.mobileharness.app.measurement"
        const val MAGIC = 0x564d3130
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
