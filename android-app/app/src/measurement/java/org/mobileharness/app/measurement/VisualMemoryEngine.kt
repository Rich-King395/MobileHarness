package org.mobileharness.app.measurement

import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.core.*
import org.mobileharness.app.model.*
import java.lang.ref.WeakReference
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal enum class VisualMemoryApp { YOUTUBE, CLOCK }
internal enum class VisualMemoryRole(val frames: Int) { GUI(1), PLANNER(2) }
internal data class VisualMemoryInput(val width: Int, val height: Int, val png: ByteArray)
internal data class VisualMemoryCase(val seq: Int, val waitMs: Int, val repetition: Int)
internal object VisualMemoryPlan {
    fun cases() = listOf(VisualMemoryCase(1, 0, 1), VisualMemoryCase(2, 0, 2),
        VisualMemoryCase(3, 5000, 1), VisualMemoryCase(4, 5000, 2))
}

internal object VisualMemoryContract {
    const val VERSION = "0.10.0-VM"
    val topFields = setOf("version", "status", "stage", "app", "role", "code", "cases", "loop", "final_snapshots",
        "body_weak_alive_after_idle", "body_weak_alive_after_gc")
    val caseFields = setOf("seq", "wait_ms", "repeat", "body_bytes", "png_bytes", "created_bodies", "cleared_bodies",
        "owners_retired", "body_owned_during_wait", "body_weak_live_at_end", "snapshots", "rss")
    val loopFields = setOf("requests", "body_bytes_max", "created_bodies", "cleared_bodies", "owners_retired",
        "body_weak_alive_count", "snapshots", "rss")
    val codes = setOf("NONE", "INVALID_ARGUMENT", "BUSY", "NOT_PREPARED", "UNAUTHORIZED_PEER", "INPUT_REJECTED",
        "INPUT_TIMEOUT", "SOCKET_EOF", "SOCKET_IO", "MEMORY_GUARD", "PREPARATION_FAILED", "VERIFICATION_FAILED",
        "TIMEOUT", "STOPPED", "OWNER_RETIREMENT_UNCONFIRMED", "INTERNAL_ERROR")
    fun accepts(width: Int, height: Int, bytes: Int, previous: Long) = width in 1..4096 && height in 1..4096 &&
        bytes in 8..(16 * 1024 * 1024) && previous in 0..(32L * 1024 * 1024) && previous + bytes <= 32L * 1024 * 1024
}

/** Diagnostics of the existing P path. No body copy/oracle, no optimization or actual network. */
internal class VisualMemoryEngine(private val context: Context, private val role: VisualMemoryRole) {
    val cases = mutableListOf<JSONObject>()
    var loop: JSONObject? = null; private set
    val finalSnapshots = mutableListOf<JSONObject>()
    var weakAfterIdle: Int? = null; private set
    var weakAfterGc: Int? = null; private set
    private val stats = VisualMemoryStats()
    private val lifetime = Lifetime()
    private var current: ActiveCase? = null
    private var warming = true
    private var loopBytes = 0
    private val weakBodies = CopyOnWriteArrayList<WeakReference<ByteArray>>()

