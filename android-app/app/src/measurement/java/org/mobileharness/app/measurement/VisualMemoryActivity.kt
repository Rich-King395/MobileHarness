package org.mobileharness.app.measurement

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** DUMP-protected entry to an existing-P memory diagnostic, not a production optimization. */
class VisualMemoryActivity : Activity() {
    private lateinit var label: TextView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(30, 80, 30, 30)
            label = TextView(this@VisualMemoryActivity).apply { textSize = 18f; text = "Visual memory diagnostic" }
            addView(label)
            addView(Button(this@VisualMemoryActivity).apply { text = "Stop diagnostic"; setOnClickListener { VisualMemoryRegistry.stop("STOPPED") } })
        })
        command(intent)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); command(intent) }
    private fun command(intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED) { finish(); return }
        when (intent.getStringExtra("command")) {
            "prepare" -> {
                val app = runCatching { VisualMemoryApp.valueOf(intent.getStringExtra("app").orEmpty()) }.getOrNull()
                val role = runCatching { VisualMemoryRole.valueOf(intent.getStringExtra("role").orEmpty()) }.getOrNull()
                if (app == null || role == null) label.text = "INVALID_ARGUMENT"
                else { VisualMemoryRegistry.prepare(applicationContext, app, role); label.text = "Waiting for authorized in-memory input" }
            }
            "run" -> { VisualMemoryRegistry.run(); label.text = "Measuring existing visual data lifetimes" }
            "stop" -> VisualMemoryRegistry.stop("STOPPED")
            else -> label.text = "INVALID_ARGUMENT"
        }
    }
    override fun onDestroy() { if (isFinishing) VisualMemoryRegistry.stop("STOPPED"); super.onDestroy() }
}

class VisualMemoryStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        if (intent.getStringExtra("command") == "stop") VisualMemoryRegistry.stop("STOPPED")
        resultCode = 0; resultData = VisualMemoryRegistry.snapshot()
    }
    companion object { const val ACTION = "org.mobileharness.app.measurement.VISUAL_MEMORY_STATUS" }
}

internal object VisualMemoryRegistry {
    private var session: VisualMemorySession? = null
    @Volatile private var cached = envelope("BLOCKED", "IDLE", "NONE", "NONE", "NOT_PREPARED", null)
    @Synchronized fun prepare(context: Context, app: VisualMemoryApp, role: VisualMemoryRole) {
        if (session?.active == true) return
        lateinit var value: VisualMemorySession
        value = VisualMemorySession(context.applicationContext, app, role) { status, stage, code, engine ->
            synchronized(this) { if (session === value) cached = envelope(status, stage, app.name, role.name, code, engine) }
        }
        session = value
        cached = envelope("RUNNING", "IDLE", app.name, role.name, "NONE", null)
        value.start()
    }
    @Synchronized fun run() { session?.run() }
    @Synchronized fun stop(code: String) { session?.stop(code) }
    @Synchronized fun openInput(app: VisualMemoryApp, role: VisualMemoryRole): ParcelFileDescriptor =
        session?.openInput(app, role) ?: throw SecurityException("INPUT_REJECTED")
    fun snapshot() = cached
    private fun envelope(status: String, stage: String, app: String, role: String, code: String, engine: VisualMemoryEngine?): String {
        val value = JSONObject().put("version", VisualMemoryContract.VERSION).put("status", status).put("stage", stage)
            .put("app", app).put("role", role).put("code", code).put("cases", JSONArray(engine?.cases ?: emptyList<JSONObject>()))
            .put("loop", engine?.loop ?: JSONObject.NULL).put("final_snapshots", JSONArray(engine?.finalSnapshots ?: emptyList<JSONObject>()))
            .put("body_weak_alive_after_idle", engine?.weakAfterIdle ?: JSONObject.NULL)
            .put("body_weak_alive_after_gc", engine?.weakAfterGc ?: JSONObject.NULL)
        check(value.keys().asSequence().toSet() == VisualMemoryContract.topFields)
        return value.toString()
    }
}

