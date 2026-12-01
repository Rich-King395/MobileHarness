package org.mobileharness.app.measurement

/**
 * Single-owner resource gate. Readers are synchronous, numeric and may only run on the
 * serial control thread. Closing it is never a wait/join and permits no later snapshots.
 */
internal class DeploymentResourceReads(
    private val ownerThread: () -> Boolean,
    private val cpuReader: () -> Long?,
    private val rssReader: () -> Long?,
) {
    @Volatile var isOpen: Boolean = false
        private set

    fun openCpu(): Long? {
        if (!ownerThread() || isOpen) return null
        isOpen = true
        return read(cpuReader)
    }

    fun closeCpu(): Long? {
        if (!ownerThread() || !isOpen) return null
        isOpen = false
        return read(cpuReader)
    }

    fun closeWithoutRead() { isOpen = false }

    fun rss(): Long? = if (ownerThread() && isOpen) read(rssReader) else null

    private fun read(reader: () -> Long?): Long? = try { reader()?.takeIf { it >= 0 } } catch (_: Throwable) { null }
}
