package org.mobileharness.app.measurement

import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.model.StrictJson
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** Signature-protected bound service, confined by the measurement manifest to :visual_receiver. */
class VisualLoopbackService : Service() {
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == IBinder.INTERFACE_TRANSACTION) { reply?.writeString(DESCRIPTOR); return true }
            if (code != START && code != STOP) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            authorizeVisualCaller(this@VisualLoopbackService)
            if (!BuildConfig.MEASUREMENT_ENABLED) throw SecurityException("MEASUREMENT_DISABLED")
            if (code == START) VisualLoopbackRegistry.start() else VisualLoopbackRegistry.stop()
            reply?.writeNoException()
            return true
        }
    }
    override fun onBind(intent: Intent): IBinder = binder
    override fun onDestroy() { VisualLoopbackRegistry.stop(); super.onDestroy() }
    companion object {
        const val DESCRIPTOR = "org.mobileharness.visual.receiver"
        const val START = IBinder.FIRST_CALL_TRANSACTION
        const val STOP = IBinder.FIRST_CALL_TRANSACTION + 1
    }
}

/** Public certificate and closed counters only. No image/body/key/file interfaces exist. */
class VisualLoopbackControlProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val owner = context ?: throw SecurityException("UNAUTHORIZED_PEER")
        authorizeVisualCaller(owner)
        if (!BuildConfig.MEASUREMENT_ENABLED || method !in setOf("status", "retire") || arg != null || extras?.isEmpty == false)
            throw IllegalArgumentException("INVALID_ARGUMENT")
        if (method == "retire") VisualLoopbackRegistry.stop()
        return VisualLoopbackRegistry.snapshot()
    }
    private fun unsupported(): Nothing { authorizeVisualCaller(checkNotNull(context)); throw UnsupportedOperationException("UNSUPPORTED_METHOD") }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = unsupported()
    override fun getType(uri: Uri): String? = unsupported()
    override fun insert(uri: Uri, values: ContentValues?): Uri? = unsupported()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()
}

private fun authorizeVisualCaller(context: Context) {
    context.enforceCallingPermission(RealCaptureAbInputProvider.PERMISSION, "UNAUTHORIZED_PEER")
    val expected = try { context.packageManager.getApplicationInfo("org.mobileharness.app", 0).uid }
        catch (_: PackageManager.NameNotFoundException) { throw SecurityException("UNAUTHORIZED_PEER") }
    if (Binder.getCallingUid() != expected || context.packageManager.checkSignatures(expected, Process.myUid()) != PackageManager.SIGNATURE_MATCH)
        throw SecurityException("UNAUTHORIZED_PEER")
}

