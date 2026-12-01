package org.mobileharness.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.mobileharness.app.core.RunFailure
import org.mobileharness.app.measurement.MeasureStage
import org.mobileharness.app.measurement.PerformanceMarkers
import org.mobileharness.app.model.ModelTransport
import org.mobileharness.app.model.OneShotJsonBody
import org.mobileharness.app.model.transportFailure
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Closed provenance for test images; real App pixels never leave the phone's loopback endpoint. */
internal enum class VisualLoopbackSource { SYNTHETIC_ONLY, REAL_APP_LOCAL_ONLY }

/** Pure protocol seam for geometry admission and the authenticated receiver echo. */
internal object VisualLoopbackGeometry {
    fun accepts(source: VisualLoopbackSource, width: Int?, height: Int?): Boolean {
        if (width == null && height == null) return true
        return source == VisualLoopbackSource.REAL_APP_LOCAL_ONLY && width != null && height != null &&
            width in 1..4096 && height in 1..4096 && width.toLong() * height * 4L <= 40L * 1024 * 1024
    }
    fun echoMatches(width: Int?, height: Int?, widthHeaders: List<String>, heightHeaders: List<String>) =
        (width == null && height == null) || (width != null && height != null &&
            widthHeaders == listOf(width.toString()) && heightHeaders == listOf(height.toString()))
}

