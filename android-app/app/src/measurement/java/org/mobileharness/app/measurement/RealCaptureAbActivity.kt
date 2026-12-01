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

/** Non-debuggable, shell/DUMP-only measurement control. No pixels are rendered or persisted. */
class RealCaptureAbActivity : Activity() {
    private lateinit var label: TextView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(30, 80, 30, 30)
            label = TextView(this@RealCaptureAbActivity).apply { textSize = 18f; text = "Real screenshot A/B measurement" }
            addView(label)
            addView(Button(this@RealCaptureAbActivity).apply {
                text = "Stop measurement"
                setOnClickListener { RealCaptureAbRegistry.stop("STOPPED"); label.text = "Stopping measurement" }
            })
        })
        command(intent)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); command(intent) }
    private fun command(intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED) { finish(); return }
        when (intent.getStringExtra("command")) {
            "prepare" -> {
                val app = runCatching { RealCaptureApp.valueOf(intent.getStringExtra("app").orEmpty()) }.getOrNull()
                if (app == null) label.text = "INVALID_ARGUMENT"
                else { RealCaptureAbRegistry.prepare(applicationContext, app); label.text = "Waiting for authorized in-memory input" }
            }
            "run" -> { RealCaptureAbRegistry.run(); label.text = "Measuring request preparation" }
            "stop" -> { RealCaptureAbRegistry.stop("STOPPED"); label.text = "Stopping measurement" }
            else -> label.text = "INVALID_ARGUMENT"
        }
    }
    override fun onDestroy() {
        if (isFinishing) RealCaptureAbRegistry.stop("STOPPED")
        super.onDestroy()
    }
}

/** Cached strings only; the host does not poll this process during a measurement batch. */
class RealCaptureAbStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        if (intent.getStringExtra("command") == "stop") RealCaptureAbRegistry.stop("STOPPED")
        resultCode = 0
        resultData = RealCaptureAbRegistry.snapshot()
    }
    companion object { const val ACTION = "org.mobileharness.app.measurement.REAL_CAPTURE_AB_STATUS" }
}

internal object RealCaptureAbRegistry {
    private var session: RealCaptureSession? = null
    @Volatile private var cached = envelope("BLOCKED", "IDLE", "NONE", "NOT_PREPARED", emptyList())
    @Synchronized fun prepare(context: Context, app: RealCaptureApp) {
        if (session?.active == true) return
        lateinit var value: RealCaptureSession
        value = RealCaptureSession(context.applicationContext, app) { status, stage, code, rows ->
            synchronized(this) {
                // A retired session can never overwrite the next App's cached result.
                if (session === value) cached = envelope(status, stage, app.name, code, rows)
            }
        }
        session = value
        cached = envelope("RUNNING", "IDLE", app.name, "NONE", emptyList())
        value.start()
    }
    @Synchronized fun run() { session?.run() }
    @Synchronized fun stop(code: String) { session?.stop(code) }
    @Synchronized fun openInput(app: RealCaptureApp): ParcelFileDescriptor =
        session?.openInput(app) ?: throw SecurityException("INPUT_REJECTED")
    fun snapshot(): String = cached
    private fun envelope(status: String, stage: String, app: String, code: String, rows: List<JSONObject>): String =
        JSONObject().put("version", "0.9.3-REAL").put("status", status).put("stage", stage).put("app", app)
            .put("code", code).put("rows", JSONArray(rows)).toString()
}

private class RealCaptureFailure(val code: String) : Exception()

