package org.mobileharness.app

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.view.WindowManager
import android.widget.TextView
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
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** DUMP-only, one raw observation to authenticated on-device RAM IPC. Not a task runner. */
class DebugVisualCodecCaptureActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    @Volatile private var channel: ParcelFileDescriptor? = null
    private var owner: Controls? = null
    private lateinit var label: TextView
    private var group = Group.CLOCK
    private var deviceConfig: MeasurementDeviceConfig? = null
    @Volatile private var raw: Raw? = null
    private var width = 0; private var height = 0; private var color = "NONE"; private var alpha = false
    private var cleared = false; private var restored = false; private var observerRestored = false
    private var cleanupUncertain = false
    private var content = "NOT_CHECKED"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        label = TextView(this).apply { textSize = 18f; setPadding(30, 80, 30, 30) }
        setContentView(label)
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
    private fun stop() { owner?.stop(); closeChannel(); job?.cancel() }
    private fun start() {
        if (job?.isCompleted == false || cleanupUncertain) return
        group = Group.entries.firstOrNull { it.name == intent.getStringExtra("group") } ?: return
        width = 0; height = 0; color = "NONE"; alpha = false
        cleared = false; restored = false; observerRestored = false; content = "NOT_CHECKED"
        deviceConfig = null
        try {
            deviceConfig = MeasurementDeviceConfig.from(intent)
            if (deviceConfig != null && group.pkg == null) throw IllegalArgumentException()
        } catch (_: Exception) { deviceConfig = null; write("FAIL", "STOPPED", "CAPTURE_FAILED"); return }
        write("RUNNING", "STARTING", "PENDING")
        job = scope.launch(Dispatchers.Default) { capture() }
    }
    private suspend fun capture() {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            write("BLOCKED", "STOPPED", "VERIFICATION_ALREADY_RUNNING"); return
        }
        var service: HarnessAccessibilityService? = null
        var previous: RuntimeControls? = null
        var probe: PlatformDiagnosticObserver? = null
        var acquired = false; var attempted = false
        val released = AtomicInteger()
        var status = "FAIL"; var code = "CAPTURE_FAILED"
        try {
            val app = application as HarnessApplication
            val pkg = deviceConfig?.targetPackage ?: group.pkg
            if (pkg != null && pkg !in withContext(Dispatchers.IO) { AuthorizedAppsStore(app).load() }) fail("APP_NOT_AUTHORIZED")
            val real = withContext(Dispatchers.Main.immediate) {
                val value = HarnessAccessibilityService.instance?.takeIf { it.connected } ?: fail("SERVICE_UNAVAILABLE")
                if (value.controls !== app.runtime || app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || value.inputInFlight) fail("SERVICE_NOT_IDLE")
                if (!value.readiness.value.unlocked) fail("DEVICE_LOCKED")
                if (value.competingServiceEnabled) fail("COMPETING_SERVICE")
                if (value.diagnosticObserver != null || value.diagnosticPngMode != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
                if (!value.overlayStopAvailable && !value.notificationControlAvailable) fail("STOP_ENTRY_UNAVAILABLE")
                value
            }
            service = real
            val temporary = Controls(real) { closeChannel(); job?.cancel() }
            withContext(Dispatchers.Main.immediate) {
                if (HarnessAccessibilityService.instance !== real || !real.connected || real.controls !== app.runtime ||
                    app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || real.inputInFlight) fail("SERVICE_NOT_IDLE")
                previous = real.controls; real.controls = temporary; owner = temporary; acquired = true
                real.setCaptureEnabled(false); real.showState(temporary.snapshot.value)
            }
            if (pkg != null) {
                withContext(Dispatchers.Main.immediate) {
                    temporary.requireOwner()
                    real.configureSession(SessionOptions("Read-only visual encoding measurement", pkg, setOf(pkg), false, 1,
                        ModelProfile(apiKey = "unused"), ModelProfile(apiKey = "unused")))
                    val launch = group.launch(packageManager, pkg) ?: fail("APP_NOT_INSTALLED")
                    startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                val gate = ForegroundStabilityGate()
                withTimeout(12_000) {
                    while (true) {
                        val ready = withContext(Dispatchers.Main.immediate) {
                            temporary.requireOwner(); gate.sample(real.isInitialAppForeground(pkg), SystemClock.uptimeMillis())
                        }
                        if (ready) break
                        delay(100)
                    }
                }
                delay(if (group == Group.YOUTUBE) 5_000 else 800)
                content = withContext(Dispatchers.Main.immediate) { contentState(real, pkg) }
                if (content == "BLOCKED_PAGE") fail("APP_CONTENT_BLOCKED")
                val observer = object : PlatformDiagnosticObserver {
                    override fun imageEncoded(source: Bitmap, png: ByteArray, screenshotUptimeMs: Long, requestedUptimeMs: Long) {
                        if (raw != null) fail("DUPLICATE_CAPTURE")
                        val code = when {
                            source.colorSpace?.isSrgb == true -> 0
                            source.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> 1
                            else -> fail("UNSUPPORTED_COLOR")
                        }
                        if (source.config != Bitmap.Config.ARGB_8888 || source.width !in 1..4096 || source.height !in 1..4096) fail("CAPTURE_FAILED")
                        if (deviceConfig?.acceptsSource(source.width, source.height, if (code == 1) "DISPLAY_P3" else "SRGB") == false) fail("CAPTURE_FAILED")
                        val sourceBytes = ByteArray(source.byteCount)
                        try {
                            source.copyPixelsToBuffer(ByteBuffer.wrap(sourceBytes))
                            val tight = ByteArray(source.width * source.height * 4)
                            for (y in 0 until source.height) sourceBytes.copyInto(tight, y * source.width * 4,
                                y * source.rowBytes, y * source.rowBytes + source.width * 4)
                            raw = Raw(source.width, source.height, code, source.hasAlpha(), tight)
                        } finally { sourceBytes.fill(0) }
                    }
                    override fun screenshotResourcesReleased() { released.incrementAndGet() }
                }
                probe = observer
                withContext(Dispatchers.Main.immediate) {
                    temporary.requireOwner(); real.diagnosticObserver = observer
                    attempted = true; real.setCaptureEnabled(true)
                    try { real.observe().png.fill(0) }
                    finally { if (temporary.owns()) real.setCaptureEnabled(false) }
                }
                withTimeout(15_000) { while (released.get() != 1) delay(20) }
                withContext(Dispatchers.Main.immediate) {
                    temporary.requireOwner(); real.configureSession(null)
                    startActivity(Intent(this@DebugVisualCodecCaptureActivity, DebugVisualCodecCaptureActivity::class.java)
                        .putExtra("command", "static").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                }
            } else { raw = synthetic(); content = "SYNTHETIC" }
            val input = raw ?: fail("CAPTURE_FAILED")
            width = input.width; height = input.height; color = if (input.color == 1) "DISPLAY_P3" else "SRGB"; alpha = input.alpha
            write("RUNNING", "CONNECTING", "PENDING")
            withContext(Dispatchers.IO) {
                val provider = packageManager.resolveContentProvider(AUTHORITY, 0) ?: fail("SOCKET_PEER_REJECTED")
                val expected = packageManager.getApplicationInfo(MEASUREMENT, 0).uid
                if (provider.packageName != MEASUREMENT || provider.applicationInfo.uid != expected ||
                    packageManager.checkSignatures(packageName, MEASUREMENT) != PackageManager.SIGNATURE_MATCH) fail("SOCKET_PEER_REJECTED")
                val bundle = contentResolver.call(Uri.parse("content://$AUTHORITY"), "open", group.name, null) ?: fail("SOCKET_FAILED")
                @Suppress("DEPRECATION") val fd = bundle.getParcelable<ParcelFileDescriptor>("channel") ?: fail("SOCKET_FAILED")
                if (bundle.keySet() != setOf("channel")) { fd.close(); fail("SOCKET_PEER_REJECTED") }
                channel = fd
                val writer = ParcelFileDescriptor.dup(fd.fileDescriptor)
                try {
                    val output = DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(writer))
                    val incoming = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(fd))
                    output.writeInt(0x56434142); output.writeInt(width); output.writeInt(height)
                    output.writeInt(input.color); output.writeInt(if (alpha) 1 else 0)
                    output.writeInt(input.bytes.size); output.write(input.bytes); output.flush()
                    if (incoming.readInt() != 1) fail("INVALID_ACK")
                    input.bytes.fill(0); raw = null; cleared = true
                    output.writeInt(2); output.flush(); write("RUNNING", "INPUT_READY", "OK")
                    if (incoming.readInt() != 3) fail("SERVER_FAILED")
                } finally { closeChannel(); runCatching { writer.close() } }
            }
            status = "PASS"; code = "OK"
        } catch (_: CancellationException) { status = "CANCELLED"; code = "CANCELLED" }
        catch (problem: Failure) { code = problem.code; status = if (code in BLOCKED) "BLOCKED" else "FAIL" }
        catch (_: OutOfMemoryError) { code = "MEMORY_GUARD" }
        catch (_: Exception) { code = "CAPTURE_FAILED" }
        finally {
            withContext(NonCancellable) {
                closeChannel()
                val retired = !attempted || withTimeoutOrNull(15_000) { while (released.get() != 1) delay(20); true } == true
                // The old imageEncoded callback may still be publishing its owned raw array.
                // Only its resource terminal permits erasing and declaring this buffer retired.
                if (retired) { raw?.bytes?.fill(0); raw = null; cleared = true }
                else cleared = false
                withContext(Dispatchers.Main.immediate) {
                    val real = service
                    if (real != null && owner?.owns() == true && retired && !real.inputInFlight) {
                        real.setCaptureEnabled(false); real.configureSession(null)
                        if (real.diagnosticObserver === probe) real.diagnosticObserver = null
                        observerRestored = real.diagnosticObserver == null
                        real.controls = previous; previous?.let { real.showState(it.snapshot.value) }
                        restored = real.controls === previous
                    }
                    if (acquired && (!restored || !observerRestored)) { cleanupUncertain = true; status = "UNCERTAIN"; code = "CLEANUP_UNCONFIRMED" }
                    if (!acquired || (restored && observerRestored)) DeviceVerification.RUNNING.set(false)
                    owner = null; write(status, if (status == "PASS") "DONE" else "STOPPED", code)
                }
            }
        }
    }
    private fun synthetic(): Raw {
        val bytes = ByteArray(1080 * 2280 * 4)
        for (y in 0 until 2280) for (x in 0 until 1080) {
            var v = if (group == Group.ENTROPY) x * 0x45d9f3b + y * 0x119de1f3 else ((x / 24) xor (y / 24)) * 0x010101
            if (group == Group.ENTROPY) { v = (v xor (v ushr 16)) * 0x45d9f3b; v = v xor (v ushr 16) }
            val at = (y * 1080 + x) * 4
            bytes[at] = (v ushr 16).toByte(); bytes[at + 1] = (v ushr 8).toByte(); bytes[at + 2] = v.toByte(); bytes[at + 3] = 255.toByte()
        }
        return Raw(1080, 2280, 1, false, bytes)
    }
    private fun contentState(real: HarnessAccessibilityService, pkg: String): String {
        val root = real.rootInActiveWindow ?: return "UNCONFIRMED"
        val pending = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        var matched = 0; var blocked = false
        try {
            if (root.packageName?.toString() != pkg) return "UNCONFIRMED"
            pending.add(root)
            while (pending.isNotEmpty() && matched < 2048) {
                val node = pending.removeLast()
                try {
                    if (!node.isVisibleToUser) continue
                    val words = listOf(node.text, node.contentDescription).map { it?.toString()?.lowercase().orEmpty() }
                    if (words.any { t -> listOf("you're offline", "no internet", "connect to the internet", "无法连接", "检查网络").any(t::contains) }) blocked = true
                    matched++
                    for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
                } finally { if (node !== root) node.recycle() }
            }
            return if (blocked) "BLOCKED_PAGE" else if (matched >= 8) "APP_CONTENT" else "UNCONFIRMED"
        } finally { pending.forEach { if (it !== root) it.recycle() }; root.recycle() }
    }
    @Synchronized private fun write(status: String, stage: String, code: String) {
        val value = JSONObject().put("version", "0.12.2-VISUAL-CAPTURE").put("group", group.name)
            .put("status", status).put("stage", stage).put("code", code).put("width", width).put("height", height)
            .put("source_color", color).put("has_alpha", alpha).put("source_cleared", cleared)
            .put("controls_restored", restored).put("observer_restored", observerRestored).put("content_readiness", content)
        deviceConfig?.appendTo(value)
        val file = AtomicFile(File(noBackupFilesDir, "visual-codec-capture.json")); val stream = file.startWrite()
        try { stream.write(value.toString().toByteArray()); file.finishWrite(stream) } catch (_: Exception) { file.failWrite(stream) }
        runOnUiThread { label.text = "Visual encoding A/B · ${group.name}\n$status · $stage" }
    }
    private fun closeChannel() { channel?.let { runCatching { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) }; runCatching { it.close() } }; channel = null }
    private class Controls(val real: HarnessAccessibilityService, val abort: () -> Unit) : RuntimeControls {
        private val stopped = AtomicBoolean()
        private val state = MutableStateFlow(RunSnapshot(state = RunState.PREPARING, message = "Visual A/B"))
        override val snapshot: StateFlow<RunSnapshot> = state
        fun owns() = real.connected && HarnessAccessibilityService.instance === real && real.controls === this
        fun requireOwner() { if (!owns() || stopped.get()) fail("OWNER_CHANGED") }
        override fun stop() { if (stopped.compareAndSet(false, true)) { if (owns()) real.setCaptureEnabled(false); abort() } }
        override fun start(options: SessionOptions) = stop()
        override fun takeover() = stop()
        override fun giveBack() = stop()
        override fun retry() = stop()
        override fun recheck() = Unit
        override fun environmentUnavailable(code: String) = stop()
    }
    private data class Raw(val width: Int, val height: Int, val color: Int, val alpha: Boolean, val bytes: ByteArray)
    private enum class Group(val pkg: String?) {
        YOUTUBE("com.google.android.youtube"), CLOCK("com.google.android.deskclock"), CALCULATOR("com.google.android.calculator"), ENTROPY(null), CALIBRATION(null);
        fun launch(pm: PackageManager, target: String? = pkg): Intent? = if (this == YOUTUBE) Intent(Intent.ACTION_VIEW,
            Uri.parse("https://www.youtube.com/results?search_query=nature+documentary")).setPackage(target)
            else target?.let(pm::getLaunchIntentForPackage)
    }
    private class Failure(val code: String) : Exception()
    private companion object {
        const val MEASUREMENT = "org.mobileharness.app.measurement"
        const val AUTHORITY = "$MEASUREMENT.visualcodec.input"
        val BLOCKED = setOf("SERVICE_UNAVAILABLE", "SERVICE_NOT_IDLE", "DEVICE_LOCKED", "COMPETING_SERVICE", "DIAGNOSTIC_OBSERVER_BUSY", "STOP_ENTRY_UNAVAILABLE", "APP_NOT_AUTHORIZED", "APP_NOT_INSTALLED", "APP_CONTENT_BLOCKED")
        fun fail(code: String): Nothing = throw Failure(code)
    }
    override fun onDestroy() { stop(); scope.cancel(); super.onDestroy() }
}
