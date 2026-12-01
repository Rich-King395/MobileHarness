package org.mobileharness.app.measurement

import org.mobileharness.app.diagnostic.preflightGui
import org.mobileharness.app.diagnostic.preflightPlanner


import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import android.os.Process
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.mobileharness.app.BuildConfig
import org.mobileharness.app.core.*
import org.mobileharness.app.model.ModelTransport
import org.mobileharness.app.model.PromptBundles
import org.mobileharness.app.model.QwenGateway
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Fixed synthetic work only. Android enforces DUMP on this measurement-only component. */
class ResourceProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MEASUREMENT_ENABLED || intent.action != ACTION) return
        val selected = runCatching {
            Selection(
                ProbeCase.valueOf(intent.getStringExtra("case") ?: "GUI_REQUEST"),
                ImageProfile.valueOf(intent.getStringExtra("profile") ?: "SMALL_FLAT"),
                ProbeMode.valueOf(intent.getStringExtra("mode") ?: "RECORD"),
                intent.getIntExtra("image_count", 1), intent.getIntExtra("history_count", 0),
                intent.getBooleanExtra("memory_sampling", false),
            ).also { it.validate() }
        }.getOrNull()
        if (selected == null) {
            resultCode = 2; resultData = "{\"measurement_version\":\"0.2.0\",\"status\":\"INVALID_ARGUMENT\"}"; return
        }
        if (!busy.compareAndSet(false, true)) {
            resultCode = 3; resultData = "{\"measurement_version\":\"0.2.0\",\"status\":\"BUSY\"}"; return
        }
        val pending = goAsync()
        executor.execute {
            try {
                pending.resultData = ResourceProbe(context.applicationContext, selected).run().toString()
                pending.resultCode = 0
            } catch (_: OutOfMemoryError) {
                pending.resultCode = 1
                pending.resultData = "{\"measurement_version\":\"0.2.0\",\"status\":\"PROBE_OOM\"}"
            } catch (_: Exception) {
                pending.resultCode = 1
                pending.resultData = "{\"measurement_version\":\"0.2.0\",\"status\":\"PROBE_FAILED\"}"
            } finally { busy.set(false); pending.finish() }
        }
    }

    internal enum class ProbeCase { IMAGE_PIPELINE, GUI_REQUEST, PLANNER_REQUEST }
    internal enum class ImageProfile { SMALL_FLAT, FULL_FLAT, FULL_PATTERN, FULL_NOISE }
    internal enum class ProbeMode { OFF, RECORD }
    internal data class Selection(val case: ProbeCase, val profile: ImageProfile, val mode: ProbeMode,
        val images: Int, val history: Int, val sampling: Boolean) {
        fun validate() {
            require(history in setOf(0, 10, 30))
            require(if (case == ProbeCase.PLANNER_REQUEST) images in 2..3 else images == 1)
            require(case != ProbeCase.IMAGE_PIPELINE || history == 0)
        }
    }
    private companion object {
        const val ACTION = "org.mobileharness.app.measurement.RUN_RESOURCE_PROBE"
        val busy = AtomicBoolean()
        val executor = Executors.newSingleThreadExecutor()
    }
}

private class ResourceProbe(private val context: Context, private val selection: ResourceProbeReceiver.Selection) {
    private val width = if (selection.profile == ResourceProbeReceiver.ImageProfile.SMALL_FLAT) 128 else 1080
    private val height = if (selection.profile == ResourceProbeReceiver.ImageProfile.SMALL_FLAT) 256 else 2280
    private val stages = ArrayList<Stage>()
    private val cpuTrace = CpuTrace()
    private val frames = ArrayList<ScreenFrame>()
    private var sourceBitmap: Bitmap? = null
    private var pngBytes = 0L
    private var requestBytes: Long? = null
    private var copyBytes = 0L
    private data class Stage(val name: String, val wall: Long, val cpu: Long?)

    fun run(): JSONObject = try { runMeasured() } finally {
        sourceBitmap?.recycle()
        frames.forEach { it.png.fill(0) }; frames.clear()
    }

