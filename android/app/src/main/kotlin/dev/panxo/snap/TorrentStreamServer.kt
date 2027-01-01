package dev.panxo.snap

import dev.panxo.snap.core.LoopbackBridgePolicy
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID
import java.net.Socket
import java.util.concurrent.TimeUnit

/** One selected file and one torrent session can be read by two sequential
 * decoder adapters through an identical loopback capability URL.
 * The native TorrentPlaybackSession is owned separately by D04's coordinator.
 */
internal class TorrentStreamServer(
    private val transfer: TorrentPlaybackSession,
    private val video: TorrentVideo,
) : NanoHTTPD("127.0.0.1", 0), AutoCloseable {
    private val capability = "/${UUID.randomUUID()}/episode.${video.path.substringAfterLast('.')}"
    private val requestLock = Any()
    private val disconnectLock = Any()
    private val readers = HttpReaderCloseGate(requestLock)
    private val sockets = HttpSocketCloseGate()
    private val clients = TrackedHttpClients()
    @Volatile private var stopped = false
    @Volatile private var ending = false

    init {
        setAsyncRunner(clients)
        // NanoHTTPD.stop() catches listener-close IOException internally.
        // Observe its actual ServerSocket.close() before allowing D05 COMPLETED.
        setServerSocketFactory(NanoHTTPD.ServerSocketFactory {
            sockets.newListeningSocket()
        })
    }

    fun matchesSelected(candidate: TorrentVideo): Boolean = candidate == video && !stopped

    val url: String get() {
        check(!stopped) { "Loopback stream closed" }
        return "http://127.0.0.1:$listeningPort$capability"
    }

    override fun serve(session: IHTTPSession): Response {
        // Opportunistically reap completed handlers during ordinary playback,
        // never before callback and actual thread termination.
        clients.reapCompleted()
        val reply = LoopbackBridgePolicy.plan(
            method = session.method.name,
            requestPath = session.uri,
            capabilityPath = capability,
            hostHeader = session.headers["host"],
            loopbackAuthority = "127.0.0.1:$listeningPort",
            rawRange = session.headers["range"],
            fileSize = video.size,
            stopped = stopped || ending,
        )
        if (!reply.accepted) {
            val status = when (reply.status) {
                405 -> Response.Status.METHOD_NOT_ALLOWED
                416 -> Response.Status.RANGE_NOT_SATISFIABLE
                else -> Response.Status.NOT_FOUND
            }
            return newFixedLengthResponse(status, "text/plain", "Unavailable")
                .apply { reply.contentRange?.let { addHeader("Content-Range", it) } }
        }
        val mime = when (video.path.substringAfterLast('.').lowercase()) {
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            else -> "video/mp4"
        }
        val status = if (reply.status == 206) Response.Status.PARTIAL_CONTENT else Response.Status.OK
        // HEAD advertises the same range length as GET without opening a
        // libtorrent file/read window or waiting for verified pieces.
        val data = if (!reply.sendBody) ByteArrayInputStream(byteArrayOf()) else synchronized(requestLock) {
            if (stopped || ending || readers.activeCount >= MAX_ACTIVE_STREAMS) return@synchronized null
            val range = reply.range ?: return@synchronized null
            val source = try {
                transfer.stream(video, range.start, range.length)
            } catch (_: Exception) {
                return@synchronized null
            }
            readers.track(source)
        } ?: return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, "text/plain", "Busy")

        return newFixedLengthResponse(status, mime, data, reply.contentLength)
            .apply {
                addHeader("Accept-Ranges", "bytes")
                addHeader("Cache-Control", "no-store")
                reply.contentRange?.let { addHeader("Content-Range", it) }
            }
    }

    /** Begin cancellation before the decoder is released. D05 still owns final teardown. */
    fun disconnectDecoder() = synchronized(disconnectLock) {
        if (stopped) return@synchronized
        ending = true
        transfer.cancelStreamReads()
        sockets.disconnectClients()
    }

    override fun close() {
        val streams = synchronized(disconnectLock) {
            synchronized(requestLock) {
                stopped = true
                readers.stopAndSnapshot()
            }
        }
        var failure: Throwable? = null
        fun record(error: Throwable) {
            if (failure == null) failure = error else failure?.addSuppressed(error)
        }
        // Stop accepting and close client sockets FIRST so a descriptor close
        // blocked in an HTTP read can be canceled before we join that reader.
        // NanoHTTPD.stop() suppresses socket errors and joins only the accept
        // thread. Our runner latches socket failures and joins client workers.
        try { stop() } catch (error: Throwable) { record(error) }
        // Even if NanoHTTPD.stop() swallowed an internal error before
        // closeAll(), request observed client shutdown independently.
        try { clients.closeAll() } catch (error: Throwable) { record(error) }
        streams.forEach { try { it.close() } catch (error: Throwable) { record(error) } }
        if (!clients.awaitDrained(5_000)) record(
            IllegalStateException("HTTP client close or worker drain incomplete"))
        try { readers.assertQuiescent() } catch (error: Throwable) { record(error) }
        try { sockets.assertQuiescent() } catch (error: Throwable) { record(error) }
        if (failure != null) throw IllegalStateException(
            "Torrent stream reader or listener cleanup incomplete", failure,
        )
    }

    /** NanoHTTPD normally logs/suppresses socket-close IOExceptions. Retain a
     * failure latch and wait for client worker termination before D05 COMPLETED.
     */
    override fun createClientHandler(socket: Socket, inputStream: InputStream): ClientHandler {
        // Both objects are ALREADY observed by ServerSocket.accept() and
        // ObservedSocket.getInputStream(), before NanoHTTPD can register us.
        return object : ClientHandler(inputStream, socket) {
            override fun close() {
                var error: Throwable? = null
                try { inputStream.close() } catch (failure: Throwable) { error = failure }
                try { socket.close() } catch (failure: Throwable) {
                    if (error == null) error = failure else error?.addSuppressed(failure)
                }
                if (error != null) {
                    clients.markCloseFailure()
                    throw IllegalStateException("HTTP connection close incomplete", error)
                }
            }
        }
    }

    private inner class TrackedHttpClients : NanoHTTPD.AsyncRunner {
        private val registry = HttpClientWorkerReaper<ClientHandler>()

        fun markCloseFailure() = registry.markCloseFailure()
        fun reapCompleted() = registry.reapCompleted()

        override fun exec(handler: ClientHandler) {
            val thread = Thread(handler, "SNAP-D05-HTTP-client").apply { isDaemon = true }
            if (!registry.register(handler, thread)) {
                try { handler.close() } catch (_: Throwable) { markCloseFailure() }
                return
            }
            try { thread.start() } catch (error: Throwable) {
                registry.failedStart(handler)
                try { handler.close() } catch (_: Throwable) { markCloseFailure() }
                throw error
            }
        }

        override fun closed(handler: ClientHandler) {
            // This callback still runs ON the worker thread. Mark it, but do
            // not reap until the thread has actually terminated.
            registry.callbackClosed(handler)
        }

        override fun closeAll() {
            registry.beginClose().forEach {
                try { it.close() } catch (_: Throwable) { markCloseFailure() }
            }
        }

        fun awaitDrained(timeoutMs: Long): Boolean = registry.awaitDrained(timeoutMs)
    }

    private companion object { const val MAX_ACTIVE_STREAMS = 8 }
}