private class RealCaptureSession(
    private val context: Context,
    private val app: RealCaptureApp,
    private val publish: (String, String, String, List<JSONObject>) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val live = AtomicBoolean(true)
    private val completed = AtomicBoolean()
    private val stopReason = AtomicReference<String?>(null)
    private val ioLock = Any()
    private val serverFd = AtomicReference<ParcelFileDescriptor?>()
    // Keep the returned end alive until READY proves that Binder has delivered its duplicate.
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

    fun run() {
        if (inputReady && active) gate.complete(Unit)
    }

    fun openInput(requestedApp: RealCaptureApp): ParcelFileDescriptor = synchronized(ioLock) {
        if (requestedApp != app || !active || completed.get() || stopReason.get() != null ||
            !waitingForChannel || !ingressTaken.compareAndSet(false, true)) throw SecurityException("INPUT_REJECTED")
        val pair = ParcelFileDescriptor.createSocketPair()
        var accepted = false
        try {
            serverFd.set(pair[0]); pendingClientFd.set(pair[1])
            if (!channel.complete(pair[0])) throw SecurityException("INPUT_REJECTED")
            accepted = true
            pair[1]
        } finally {
            if (!accepted) {
                serverFd.set(null); pendingClientFd.set(null)
                pair.forEach(::shutdownAndClose)
            }
        }
    }

    fun stop(code: String) {
        if (!active || completed.get()) return
        stopReason.compareAndSet(null, code.takeIf { it in RealCaptureAbContract.codes } ?: "STOPPED")
        closeIo()
        job?.cancel()
        scope.launch {
            delay(12_000)
            if (job?.isCompleted == false) publish("UNCERTAIN", "CLEANUP_UNCERTAIN", "OWNER_RETIREMENT_UNCONFIRMED", emptyList())
        }
    }

    private fun closeIo() = synchronized(ioLock) {
        shutdownAndClose(serverFd.getAndSet(null))
        shutdownAndClose(pendingClientFd.getAndSet(null))
    }

    private suspend fun execute() {
        val images = mutableListOf<RealCapturedInput>()
        var eofMonitor: Job? = null
        var engine: RealCaptureAbEngine? = null
        var finalCode = "INTERNAL_ERROR"
        var finalStatus = "FAIL"
        var finalRows: List<JSONObject> = emptyList()
        try {
            waitingForChannel = true
            publish("RUNNING", "LISTENING", "NONE", emptyList())
            // The FD is registered before completing this deferred, so cancellation cannot lose its owner.
            val connection = channel.await()
            waitingForChannel = false
            val reader = DataInputStream(FileInputStream(connection.fileDescriptor))
            val writer = DataOutputStream(FileOutputStream(connection.fileDescriptor))
            withContext(Dispatchers.IO) {
                if (reader.readInt() != MAGIC || reader.readUTF() != app.name || reader.readInt() != 2)
                    throw RealCaptureFailure("INPUT_REJECTED")
                var total = 0L
                repeat(2) {
                    val width = reader.readInt(); val height = reader.readInt(); val count = reader.readInt()
                    if (!RealCaptureInputLimits.accepts(width, height, count, total)) throw RealCaptureFailure("INPUT_REJECTED")
                    val bytes = ByteArray(count)
                    images.add(RealCapturedInput(width, height, bytes))
                    reader.readFully(bytes)
                    total += count
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outMimeType != "image/png" || bounds.outWidth != width || bounds.outHeight != height)
                        throw RealCaptureFailure("INPUT_REJECTED")
                }
                writer.writeInt(1); writer.flush()
                if (reader.readInt() != 2) throw RealCaptureFailure("INPUT_REJECTED")
                // Do not shutdown this duplicate: it names the client's live endpoint.
                runCatching { pendingClientFd.getAndSet(null)?.close() }
            }
            eofMonitor = scope.launch(Dispatchers.IO) {
                try {
                    reader.readInt() // No more client messages are permitted before terminal DONE.
                    if (!completed.get()) stop("INPUT_REJECTED")
                } catch (_: EOFException) { if (!completed.get()) stop("SOCKET_EOF") }
                catch (_: IOException) { if (!completed.get()) stop("SOCKET_IO") }
            }
            inputReady = true
            publish("RUNNING", "INPUT_READY", "NONE", emptyList())
            gate.await()
            watchdog?.cancelAndJoin()
            watchdog = scope.launch { delay(240_000); stop("TIMEOUT") }
            publish("RUNNING", "RUNNING", "NONE", emptyList())
            delay(500) // Activity run intent is foreground; settle its rendering before counters can open.
            val worker = RealCaptureAbEngine(context)
            engine = worker
            val outcome = worker.run(app, images)
            finalRows = outcome.rows
            finalCode = outcome.code
            finalStatus = if (outcome.code == "NONE") "PASS" else "FAIL"
            // Engine returned only after all request builders/timers retired. Clear borrowed images before DONE.
            images.forEach { it.png.fill(0) }; images.clear()
            currentCoroutineContext().ensureActive()
            completed.set(true)
            watchdog?.cancelAndJoin()
            // Stop the read-only EOF monitor while keeping the output half available for the last DONE.
            try { Os.shutdown(connection.fileDescriptor, OsConstants.SHUT_RD) }
            catch (_: Exception) {
                runCatching { connection.close() }
                throw RealCaptureFailure("SOCKET_IO")
            }
            eofMonitor?.cancelAndJoin(); eofMonitor = null
            live.set(false)
            publish(finalStatus, "FINISHED", finalCode, finalRows)
            withContext(Dispatchers.IO) { writer.writeInt(if (finalStatus == "PASS") 3 else -3); writer.flush() }
        } catch (cancelled: CancellationException) {
            finalCode = stopReason.get() ?: "STOPPED"
            finalStatus = if (finalCode in setOf("STOPPED", "SOCKET_EOF")) "CANCELLED" else "FAIL"
        } catch (failure: Exception) {
            finalCode = stopReason.get() ?: when (failure) {
                is RealCaptureFailure -> failure.code
                is EOFException -> "SOCKET_EOF"
                is IOException -> "SOCKET_IO"
                else -> "INTERNAL_ERROR"
            }
            finalStatus = if (finalCode in setOf("STOPPED", "SOCKET_EOF")) "CANCELLED" else "FAIL"
        } catch (_: OutOfMemoryError) {
            finalCode = "MEMORY_GUARD"; finalStatus = "FAIL"
        } finally {
            withContext(NonCancellable) {
                completed.set(true)
                closeIo()
                eofMonitor?.cancelAndJoin()
                watchdog?.cancelAndJoin()
                // An exception cannot escape Engine.run until its NonCancellable worker joins finished.
                images.forEach { it.png.fill(0) }; images.clear()
                finalRows = engine?.completedRows?.toList() ?: finalRows
                publish(finalStatus, "FINISHED", finalCode, finalRows)
                live.set(false)
                scope.cancel()
            }
        }
    }

    private companion object {
        const val MAGIC = 0x52414233
        fun shutdownAndClose(fd: ParcelFileDescriptor?) {
            if (fd == null) return
            runCatching { Os.shutdown(fd.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { fd.close() }
        }
    }
}
