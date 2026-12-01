package org.mobileharness.app.model

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.mobileharness.app.core.GuiContext
import org.mobileharness.app.core.GuiReply
import org.mobileharness.app.core.ModelGateway
import org.mobileharness.app.core.ModelProfile
import org.mobileharness.app.core.PlannerContext
import org.mobileharness.app.core.PlannerDecision
import org.mobileharness.app.core.RunFailure
import org.mobileharness.app.measurement.MeasureStage
import org.mobileharness.app.measurement.PerformanceMarkers
import org.mobileharness.app.measurement.DeploymentPoint
import org.mobileharness.app.measurement.DeploymentProbe
import org.mobileharness.app.measurement.DeploymentRole
import org.mobileharness.app.measurement.DeploymentWorkKind
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class QwenGateway internal constructor(
    assetReader: (String) -> String,
    private val transport: ModelTransport,
    automaticAssetReader: ((String) -> String)? = null,
    private val prepareDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val preparationMode: PreparationMode = PreparationMode.REFERENCE,
    private val preparationObserver: PreparationObserver? = null,
    private val preparationLifecycleObserver: PreparationLifecycleObserver? = null,
    private val preparationCostObserver: PreparationCostObserver? = null,
    private val keyResolver: (ModelProfile) -> String = { it.apiKey },
) : ModelGateway {
    /** Closed policy enum for local verification; contains no request or profile data. */
    internal val requestPreparationMode: PreparationMode get() = preparationMode
    constructor(context: Context) : this(context, { it.apiKey })

    constructor(context: Context, keyResolver: (ModelProfile) -> String) : this(context, keyResolver, PreparationDefaults.productionMode)

    internal constructor(context: Context, keyResolver: (ModelProfile) -> String, preparationMode: PreparationMode) : this(
        { name -> context.applicationContext.assets.open(PromptBundles.assetPath("1.1.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
        OkHttpModelTransport(),
        { name -> context.applicationContext.assets.open(PromptBundles.assetPath("1.2.0", name)).bufferedReader(Charsets.UTF_8).use { it.readText() } },
        preparationMode = preparationMode,
        keyResolver = keyResolver,
    )

    private val assembler = ModelRequestAssembler(assetReader)
    private val automaticAssembler by lazy {
        automaticAssetReader?.let { reader -> ModelRequestAssembler(reader).also {
            require(it.executionTools == assembler.executionTools && it.observationTools == assembler.observationTools)
        } }
    }
    private val protocol = QwenProtocol(assembler.executionTools, assembler.observationTools)
    private val flashProtocol by lazy { QwenProtocol(FlashToolProtocol.tools(assembler.executionTools),
        FlashToolProtocol.tools(assembler.observationTools), flashWireNames = true) }
    /** Debug inspection receives only fixed enums/counts, never response text or arguments. */
    internal var protocolDiagnosticObserver: ((ProtocolDiagnostic) -> Unit)? = null
    private val lock = Any()
    private var generation = 0L
    private var preparationSequence = 0L
    private var prepared: Prepared? = null
    private var activePreparation: PreparationControl? = null
    private val jobs = HashSet<Job>()
    private class Prepared(val context: Any, val generation: Long, val endpoint: String, val key: String,
        val body: ByteArray, val control: PreparationControl) {
        var signalEpoch: Long? = null
    }
    private class Preparation(val generation: Long, val sequence: Long, val displaced: Prepared?, val control: PreparationControl)

    override suspend fun prepareGui(context: GuiContext) {
        prepareOnWorker(cache = true, measured = true, role = PreparationRole.GUI) { generation, control -> buildGui(context, generation, control) }
    }

    override suspend fun preparePlanner(context: PlannerContext) {
        prepareOnWorker(cache = true, measured = true, role = PreparationRole.PLANNER) { generation, control -> buildPlanner(context, generation, control) }
    }

    override suspend fun gui(context: GuiContext): GuiReply {
        val request = takePrepared(context) ?: prepareOnWorker(cache = false, role = PreparationRole.GUI) { generation, control -> buildGui(context, generation, control) }
        return execute(request) { response ->
            val text = decode(response)
            val allowAuxiliaryText = context.options.adapterVersion in setOf("1.3.0", "1.4.0", "1.5.0", "1.6.0", FlashToolProtocol.VERSION)
            val guiProtocol = if (context.options.adapterVersion == FlashToolProtocol.VERSION) flashProtocol else protocol
            protocolDiagnosticObserver?.let { observer ->
                val diagnostic = guiProtocol.inspectGui(text, context.phase, allowAuxiliaryText = allowAuxiliaryText).copy(
                    correctionState = if (context.options.adapterVersion in setOf("1.6.0", FlashToolProtocol.VERSION) &&
                        GuiProtocolCorrection.reason(context.protocolFailureReason) != null)
                        ProtocolCorrectionState.PARAMETER_FEEDBACK else ProtocolCorrectionState.NONE)
                runCatching { observer(diagnostic) }
            }
            guiProtocol.gui(text, context.phase, allowAuxiliaryText = allowAuxiliaryText)
        }
    }

    override suspend fun planner(context: PlannerContext): PlannerDecision {
        val request = takePrepared(context) ?: prepareOnWorker(cache = false, role = PreparationRole.PLANNER) { generation, control -> buildPlanner(context, generation, control) }
        return execute(request) { response ->
            val text = decode(response)
            protocolDiagnosticObserver?.let { observer ->
                val diagnostic = protocol.inspectPlanner(text, context.callIndex)
                runCatching { observer(diagnostic) }
            }
            protocol.planner(text, context.callIndex)
        }
    }

    private fun buildGui(context: GuiContext, requestGeneration: Long, control: PreparationControl): Prepared {
        val url = endpoint(context.options.gui.baseUrl)
        val key = control.stage(PreparationStage.KEY) { resolveKey(context.options.gui) }
        control.checkpoint(PreparationStage.KEY)
        val body = assembler(context.options.promptBundleVersion).gui(context, control)
        control.bodyCreated()
        try { return Prepared(context, requestGeneration, url, key, body, control) }
        catch (failure: Throwable) { body.fill(0); control.bodyCleared(); throw failure }
    }

    private fun buildPlanner(context: PlannerContext, requestGeneration: Long, control: PreparationControl): Prepared {
        val url = endpoint(context.options.planner.baseUrl)
        val key = control.stage(PreparationStage.KEY) { resolveKey(context.options.planner) }
        control.checkpoint(PreparationStage.KEY)
        val body = assembler(context.options.promptBundleVersion).planner(context, control)
        control.bodyCreated()
        try { return Prepared(context, requestGeneration, url, key, body, control) }
        catch (failure: Throwable) { body.fill(0); control.bodyCleared(); throw failure }
    }

    /** Expensive preparation never holds the cancellation lock. Only the latest reservation may publish. */
    private fun prepareRequest(
        cache: Boolean, role: PreparationRole, checkActive: () -> Unit,
        workerControl: AtomicReference<PreparationControl?>,
        signalEpoch: Long?,
        build: (Long, PreparationControl) -> Prepared,
    ): Prepared {
        val reservation = synchronized(lock) {
            activePreparation?.invalidate()
            val displaced = prepared
            prepared = null
            val control = PreparationControl(preparationMode, checkActive, preparationObserver,
                preparationLifecycleObserver, preparationCostObserver)
            activePreparation = control
            Preparation(generation, ++preparationSequence, displaced, control)
        }
        reservation.displaced?.let(::clearBody)
        val control = reservation.control
        workerControl.set(control)
        control.started(role)
        var candidate: Prepared? = null
        try {
            control.boundary()
            val request = build(reservation.generation, control)
            request.signalEpoch = signalEpoch
            candidate = request
            control.boundary()
            synchronized(lock) {
                if (reservation.generation != generation || reservation.sequence != preparationSequence)
                    throw CancellationException()
                if (cache) prepared = request
            }
            control.workExited()
            return request
        } catch (failure: Throwable) {
            control.workExited()
            candidate?.let(::clearBody)
            throw failure
        } finally {
            synchronized(lock) { if (activePreparation === control) activePreparation = null }
        }
    }

    /** withContext can cancel while delivering its result; retain ownership until that handoff succeeds. */
    private suspend fun prepareOnWorker(
        cache: Boolean, measured: Boolean = false, role: PreparationRole,
        build: (Long, PreparationControl) -> Prepared,
    ): Prepared {
        // Capture before dispatch: late worker completion must retain its original observer scope.
        val signalEpoch = DeploymentProbe.signalEpoch()
        val handoff = AtomicReference<Prepared?>()
        val workerControl = AtomicReference<PreparationControl?>()
        try {
            return withContext(prepareDispatcher) {
                val owner = currentCoroutineContext()
                try {
                    val request = if (measured) PerformanceMarkers.measure(MeasureStage.REQUEST_PREFLIGHT) {
                        prepareRequest(cache, role, { owner.ensureActive() }, workerControl, signalEpoch, build)
                    } else prepareRequest(cache, role, { owner.ensureActive() }, workerControl, signalEpoch, build)
                    handoff.set(request)
                    request
                } finally {
                    // Include worker-local cleanup, measurement unwinding and result publication.
                    // A cancelled dispatcher handoff may still wipe the body later on the caller.
                    workerControl.get()?.workerCleaned()
                }
            }
        } catch (cancelled: CancellationException) {
            handoff.get()?.let { request ->
                if (cache) discardPrepared(request) else clearBody(request)
            }
            throw cancelled
        }
    }

    private fun takePrepared(context: Any): Prepared? = synchronized(lock) {
        prepared?.takeIf { it.context === context }?.also { prepared = null }
    }

    private fun discardPrepared(request: Prepared) {
        val orphan = synchronized(lock) {
            prepared?.takeIf { it === request }?.also { prepared = null }
        }
        orphan?.let(::clearBody)
    }

    private fun clearBody(request: Prepared) {
        val size = request.body.size.toLong()
        request.control.cost(PreparationCostStage.BODY_CLEANUP,
            capacityBytes = size, writtenBytes = size, clearedBytes = size) { request.body.fill(0) }
        request.control.bodyCleared()
    }

    private fun assembler(version: String): ModelRequestAssembler = when (version) {
        "1.1.0" -> assembler
        "1.2.0" -> automaticAssembler ?: throw RunFailure("COORDINATOR", "INVALID_STATE")
        else -> throw RunFailure("COORDINATOR", "INVALID_STATE")
    }

    private suspend fun <T> execute(request: Prepared, parse: (ByteArray) -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        var deploymentResponseStarted = false
        var responseBufferReturned = false
        try {
            synchronized(lock) {
                if (request.generation != generation) throw CancellationException()
                jobs.add(job)
            }
            currentCoroutineContext().ensureActive()
            val transportOwner = DeploymentProbe.beginOwned(DeploymentWorkKind.TRANSPORT)
            val response = try { transport.exchange(request.endpoint, request.key, request.body) }
                finally { DeploymentProbe.endOwned(transportOwner) }
            responseBufferReturned = true
            try {
                currentCoroutineContext().ensureActive()
                if (DeploymentProbe.isActive) {
                    emitDeploymentResponse(DeploymentPoint.RESPONSE_BYTES_READY, request)
                    deploymentResponseStarted = true
                }
                PerformanceMarkers.measure(MeasureStage.RESPONSE_PARSE) { parse(response) }
            } finally { response.fill(0) }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (failure: RunFailure) { throw failure
        } catch (_: Exception) { throw RunFailure("MODEL", "TRANSPORT_ERROR")
        } finally {
            clearBody(request)
            synchronized(lock) { jobs.remove(job) }
            if (deploymentResponseStarted) emitDeploymentResponse(DeploymentPoint.RESPONSE_LOCAL_END, request)
            else if (!responseBufferReturned) emitDeploymentResponse(DeploymentPoint.RESPONSE_UNAVAILABLE, request)
        }
    }

    /** Project only fixed metadata; the probe never receives the request context or response. */
    private fun emitDeploymentResponse(point: DeploymentPoint, request: Prepared) {
        if (!DeploymentProbe.isActive) return
        when (val context = request.context) {
            is GuiContext -> DeploymentProbe.emit(point, role = DeploymentRole.GUI, phase = context.phase,
                signalEpoch = request.signalEpoch)
            is PlannerContext -> DeploymentProbe.emit(point, role = DeploymentRole.PLANNER, index = context.callIndex,
                signalEpoch = request.signalEpoch)
        }
    }

    override fun cancelAll() {
        val cancelled = synchronized(lock) {
            generation++
            preparationSequence++
            activePreparation?.invalidate()
            activePreparation = null
            val previous = prepared
            prepared = null
            val active = jobs.toList()
            jobs.clear()
            previous to active
        }
        cancelled.first?.let(::clearBody)
        cancelled.second.forEach { it.cancel() }
        transport.cancelAll()
    }

    private fun resolveKey(profile: ModelProfile): String = PerformanceMarkers.measure(MeasureStage.KEY_RESOLVE) {
        try {
            keyResolver(profile).also { validateKey(it) }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { throw RunFailure("COORDINATOR", "INVALID_STATE") }
    }

    private fun validateKey(key: String) {
        if (key.isBlank() || key.any { it <= ' ' || it >= '\u007f' }) throw RunFailure("COORDINATOR", "INVALID_STATE")
    }

    private fun decode(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) { throw RunFailure("MODEL", "INVALID_OUTPUT", protocolReason = "RESPONSE_UTF8_INVALID") }

    internal companion object {
        fun endpoint(value: String): String {
            val parsed = value.toHttpUrlOrNull() ?: throw RunFailure("COORDINATOR", "INVALID_STATE")
            val hasUserInfo = try { URI(value).rawUserInfo != null } catch (_: Exception) { true }
            if (hasUserInfo || parsed.scheme != "https" || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.query != null || parsed.fragment != null) {
                throw RunFailure("COORDINATOR", "INVALID_STATE")
            }
            val path = parsed.encodedPath.trimEnd('/')
            val normalized = if (path.endsWith("/chat/completions")) path else "$path/chat/completions"
            return parsed.newBuilder().encodedPath(normalized).build().toString()
        }
    }
}

internal interface ModelTransport {
    suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray
    fun cancelAll()
}

internal class RequestReplayBlockedException : IOException()

/** Classification uses only exception types, never messages, URLs, headers or raw causes. */
internal fun transportFailure(error: IOException): RunFailure = RunFailure("MODEL", "TRANSPORT_ERROR", transportReason = when (error) {
    is UnknownHostException -> "DNS_FAILURE"
    is SSLHandshakeException -> "TLS_HANDSHAKE_FAILED"
    is SSLPeerUnverifiedException -> "TLS_PEER_UNVERIFIED"
    is SocketTimeoutException -> "TIMEOUT"
    is ConnectException -> "CONNECT_FAILED"
    is RequestReplayBlockedException -> "REQUEST_REPLAY_BLOCKED"
    else -> "NETWORK_IO"
})

/** Also blocks OkHttp's 503/421 follow-ups, which are independent of its connection-retry flag. */
internal class OneShotJsonBody(private val bytes: ByteArray) : RequestBody() {
    private val written = AtomicBoolean()
    private val readerLock = Any()
    private val readerReleased = CompletableDeferred<Unit>()
    private var reading = false
    private var retired = false
    override fun contentType() = "application/json; charset=utf-8".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) {
        synchronized(readerLock) {
            if (retired || !written.compareAndSet(false, true)) throw RequestReplayBlockedException()
            reading = true
        }
        try {
            PerformanceMarkers.measure(MeasureStage.HTTP_UPLOAD) { sink.write(bytes) }
        } finally {
            val release = synchronized(readerLock) { reading = false; retired }
            if (release) readerReleased.complete(Unit)
        }
    }

    /** Stop new readers before waiting; coroutine cancellation alone is not writer quiescence. */
    internal suspend fun retireAndAwaitReader() {
        val release = synchronized(readerLock) { retired = true; !reading }
        if (release) readerReleased.complete(Unit)
        withContext(NonCancellable) { readerReleased.await() }
    }
}

internal class OkHttpModelTransport(private val callFactory: Call.Factory? = null) : ModelTransport {
    internal val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .cache(null).connectTimeout(15, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build()
    private val active = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())

    override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
        val requestBody = OneShotJsonBody(body)
        try { return exchangeWithBody(endpoint, key, requestBody) }
        finally { requestBody.retireAndAwaitReader() }
    }

    private suspend fun exchangeWithBody(endpoint: String, key: String, requestBody: OneShotJsonBody): ByteArray = suspendCancellableCoroutine { continuation ->
        val request = try { Request.Builder().url(endpoint).header("Authorization", "Bearer $key")
            .post(requestBody).build() }
        catch (_: Exception) { continuation.resumeWithException(RunFailure("COORDINATOR", "INVALID_STATE")); return@suspendCancellableCoroutine }
        val call = (callFactory ?: client).newCall(request)
        active.add(call)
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
                            val responseBody = value.body ?: throw RunFailure("MODEL", "INVALID_OUTPUT", protocolReason = "RESPONSE_BODY_MISSING")
                            // Response bodies never enter a disk cache or diagnostic logger.
                            val source = responseBody.source()
                            if (source.request(8_000_001L)) throw RunFailure("MODEL", "INVALID_OUTPUT", protocolReason = "RESPONSE_TOO_LARGE")
                            source.readByteArray()
                        }
                    }
                    // A resumed value can still be discarded by prompt cancellation before
                    // its caller runs. That handoff retains ownership until actual delivery.
                    if (continuation.isActive) continuation.resume(bytes) { _, value, _ -> value.fill(0) }
                    else bytes.fill(0)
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

    override fun cancelAll() { active.toList().forEach { it.cancel() } }
}
