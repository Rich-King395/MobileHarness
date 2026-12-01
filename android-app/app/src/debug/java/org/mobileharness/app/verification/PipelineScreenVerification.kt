package org.mobileharness.app.verification

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.mobileharness.app.HarnessApplication
import org.mobileharness.app.core.*
import org.mobileharness.app.model.*
import org.mobileharness.app.platform.HarnessAccessibilityService
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Real capture/Coordinator/Pipeline regression on the fixed fixture; all content stays in RAM. */
internal class PipelineScreenVerification(context: Context) {
    private val context = context.applicationContext
    private var retainedCleanupLock = false

    data class CaseResult(
        val id: String,
        val status: String = "NOT_RUN",
        val code: String = "PENDING",
        val captures: Int = 0,
        val requestComparisons: Int = 0,
        val pngComparisons: Int = 0,
        val guiCalls: Int = 0,
        val plannerCalls: Int = 0,
        val guiUsed: Int = 0,
        val plannerUsed: Int = 0,
        val pngUnchanged: Boolean = false,
        val bytesEqual: Boolean = false,
        val decodedPngEqual: Boolean = false,
        val manualNoObservation: Boolean = false,
        val staleReplyDiscarded: Boolean = false,
        val freshAfterReturn: Boolean = false,
        val historyIsolated: Boolean = false,
        val sharedBudget: Boolean = false,
        val plannerBounded: Boolean = false,
        val noNativeInput: Boolean = false,
        val controlsRestored: Boolean = false,
    )

    data class Result(
        val status: String = "RUNNING",
        val code: String = "PENDING",
        val cases: List<CaseResult> = IDS.map { CaseResult(it) },
    )

    suspend fun run(report: (Result) -> Unit) {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            report(Result("BLOCKED", "VERIFICATION_ALREADY_RUNNING")); return
        }
        var value = Result()
        try {
            report(value)
            for (id in IDS) {
                val result = try {
                    if (id == "WIRE_FIDELITY") fidelity() else handoff(id == "HANDOFF_ON")
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (failure: Exception) {
                    CaseResult(id, if (failure is CleanupUncertain) "UNCERTAIN" else "FAIL", safeCode(failure))
                }
                value = value.copy(cases = value.cases.map { if (it.id == id) result else it })
                report(value)
                if (result.status != "PASS") {
                    report(value.copy(status = result.status, code = result.code)); return
                }
                delay(650) // Planned independent-fixture pacing, never a screenshot retry.
            }
            report(value.copy(status = "PASS", code = "OK"))
        } catch (cancelled: CancellationException) {
            report(value.copy(status = "CANCELLED", code = "CANCELLED")); throw cancelled
        } finally { if (!retainedCleanupLock) DeviceVerification.RUNNING.set(false) }
    }

