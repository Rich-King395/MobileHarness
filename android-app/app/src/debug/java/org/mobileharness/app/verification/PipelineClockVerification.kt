package org.mobileharness.app.verification

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import org.mobileharness.app.HarnessApplication
import org.mobileharness.app.core.*
import org.mobileharness.app.model.PreparationMode
import org.mobileharness.app.model.PreparationDefaults
import org.mobileharness.app.model.ProtocolReason
import org.mobileharness.app.model.QwenGateway
import org.mobileharness.app.platform.ForegroundStabilityGate
import org.mobileharness.app.platform.HarnessAccessibilityService
import org.mobileharness.app.storage.AuthorizedAppsStore
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.floor

/**
 * One fixed Clock navigation task through the real candidate, cloud and phone executor.
 * Only closed counters and outcomes leave this engine. No task, key, pixels, coordinates,
 * model text, frame/session identity, trace or screenshot history is persisted here.
 */
internal class PipelineClockVerification(context: Context) {
    private val context = context.applicationContext

    data class Result(
        val status: String = "RUNNING",
        val code: String = "PENDING",
        val state: String = "IDLE",
        val guiCalls: Int = 0,
        val guiParsed: Int = 0,
        val guiUsed: Int = 0,
        val plannerCalls: Int = 0,
        val plannerUsed: Int = 0,
        val observations: Int = 0,
        val actions: Int = 0,
        val completedActions: Int = 0,
        val errors: Int = 0,
        val recoveries: Int = 0,
        val terminalReason: String = "NONE",
        val errorCategory: String = "NONE",
        val errorCode: String = "NONE",
        val transportReason: String = "NONE",
        val protocolReason: String = "NONE",
        val modelEnded: Boolean = false,
        val taskVerified: Boolean? = null,
        val manualSeen: Boolean = false,
        val readonlyActionRejected: Boolean = false,
        val controlsRestored: Boolean = false,
        val nativeTerminalConfirmed: Boolean = false,
    )

    private val result = AtomicReference(Result())
    private val human = AtomicBoolean()
    val latest: Result get() = result.get()