    private fun runMeasured(): JSONObject {
        val fixtureCpu = Debug.threadCpuTimeNanos()
        val fixtureStarted = System.nanoTime()
        if (selection.case == ResourceProbeReceiver.ProbeCase.IMAGE_PIPELINE) {
            sourceBitmap = bitmap(0)
        } else {
            repeat(selection.images) { index ->
                val source = bitmap(index)
                try {
                    val bytes = ByteArrayOutputStream().use { output ->
                        check(source.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
                    }
                    frames.add(ScreenFrame("synthetic-$index", bytes, width, height))
                    pngBytes += bytes.size
                } finally { source.recycle() }
            }
        }
        val fixtureWall = System.nanoTime() - fixtureStarted
        val fixtureCpuNs = Debug.threadCpuTimeNanos() - fixtureCpu
        stages.add(Stage("FIXTURE_GENERATE", fixtureWall, fixtureCpuNs))
        val runtime = Runtime.getRuntime()
        val limit = runtime.maxMemory()
        val before = memory()
        val base64Chars = frames.sumOf { 4L * ((it.png.size + 2L) / 3L) }
        val estimatedBody = base64Chars + 250_000L + selection.history * 1_024L
        // A conservative admission model, not a measured physical peak. Never shrink inputs.
        val estimate = if (selection.case == ResourceProbeReceiver.ProbeCase.IMAGE_PIPELINE)
            width.toLong() * height * 16 else pngBytes + base64Chars * 6 + estimatedBody * 2
        val skip = before.javaHeap + estimate > limit * 7 / 10 || estimatedBody >= 64_000_000L
        var wall: Long? = null
        var cpu: Long? = null
        var processCpu: Long? = null
        var gcBefore: Map<String, Long?> = emptyMap()
        var gcAfter: Map<String, Long?> = emptyMap()
        val sampler = RssSampler(selection.sampling)
        val recorder = if (selection.mode == ResourceProbeReceiver.ProbeMode.RECORD)
            MeasurementRecorder(capacity = 128, trace = cpuTrace) else null
        var installed = false
        try {
            if (!skip) {
                if (recorder != null) { check(PerformanceMarkers.install(recorder)); installed = true }
                sampler.start()
                gcBefore = gc()
                val thread = Thread.currentThread().id
                val startCpu = Debug.threadCpuTimeNanos()
                val startProcess = Process.getElapsedCpuTime()
                val start = System.nanoTime()
                when (selection.case) {
                    ResourceProbeReceiver.ProbeCase.IMAGE_PIPELINE -> imageWork()
                    ResourceProbeReceiver.ProbeCase.GUI_REQUEST,
                    ResourceProbeReceiver.ProbeCase.PLANNER_REQUEST -> requestWork()
                }
                wall = System.nanoTime() - start
                processCpu = Process.getElapsedCpuTime() - startProcess
                cpu = if (Thread.currentThread().id == thread) Debug.threadCpuTimeNanos() - startCpu else null
                gcAfter = gc()
            }
        } finally {
            sampler.close()
            if (installed && recorder != null) PerformanceMarkers.remove(recorder)
        }
        val after = memory()
        val snapshot = recorder?.snapshot() ?: MeasurementSnapshot(emptyList(), 0, 0, 0)
        snapshot.records.forEach { record -> stages.add(Stage(record.stage.name, record.durationNs,
            cpuTrace.consume(record.stage))) }
        val output = JSONObject().apply {
            put("measurement_version", "0.2.0"); put("status", if (skip) "SKIPPED_MEMORY_GUARD" else "OK")
            put("case_id", selection.case.name); put("profile", selection.profile.name)
            put("image_count", selection.images); put("history_count", selection.history)
            put("mode", selection.mode.name); put("memory_sampling", selection.sampling)
            put("width", width); put("height", height)
            number("wall_duration_ns", wall); number("thread_cpu_duration_ns", cpu); number("process_cpu_duration_ms", processCpu)
            put("fixture_wall_ns", fixtureWall); put("fixture_thread_cpu_ns", fixtureCpuNs)
            put("png_bytes", pngBytes); number("request_body_bytes", requestBytes); put("software_copy_bytes", copyBytes)
            put("estimated_request_peak_bytes", estimate); put("java_heap_limit_bytes", limit)
            put("java_heap_before_bytes", before.javaHeap); put("java_heap_after_bytes", after.javaHeap)
            put("native_heap_before_bytes", before.nativeHeap); put("native_heap_after_bytes", after.nativeHeap)
            number("pss_before_kb", before.pss); number("pss_after_kb", after.pss)
            number("rss_before_kb", before.rss); number("rss_after_kb", after.rss)
            number("rss_observed_peak_kb", sampler.peak.takeIf { sampler.count > 0 })
            put("rss_sample_count", sampler.count); put("rss_sampling_interval_ms", 20); put("rss_sampling_errors", sampler.errors)
            GC_KEYS.forEach { (field, _) -> number(field, delta(gcBefore[field], gcAfter[field])) }
            put("stages", JSONArray().apply { stages.forEach { stage -> put(JSONObject().apply {
                put("stage", stage.name); put("wall_ns", stage.wall); number("thread_cpu_ns", stage.cpu)
            }) } })
            put("dropped", snapshot.dropped); put("incomplete", snapshot.incomplete); put("errors", snapshot.errors)
        }
        return output
    }

    private fun imageWork() {
        val source = checkNotNull(sourceBitmap)
        val copied = measured("SOFTWARE_BITMAP_COPY") { checkNotNull(source.copy(Bitmap.Config.ARGB_8888, false)) }
        copyBytes = width.toLong() * height * 4
        try {
            val png = ByteArrayOutputStream().use { output ->
                measured("PNG_ENCODE") { check(copied.compress(Bitmap.CompressFormat.PNG, 100, output)) }
                measured("PNG_OUTPUT_COPY") { output.toByteArray() }
            }
            pngBytes = png.size.toLong()
            png.fill(0)
        } finally { copied.recycle() }
    }

    private fun requestWork() {
        val planner = selection.case == ResourceProbeReceiver.ProbeCase.PLANNER_REQUEST
        val transport = object : ModelTransport {
            override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray {
                requestBytes = body.size.toLong()
                return (if (planner) PLANNER_RESPONSE else GUI_RESPONSE).toByteArray(Charsets.UTF_8)
            }
            override fun cancelAll() = Unit
        }
        val reader: (String) -> String = { name -> context.assets.open(PromptBundles.assetPath("1.1.0", name))
            .bufferedReader(Charsets.UTF_8).use { it.readText() } }
        val gateway = measured("GATEWAY_INIT") { QwenGateway(reader, transport) }
        val options = SessionOptions("Synthetic resource fixture", "synthetic.fixture", setOf("synthetic.fixture"), true, 30,
            ModelProfile("https://example.invalid/v1", "synthetic", "synthetic-not-a-secret"),
            ModelProfile("https://example.invalid/v1", "synthetic", "synthetic-not-a-secret"))
        val history = List(selection.history) { index -> Turn(GuiReply("synthetic-$index",
            PhoneAction("wait", mapOf("duration_ms" to 100)), "{\"duration_ms\":100}"), ActionResult("completed")) }
        try {
            if (planner) {
                val request = PlannerContext(options, if (frames.size == 3) 2 else 1, history, frames,
                    frames.last().id, frames.first().id)
                measured("PLANNER_PREFLIGHT_TOTAL") { gateway.preflightPlanner(request) }
                measured("EXCHANGE_PARSE_TOTAL") { runBlocking { gateway.planner(request) } }
            } else {
                val request = GuiContext(options, Phase.ORIGINAL, history = history, frame = frames.single())
                measured("GUI_PREFLIGHT_TOTAL") { gateway.preflightGui(request) }
                measured("EXCHANGE_PARSE_TOTAL") { runBlocking { gateway.gui(request) } }
            }
        } finally { gateway.cancelAll() }
    }

    private inline fun <T> measured(name: String, block: () -> T): T {
        val thread = Thread.currentThread().id
        val cpu = Debug.threadCpuTimeNanos()
        val start = System.nanoTime()
        try { return block() } finally {
            stages.add(Stage(name, System.nanoTime() - start,
                if (Thread.currentThread().id == thread) Debug.threadCpuTimeNanos() - cpu else null))
        }
    }

    private fun bitmap(index: Int): Bitmap {
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        result.eraseColor(Color.rgb(232, 239, 247))
        when (selection.profile) {
            ResourceProbeReceiver.ImageProfile.SMALL_FLAT, ResourceProbeReceiver.ImageProfile.FULL_FLAT -> Unit
            ResourceProbeReceiver.ImageProfile.FULL_PATTERN -> {
                val canvas = Canvas(result)
                val paint = Paint().apply { isAntiAlias = true }
                paint.color = Color.rgb(47, 108, 173); canvas.drawRect(0f, 0f, width.toFloat(), 170f, paint)
                repeat(18) { row ->
                    val y = 210f + row * 110f
                    paint.color = if (row % 2 == 0) Color.WHITE else Color.rgb(218, 232, 246)
                    canvas.drawRect(28f, y, width - 28f, y + 90f, paint)
                    paint.color = Color.rgb(25, 38, 58); paint.textSize = 31f
                    canvas.drawText("Synthetic row $row fixture $index", 48f, y + 55f, paint)
                }
            }
            ResourceProbeReceiver.ImageProfile.FULL_NOISE -> {
                var seed = 0x1234567 + index
                val row = IntArray(width)
                repeat(height) { y ->
                    repeat(width) { x ->
                        seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                        row[x] = 0xff000000.toInt() or (seed and 0x00ffffff)
                    }
                    result.setPixels(row, 0, width, 0, y, width, 1)
                }
                row.fill(0)
            }
        }
        return result
    }

    private data class Memory(val javaHeap: Long, val nativeHeap: Long, val pss: Long?, val rss: Long?)
    private fun memory(): Memory {
        val runtime = Runtime.getRuntime()
        return Memory(runtime.totalMemory() - runtime.freeMemory(), Debug.getNativeHeapAllocatedSize(),
            runCatching { Debug.getPss() }.getOrNull(), rss())
    }
    // ART counters are approximate and process-wide. Blocking GC time is not a
    // reconstruction of every thread's exact stop-the-world pause interval.
    private fun gc(): Map<String, Long?> = GC_KEYS.associate { (field, key) ->
        field to runCatching { Debug.getRuntimeStat(key)?.toLongOrNull() }.getOrNull()
    }
    private fun delta(before: Long?, after: Long?): Long? =
        if (before != null && after != null && after >= before) after - before else null
    private fun JSONObject.number(name: String, value: Long?) { put(name, value ?: JSONObject.NULL) }

    private class CpuTrace : MeasureTrace {
        private data class Start(val thread: Long, val cpu: Long)
        private val pending = HashMap<Int, Start>()
        private val completed = HashMap<MeasureStage, ArrayDeque<Long?>>()
        override fun begin(stage: MeasureStage, cookie: Int) {
            pending[cookie] = Start(Thread.currentThread().id, Debug.threadCpuTimeNanos())
        }
        override fun end(stage: MeasureStage, cookie: Int) {
            val start = pending.remove(cookie) ?: return
            val cpu = if (start.thread == Thread.currentThread().id) Debug.threadCpuTimeNanos() - start.cpu else null
            completed.getOrPut(stage) { ArrayDeque() }.add(cpu)
        }
        fun consume(stage: MeasureStage): Long? = completed[stage]?.removeFirstOrNull()
    }

    private class RssSampler(private val enabled: Boolean) {
        private val active = AtomicBoolean()
        private val maximum = AtomicLong()
        private val samples = AtomicInteger()
        private val failures = AtomicInteger()
        private var worker: Thread? = null
        val peak get() = maximum.get()
        val count get() = samples.get()
        val errors get() = failures.get()
        fun start() {
            if (!enabled) return
            active.set(true)
            val ready = CountDownLatch(1)
            worker = Thread {
                try {
                    RandomAccessFile("/proc/self/status", "r").use { file ->
                        val bytes = ByteArray(8192)
                        while (active.get()) {
                            val value = readRss(file, bytes)
                            if (value != null) { samples.incrementAndGet(); maximum.accumulateAndGet(value, ::maxOf) }
                            else failures.incrementAndGet()
                            ready.countDown()
                            Thread.sleep(20)
                        }
                    }
                } catch (_: InterruptedException) { }
                catch (_: Exception) { failures.incrementAndGet() }
                finally { ready.countDown() }
            }.apply { isDaemon = true; start() }
            check(ready.await(500, TimeUnit.MILLISECONDS))
        }
        fun close() {
            active.set(false); worker?.interrupt(); worker?.join(250)
            if (worker?.isAlive == true) failures.incrementAndGet()
        }
    }

    private companion object {
        val GC_KEYS = listOf("gc_count_delta" to "art.gc.gc-count", "gc_time_ms_delta" to "art.gc.gc-time",
            "blocking_gc_count_delta" to "art.gc.blocking-gc-count", "blocking_gc_time_ms_delta" to "art.gc.blocking-gc-time",
            "allocated_bytes_delta" to "art.gc.bytes-allocated", "freed_bytes_delta" to "art.gc.bytes-freed")
        fun rss(): Long? = runCatching { RandomAccessFile("/proc/self/status", "r").use { readRss(it, ByteArray(8192)) } }.getOrNull()
        fun readRss(file: RandomAccessFile, bytes: ByteArray): Long? {
            file.seek(0); val length = file.read(bytes)
            val label = byteArrayOf(86, 109, 82, 83, 83, 58)
            for (offset in 0..(length - label.size).coerceAtLeast(-1)) {
                if (label.indices.all { bytes[offset + it] == label[it] }) {
                    var value = 0L; var found = false; var index = offset + label.size
                    while (index < length && bytes[index].toInt() in 9..32) index++
                    while (index < length && bytes[index].toInt() in 48..57) {
                        found = true; value = value * 10 + bytes[index].toInt() - 48; index++
                    }
                    return value.takeIf { found }
                }
            }
            return null
        }
        const val GUI_RESPONSE = "{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"synthetic\",\"type\":\"function\",\"function\":{\"name\":\"wait\",\"arguments\":\"{\\\"duration_ms\\\":100}\"}}]}}]}"
        const val PLANNER_RESPONSE = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"completion_status\\\":\\\"INCOMPLETE\\\",\\\"decision\\\":\\\"FALLBACK\\\",\\\"objective\\\":\\\"Synthetic objective\\\",\\\"completion_conditions\\\":[]}\"}}]}"
    }
}