    private suspend fun fidelity(): CaseResult {
        var result = CaseResult("WIRE_FIDELITY", "RUNNING")
        withFixture { f ->
            val selected = options(harness = true, budget = 2)
            withContext(Dispatchers.Main.immediate) {
                f.phone.configureSession(selected)
                f.phone.setCaptureEnabled(true)
            }
            val frames = mutableListOf<ScreenFrame>()
            repeat(3) { ordinal ->
                if (ordinal > 0) delay(450)
                frames.add(f.phone.observe())
            }
            withContext(Dispatchers.Main.immediate) { f.phone.setCaptureEnabled(false) }
            requireThat(frames.map { it.id }.distinct().size == 3, "FRESH_FRAME_ID_MISMATCH")
            val unchanged = frames.map { it.png.copyOf() }
            var comparisons = 0
            var pngComparisons = 0
            try {
                withContext(Dispatchers.Default) {
                    for (bundle in listOf("1.1.0", "1.2.0")) {
                        val opts = if (bundle == "1.1.0") selected else selected.copy(
                            initialPackage = homePackage(), startMode = StartMode.HOME_AUTO,
                            homePackage = homePackage(), authorizedAppLabels = mapOf(PACKAGE to "Synthetic fixture"),
                        )
                        val assembler = ModelRequestAssembler(assets(bundle))
                        for (phase in Phase.entries) {
                            val request = GuiContext(opts, phase, "Observe the fixed synthetic page",
                                listOf("The synthetic page is visible"), emptyList(), frames.last())
                            val reference = assembler.gui(request, PreparationControl(PreparationMode.REFERENCE))
                            var candidate: ByteArray? = null
                            try {
                                candidate = assembler.gui(request, PreparationControl(PreparationMode.PIPELINED))
                                requireThat(reference.contentEquals(candidate), "REQUEST_BYTES_MISMATCH")
                                pngComparisons += verifyImagePayloads(candidate, listOf(frames.last()))
                                comparisons++
                            } finally { reference.fill(0); candidate?.fill(0) }
                        }
                        for (call in 1..2) {
                            val evidence = if (call == 1) frames.take(2) else frames.toList()
                            val request = PlannerContext(opts, call, emptyList(), evidence, evidence.last().id,
                                evidence.first().id, "Observe the synthetic fixture", listOf("Fixture visible"),
                                "Synthetic read-only check", false)
                            val reference = assembler.planner(request, PreparationControl(PreparationMode.REFERENCE))
                            var candidate: ByteArray? = null
                            try {
                                candidate = assembler.planner(request, PreparationControl(PreparationMode.PIPELINED))
                                requireThat(reference.contentEquals(candidate), "REQUEST_BYTES_MISMATCH")
                                pngComparisons += verifyImagePayloads(candidate, evidence)
                                comparisons++
                            } finally { reference.fill(0); candidate?.fill(0) }
                        }
                    }
                }
                requireThat(frames.indices.all { frames[it].png.contentEquals(unchanged[it]) }, "PNG_SOURCE_CHANGED")
                requireThat(comparisons == 12 && pngComparisons == 18, "FIDELITY_CASE_COUNT_MISMATCH")
                result = result.copy(captures = f.phone.frames.size, requestComparisons = comparisons,
                    pngComparisons = pngComparisons, pngUnchanged = true, bytesEqual = true,
                    decodedPngEqual = true, noNativeInput = f.guarded.performCalls.get() == 0)
                requireThat(result.noNativeInput, "UNEXPECTED_NATIVE_INPUT")
            } finally { unchanged.forEach { it.fill(0) } }
        }
        return result.copy(status = "PASS", code = "OK", controlsRestored = true)
    }

