package org.mobileharness.app.measurement

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Isolated optimized measurement package. Shell/DUMP-only, no ordinary user/model entry. */
class VisualCodecAbActivity : Activity() {
    private lateinit var label: TextView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(30, 80, 30, 30)
            label = TextView(this@VisualCodecAbActivity).apply { textSize = 18f; text = "Visual codec A/B" }
            addView(label)
            addView(Button(this@VisualCodecAbActivity).apply {
                text = "Stop measurement"; setOnClickListener { VisualCodecAbRegistry.stop("STOPPED") }
            })
        })
        command(intent)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); command(intent) }
    private fun command(intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED) { finish(); return }
        when (intent.getStringExtra("command")) {
            "prepare" -> {
                val group = VisualCodecGroup.entries.firstOrNull { it.name == intent.getStringExtra("group") }
                if (group == null) label.text = "INVALID_ARGUMENT"
                else { VisualCodecAbRegistry.prepare(applicationContext, group); label.text = "Waiting for RAM input" }
            }
            "run" -> { label.text = "Measuring visual codec"; VisualCodecAbRegistry.run() }
            "stop" -> VisualCodecAbRegistry.stop("STOPPED")
            else -> label.text = "INVALID_ARGUMENT"
        }
    }
    override fun onDestroy() {
        if (isFinishing) VisualCodecAbRegistry.stop("STOPPED")
        super.onDestroy()
    }
}

/** Snapshot is already serialized; no hot-window traversal of measured rows or pixels. */
class VisualCodecAbStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        if (intent.getStringExtra("command") == "stop") VisualCodecAbRegistry.stop("STOPPED")
        resultCode = 0; resultData = VisualCodecAbRegistry.snapshot()
    }
    companion object { const val ACTION = "org.mobileharness.app.measurement.VISUAL_CODEC_AB_STATUS" }
}

internal object VisualCodecAbRegistry {
    private var session: VisualCodecSession? = null
    @Volatile private var cached = envelope("BLOCKED", "IDLE", "NONE", "NOT_PREPARED", emptyList())
    @Synchronized fun prepare(context: Context, group: VisualCodecGroup) {
        if (session?.active == true) return
        lateinit var owner: VisualCodecSession
        owner = VisualCodecSession(group) { status, stage, code, rows -> synchronized(this) {
            if (session === owner) cached = envelope(status, stage, group.name, code, rows)
        } }
        session = owner
        cached = envelope("RUNNING", "IDLE", group.name, "NONE", emptyList())
        owner.start()
    }
    @Synchronized fun run() { session?.run() }
    @Synchronized fun stop(code: String) { session?.stop(code) }
    @Synchronized fun openInput(group: VisualCodecGroup): ParcelFileDescriptor =
        session?.openInput(group) ?: throw SecurityException("INPUT_REJECTED")
    fun snapshot(): String = cached
    private fun envelope(status: String, stage: String, group: String, code: String, rows: List<JSONObject>): String =
        JSONObject().put("version", VisualCodecAbContract.VERSION).put("status", status).put("stage", stage)
            .put("group", group).put("code", code).put("rows", JSONArray(rows)).toString()
}