private class VisualMemoryFailure(val code: String) : Exception()
private class VisualMemorySession(private val context: Context, private val app: VisualMemoryApp,
    private val role: VisualMemoryRole, private val publish: (String, String, String, VisualMemoryEngine?) -> Unit) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val live = AtomicBoolean(true)
    private val completed = AtomicBoolean()
    private val stopReason = AtomicReference<String?>(null)
    private val ioLock = Any()
    private val serverFd = AtomicReference<ParcelFileDescriptor?>()
    private val pendingClientFd = AtomicReference<ParcelFileDescriptor?>()
    private val channel = CompletableDeferred<ParcelFileDescriptor>()
    private val ingressTaken = AtomicBoolean()
    private val gate = CompletableDeferred<Unit>()
    private var job: Job? = null
    private var watchdog: Job? = null
    @Volatile private var inputReady = false
    @Volatile private var waitingForChannel = false
    val active get() = live.get()

    fun start() {
        job = scope.launch(start = CoroutineStart.LAZY) { execute() }
        watchdog = scope.launch { delay(180_000); stop("INPUT_TIMEOUT") }
        job?.start()
    }
    fun run() { if (inputReady && active) gate.complete(Unit) }
    fun openInput(requestedApp: VisualMemoryApp, requestedRole: VisualMemoryRole): ParcelFileDescriptor = synchronized(ioLock) {
        if (requestedApp != app || requestedRole != role || !active || completed.get() || stopReason.get() != null ||
            !waitingForChannel || !ingressTaken.compareAndSet(false, true)) throw SecurityException("INPUT_REJECTED")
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
        stopReason.compareAndSet(null, code.takeIf { it in VisualMemoryContract.codes } ?: "STOPPED")
        closeIo(); job?.cancel()
        scope.launch {
            delay(12_000)
            if (job?.isCompleted == false) publish("UNCERTAIN", "CLEANUP_UNCERTAIN", "OWNER_RETIREMENT_UNCONFIRMED", null)
        }
    }
    private fun closeIo() = synchronized(ioLock) {
        shutdownAndClose(serverFd.getAndSet(null)); shutdownAndClose(pendingClientFd.getAndSet(null))
    }
    private suspend fun execute() {
        val images = mutableListOf<VisualMemoryInput>()
        var monitor: Job? = null
        var engine: VisualMemoryEngine? = null
        var finalStatus = "FAIL"
        var finalCode = "INTERNAL_ERROR"
        try {
            waitingForChannel = true
            publish("RUNNING", "LISTENING", "NONE", null)
            val connection = channel.await(); waitingForChannel = false
            val reader = DataInputStream(FileInputStream(connection.fileDescriptor))
            val writer = DataOutputStream(FileOutputStream(connection.fileDescriptor))
            withContext(Dispatchers.IO) {
                if (reader.readInt() != MAGIC || reader.readUTF() != app.name || reader.readUTF() != role.name || reader.readInt() != role.frames)
                    throw VisualMemoryFailure("INPUT_REJECTED")
                var total = 0L
                repeat(role.frames) {
                    val width = reader.readInt(); val height = reader.readInt(); val count = reader.readInt()
                    if (!VisualMemoryContract.accepts(width, height, count, total)) throw VisualMemoryFailure("INPUT_REJECTED")
                    val bytes = ByteArray(count); images.add(VisualMemoryInput(width, height, bytes)); reader.readFully(bytes); total += count
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outMimeType != "image/png" || bounds.outWidth != width || bounds.outHeight != height)
                        throw VisualMemoryFailure("INPUT_REJECTED")
                }
                writer.writeInt(1); writer.flush()
                if (reader.readInt() != 2) throw VisualMemoryFailure("INPUT_REJECTED")
                runCatching { pendingClientFd.getAndSet(null)?.close() }
            }
            monitor = scope.launch(Dispatchers.IO) {
                try { reader.readInt(); if (!completed.get()) stop("INPUT_REJECTED") }
                catch (_: EOFException) { if (!completed.get()) stop("SOCKET_EOF") }
                catch (_: IOException) { if (!completed.get()) stop("SOCKET_IO") }
            }
            inputReady = true; publish("RUNNING", "INPUT_READY", "NONE", null)
            gate.await()
            watchdog?.cancelAndJoin()
            watchdog = scope.launch { delay(240_000); stop("TIMEOUT") }
            publish("RUNNING", "RUNNING", "NONE", null)
            delay(500)
            val diagnostic = VisualMemoryEngine(context, role); engine = diagnostic
            diagnostic.run(images)
            images.forEach { it.png.fill(0) }; images.clear()
            currentCoroutineContext().ensureActive()
            completed.set(true); watchdog?.cancelAndJoin()
            try { Os.shutdown(connection.fileDescriptor, OsConstants.SHUT_RD) }
            catch (_: Exception) { runCatching { connection.close() }; throw VisualMemoryFailure("SOCKET_IO") }
            monitor?.cancelAndJoin(); monitor = null
            finalStatus = "PASS"; finalCode = "NONE"; live.set(false)
            publish(finalStatus, "FINISHED", finalCode, engine)
            withContext(Dispatchers.IO) { writer.writeInt(3); writer.flush() }
        } catch (cancelled: CancellationException) {
            finalCode = stopReason.get() ?: "STOPPED"
            finalStatus = if (finalCode in setOf("STOPPED", "SOCKET_EOF")) "CANCELLED" else "FAIL"
        } catch (failure: Exception) {
            finalCode = stopReason.get() ?: when (failure) {
                is VisualMemoryFailure -> failure.code
                is IOException -> "SOCKET_IO"
                else -> "PREPARATION_FAILED"
            }
            finalStatus = if (finalCode in setOf("STOPPED", "SOCKET_EOF")) "CANCELLED" else "FAIL"
        } catch (_: OutOfMemoryError) { finalCode = "MEMORY_GUARD"; finalStatus = "FAIL" }
        finally {
            withContext(NonCancellable) {
                completed.set(true); closeIo(); monitor?.cancelAndJoin(); watchdog?.cancelAndJoin()
                images.forEach { it.png.fill(0) }; images.clear()
                publish(finalStatus, "FINISHED", finalCode, engine)
                live.set(false); scope.cancel()
            }
        }
    }
    private companion object {
        const val MAGIC = 0x564d3130
        fun shutdownAndClose(value: ParcelFileDescriptor?) {
            if (value == null) return
            runCatching { Os.shutdown(value.fileDescriptor, OsConstants.SHUT_RDWR) }; runCatching { value.close() }
        }
    }
}