    private suspend fun handoff(harness: Boolean): CaseResult {
        val id = if (harness) "HANDOFF_ON" else "HANDOFF_OFF"
        var result = CaseResult(id, "RUNNING")
        withFixture { f ->
            val opts = options(harness, budget = 2)
            withContext(Dispatchers.Main.immediate) { f.coordinator.start(opts) }
            await("INITIAL_GUI_TIMEOUT") { f.transport.guiCalls.size == 1 }
            requireThat(f.gateway.guiSeen.size == 1, "INITIAL_GUI_COUNT_MISMATCH")
            val initial = f.gateway.guiSeen.single()
            val oldCall = f.transport.guiCalls.single()
            requireThat(f.coordinator.snapshot.value.guiUsed == 1, "INITIAL_BUDGET_MISMATCH")

            withContext(Dispatchers.Main.immediate) { f.coordinator.takeover() }
            await("MANUAL_TIMEOUT") { f.coordinator.snapshot.value.state == RunState.MANUAL }
            val observations = f.guarded.observeCalls.get()
            val frames = f.guarded.frameCount.get()
            val guiCalls = f.gateway.guiSeen.size
            val plannerCalls = f.gateway.plannerSeen.size
            val manual = f.coordinator.snapshot.value
            requireThat(!f.real.captureEnabled, "MANUAL_CAPTURE_ENABLED")
            // Only this test's state/counts are inspected during manual ownership.
            delay(650)
            val noManualObservation = f.coordinator.snapshot.value.state == RunState.MANUAL &&
                !f.real.captureEnabled && observations == f.guarded.observeCalls.get() &&
                frames == f.guarded.frameCount.get() && guiCalls == f.gateway.guiSeen.size &&
                plannerCalls == f.gateway.plannerSeen.size && f.guarded.performCalls.get() == 0
            requireThat(noManualObservation, "MANUAL_OBSERVATION_DETECTED")
            requireThat(manual.guiUsed == 1 && manual.plannerUsed == 0 && manual.budget == 2 &&
                f.coordinator.snapshot.value.guiUsed == 1, "MANUAL_BUDGET_CHANGED")

            delay(450)
            withContext(Dispatchers.Main.immediate) { f.coordinator.giveBack() }
            if (harness) {
                await("PLANNER_TIMEOUT") { f.transport.plannerCalls.size == 1 }
                val planned = f.gateway.plannerSeen.single()
                requireThat(planned.index == 1 && planned.previous == initial.frameId &&
                    planned.current != initial.frameId && planned.frameIds.size == 2 && planned.actions == 0,
                    "PLANNER_EVIDENCE_MISMATCH")
                f.transport.answer(f.transport.plannerCalls.single(), FALLBACK_REPLY)
            }
            await("RETURNED_GUI_TIMEOUT") { f.transport.guiCalls.size == 2 }
            requireThat(f.gateway.guiSeen.size == 2, "RETURNED_GUI_COUNT_MISMATCH")
            val returned = f.gateway.guiSeen.last()
            val fresh = returned.frameId != initial.frameId && f.guarded.observeCalls.get() == observations + 1 &&
                f.guarded.frameCount.get() == frames + 1
            val history = returned.phase == Phase.ORIGINAL && returned.historySize == 0 && returned.notice == 0
            requireThat(fresh && history, "RETURNED_HISTORY_OR_FRAME_MISMATCH")
            requireThat(f.coordinator.snapshot.value.guiUsed == 2 && f.coordinator.snapshot.value.budget == 2 &&
                f.coordinator.snapshot.value.plannerUsed == if (harness) 1 else 0, "RETURNED_BUDGET_MISMATCH")
            // Deliver the old valid tap only after a fresh candidate request is already waiting.
            f.transport.answer(oldCall, OLD_TAP_REPLY)
            await("OLD_REPLY_RETIRE_TIMEOUT") { oldCall.returned.isCompleted && initial.completed.isCompleted }
            // Complete the gateway call, then cross the coordinator's Main dispatcher before asserting.
            withContext(Dispatchers.Main.immediate) { }
            val discarded = f.guarded.performCalls.get() == 0 && f.audit.actionCount("tap") == 0 &&
                f.transport.guiCalls.size == 2 && f.gateway.guiSeen.size == 2
            requireThat(discarded, "STALE_REPLY_EXECUTED")
            f.transport.answer(f.transport.guiCalls.last(), FINISH_REPLY)
            await("FINISH_TIMEOUT") { f.coordinator.snapshot.value.state == RunState.ENDED }
            val ended = f.coordinator.snapshot.value
            requireThat(ended.guiUsed == 2 && ended.budget == 2 && ended.plannerUsed == if (harness) 1 else 0,
                "SHARED_BUDGET_MISMATCH")
            requireThat(f.audit.actionCount("tap") == 0 && f.guarded.performCalls.get() == 0 && !f.real.inputInFlight,
                "UNEXPECTED_NATIVE_INPUT")
            requireThat(f.phone.unchanged(), "PNG_SOURCE_CHANGED")
            result = result.copy(captures = f.phone.frames.size, guiCalls = f.gateway.guiSeen.size,
                plannerCalls = f.gateway.plannerSeen.size, guiUsed = ended.guiUsed, plannerUsed = ended.plannerUsed,
                pngUnchanged = true, manualNoObservation = noManualObservation, staleReplyDiscarded = discarded,
                freshAfterReturn = fresh, historyIsolated = history, sharedBudget = true,
                plannerBounded = ended.plannerUsed == if (harness) 1 else 0, noNativeInput = true)
        }
        return result.copy(status = "PASS", code = "OK", controlsRestored = true)
    }