private class VisualCodecSession(
    private val group: VisualCodecGroup,
    private val publish: (String, String, String, List<JSONObject>) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val live = AtomicBoolean(true)
    private val completed = AtomicBoolean()
    private val stopReason = AtomicReference<String?>(null)
    private val ioLock = Any()
    private val serverFd = AtomicReference<ParcelFileDescriptor?>()
    private val pendingClientFd = AtomicReference<ParcelFileDescriptor?>()
    private val channel = CompletableDeferred<ParcelFileDescriptor>()
    private val taken = AtomicBoolean()
    private val gate = CompletableDeferred<Unit>()
    private var job: Job? = null
    private var watchdog: Job? = null
    @Volatile private var inputReady = false
    @Volatile private var waitingForInput = false
    // A cancellation request does not retire a synchronous native owner or its cleanup.
    val active get() = live.get() || job?.isCompleted == false

    fun start() {
        job = scope.launch(start = CoroutineStart.LAZY) { execute() }
        watchdog = scope.launch { delay(180_000); stop("INPUT_TIMEOUT") }
        job?.start()
    }
    fun run() { if (inputReady && active) gate.complete(Unit) }
    fun openInput(requested: VisualCodecGroup): ParcelFileDescriptor = synchronized(ioLock) {
        if (requested != group || !active || completed.get() || stopReason.get() != null || !waitingForInput || !taken.compareAndSet(false, true))
            throw SecurityException("INPUT_REJECTED")
        val pair = ParcelFileDescriptor.createSocketPair()
        var accepted = false
        try {
            serverFd.set(pair[0]); pendingClientFd.set(pair[1])
            if (!channel.complete(pair[0])) throw SecurityException("INPUT_REJECTED")
            accepted = true; pair[1]
        } finally { if (!accepted) { serverFd.set(null); pendingClientFd.set(null); pair.forEach(::shutdownAndClose) } }
    }
    fun stop(code: String) {
        if (!active || completed.get()) return
        stopReason.compareAndSet(null, code.takeIf { it in VisualCodecAbContract.codes } ?: "STOPPED")
        closeIo(); job?.cancel()
        scope.launch {
            delay(12_000)
            if (job?.isCompleted == false) publish("UNCERTAIN", "CLEANUP_UNCERTAIN", "OWNER_RETIREMENT_UNCONFIRMED", emptyList())
        }
    }
    private fun closeIo() = synchronized(ioLock) {
        shutdownAndClose(serverFd.getAndSet(null)); shutdownAndClose(pendingClientFd.getAndSet(null))
    }
    private fun invalid(): Boolean = stopReason.get() != null || !live.get()

    private suspend fun execute() {
        var source: Bitmap? = null
        var rawInput: ByteArray? = null
        var monitor: Job? = null
        var engine: VisualCodecAbEngine? = null
        var code = "INTERNAL_ERROR"; var status = "FAIL"; var rows: List<JSONObject> = emptyList()
        try {
            waitingForInput = true
            publish("RUNNING", "LISTENING", "NONE", emptyList())
            val connection = channel.await(); waitingForInput = false
            val input = DataInputStream(FileInputStream(connection.fileDescriptor))
            val output = DataOutputStream(FileOutputStream(connection.fileDescriptor))
            withContext(Dispatchers.IO) {
                if (input.readInt() != MAGIC) throw VisualCodecFailure("INPUT_REJECTED")
                val width = input.readInt(); val height = input.readInt(); val color = input.readInt()
                val alpha = input.readInt(); val count = input.readInt()
                if (!VisualCodecInputLimits.accepts(width, height, color, alpha, count)) throw VisualCodecFailure("INPUT_REJECTED")
                val bytes = ByteArray(count).also { rawInput = it }; input.readFully(bytes)
                // Candidate eligibility requires all actual alpha bytes opaque, independent of the flag.
                if ((3 until bytes.size step 4).any { bytes[it] != 255.toByte() }) throw VisualCodecFailure("INPUT_REJECTED")
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, true,
                    ColorSpace.get(if (color == 0) ColorSpace.Named.SRGB else ColorSpace.Named.DISPLAY_P3)).also { source = it }
                if (bitmap.rowBytes == width * 4) bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
                else {
                    val padded = ByteArray(bitmap.byteCount)
                    try {
                        repeat(height) { y -> bytes.copyInto(padded, y * bitmap.rowBytes, y * width * 4, (y + 1) * width * 4) }
                        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(padded))
                    } finally { padded.fill(0) }
                }
                bitmap.setHasAlpha(alpha == 1)
                bytes.fill(0); rawInput = null
                output.writeInt(1); output.flush()
                if (input.readInt() != 2) throw VisualCodecFailure("INPUT_REJECTED")
                // READY/ACK proves the client's Binder duplicate is live. Do not shutdown it.
                runCatching { pendingClientFd.getAndSet(null)?.close() }
            }
            monitor = scope.launch(Dispatchers.IO) {
                try { input.readInt(); if (!completed.get()) stop("INPUT_REJECTED") }
                catch (_: EOFException) { if (!completed.get()) stop("SOCKET_EOF") }
                catch (_: IOException) { if (!completed.get()) stop("SOCKET_IO") }
            }
            inputReady = true
            publish("RUNNING", "INPUT_READY", "NONE", emptyList())
            gate.await(); watchdog?.cancelAndJoin()
            watchdog = scope.launch { delay(240_000); stop("TIMEOUT") }
            publish("RUNNING", "RUNNING", "NONE", emptyList())
            delay(500)
            val worker = VisualCodecAbEngine(::invalid).also { engine = it }
            val outcome = worker.run(group, checkNotNull(source))
            rows = outcome.rows; code = outcome.code; status = if (code == "NONE") "PASS" else "FAIL"
            source?.recycle(); source = null
            currentCoroutineContext().ensureActive()
            completed.set(true); watchdog?.cancelAndJoin()
            Os.shutdown(connection.fileDescriptor, OsConstants.SHUT_RD)
            monitor?.cancelAndJoin(); monitor = null
            // All bitmap/native owners have retired before DONE can release the bridge.
            live.set(false); publish(status, "FINISHED", code, rows)
            withContext(Dispatchers.IO) { output.writeInt(if (status == "PASS") 3 else -3); output.flush() }
        } catch (_: CancellationException) {
            code = stopReason.get() ?: "STOPPED"; status = if (code in setOf("STOPPED", "SOCKET_EOF")) "CANCELLED" else "FAIL"
        } catch (failure: Exception) {
            code = stopReason.get() ?: when (failure) { is VisualCodecFailure -> failure.code; is EOFException -> "SOCKET_EOF"; is IOException -> "SOCKET_IO"; else -> "INTERNAL_ERROR" }
            status = if (code in setOf("STOPPED", "SOCKET_EOF")) "CANCELLED" else "FAIL"
        } catch (_: OutOfMemoryError) { code = "MEMORY_GUARD"; status = "FAIL" }
        finally {
            withContext(NonCancellable) {
                completed.set(true); closeIo(); monitor?.cancelAndJoin(); watchdog?.cancelAndJoin()
                rawInput?.fill(0); source?.recycle()
                rows = engine?.completedRows?.toList() ?: rows
                publish(status, "FINISHED", code, rows); live.set(false); scope.cancel()
            }
        }
    }
    private companion object {
        const val MAGIC = 0x56434142
        fun shutdownAndClose(fd: ParcelFileDescriptor?) {
            if (fd == null) return
            runCatching { Os.shutdown(fd.fileDescriptor, OsConstants.SHUT_RDWR) }; runCatching { fd.close() }
        }
    }
}
