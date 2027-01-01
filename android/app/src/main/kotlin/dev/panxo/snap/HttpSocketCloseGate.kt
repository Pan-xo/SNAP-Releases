package dev.panxo.snap

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Observes socket close errors NanoHTTPD 2.3.1 otherwise logs and swallows
 * in safeClose() during its ordinary ClientHandler.run() finally block.
 * The FIRST close exception is sticky, even if a retry returns normally.
 *
 * No raw socket identifiers or private HTTP capability strings are recorded.
 */
internal class HttpSocketCloseGate {
    private val lock = Any()
    private var failed = false
    // Every accepted Socket is owned before NanoHTTPD's fallible setup.
    private val accepted = LinkedHashSet<ObservedSocket>()

    val acceptedCount: Int get() = synchronized(lock) { accepted.size }

    fun markCloseFailure() = synchronized(lock) { failed = true }

    /** Interrupt decoder I/O before its release deadline; keep close failures sticky. */
    fun disconnectClients() {
        val sockets = synchronized(lock) { accepted.toList() }
        sockets.forEach { runCatching { it.close() } }
    }

    fun assertQuiescent() = synchronized(lock) {
        check(!failed && accepted.isEmpty()) {
            "HTTP socket close not acknowledged or accepted descriptor still owned"
        }
    }

    fun watchInput(source: InputStream): InputStream = object : FilterInputStream(source) {
        override fun close() {
            try { super.close() } catch (error: Throwable) {
                markCloseFailure()
                throw error
            }
        }
    }

    fun watchOutput(source: OutputStream): OutputStream = object : FilterOutputStream(source) {
        // Android's inherited FilterOutputStream.write(byte[],off,len)
        // decomposes buffers into individual writes. Keep one real bulk write.
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            source.write(buffer, offset, length)
        }

        override fun close() {
            try { super.close() } catch (error: Throwable) {
                markCloseFailure()
                throw error
            }
        }
    }

    /**
     * Same function is used by the listening accept() override and synthetic
     * pre-handler failure injections. Handler registration is NOT required
     * for accepted descriptor ownership.
     */
    fun watchSocket(source: Socket): Socket {
        val observed = ObservedSocket(source)
        synchronized(lock) { accepted.add(observed) }
        return observed
    }

    private inner class ObservedSocket(private val source: Socket) : Socket() {
        private val wrappedInput by lazy { watchInput(source.getInputStream()) }
        private val wrappedOutput by lazy { watchOutput(source.getOutputStream()) }

        // NanoHTTPD catches setup IOException without closing the socket.
        // Close the already-registered descriptor ourselves before rethrowing.
        private fun rejectSetup(error: Throwable): Nothing {
            try { close() } catch (closeError: Throwable) {
                if (closeError !== error) error.addSuppressed(closeError)
            }
            throw error
        }

        override fun setSoTimeout(timeout: Int) {
            try { source.soTimeout = timeout } catch (error: Throwable) {
                rejectSetup(error)
            }
        }

        override fun getInputStream(): InputStream = try {
            wrappedInput
        } catch (error: Throwable) {
            rejectSetup(error)
        }

        override fun getOutputStream(): OutputStream = wrappedOutput
        override fun getInetAddress(): InetAddress? = source.inetAddress
        override fun isClosed(): Boolean = source.isClosed

        override fun close() {
            try { source.close() } catch (error: Throwable) {
                markCloseFailure()
                throw error
            }
            synchronized(lock) { accepted.remove(this) }
        }
    }

    fun newListeningSocket(): ServerSocket = object : ServerSocket() {
        // NanoHTTPD.ServerRunnable uses THIS returned socket before
        // setSoTimeout/getInputStream/createClientHandler. No pre-handler leak.
        override fun accept(): Socket {
            val raw = super.accept()
            return try { watchSocket(raw) } catch (error: Throwable) {
                try { raw.close() } catch (closeError: Throwable) {
                    markCloseFailure()
                    if (closeError !== error) error.addSuppressed(closeError)
                }
                throw error
            }
        }

        override fun close() {
            try { super.close() } catch (error: Throwable) {
                markCloseFailure()
                throw error
            }
        }
    }
}