    suspend fun run(report: (Result) -> Unit) {
        if (!DeviceVerification.RUNNING.compareAndSet(false, true)) {
            val blocked = Result(status = "BLOCKED", code = "VERIFICATION_ALREADY_RUNNING")
            result.set(blocked)
            report(blocked)
            return
        }
        result.set(Result())
        human.set(false)
        var service: HarnessAccessibilityService? = null
        var previous: RuntimeControls? = null
        var ownerScope: CoroutineScope? = null
        var runtime: Coordinator? = null
        var gateway: QwenGateway? = null
        var phone: ClockPhone? = null
        var savedFlags: Int? = null
        var deferredCleanup = false
        val done = CompletableDeferred<Unit>()
        try {
            val app = context as? HarnessApplication ?: fail("INVALID_STATE")
            val real = withContext(Dispatchers.Main.immediate) {
                val value = HarnessAccessibilityService.instance?.takeIf { it.connected }
                    ?: fail("SERVICE_UNAVAILABLE")
                if (value.controls !== app.runtime || value.controls?.snapshot?.value?.state !in setOf(RunState.IDLE, RunState.ENDED) || value.inputInFlight)
                    fail("SERVICE_NOT_IDLE")
                if (!value.readiness.value.unlocked) fail("DEVICE_LOCKED")
                if (value.competingServiceEnabled) fail("COMPETING_SERVICE")
                if (value.diagnosticObserver != null) fail("DIAGNOSTIC_OBSERVER_BUSY")
                if (HarnessAccessibilityService.sensitivePageVisible) fail("SENSITIVE_PAGE_VISIBLE")
                if (!value.overlayStopAvailable && !value.notificationControlAvailable) fail("STOP_ENTRY_UNAVAILABLE")
                value.setCaptureEnabled(false)
                previous = value.controls
                value
            }
            service = real
            val profiles = withContext(Dispatchers.IO) {
                if (CLOCK !in AuthorizedAppsStore(app).load()) fail("APP_NOT_AUTHORIZED")
                if (!app.profiles.hasKey("gui")) fail("GUI_NOT_CONFIGURED")
                app.profiles.metadata("gui") to app.profiles.metadata("planner")
            }
            if (context.packageManager.getLaunchIntentForPackage(CLOCK) == null) fail("APP_NOT_INSTALLED")
            val model = if (PreparationDefaults.productionMode == PreparationMode.PIPELINED)
                QwenGateway(context, app.profiles::keyFor)
            else QwenGateway(context, app.profiles::keyFor, PreparationMode.PIPELINED)
            gateway = model
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            ownerScope = scope
            val guarded = ClockPhone(real, done, report)
            phone = guarded
            val coordinator = Coordinator(scope, CountingGateway(model, report), guarded, ClosedAudit(report))
            runtime = coordinator
            guarded.coordinator = coordinator
            val home = withContext(Dispatchers.Main.immediate) {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val info = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
                    ?.takeIf { it.packageName != "android" && !it.name.contains("ResolverActivity") && it.enabled && it.exported && it.applicationInfo.enabled }
                    ?: fail("HOME_UNAVAILABLE")
                intent.component = ComponentName(info.packageName, info.name)
                intent.selector = null
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                guarded.home = info.packageName
                real.controls = coordinator
                savedFlags = real.serviceInfo.flags
                real.serviceInfo = real.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
                real.showState(coordinator.snapshot.value)
                context.startActivity(intent)
                info.packageName
            }
            val ready = withContext(Dispatchers.Main.immediate) {
                val stability = ForegroundStabilityGate()
                withTimeoutOrNull(8_000) {
                    while (true) {
                        if (!real.connected || real.controls !== coordinator || !real.readiness.value.unlocked) fail("SERVICE_UNAVAILABLE")
                        if (stability.sample(real.isInitialAppForeground(home), android.os.SystemClock.uptimeMillis())) return@withTimeoutOrNull true
                        delay(100)
                    }
                } == true
            }
            if (!ready) fail("HOME_NOT_READY")
            withContext(Dispatchers.Main.immediate) {
                coordinator.start(SessionOptions(TASK, home, setOf(CLOCK), true, BUDGET,
                    profiles.first, profiles.second, StartMode.HOME_AUTO, home, mapOf(CLOCK to "Clock")))
            }
            val ended = withTimeoutOrNull(240_000) { done.await(); true } == true
            if (!ended) {
                change(report) { it.copy(status = "INCONCLUSIVE", code = "REGRESSION_TIME_LIMIT") }
            } else if (human.get()) {
                change(report) { it.copy(status = "INTERRUPTED", code = "USER_CONTROL", manualSeen = true) }
            } else if (latest.readonlyActionRejected) {
                change(report) { it.copy(status = "MODEL_DECISION", code = "MODEL_ACTION_OUTSIDE_TEST_SCOPE") }
            } else if (latest.terminalReason == "user_stop") {
                change(report) { it.copy(status = "INTERRUPTED", code = "USER_STOP") }
            } else {
                // Independent evidence is read only after the task ended, never during human control,
                // and is neither passed to the model nor used to change any returned action.
                val verified = withContext(Dispatchers.Main.immediate) {
                    if (coordinator.snapshot.value.state == RunState.ENDED && !real.inputInFlight) verifyStopwatch(real) else null
                }
                change(report) { it.copy(taskVerified = verified) }
                val value = latest
                val pipelineFailure = value.errors > 0 || value.errorCode != "NONE"
                val passed = !pipelineFailure && value.guiParsed > 0 && value.completedActions > 0 &&
                    value.guiCalls == value.guiUsed && value.guiUsed <= BUDGET && value.plannerCalls == 0 && value.plannerUsed == 0
                change(report) { it.copy(
                    status = if (passed) "PASS" else if (pipelineFailure) "FAIL" else "INCONCLUSIVE",
                    code = when {
                        pipelineFailure -> failureClass(value)
                        !passed -> "REAL_ACTION_COVERAGE_INCOMPLETE"
                        value.terminalReason == "model_unable" -> "PIPELINE_PASS_MODEL_UNABLE"
                        value.terminalReason == "budget_exhausted" -> "PIPELINE_PASS_BUDGET_END"
                        verified == true -> "PIPELINE_PASS_TASK_CONFIRMED"
                        else -> "PIPELINE_PASS_TASK_NOT_CONFIRMED"
                    },
                ) }
            }
        } catch (cancelled: CancellationException) {
            change(report) { it.copy(status = "CANCELLED", code = if (human.get()) "USER_CONTROL" else "CANCELLED") }
            throw cancelled
        } catch (failure: Exception) {
            val code = if (failure is Blocked) failure.code else "REGRESSION_FAILURE"
            change(report) { it.copy(status = if (failure is Blocked) "BLOCKED" else "FAIL", code = code) }
        } finally {
            withContext(NonCancellable) {
                val real = service
                val coordinator = runtime
                val scope = ownerScope
                withContext(Dispatchers.Main.immediate) {
                    if (real != null && real.controls === coordinator) real.setCaptureEnabled(false)
                    coordinator?.stop()
                    gateway?.cancelAll()
                }
                suspend fun restore(): Boolean {
                    val terminal = withTimeoutOrNull(12_000) {
                        while (real?.inputInFlight == true || coordinator?.snapshot?.value?.state !in setOf(null, RunState.IDLE, RunState.ENDED)) delay(20)
                        scope?.coroutineContext?.get(Job)?.cancelAndJoin()
                        true
                    } == true
                    if (!terminal) return false
                    return withContext(Dispatchers.Main.immediate) {
                        if (real == null) {
                            scope?.cancel()
                            change(report) { it.copy(nativeTerminalConfirmed = true) }
                            true
                        } else if (previous != null && HarnessAccessibilityService.instance === real && real.controls === previous) {
                            // A preflight failure before our controls were installed needs no rebind.
                            // Never configure or stop the original runtime from this branch.
                            phone?.releaseFrame()
                            change(report) { it.copy(controlsRestored = true, nativeTerminalConfirmed = true) }
                            true
                        } else if (previous != null && HarnessAccessibilityService.instance === real && real.controls === coordinator) {
                            real.setCaptureEnabled(false)
                            real.configureSession(null)
                            phone?.releaseFrame()
                            savedFlags?.let { flags -> real.serviceInfo = real.serviceInfo.apply { this.flags = flags } }
                            real.controls = previous
                            real.showState(checkNotNull(previous).snapshot.value)
                            change(report) { it.copy(controlsRestored = true, nativeTerminalConfirmed = true) }
                            true
                        } else {
                            // Do not overwrite controls that another owner acquired.
                            phone?.releaseFrame()
                            false
                        }
                    }
                }
                if (!restore()) {
                    change(report) { it.copy(status = "UNCERTAIN", code = "INPUT_OR_OWNER_TERMINAL_UNCONFIRMED") }
                    // Keep stop ownership until native and cancelled worker terminals are genuine.
                    // This detached cleanup does not capture, navigate or resume any model work.
                    deferredCleanup = true
                    CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                        try {
                            withTimeoutOrNull(180_000) {
                                while (real?.inputInFlight == true || coordinator?.snapshot?.value?.state !in setOf(null, RunState.IDLE, RunState.ENDED)) delay(100)
                                scope?.coroutineContext?.get(Job)?.cancelAndJoin()
                                restore()
                            }
                        } finally { DeviceVerification.RUNNING.set(false); cancel() }
                    }
                }
            }
            if (!deferredCleanup) DeviceVerification.RUNNING.set(false)
            report(latest)
        }
    }

    private inner class CountingGateway(private val real: QwenGateway, private val report: (Result) -> Unit) : ModelGateway {
        override suspend fun prepareGui(context: GuiContext) = real.prepareGui(context)
        override suspend fun preparePlanner(context: PlannerContext) = real.preparePlanner(context)
        override suspend fun gui(context: GuiContext): GuiReply {
            if (human.get()) throw CancellationException()
            change(report) { it.copy(guiCalls = it.guiCalls + 1) }
            return real.gui(context).also { reply ->
                change(report) { it.copy(guiParsed = it.guiParsed + 1, modelEnded = it.modelEnded || reply.action.name == "finish") }
            }
        }
        override suspend fun planner(context: PlannerContext): PlannerDecision {
            if (human.get()) throw CancellationException()
            change(report) { it.copy(plannerCalls = it.plannerCalls + 1) }
            return real.planner(context)
        }
        override fun cancelAll() = real.cancelAll()
    }

    private inner class ClosedAudit(private val report: (Result) -> Unit) : AuditSink {
        override fun begin(sessionId: String, options: SessionOptions) = Unit
        override fun event(event: String, data: Map<String, Any?>) {
            when (event) {
                "session_ended" -> change(report) { it.copy(terminalReason = (data["reason"] as? String)?.takeIf { value -> value in END_REASONS } ?: "OTHER") }
                "error" -> change(report) { it.copy(
                    errors = it.errors + 1,
                    errorCategory = (data["category"] as? String)?.takeIf { value -> value in setOf("MODEL", "DEVICE", "COORDINATOR") } ?: "OTHER",
                    errorCode = (data["code"] as? String)?.takeIf { value -> value in ERROR_CODES } ?: "OTHER",
                    transportReason = (data["transport_reason"] as? String)?.takeIf { value -> value in TRANSPORT_REASONS } ?: "NONE",
                    protocolReason = (data["protocol_reason"] as? String)?.takeIf { value -> ProtocolReason.entries.any { reason -> reason.name == value } } ?: "NONE",
                ) }
                "recovery" -> if (data["status"] == "scheduled") change(report) { it.copy(recoveries = it.recoveries + 1) }
            }
        }
    }

    private inner class ClockPhone(
        private val real: HarnessAccessibilityService,
        private val done: CompletableDeferred<Unit>,
        private val report: (Result) -> Unit,
    ) : PhonePort {
        lateinit var coordinator: Coordinator
        lateinit var home: String
        private var retained: ScreenFrame? = null
        override val connected get() = real.connected && HarnessAccessibilityService.instance === real
        override val inputInFlight get() = real.inputInFlight
        private fun ownsControls() = ::coordinator.isInitialized && HarnessAccessibilityService.instance === real && real.controls === coordinator
        override fun configureSession(options: SessionOptions?) {
            if (ownsControls()) real.configureSession(options)
            else if (options != null) throw RunFailure("DEVICE", "SERVICE_DISCONNECTED")
        }
        override fun setCaptureEnabled(enabled: Boolean) {
            if (ownsControls()) real.setCaptureEnabled(enabled && !human.get())
        }
        override fun showState(snapshot: RunSnapshot) {
            if (snapshot.state in setOf(RunState.PAUSING, RunState.MANUAL)) {
                human.set(true)
                if (ownsControls()) real.setCaptureEnabled(false)
            }
            change(report) { it.copy(state = snapshot.state.name, guiUsed = snapshot.guiUsed,
                plannerUsed = snapshot.plannerUsed, manualSeen = human.get()) }
            if (ownsControls()) real.showState(snapshot)
            if (snapshot.state in setOf(RunState.PAUSING, RunState.MANUAL, RunState.BLOCKED, RunState.UNCERTAIN, RunState.ENDED)) done.complete(Unit)
        }

        override suspend fun observe(): ScreenFrame = withContext(Dispatchers.Main.immediate) {
            requireAutomation()
            val frame = real.observe()
            try {
                requireAutomation()
                val decoded = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size, decoded)
                if (decoded.outMimeType != "image/png" || decoded.outWidth != frame.width || decoded.outHeight != frame.height)
                    throw RunFailure("DEVICE", "SCREENSHOT_FAILED")
                // Drop our old reference, but never overwrite a PNG borrowed by a retiring worker.
                // The coordinator/worker owns any remaining reference; no screenshot history here.
                retained = frame
                change(report) { it.copy(observations = it.observations + 1) }
                frame
            } catch (failure: Exception) { frame.png.fill(0); throw failure }
        }

        override suspend fun perform(action: PhoneAction, frame: ScreenFrame, allowedPackages: Set<String>, canDispatch: () -> Boolean): ActionResult =
            withContext(Dispatchers.Main.immediate) {
                requireAutomation()
                if (!canDispatch()) throw CancellationException()
                if (allowedPackages != setOf(CLOCK) || !readonlyAction(action, frame)) {
                    change(report) { it.copy(readonlyActionRejected = true) }
                    coordinator.stop()
                    // A test-scope rejection is a model decision, never an APK input failure.
                    return@withContext ActionResult("rejected", failureReason = ExecutionFailureReason.PROTECTED_INPUT)
                }
                change(report) { it.copy(actions = it.actions + 1) }
                real.perform(action, frame, allowedPackages, canDispatch).also { result ->
                    if (result.status == "completed") change(report) { it.copy(completedActions = it.completedActions + 1) }
                }
            }

        private fun requireAutomation() {
            if (human.get() || coordinator.snapshot.value.state in setOf(RunState.PAUSING, RunState.MANUAL)) throw CancellationException()
            if (!connected || real.controls !== coordinator) throw RunFailure("DEVICE", "SERVICE_DISCONNECTED")
        }

        private fun readonlyAction(action: PhoneAction, frame: ScreenFrame): Boolean = when (action.name) {
            "launch_app" -> action.arguments["package_name"] == CLOCK
            "press_key" -> action.arguments["key"] in setOf("home", "back")
            "tap" -> {
                val x = (action.arguments["x"] as? Number)?.toInt()
                val y = (action.arguments["y"] as? Number)?.toInt()
                if (x == null || y == null || x !in 0..1000 || y !in 0..1000) false
                else navigationContains(real, floor(x * frame.width / 1000.0).toInt(), floor(y * frame.height / 1000.0).toInt(), frame)
            }
            else -> false
        }

        fun releaseFrame() { retained?.png?.fill(0); retained = null }
    }

    /** Only existing navigation-tab bounds authorize the unchanged proposed tap. No coordinates escape. */
    private fun navigationContains(real: HarnessAccessibilityService, x: Int, y: Int, frame: ScreenFrame): Boolean {
        if (human.get()) return false
        val root = real.rootInActiveWindow ?: return false
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        try {
            if (root.packageName?.toString() != CLOCK) return false
            pending.add(root)
            var visited = 0
            while (pending.isNotEmpty()) {
                val node = pending.removeLast()
                try {
                    if (++visited > 2048) return false
                    if (!node.refresh() || !node.isVisibleToUser || node.packageName?.toString() != CLOCK) continue
                    if (label(node.text) in NAVIGATION_LABELS || label(node.contentDescription) in NAVIGATION_LABELS) {
                        var candidate: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
                        try {
                            repeat(4) {
                                val current = candidate ?: return@repeat
                                val bounds = Rect().also(current::getBoundsInScreen)
                                if (current.isClickable && bounds.width() in 1..(frame.width / 2) &&
                                    bounds.height() in 1..(frame.height / 3) && bounds.contains(x, y)) return true
                                val parent = current.parent
                                current.recycle(); candidate = parent
                            }
                        } finally { candidate?.recycle() }
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
                } finally { if (node !== root) node.recycle() }
            }
            return false
        } finally {
            while (pending.isNotEmpty()) pending.removeLast().let { if (it !== root) it.recycle() }
            root.recycle()
        }
    }

    /** Read-only independent outcome; no UI read is attempted after any manual transition. */
    private fun verifyStopwatch(real: HarnessAccessibilityService): Boolean? {
        if (human.get()) return null
        val root = real.rootInActiveWindow ?: return null
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        try {
            if (!root.refresh() || root.packageName?.toString() != CLOCK) return null
            pending.add(root)
            var visited = 0
            var found = false
            while (pending.isNotEmpty()) {
                val node = pending.removeLast()
                try {
                    if (++visited > 2048) return null
                    if (!node.refresh() || !node.isVisibleToUser || node.packageName?.toString() != CLOCK) continue
                    if (label(node.text) in STOPWATCH_LABELS || label(node.contentDescription) in STOPWATCH_LABELS) {
                        found = true
                        if (node.isSelected) return true
                        var parent = node.parent
                        try {
                            repeat(3) {
                                val value = parent ?: return@repeat
                                if (value.isVisibleToUser && value.isSelected) return true
                                val next = value.parent; value.recycle(); parent = next
                            }
                        } finally { parent?.recycle() }
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
                } finally { if (node !== root) node.recycle() }
            }
            return if (found) false else null
        } catch (_: Exception) { return null }
        finally {
            while (pending.isNotEmpty()) pending.removeLast().let { if (it !== root) it.recycle() }
            root.recycle()
        }
    }

    private fun change(report: (Result) -> Unit, update: (Result) -> Result) { report(result.updateAndGet { current -> update(current) }) }
    private class Blocked(val code: String) : Exception()
    private fun fail(code: String): Nothing = throw Blocked(code)

    private companion object {
        const val CLOCK = "com.google.android.deskclock"
        const val BUDGET = 8
        const val TASK = "Open the authorized Clock App and show the Stopwatch tab. Use only App launch, existing tab navigation taps, home/back, wait and finish. Do not start, stop or reset a stopwatch or timer. Do not edit alarms, clocks, bedtime or any settings. Finish when the Stopwatch tab is visible. Do not open other Apps."
        val STOPWATCH_LABELS = setOf("stopwatch", "秒表")
        val NAVIGATION_LABELS = STOPWATCH_LABELS + setOf("alarm", "alarms", "闹钟", "clock", "时钟", "timer", "计时器", "bedtime", "就寝", "就寝时间")
        val END_REASONS = setOf("model_declared_complete", "model_unable", "user_stop", "budget_exhausted", "interrupted", "runtime_failure")
        val ERROR_CODES = setOf("TRANSPORT_ERROR", "API_ERROR", "INVALID_OUTPUT", "AUTHORIZATION_UNAVAILABLE", "SCREENSHOT_FAILED",
            "INPUT_FAILED", "INPUT_STATUS_UNKNOWN", "SERVICE_DISCONNECTED", "INVALID_STATE", "PAUSE_UNCONFIRMED", "STOP_ENTRY_UNAVAILABLE", "OBSERVATION_UNAVAILABLE")
        val TRANSPORT_REASONS = setOf("DNS_FAILURE", "TLS_HANDSHAKE_FAILED", "TLS_PEER_UNVERIFIED", "TIMEOUT", "CONNECT_FAILED", "REQUEST_REPLAY_BLOCKED", "NETWORK_IO")
        fun label(value: CharSequence?): String = value?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        fun failureClass(value: Result): String = when {
            value.errorCategory == "DEVICE" -> "DEVICE_EXECUTION_FAILURE"
            value.errorCode == "INVALID_OUTPUT" -> "MODEL_PROTOCOL_FAILURE"
            value.errorCode in setOf("TRANSPORT_ERROR", "API_ERROR") -> "MODEL_SERVICE_FAILURE"
            else -> "RUNTIME_FAILURE"
        }
    }
}
