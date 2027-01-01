package dev.panxo.snap

import java.io.FilterInputStream
import java.io.InputStream

/**
 * Live GET descriptor ownership independent of NanoHTTPD's swallowed IO errors.
 * A FIRST failed close permanently poisons this gate, even when later retries
 * return success because the underlying RandomAccessFile is already flagged closed.
 */
internal class HttpReaderCloseGate(private val lock: Any = Any()) {
    private val active = LinkedHashSet<Tracked>()
    private var stopping = false
    private var failedClose = false

    val activeCount: Int get() = synchronized(lock) { active.size }

    fun track(source: InputStream): InputStream = synchronized(lock) {
        check(!stopping) { "HTTP reader gate is closed" }
        Tracked(source).also { active.add(it) }
    }

    fun stopAndSnapshot(): List<InputStream> = synchronized(lock) {
        stopping = true
        active.toList()
    }

    fun assertQuiescent() = synchronized(lock) {
        check(!failedClose && active.isEmpty()) {
            "HTTP descriptor close failed or active reader remains"
        }
    }

    private inner class Tracked(source: InputStream) : FilterInputStream(source) {
        private var closedSuccessfully = false

        @Synchronized override fun close() {
            if (closedSuccessfully) return
            try {
                super.close()
            } catch (error: Throwable) {
                synchronized(lock) { failedClose = true }
                throw error
            }
            // Track through the LAST successful descriptor close, not merely
            // through NanoHTTPD Response.close() or beginning of shutdown.
            synchronized(lock) {
                closedSuccessfully = true
                active.remove(this)
            }
        }
    }
}