internal object VisualLoopbackRegistry {
    private var worker: Thread? = null
    private val stopping = AtomicBoolean()
    @Volatile private var server: SSLServerSocket? = null
    @Volatile private var active: SSLSocket? = null
    private var certificate: ByteArray? = null
    private var capability: String? = null
    private var status = "STOPPED"
    private var code = "NONE"
    private var served = 0
    private var failed = 0
    private var lastCpuMs = 0L
    private var lastBodyBytes = 0
    @Synchronized fun start() {
        if (worker?.isAlive == true) return
        stopping.set(false); status = "STARTING"; code = "NONE"
        served = 0; failed = 0; lastCpuMs = 0; lastBodyBytes = 0
        worker = Thread(::serve, "visual-loopback-receiver").apply { isDaemon = true; start() }
    }
    @Synchronized fun stop() {
        stopping.set(true)
        if (worker?.isAlive == true) status = "STOPPING"
        runCatching { active?.close() }; runCatching { server?.close() }; worker?.interrupt()
    }
    @Synchronized fun snapshot(): Bundle = Bundle().apply {
        putString("status", status); putString("code", code); putInt("port", PORT)
        putInt("served", served); putInt("failed", failed); putLong("last_cpu_ms", lastCpuMs)
        putInt("last_body_bytes", lastBodyBytes)
        // A requested stop is not retirement. The caller can wait until the actual
        // worker exited its body/decode/finally path and no accepted socket remains.
        putBoolean("worker_alive", worker?.isAlive == true)
        putBoolean("socket_active", active != null)
        if (status == "READY") {
            certificate?.let { putByteArray("certificate", it.copyOf()) }
            capability?.let { putString("capability", it) }
        }
    }
    private fun serve() {
        var identity: VisualLoopbackIdentity? = null
        try {
            val generated = VisualLoopbackCertificate.create()
            identity = generated
            // Explicit software keystore, initialized without a stream: never AndroidKeyStore or a file.
            val keyStore = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            val ephemeralPassword = CharArray(0)
            val managers = try {
                keyStore.setKeyEntry("visual-synthetic", generated.privateKey, ephemeralPassword, arrayOf(generated.certificate))
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, ephemeralPassword) }
            } finally { ephemeralPassword.fill('\u0000') }
            val ssl = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            val listener = ssl.serverSocketFactory.createServerSocket(PORT, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            listener.enabledProtocols = arrayOf("TLSv1.2")
            server = listener
            val random = ByteArray(24).apply { SecureRandom().nextBytes(this) }
            val requestCapability = try { Base64.getUrlEncoder().withoutPadding().encodeToString(random) } finally { random.fill(0) }
            synchronized(this) {
                certificate = generated.certificate.encoded; capability = requestCapability
                status = if (stopping.get()) "STOPPING" else "READY"
            }
            while (!stopping.get()) {
                val socket = listener.accept() as SSLSocket
                active = socket
                val cpuStart = Process.getElapsedCpuTime()
                try {
                    socket.use { value ->
                        value.enabledProtocols = arrayOf("TLSv1.2"); value.soTimeout = 300_000
                        value.startHandshake()
                        val input = BufferedInputStream(value.inputStream, 8192)
                        val request = VisualLoopbackHttp.readHeaders(input, requestCapability)
                        val body = ByteArray(request.bodyBytes)
                        val bodyReadNs: Long
                        try {
                            bodyReadNs = VisualLoopbackHttp.readBody(input, body, request.rateMbps) { stopping.get() }
                            VisualLoopbackHttp.validateImageBody(body, request.width ?: 1080, request.height ?: 2280)
                        } finally { body.fill(0) }
                        if (stopping.get()) throw InterruptedException()
                        Thread.sleep(500)
                        // Coarse receiver-process CPU includes TLS, receive, parse, decode and the
                        // fixed wait, through this point. It excludes response-write/teardown tails.
                        val cpu = (Process.getElapsedCpuTime() - cpuStart).coerceAtLeast(0)
                        val response = VisualLoopbackHttp.FINISH_RESPONSE.toByteArray(Charsets.UTF_8)
                        val header = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${response.size}\r\n" +
                            "Connection: close\r\nX-Visual-Receiver-Cpu-Ms: $cpu\r\n" +
                            "X-Visual-Receiver-Body-Read-Ns: $bodyReadNs\r\nX-Visual-Source-Kind: ${request.sourceKind.name}\r\n" +
                            (request.width?.let { "X-Visual-Width: $it\r\nX-Visual-Height: ${request.height}\r\n" } ?: "") + "\r\n"
                        val output = value.outputStream
                        output.write(header.toByteArray(Charsets.US_ASCII)); output.write(response); output.flush()
                        response.fill(0)
                        synchronized(this) { served++; lastCpuMs = cpu; lastBodyBytes = request.bodyBytes }
                    }
                } catch (_: Exception) {
                    if (!stopping.get()) synchronized(this) { failed++; code = "REQUEST_FAILED" }
                    runCatching { socket.close() }
                } finally { active = null }
            }
        } catch (_: Exception) {
            if (!stopping.get()) synchronized(this) { status = "FAILED"; code = "SERVER_FAILED" }
        } finally {
            runCatching { active?.close() }; runCatching { server?.close() }
            active = null; server = null
            runCatching { identity?.privateKey?.destroy() }
            synchronized(this) { certificate?.fill(0); certificate = null; capability = null; if (status != "FAILED") status = "STOPPED" }
        }
    }
    const val PORT = 18443
}

