package org.mobileharness.app.measurement

import android.os.Debug
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Explicit diagnostics only. No payload, identities, images or normal-path hooks. */
internal enum class VisualMemoryStage {
    BASELINE, CAPTURE_BEGIN, PIXELS_READY, PNG_READY, CAPTURE_RELEASED, INPUT_READY,
    PREPARED, UPLOAD, WAIT_1S, WAIT_5S, RESPONSE, END, IDLE_2S, FORCED_GC,
    LOOP_BEGIN, LOOP_STEP, LOOP_END,
}

internal class VisualMemoryStats(private val originNanos: Long = System.nanoTime()) {
    fun snapshot(stage: VisualMemoryStage, bitmapBytes: Long? = null): JSONObject {
        val begin = System.nanoTime()
        val runtime = Runtime.getRuntime()
        val memory = runCatching { Debug.MemoryInfo().also(Debug::getMemoryInfo) }.getOrNull()
        val value = JSONObject().put("stage", stage.name).put("relative_ns", (begin - originNanos).coerceAtLeast(0))
        fun number(name: String, number: Long?) { value.put(name, number?.takeIf { it >= 0 } ?: JSONObject.NULL) }
        fun stat(key: String): Long? = runCatching { Debug.getRuntimeStat(key)?.toLongOrNull() }.getOrNull()
        fun pss(key: String): Long? = runCatching { memory?.getMemoryStat(key)?.toLongOrNull() }.getOrNull()
        number("bitmap_bytes", bitmapBytes)
        number("java_used_bytes", runtime.totalMemory() - runtime.freeMemory())
        number("java_committed_bytes", runtime.totalMemory())
        number("java_limit_bytes", runtime.maxMemory())
        number("native_allocated_bytes", runCatching { Debug.getNativeHeapAllocatedSize() }.getOrNull())
        number("total_pss_kb", memory?.totalPss?.toLong())
        number("java_pss_kb", pss("summary.java-heap"))
        number("native_pss_kb", pss("summary.native-heap"))
        number("graphics_pss_kb", pss("summary.graphics"))
        number("rss_kb", VisualMemoryRssSampler.readOnce())
        number("gc_count", stat("art.gc.gc-count"))
        number("gc_time_ms", stat("art.gc.gc-time"))
        number("allocated_bytes", stat("art.gc.bytes-allocated"))
        number("sample_wall_ns", System.nanoTime() - begin)
        check(value.keys().asSequence().toSet() == FIELDS)
        return value
    }
    companion object {
        val FIELDS = setOf("stage", "relative_ns", "bitmap_bytes", "java_used_bytes", "java_committed_bytes",
            "java_limit_bytes", "native_allocated_bytes", "total_pss_kb", "java_pss_kb", "native_pss_kb",
            "graphics_pss_kb", "rss_kb", "gc_count", "gc_time_ms", "allocated_bytes", "sample_wall_ns")
    }
}

/** RSS sampling reuses its file and byte buffer; observed peak may miss shorter peaks. */
internal class VisualMemoryRssSampler(private val intervalMs: Long = 10) {
    private val active = AtomicBoolean()
    private val samples = AtomicInteger()
    private val errors = AtomicInteger()
    private val peak = AtomicLong(-1)
    private var worker: Thread? = null
    init { require(intervalMs in 1..1000) }
    fun start() {
        check(worker == null)
        active.set(true)
        worker = Thread {
            try {
                RandomAccessFile("/proc/self/statm", "r").use { file ->
                    val bytes = ByteArray(128)
                    val pageKb = Os.sysconf(OsConstants._SC_PAGESIZE) / 1024
                    while (active.get()) {
                        try {
                            file.seek(0)
                            val rss = parseRss(file.read(bytes), bytes, pageKb)
                            if (rss == null) errors.incrementAndGet()
                            else { samples.incrementAndGet(); peak.accumulateAndGet(rss, ::maxOf) }
                        } catch (_: Exception) { errors.incrementAndGet() }
                        try { Thread.sleep(intervalMs) } catch (_: InterruptedException) { break }
                    }
                    bytes.fill(0)
                }
            } catch (_: Exception) { errors.incrementAndGet() }
            finally { active.set(false) }
        }.apply { isDaemon = true; name = "visual-memory-rss"; start() }
    }
    fun finish(): JSONObject {
        active.set(false)
        worker?.interrupt()
        worker?.join(2_000)
        return JSONObject().put("observed_peak_kb", peak.get().takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("samples", samples.get()).put("errors", errors.get()).put("interval_ms", intervalMs)
            .put("terminated", worker?.isAlive != true)
    }
    companion object {
        val FIELDS = setOf("observed_peak_kb", "samples", "errors", "interval_ms", "terminated")
        fun readOnce(): Long? = runCatching {
            RandomAccessFile("/proc/self/statm", "r").use { file ->
                val bytes = ByteArray(128)
                try { parseRss(file.read(bytes), bytes, Os.sysconf(OsConstants._SC_PAGESIZE) / 1024) }
                finally { bytes.fill(0) }
            }
        }.getOrNull()
        internal fun parseRss(count: Int, bytes: ByteArray, pageKb: Long): Long? {
            if (count <= 0 || count > bytes.size || pageKb <= 0) return null
            var i = 0
            while (i < count && bytes[i].toInt() in 48..57) i++
            if (i == 0 || i >= count || bytes[i].toInt() != 32) return null
            while (i < count && bytes[i].toInt() == 32) i++
            val begin = i
            var pages = 0L
            while (i < count && bytes[i].toInt() in 48..57) {
                val digit = bytes[i++].toInt() - 48
                if (pages > (Long.MAX_VALUE - digit) / 10) return null
                pages = pages * 10 + digit
            }
            return if (i > begin && pages <= Long.MAX_VALUE / pageKb) pages * pageKb else null
        }
    }
}