    suspend fun run(inputs: List<VisualMemoryInput>) {
        require(inputs.size == role.frames)
        val sourceBytes = inputs.sumOf { it.png.size.toLong() }
        val frames = inputs.mapIndexed { i, value -> ScreenFrame("visual-$i", value.png, value.width, value.height) }
        val options = SessionOptions("Read-only fixed visual memory diagnostic", "visual.home", setOf("visual.app"), true, 30,
            ModelProfile("https://example.invalid/v1", "fixed-gui", "test"), ModelProfile("https://example.invalid/v1", "fixed-planner", "test"),
            StartMode.HOME_AUTO, "visual.home", mapOf("visual.app" to "Authorized App"))
        fun gui(value: List<ScreenFrame>) = GuiContext(options, Phase.ORIGINAL, frame = value.single())
        fun planner(value: List<ScreenFrame>) = PlannerContext(options, 1, emptyList(), value, value.last().id, value.first().id)
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                if (!warming) {
                    weakBodies.add(WeakReference(body))
                    val active = current
                    if (active != null) {
                        active.bytes = body.size
                        active.weak = WeakReference(body)
                        active.snapshots.add(stats.snapshot(VisualMemoryStage.UPLOAD))
                        if (active.waitMs > 0) {
                            val waitStart = System.nanoTime()
                            delayUntil(waitStart + 1_000_000_000L)
                            active.ownedDuringWait = lifetime.active() > 0
                            active.snapshots.add(stats.snapshot(VisualMemoryStage.WAIT_1S))
                            delayUntil(waitStart + 5_000_000_000L)
                            active.ownedDuringWait = active.ownedDuringWait && lifetime.active() > 0
                            active.snapshots.add(stats.snapshot(VisualMemoryStage.WAIT_5S))
                        }
                        active.snapshots.add(stats.snapshot(VisualMemoryStage.RESPONSE))
                    } else loopBytes = maxOf(loopBytes, body.size)
                }
                return reply()
            }
            override fun cancelAll() = Unit
        }
        val gateway = QwenGateway(assets("1.1.0"), transport, assets("1.2.0"),
            preparationMode = PreparationMode.PIPELINED, preparationLifecycleObserver = lifetime)
        suspend fun request(value: List<ScreenFrame>, prepared: () -> Unit = {}) {
            if (role == VisualMemoryRole.GUI) {
                val request = gui(value); gateway.prepareGui(request); prepared(); gateway.gui(request)
            } else {
                val request = planner(value); gateway.preparePlanner(request); prepared(); gateway.planner(request)
            }
        }
        try {
            val tiny = Base64.getDecoder().decode(TINY_PNG)
            try { request(frames.mapIndexed { i, _ -> ScreenFrame("warm-$i", tiny, 1, 1) }) }
            finally {
                withContext(NonCancellable) { gateway.cancelAll(); lifetime.awaitRetirement() }
                tiny.fill(0)
            }
            warming = false
            finalSnapshots.add(stats.snapshot(VisualMemoryStage.INPUT_READY))
            for (selection in VisualMemoryPlan.cases()) {
                currentCoroutineContext().ensureActive()
                val execution = ActiveCase(selection.waitMs)
                current = execution
                val start = lifetime.counts()
                val sampler = VisualMemoryRssSampler()
                sampler.start()
                var rss: JSONObject? = null
                try {
                    execution.snapshots.add(stats.snapshot(VisualMemoryStage.BASELINE))
                    request(frames) { execution.snapshots.add(stats.snapshot(VisualMemoryStage.PREPARED)) }
                    execution.snapshots.add(stats.snapshot(VisualMemoryStage.END))
                } finally { rss = sampler.finish(); current = null }
                val counts = lifetime.counts() - start
                val retired = counts.created == 1 && counts.cleared == 1 && counts.started == counts.cleaned && lifetime.active() == 0
                val row = JSONObject().put("seq", selection.seq).put("wait_ms", selection.waitMs).put("repeat", selection.repetition)
                    .put("body_bytes", execution.bytes).put("png_bytes", sourceBytes)
                    .put("created_bodies", counts.created).put("cleared_bodies", counts.cleared).put("owners_retired", retired)
                    .put("body_owned_during_wait", execution.ownedDuringWait).put("body_weak_live_at_end", execution.weak?.get() != null)
                    .put("snapshots", JSONArray(execution.snapshots)).put("rss", rss)
                check(row.keys().asSequence().toSet() == VisualMemoryContract.caseFields)
                cases.add(row)
                check(retired && rss?.getBoolean("terminated") == true && execution.bytes > 0)
            }
            if (role == VisualMemoryRole.GUI) {
                val snapshots = mutableListOf<JSONObject>()
                val start = lifetime.counts(); val weakStart = weakBodies.size
                val sampler = VisualMemoryRssSampler(); sampler.start()
                var rss: JSONObject? = null
                try {
                    snapshots.add(stats.snapshot(VisualMemoryStage.LOOP_BEGIN))
                    repeat(30) { index ->
                        request(frames)
                        if ((index + 1) % 5 == 0) snapshots.add(stats.snapshot(VisualMemoryStage.LOOP_STEP))
                    }
                    snapshots.add(stats.snapshot(VisualMemoryStage.LOOP_END))
                } finally { rss = sampler.finish() }
                val counts = lifetime.counts() - start
                val retired = counts.created == 30 && counts.cleared == 30 && counts.started == counts.cleaned && lifetime.active() == 0
                loop = JSONObject().put("requests", 30).put("body_bytes_max", loopBytes)
                    .put("created_bodies", counts.created).put("cleared_bodies", counts.cleared).put("owners_retired", retired)
                    .put("body_weak_alive_count", weakBodies.drop(weakStart).count { it.get() != null })
                    .put("snapshots", JSONArray(snapshots)).put("rss", rss)
                check(checkNotNull(loop).keys().asSequence().toSet() == VisualMemoryContract.loopFields)
                check(retired && rss?.getBoolean("terminated") == true)
            }
            delay(2_000)
            finalSnapshots.add(stats.snapshot(VisualMemoryStage.IDLE_2S))
            weakAfterIdle = weakBodies.count { it.get() != null }
            System.gc()
            delay(250)
            finalSnapshots.add(stats.snapshot(VisualMemoryStage.FORCED_GC))
            weakAfterGc = weakBodies.count { it.get() != null }
        } finally {
            withContext(NonCancellable) { gateway.cancelAll(); lifetime.awaitRetirement() }
            current = null
        }
    }

    private data class ActiveCase(val waitMs: Int, var bytes: Int = 0, var ownedDuringWait: Boolean = false,
        var weak: WeakReference<ByteArray>? = null, val snapshots: MutableList<JSONObject> = mutableListOf())
    private data class Counts(val created: Int, val cleared: Int, val started: Int, val cleaned: Int) {
        operator fun minus(other: Counts) = Counts(created - other.created, cleared - other.cleared, started - other.started, cleaned - other.cleaned)
    }
    private class Lifetime : PreparationLifecycleObserver {
        private val created = AtomicInteger(); private val cleared = AtomicInteger()
        private val started = AtomicInteger(); private val cleaned = AtomicInteger()
        override fun started(control: PreparationControl, role: PreparationRole) { started.incrementAndGet() }
        override fun bodyCreated(control: PreparationControl) { created.incrementAndGet() }
        override fun bodyCleared(control: PreparationControl) { cleared.incrementAndGet() }
        override fun workerCleaned(control: PreparationControl) { cleaned.incrementAndGet() }
        fun counts() = Counts(created.get(), cleared.get(), started.get(), cleaned.get())
        fun active() = created.get() - cleared.get()
        suspend fun awaitRetirement() { while (started.get() != cleaned.get() || active() != 0) delay(10) }
    }
    private fun assets(version: String): (String) -> String = { name -> context.assets.open(PromptBundles.assetPath(version, name)).bufferedReader(Charsets.UTF_8).use { it.readText() } }
    private fun reply() = (if (role == VisualMemoryRole.GUI) GUI_REPLY else PLANNER_REPLY).toByteArray(Charsets.UTF_8)
    private suspend fun delayUntil(due: Long) { val remaining = due - System.nanoTime(); if (remaining > 0) delay((remaining + 999_999) / 1_000_000) }
    private companion object {
        const val TINY_PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j3ioAAAAASUVORK5CYII="
        const val GUI_REPLY = """{"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"fixed","type":"function","function":{"name":"finish","arguments":"{\"outcome\":\"completed\",\"message\":\"Fixed memory diagnostic\"}"}}]}}]}"""
        const val PLANNER_REPLY = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\"completion_status\":\"INCOMPLETE\",\"decision\":\"FALLBACK\",\"objective\":\"Fixed memory objective\",\"completion_conditions\":[]}"}}]}"""
    }
}