/** Isolated loopback transport. No production endpoint, trust store or key is touched. */
internal class DebugVisualLoopbackTransport(
    private val context: Context,
    private val rateMbps: Int,
    private val sourceKind: VisualLoopbackSource = VisualLoopbackSource.SYNTHETIC_ONLY,
    private val expectedWidth: Int? = null,
    private val expectedHeight: Int? = null,
) : ModelTransport, Closeable {
    init {
        require(VisualLoopbackGeometry.accepts(sourceKind, expectedWidth, expectedHeight))
    }
    private var lease: VisualReceiverLease? = null
    private var client: OkHttpClient? = null
    private val active = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())
    private val attempted = AtomicBoolean()
    var lastReceiverCpuMs: Long? = null
        private set
    /** Server readBody entry -> paced body-consumed. Excludes header/array setup, TLS, decode and response. */
    var lastReceiverBodyReadNs: Long? = null
        private set
    var completedExchanges: Int = 0
        private set

    suspend fun initialize() {
        check(rateMbps in setOf(1, 5, 20) && lease == null && client == null)
        val owned = VisualReceiverLease.open(context.applicationContext)
        try {
            val certificate = withContext(Dispatchers.IO) {
                CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(owned.certificate)) as X509Certificate
            }
            val store = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("visual-loopback-only", certificate) }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
                .trustManagers.filterIsInstance<X509TrustManager>().single()
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            client = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust)
                .proxy(Proxy.NO_PROXY)
                .connectionSpecs(listOf(okhttp3.ConnectionSpec.Builder(okhttp3.ConnectionSpec.MODERN_TLS).tlsVersions(okhttp3.TlsVersion.TLS_1_2).build()))
                .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).cache(null)
                .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .connectTimeout(15, TimeUnit.SECONDS).readTimeout(300, TimeUnit.SECONDS)
                .writeTimeout(300, TimeUnit.SECONDS).callTimeout(300, TimeUnit.SECONDS).build()
            // OkHttp's default hostname verifier validates the fixed endpoint against the cert SAN.
            lease = owned
        } catch (failure: Throwable) { owned.close(); throw failure }
    }

    override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
        if (endpoint != ENDPOINT || !attempted.compareAndSet(false, true)) throw RunFailure("COORDINATOR", "INVALID_STATE")
        val selected = client ?: throw RunFailure("COORDINATOR", "INVALID_STATE")
        val requestBody = OneShotJsonBody(body)
        try {
            return suspendCancellableCoroutine { continuation ->
                // The key parameter is deliberately never forwarded. Both declared source kinds
                // are authorized diagnostic pixels in RAM, sent only to this fixed local endpoint.
                val sourceHeader = when (sourceKind) {
                    VisualLoopbackSource.SYNTHETIC_ONLY -> "X-Visual-Synthetic-Only"
                    VisualLoopbackSource.REAL_APP_LOCAL_ONLY -> "X-Visual-Real-App-Local-Only"
                }
                val builder = Request.Builder().url(ENDPOINT).header("X-Visual-Rate", rateMbps.toString())
                    .header(sourceHeader, "1").header("X-Visual-Capability", checkNotNull(lease).capability)
                    .header("Connection", "close")
                if (expectedWidth != null && expectedHeight != null) {
                    builder.header("X-Visual-Width", expectedWidth.toString()).header("X-Visual-Height", expectedHeight.toString())
                }
                val request = builder.post(requestBody).build()
                val call = selected.newCall(request); active.add(call)
                continuation.invokeOnCancellation { call.cancel() }
                if (!continuation.isActive) { active.remove(call); call.cancel(); return@suspendCancellableCoroutine }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        active.remove(call)
                        if (continuation.isActive) continuation.resumeWithException(transportFailure(e))
                    }
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val bytes = PerformanceMarkers.measure(MeasureStage.HTTP_RESPONSE_READ) {
                                response.use { value ->
                                    if (!value.isSuccessful) throw RunFailure("MODEL", "API_ERROR", httpStatus = value.code)
                                    val cpu = value.header("X-Visual-Receiver-Cpu-Ms")?.toLongOrNull()
                                    if (cpu == null || cpu !in 0..300_000) throw RunFailure("MODEL", "INVALID_OUTPUT")
                                    val bodyReadNs = value.header("X-Visual-Receiver-Body-Read-Ns")?.toLongOrNull()
                                    if (bodyReadNs == null || bodyReadNs !in 1..300_000_000_000L ||
                                        value.header("X-Visual-Source-Kind") != sourceKind.name)
                                        throw RunFailure("MODEL", "INVALID_OUTPUT")
                                    if (!VisualLoopbackGeometry.echoMatches(expectedWidth, expectedHeight,
                                            value.headers("X-Visual-Width"), value.headers("X-Visual-Height")))
                                        throw RunFailure("MODEL", "INVALID_OUTPUT")
                                    val responseBody = value.body ?: throw RunFailure("MODEL", "INVALID_OUTPUT")
                                    val source = responseBody.source()
                                    if (source.request(65_537)) throw RunFailure("MODEL", "INVALID_OUTPUT")
                                    source.readByteArray().also {
                                        lastReceiverCpuMs = cpu; lastReceiverBodyReadNs = bodyReadNs; completedExchanges++
                                    }
                                }
                            }
                            if (continuation.isActive) continuation.resume(bytes) else bytes.fill(0)
                        } catch (failure: Exception) {
                            val safe = when (failure) {
                                is RunFailure -> failure
                                is IOException -> transportFailure(failure)
                                else -> RunFailure("MODEL", "TRANSPORT_ERROR")
                            }
                            if (continuation.isActive) continuation.resumeWithException(safe)
                        } finally { active.remove(call) }
                    }
                })
            }
        } finally { requestBody.retireAndAwaitReader() }
    }

    override fun cancelAll() { active.toList().forEach { it.cancel() } }
    override fun close() {
        cancelAll()
        client?.let { value -> value.connectionPool.evictAll(); value.dispatcher.executorService.shutdown() }
        client = null; lease?.close(); lease = null
    }

    companion object {
        const val ENDPOINT = "https://127.0.0.1:18443/chat/completions"
        /** Hold one lease outside the complete condition so per-trial TLS clients share only the server. */
        suspend fun holdServer(context: Context): Closeable = VisualReceiverLease.open(context.applicationContext)

        /**
         * Batch-final cleanup only, after every client/server lease is closed. No hot-window
         * polling: wait for the remote worker's actual terminal, not just unbind/STOP delivery.
         */
        suspend fun stopReceiverAndAwait(context: Context, timeoutMs: Long = 15_000): Boolean {
            if (timeoutMs !in 1..30_000) return false
            return withContext(NonCancellable) {
                try {
                    withTimeoutOrNull(timeoutMs) {
                        val local = context.applicationContext
                        val authority = "org.mobileharness.app.measurement.visualhttps.control"
                        val uri = Uri.parse("content://$authority")
                        withContext(Dispatchers.IO) {
                            val pm = local.packageManager
                            val application = pm.getApplicationInfo("org.mobileharness.app.measurement", 0)
                            val provider = pm.resolveContentProvider(authority, 0) ?: throw IOException("RECEIVER_UNAVAILABLE")
                            if (provider.packageName != "org.mobileharness.app.measurement" ||
                                provider.applicationInfo.uid != application.uid ||
                                pm.checkSignatures(local.packageName, provider.packageName) != PackageManager.SIGNATURE_MATCH)
                                throw IOException("RECEIVER_PEER_REJECTED")
                            local.contentResolver.call(uri, "retire", null, null) ?: throw IOException("RECEIVER_UNAVAILABLE")
                        }
                        while (true) {
                            val value = withContext(Dispatchers.IO) { local.contentResolver.call(uri, "status", null, null) }
                                ?: throw IOException("RECEIVER_UNAVAILABLE")
                            val worker = value.get("worker_alive") as? Boolean ?: throw IOException("RECEIVER_STATUS_INVALID")
                            val socket = value.get("socket_active") as? Boolean ?: throw IOException("RECEIVER_STATUS_INVALID")
                            if (!worker && !socket && value.getString("status") in setOf("STOPPED", "FAILED")) return@withTimeoutOrNull true
                            delay(20)
                        }
                        @Suppress("UNREACHABLE_CODE")
                        false
                    } ?: false
                } catch (_: Exception) { false }
            }
        }
    }
}