    private suspend fun withFixture(block: suspend (Fixture) -> Unit) {
        val app = context as? HarnessApplication ?: fail("APP_UNAVAILABLE")
        val real = withContext(Dispatchers.Main.immediate) {
            val service = HarnessAccessibilityService.instance ?: fail("SERVICE_UNAVAILABLE")
            if (!service.connected || !service.readiness.value.unlocked || service.competingServiceEnabled || service.inputInFlight)
                fail("DEVICE_NOT_READY")
            if (service.controls !== app.runtime || app.runtime.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED))
                fail("RUNTIME_NOT_IDLE")
            if (service.diagnosticObserver != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
            service
        }
        val original = checkNotNull(real.controls)
        val transport = GateTransport()
        val model = QwenGateway(assets("1.1.0"), transport, assets("1.2.0"), preparationMode = PreparationMode.PIPELINED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val gateway = RecordedGateway(model)
        val guarded = OwnedPhone(real)
        val phone = TrackedPhone(guarded)
        val audit = DeviceVerification.MemoryAudit()
        val coordinator = Coordinator(scope, gateway, phone, audit)
        guarded.coordinator = coordinator
        val fixture = Fixture(real, guarded, phone, gateway, transport, audit, coordinator)
        try {
            withContext(Dispatchers.Main.immediate) {
                if (HarnessAccessibilityService.instance !== real || !real.connected || real.controls !== original ||
                    original.snapshot.value.state !in setOf(RunState.IDLE, RunState.ENDED) || real.inputInFlight)
                    fail("DEVICE_OWNER_CHANGED")
                real.controls = coordinator
                phone.setCaptureEnabled(false)
                phone.showState(coordinator.snapshot.value)
                context.startActivity(Intent("org.mobileharness.fixture.action.RESET").setClassName(PACKAGE, "$PACKAGE.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            delay(650)
            withContext(Dispatchers.Main.immediate) {
                guarded.requireFixture()
                requireThat(!HarnessAccessibilityService.sensitivePageVisible, "SENSITIVE_PAGE_VISIBLE")
                requireThat(real.overlayStopAvailable || real.notificationControlAvailable, "STOP_ENTRY_UNAVAILABLE")
            }
            block(fixture)
        } finally {
            withContext(NonCancellable) {
                // Each shutdown action is independent: a failed stop must not skip gate release or cancellation.
                var shutdownFailed = false
                try {
                    withContext(Dispatchers.Main.immediate) {
                        if (guarded.ownsControls()) real.setCaptureEnabled(false)
                        runCatching { coordinator.stop() }.onFailure { shutdownFailed = true }
                        runCatching { gateway.cancelAll() }.onFailure { shutdownFailed = true }
                        runCatching { transport.releaseAll() }.onFailure { shutdownFailed = true }
                    }
                } catch (_: Exception) {
                    shutdownFailed = true
                } finally {
                    scope.cancel()
                    // Also release when a service call above threw before the individual shutdown actions ran.
                    runCatching { gateway.cancelAll() }.onFailure { shutdownFailed = true }
                    runCatching { transport.releaseAll() }.onFailure { shutdownFailed = true }
                }

                suspend fun restoreAfterJoin(): Boolean {
                    // All request builders and old replies have genuinely retired before wiping borrowed PNGs.
                    transport.clear(); phone.clear(); gateway.clear(); audit.clear()
                    return withContext(Dispatchers.Main.immediate) {
                        val currentService = HarnessAccessibilityService.instance
                        when {
                            guarded.ownsControls() && !real.inputInFlight -> {
                                real.setCaptureEnabled(false)
                                real.configureSession(null)
                                real.controls = original
                                real.showState(original.snapshot.value)
                                real.controls === original
                            }
                            currentService != null && currentService.controls === original && !currentService.inputInFlight &&
                                original.snapshot.value.state in setOf(RunState.IDLE, RunState.ENDED) -> true
                            else -> false // Another owner is never configured, stopped, rebound or shown our state.
                        }
                    }
                }

                val joined = withTimeoutOrNull(12_000) { scope.coroutineContext.job.join(); true } == true
                if (!joined) {
                    retainedCleanupLock = true
                    // No active test work is resumed. Keep the global verifier lock until the cancelled scope joins.
                    CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                        try {
                            scope.coroutineContext.job.join()
                            if (runCatching { restoreAfterJoin() }.getOrDefault(false))
                                DeviceVerification.RUNNING.set(false)
                            // An unconfirmed foreign owner retains the lock until process restart.
                        } finally { cancel() }
                    }
                    throw CleanupUncertain()
                }
                val restored = runCatching { restoreAfterJoin() }.getOrDefault(false)
                if (!restored) retainedCleanupLock = true
                if (!restored || shutdownFailed) throw CleanupUncertain()
            }
        }
    }

    private data class Fixture(
        val real: HarnessAccessibilityService,
        val guarded: OwnedPhone,
        val phone: TrackedPhone,
        val gateway: RecordedGateway,
        val transport: GateTransport,
        val audit: DeviceVerification.MemoryAudit,
        val coordinator: Coordinator,
    )

    /** A real service/capture adapter with a strict owner fence; this test can never submit native input. */
    private class OwnedPhone(private val real: HarnessAccessibilityService) : PhonePort {
        lateinit var coordinator: Coordinator
        val observeCalls = AtomicInteger()
        val frameCount = AtomicInteger()
        val performCalls = AtomicInteger()
        fun ownsControls() = ::coordinator.isInitialized && HarnessAccessibilityService.instance === real &&
            real.connected && real.controls === coordinator
        override val connected get() = ownsControls()
        override val inputInFlight get() = ownsControls() && real.inputInFlight
        override fun configureSession(options: SessionOptions?) {
            if (ownsControls()) real.configureSession(options)
            else if (options != null) fail("DEVICE_OWNER_CHANGED")
        }
        override fun setCaptureEnabled(enabled: Boolean) {
            if (ownsControls()) real.setCaptureEnabled(enabled)
            else if (enabled) fail("DEVICE_OWNER_CHANGED")
        }
        override fun showState(snapshot: RunSnapshot) {
            if (ownsControls()) real.showState(snapshot)
        }
        fun requireFixture() {
            requireThat(ownsControls(), "DEVICE_OWNER_CHANGED")
            requireThat(coordinator.snapshot.value.state != RunState.MANUAL, "MANUAL_OBSERVATION_DETECTED")
            val root = real.rootInActiveWindow ?: fail("FIXTURE_NOT_VISIBLE")
            try { requireThat(root.packageName?.toString() == PACKAGE, "FIXTURE_NOT_VISIBLE") }
            finally { root.recycle() }
        }
        override suspend fun observe(): ScreenFrame = withContext(Dispatchers.Main.immediate) {
            requireFixture()
            observeCalls.incrementAndGet()
            val frame = real.observe()
            try {
                requireFixture()
                val decoded = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size, decoded)
                requireThat(decoded.outMimeType == "image/png" && decoded.outWidth == frame.width &&
                    decoded.outHeight == frame.height, "PNG_PIXELS_MISMATCH")
                frameCount.incrementAndGet()
                frame
            } catch (failure: Exception) { frame.png.fill(0); throw failure }
        }
        override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>,
            canDispatch: () -> Boolean): ActionResult {
            performCalls.incrementAndGet()
            fail("UNEXPECTED_NATIVE_INPUT")
        }
    }

    private class TrackedPhone(private val guarded: OwnedPhone) : PhonePort by guarded {
        val frames = CopyOnWriteArrayList<ScreenFrame>()
        private val checks = CopyOnWriteArrayList<ByteArray>()
        override suspend fun observe(): ScreenFrame = guarded.observe().also {
            checks.add(MessageDigest.getInstance("SHA-256").digest(it.png))
            frames.add(it)
        }
        fun unchanged(): Boolean = frames.indices.all { index ->
            val current = MessageDigest.getInstance("SHA-256").digest(frames[index].png)
            try { current.contentEquals(checks[index]) } finally { current.fill(0) }
        }
        fun clear() {
            frames.forEach { it.png.fill(0) }; frames.clear()
            checks.forEach { it.fill(0) }; checks.clear()
        }
    }

    private data class SeenGui(val frameId: String, val phase: Phase, val historySize: Int, val notice: Int?) {
        val completed = CompletableDeferred<Unit>()
    }
    private data class SeenPlanner(val index: Int, val frameIds: List<String>, val current: String, val previous: String?, val actions: Int)
    private class RecordedGateway(private val delegate: QwenGateway) : ModelGateway {
        val guiSeen = CopyOnWriteArrayList<SeenGui>()
        val plannerSeen = CopyOnWriteArrayList<SeenPlanner>()
        override suspend fun prepareGui(context: GuiContext) = delegate.prepareGui(context)
        override suspend fun preparePlanner(context: PlannerContext) = delegate.preparePlanner(context)
        override suspend fun gui(context: GuiContext): GuiReply {
            val seen = SeenGui(context.frame.id, context.phase, context.history.size, context.returnNoticeIndex)
            guiSeen.add(seen)
            return try { delegate.gui(context) } finally { seen.completed.complete(Unit) }
        }
        override suspend fun planner(context: PlannerContext): PlannerDecision {
            plannerSeen.add(SeenPlanner(context.callIndex, context.frames.map { it.id }, context.currentFrameId,
                context.preHandoffFrameId, context.completedActions.size))
            return delegate.planner(context)
        }
        override fun cancelAll() = delegate.cancelAll()
        fun clear() { guiSeen.clear(); plannerSeen.clear() }
    }

    private class TransportCall(val planner: Boolean, val ignoreCancellation: Boolean) {
        val answer = CompletableDeferred<ByteArray>()
        val returned = CompletableDeferred<Unit>()
    }
    private class GateTransport : ModelTransport {
        val guiCalls = CopyOnWriteArrayList<TransportCall>()
        val plannerCalls = CopyOnWriteArrayList<TransportCall>()
        private val ownedReplies = CopyOnWriteArrayList<ByteArray>()
        override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
            val planner = StrictJson.parse(body.toString(Charsets.UTF_8)).asJsonObject["model"].asString == "synthetic-planner"
            val call = TransportCall(planner, !planner && guiCalls.isEmpty())
            if (planner) plannerCalls.add(call) else guiCalls.add(call)
            return try {
                if (call.ignoreCancellation) withContext(NonCancellable) { call.answer.await() } else call.answer.await()
            } finally { call.returned.complete(Unit) }
        }
        override fun cancelAll() = Unit // Deliberately hold one valid old reply beyond cancellation.
        fun answer(call: TransportCall, reply: String) {
            val bytes = reply.toByteArray(Charsets.UTF_8)
            ownedReplies.add(bytes)
            requireThat(call.answer.complete(bytes), "DUPLICATE_FAKE_REPLY")
        }
        fun releaseAll() {
            (guiCalls + plannerCalls).forEach { call ->
                if (!call.answer.isCompleted) {
                    val bytes = (if (call.planner) FALLBACK_REPLY else FINISH_REPLY).toByteArray(Charsets.UTF_8)
                    ownedReplies.add(bytes); if (!call.answer.complete(bytes)) bytes.fill(0)
                }
            }
        }
        fun clear() { ownedReplies.forEach { it.fill(0) }; ownedReplies.clear(); guiCalls.clear(); plannerCalls.clear() }
    }