internal enum class VisualLoopbackSourceKind { SYNTHETIC_ONLY, REAL_APP_LOCAL_ONLY }
internal data class VisualLoopbackRequest(val bodyBytes: Int, val rateMbps: Int, val sourceKind: VisualLoopbackSourceKind,
    val width: Int? = null, val height: Int? = null)

/** Narrow authenticated loopback diagnostics. Real App pixels are local/RAM only, never mislabeled synthetic. */
internal object VisualLoopbackHttp {
    const val MAX_BODY_BYTES = 32 * 1024 * 1024
    const val PREFIX = "data:image/png;base64,"
    const val FINISH_RESPONSE = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"visual_synthetic_finish","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"completed\",\"message\":\"Synthetic visual observation checked\"}"}}]}}]}"""
    private val CONTROL_HEADERS = setOf("x-visual-synthetic-only", "x-visual-real-app-local-only", "x-visual-capability", "x-visual-rate",
        "x-visual-width", "x-visual-height")
    fun readHeaders(input: InputStream, expectedCapability: String): VisualLoopbackRequest {
        var total = 0
        fun line(): String {
            val output = ByteArrayOutputStream()
            var previous = -1
            while (true) {
                val value = input.read()
                require(value >= 0 && ++total <= 16_384) { "INVALID_HEADERS" }
                if (previous == 13 && value == 10) break
                require(value in 9..126 && value != 10) { "INVALID_HEADERS" }
                if (previous >= 0) output.write(previous)
                previous = value
            }
            return output.toString(Charsets.US_ASCII.name())
        }
        require(line() == "POST /chat/completions HTTP/1.1") { "INVALID_REQUEST_LINE" }
        val headers = mutableMapOf<String, String>()
        while (true) {
            val row = line(); if (row.isEmpty()) break
            val split = row.indexOf(':'); require(split > 0) { "INVALID_HEADERS" }
            val name = row.substring(0, split).lowercase(java.util.Locale.ROOT)
            require(headers.put(name, row.substring(split + 1).trim()) == null) { "DUPLICATE_HEADER" }
        }
        require("transfer-encoding" !in headers) { "INVALID_HEADERS" }
        // Exactly one explicit provenance marker is required. Unknown visual control headers
        // cannot silently select a source kind or alter this closed diagnostic protocol.
        require(headers.keys.none { it.startsWith("x-visual-") && it !in CONTROL_HEADERS }) { "INVALID_HEADERS" }
        val synthetic = headers["x-visual-synthetic-only"]
        val realApp = headers["x-visual-real-app-local-only"]
        val sourceKind = when {
            synthetic == "1" && realApp == null -> VisualLoopbackSourceKind.SYNTHETIC_ONLY
            realApp == "1" && synthetic == null -> VisualLoopbackSourceKind.REAL_APP_LOCAL_ONLY
            else -> throw IllegalArgumentException("INVALID_HEADERS")
        }
        require(headers["x-visual-capability"] == expectedCapability) { "UNAUTHORIZED_REQUEST" }
        val widthText = headers["x-visual-width"]; val heightText = headers["x-visual-height"]
        require((widthText == null) == (heightText == null)) { "INVALID_HEADERS" }
        var width: Int? = null; var height: Int? = null
        if (widthText != null && heightText != null) {
            require(sourceKind == VisualLoopbackSourceKind.REAL_APP_LOCAL_ONLY &&
                widthText.matches(Regex("[1-9][0-9]{0,3}")) && heightText.matches(Regex("[1-9][0-9]{0,3}"))) { "INVALID_HEADERS" }
            width = widthText.toIntOrNull(); height = heightText.toIntOrNull()
            require(width != null && height != null && acceptsDimensions(width, height, width, height)) { "INVALID_HEADERS" }
        }
        require(headers["content-type"]?.substringBefore(';')?.trim() == "application/json") { "INVALID_HEADERS" }
        val length = headers["content-length"]?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull()
        val rate = headers["x-visual-rate"]?.toIntOrNull()
        require(length != null && length in 1..MAX_BODY_BYTES && rate in setOf(1, 5, 20)) { "INVALID_HEADERS" }
        return VisualLoopbackRequest(length, checkNotNull(rate), sourceKind, width, height)
    }

    /** Actual receiver body-read/pacing wall interval, excluding headers/TLS/decode/response. */
    fun readBody(input: InputStream, body: ByteArray, rateMbps: Int, stopped: () -> Boolean): Long {
        require(rateMbps in setOf(1, 5, 20))
        val start = System.nanoTime(); var received = 0
        while (received < body.size) {
            if (stopped()) throw InterruptedException()
            val count = input.read(body, received, minOf(16_384, body.size - received))
            require(count > 0) { "BODY_INCOMPLETE" }; received += count
            val target = start + received.toLong() * 8_000L / rateMbps
            while (true) {
                if (stopped()) throw InterruptedException()
                val remaining = target - System.nanoTime(); if (remaining <= 0) break
                Thread.sleep(minOf(remaining, 20_000_000L) / 1_000_000L, (minOf(remaining, 20_000_000L) % 1_000_000L).toInt())
            }
        }
        return System.nanoTime() - start
    }

    fun acceptsDimensions(actualWidth: Int, actualHeight: Int, expectedWidth: Int = 1080, expectedHeight: Int = 2280) =
        expectedWidth in 1..4096 && expectedHeight in 1..4096 &&
            expectedWidth.toLong() * expectedHeight * 4L <= 40L * 1024 * 1024 &&
            actualWidth == expectedWidth && actualHeight == expectedHeight

    fun validateImageBody(body: ByteArray, expectedWidth: Int = 1080, expectedHeight: Int = 2280) {
        require(acceptsDimensions(expectedWidth, expectedHeight, expectedWidth, expectedHeight)) { "INVALID_DIMENSIONS" }
        val root = StrictJson.parse(body.toString(Charsets.UTF_8)).asJsonObject
        val messages = root.getAsJsonArray("messages") ?: error("INVALID_BODY")
        var images = 0
        for (message in messages) {
            val content = message.asJsonObject.get("content")
            if (content?.isJsonArray != true) continue
            for (part in content.asJsonArray) {
                val item = part.asJsonObject
                if (item.get("type")?.asString != "image_url") continue
                val url = item.getAsJsonObject("image_url")?.get("url")?.asString ?: error("INVALID_IMAGE")
                require(url.startsWith(PREFIX)) { "INVALID_IMAGE" }
                val png = Base64.getDecoder().decode(url.substring(PREFIX.length))
                var bitmap: Bitmap? = null
                try {
                    require(png.size in 8..16 * 1024 * 1024 && png.take(8).toByteArray().contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))) { "INVALID_IMAGE" }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
                    require(acceptsDimensions(bounds.outWidth, bounds.outHeight, expectedWidth, expectedHeight)) { "INVALID_DIMENSIONS" }
                    bitmap = BitmapFactory.decodeByteArray(png, 0, png.size,
                        BitmapFactory.Options().apply { inScaled = false; inPreferredConfig = Bitmap.Config.ARGB_8888 })
                    require(bitmap != null && acceptsDimensions(bitmap.width, bitmap.height, expectedWidth, expectedHeight)) { "DECODE_FAILED" }
                    images++
                } finally { bitmap?.recycle(); png.fill(0) }
            }
        }
        require(images == 1) { "IMAGE_COUNT" }
    }
}