private class VisualReceiverLease(private val context: Context) : Closeable {
    private val connected = CompletableDeferred<IBinder>()
    private var bound = false
    var certificate: ByteArray = byteArrayOf()
        private set
    var capability: String = ""
        private set
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { connected.complete(service) }
        override fun onServiceDisconnected(name: ComponentName) { if (!connected.isCompleted) connected.completeExceptionally(IOException("RECEIVER_DISCONNECTED")) }
        override fun onNullBinding(name: ComponentName) { connected.completeExceptionally(IOException("RECEIVER_BIND_FAILED")) }
        override fun onBindingDied(name: ComponentName) { if (!connected.isCompleted) connected.completeExceptionally(IOException("RECEIVER_BIND_FAILED")) }
    }
    private suspend fun initialize() {
        val pm = context.packageManager
        val application = pm.getApplicationInfo(PACKAGE, 0)
        val provider = pm.resolveContentProvider(AUTHORITY, 0) ?: throw IOException("RECEIVER_UNAVAILABLE")
        if (provider.packageName != PACKAGE || provider.applicationInfo.uid != application.uid ||
            pm.checkSignatures(context.packageName, PACKAGE) != PackageManager.SIGNATURE_MATCH)
            throw IOException("RECEIVER_PEER_REJECTED")
        withContext(Dispatchers.Main.immediate) {
            bound = context.bindService(Intent().setComponent(ComponentName(PACKAGE, SERVICE)), connection, Context.BIND_AUTO_CREATE)
            if (!bound) throw IOException("RECEIVER_BIND_FAILED")
        }
        val binder = withTimeout(15_000) { connected.await() }
        withContext(Dispatchers.IO) {
            val data = Parcel.obtain(); val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("org.mobileharness.visual.receiver")
                if (!binder.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)) throw IOException("RECEIVER_BIND_FAILED")
                reply.readException()
            } finally { data.recycle(); reply.recycle() }
        }
        withTimeout(15_000) {
            while (true) {
                val value = withContext(Dispatchers.IO) { context.contentResolver.call(Uri.parse("content://$AUTHORITY"), "status", null, null) }
                    ?: throw IOException("RECEIVER_UNAVAILABLE")
                when (value.getString("status")) {
                    "READY" -> {
                        if (value.getInt("port") != 18443) throw IOException("RECEIVER_PEER_REJECTED")
                        certificate = value.getByteArray("certificate") ?: throw IOException("RECEIVER_CERTIFICATE_MISSING")
                        if (certificate.size !in 256..8192) throw IOException("RECEIVER_CERTIFICATE_INVALID")
                        capability = value.getString("capability")?.takeIf { it.length == 32 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
                            ?: throw IOException("RECEIVER_CAPABILITY_INVALID")
                        return@withTimeout
                    }
                    "FAILED", "STOPPING", "STOPPED" -> throw IOException("RECEIVER_UNAVAILABLE")
                    "STARTING" -> delay(50)
                    else -> throw IOException("RECEIVER_UNAVAILABLE")
                }
            }
        }
    }
    override fun close() {
        certificate.fill(0); certificate = byteArrayOf(); capability = ""
        if (bound) { bound = false; runCatching { context.unbindService(connection) } }
    }
    companion object {
        private const val PACKAGE = "org.mobileharness.app.measurement"
        private const val SERVICE = "org.mobileharness.app.measurement.VisualLoopbackService"
        private const val AUTHORITY = "org.mobileharness.app.measurement.visualhttps.control"
        suspend fun open(context: Context): VisualReceiverLease {
            val value = VisualReceiverLease(context)
            try { value.initialize(); return value }
            catch (failure: Throwable) { withContext(NonCancellable) { value.close() }; throw failure }
        }
    }
}