    private fun verifyImagePayloads(body: ByteArray, frames: List<ScreenFrame>): Int {
        var index = 0
        fun inspect(value: com.google.gson.JsonElement) {
            if (value.isJsonArray) { value.asJsonArray.forEach(::inspect); return }
            if (!value.isJsonObject) return
            val objectValue = value.asJsonObject
            if (objectValue["type"]?.isJsonPrimitive == true && objectValue["type"].asString == "image_url") {
                requireThat(index < frames.size, "EXTRA_IMAGE_PAYLOAD")
                val frame = frames[index++]
                val data = objectValue["image_url"].asJsonObject["url"].asString
                requireThat(data.startsWith("data:image/png;base64,"), "IMAGE_PREFIX_MISMATCH")
                val decoded = Base64.getDecoder().decode(data.substringAfter(','))
                var original: android.graphics.Bitmap? = null
                var candidate: android.graphics.Bitmap? = null
                try {
                    requireThat(decoded.contentEquals(frame.png), "PNG_BYTES_MISMATCH")
                    original = BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size)
                    candidate = BitmapFactory.decodeByteArray(decoded, 0, decoded.size)
                    requireThat(original != null && candidate != null && candidate.width == frame.width &&
                        candidate.height == frame.height && original.sameAs(candidate), "PNG_PIXELS_MISMATCH")
                } finally { original?.recycle(); candidate?.recycle(); decoded.fill(0) }
                return
            }
            objectValue.entrySet().forEach { inspect(it.value) }
        }
        inspect(StrictJson.parse(body.toString(Charsets.UTF_8)))
        requireThat(index == frames.size, "IMAGE_COUNT_MISMATCH")
        return index
    }

    private fun options(harness: Boolean, budget: Int) = SessionOptions("Synthetic pipeline screen regression", PACKAGE,
        setOf(PACKAGE), harness, budget, ModelProfile("https://example.invalid/v1", "synthetic-gui", "test"),
        ModelProfile("https://example.invalid/v1", "synthetic-planner", "test"))

    private fun assets(bundle: String): (String) -> String = { name ->
        context.assets.open(PromptBundles.assetPath(bundle, name)).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    private fun homePackage(): String = context.packageManager.resolveActivity(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY,
    )?.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != "android" } ?: fail("HOME_UNAVAILABLE")

    private class Failure(val safeCode: String) : Exception(safeCode)
    private class CleanupUncertain : Exception("CLEANUP_TERMINAL_UNCONFIRMED")
    private companion object {
        val IDS = listOf("WIRE_FIDELITY", "HANDOFF_OFF", "HANDOFF_ON")
        const val PACKAGE = "org.mobileharness.fixture"
        const val OLD_TAP_REPLY = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"old","type":"function","function":{"name":"tap","arguments":"{\"x\":100,\"y\":100}"}}]}}]}"""
        const val FINISH_REPLY = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"new","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"unable\",\"message\":\"Synthetic regression ends here\"}"}}]}}]}"""
        const val FALLBACK_REPLY = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\"completion_status\":\"INCOMPLETE\",\"decision\":\"FALLBACK\",\"objective\":\"Synthetic pipeline screen regression\",\"completion_conditions\":[]}"}}]}"""
        fun fail(code: String): Nothing = throw Failure(code)
        fun requireThat(value: Boolean, code: String) { if (!value) fail(code) }
        suspend fun await(code: String, condition: () -> Boolean) {
            try { withTimeout(8_000) { while (!condition()) delay(25) } }
            catch (_: TimeoutCancellationException) { fail(code) }
        }
        fun safeCode(failure: Exception): String = when (failure) {
            is CleanupUncertain -> "CLEANUP_TERMINAL_UNCONFIRMED"
            is Failure -> failure.safeCode
            is RunFailure -> failure.code.takeIf { it in setOf("AUTHORIZATION_UNAVAILABLE", "SCREENSHOT_FAILED", "INPUT_FAILED",
                "INVALID_STATE", "INVALID_OUTPUT", "TRANSPORT_ERROR") } ?: "PIPELINE_SCREEN_FAILED"
            else -> "PIPELINE_SCREEN_FAILED"
        }
    }
}