/**
 * Small testable HTTP worker registry. No timer or permanent reaper thread:
 * reap on new connections and requests while playing, and on final close.
 */
internal class HttpClientWorkerReaper<H : Any> {
    private val lock = Any()
    private val running = LinkedHashMap<H, Thread>()
    private val callbackClosed = HashSet<H>()
    private var closing = false
    private var closeFailed = false

    val trackedCount: Int get() = synchronized(lock) { running.size }

    fun markCloseFailure() = synchronized(lock) { closeFailed = true }

    fun register(handler: H, worker: Thread): Boolean = synchronized(lock) {
        reapLocked()
        if (closing) false else {
            check(!running.containsKey(handler)) { "Duplicate HTTP worker identity" }
            running[handler] = worker
            true
        }
    }

    fun failedStart(handler: H) = synchronized(lock) {
        running.remove(handler)
        callbackClosed.remove(handler)
        closeFailed = true
    }

    fun callbackClosed(handler: H) = synchronized(lock) {
        if (running.containsKey(handler)) callbackClosed.add(handler)
    }

    private fun reapLocked(): Int {
        var removed = 0
        val entries = running.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (callbackClosed.contains(entry.key) && !entry.value.isAlive) {
                callbackClosed.remove(entry.key)
                entries.remove()
                removed++
            }
        }
        return removed
    }

    fun reapCompleted(): Int = synchronized(lock) { reapLocked() }

    fun beginClose(): List<H> = synchronized(lock) {
        closing = true
        reapLocked()
        running.keys.toList()
    }

    fun awaitDrained(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val snapshot = synchronized(lock) {
            reapLocked()
            running.toMap()
        }
        for (worker in snapshot.values) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return false
            try {
                worker.join(maxOf(1L, TimeUnit.NANOSECONDS.toMillis(remaining)))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            if (worker.isAlive) return false
        }
        return synchronized(lock) {
            reapLocked()
            closing && running.isEmpty() && !closeFailed
        }
    }
}
