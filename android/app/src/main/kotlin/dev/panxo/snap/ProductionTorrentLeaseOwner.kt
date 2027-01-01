package dev.panxo.snap

import dev.panxo.snap.core.SharedBridgeRetention
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D05's production owner of ONE selected libtorrent session and ONE protected
 * loopback server. The playback owner survives the gap between decoder leases.
 *
 * Must be constructed only after TorrentPlaybackSession.select() confirmed
 * this exact file from native torrent metadata. No second torrent is created.
 *
 * The historical Activity Executor parameter is retained for call-site
 * compatibility only. Its queue is NOT trusted for native teardown; an owner-
 * controlled worker survives Activity worker.shutdownNow().
 */
internal class ProductionTorrentLeaseOwner(
    private val transfer: TorrentPlaybackSession,
    private val server: TorrentStreamServer,
    val selectedKey: String,
    private val video: TorrentVideo,
    @Suppress("UNUSED_PARAMETER") shutdownWorker: Executor,
) : AutoCloseable, NativeCacheAdmission.Ticket.OwnerWitness {
    init {
        val expectedHash = transfer.hash.lowercase(Locale.ROOT)
        require(Regex("[a-f0-9]{40}").matches(expectedHash))
        require(selectedKey == "$expectedHash.${video.index}")
        require(video.index >= 0 && video.size > 0 && video.path.isNotBlank())
        require(transfer.matchesSelected(video)) { "Native selected-file metadata mismatch" }
        require(transfer.selectedSizeBytes() == video.size) {
            "Selected file has not been confirmed by the native torrent"
        }
        require(server.matchesSelected(video)) { "Bridge references another selected file" }
        // Claim on the native transfer, not this wrapper's private refcount:
        // two wrappers (even using different bridges) must not create competing
        // playback owners for one torrent/cache/selected file.
        transfer.claimProductionPlaybackOwner(video)
    }

    private val guard = Any()
    private val retention = SharedBridgeRetention(selectedKey)
    private val playbackLease = retention.retainPlaybackOwner(selectedKey)
    private val finished = AtomicBoolean(false)
    private val cleanup = NativeTeardownGate()

    /** Strict reference identity, not just a matching hash or file title. */
    internal fun ownsNativeResources(
        session: TorrentPlaybackSession, listener: TorrentStreamServer,
    ): Boolean = transfer === session && server === listener

    /** Never serialize or log this private capability URL. */
    val endpoint: String get() {
        check(!finished.get()) { "Playback owner has ended" }
        return server.url
    }

    /**
     * There can only be one active decoder, even during a fallback.
     * An old decoder must release() before D04 may request the next lease.
     */
    fun acquireDecoderLease(forSelectedKey: String): AutoCloseable {
        val lease = synchronized(guard) {
            check(!finished.get()) { "Playback already ending" }
            retention.retainDecoder(forSelectedKey)
        }
        val released = AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) {
                lease.close()
                scheduleShutdownIfIdle()
            }
        }
    }

    fun activeLeases(): Int = retention.activeLeases()
    fun readyForReplacement(): Boolean = retention.hasPlaybackOwner() && retention.activeLeases() == 1
    fun isEnded(): Boolean = finished.get()

    /** Final native teardown acknowledgement; COMPLETED is the only success. */
    fun nativeCleanupState(): NativeTeardownGate.State = cleanup.state()

    /**
     * D04 may wait only on an independent lifecycle coordination worker.
     * Never block onStop/onDestroy's UI thread or treat timeout as success.
     */
    fun awaitNativeCleanup(timeout: Long, unit: TimeUnit): Boolean =
        cleanup.awaitCompletion(timeout, unit)

    /** Admission reads the actual terminal state, never a Boolean latch alone. */
    override fun state(): NativeTeardownGate.State = nativeCleanupState()
    override fun await(timeout: Long, unit: TimeUnit): Boolean =
        awaitNativeCleanup(timeout, unit)
    override fun endPlayback() = close()

    /** End playback once; in-flight HTTP requests and native IO end off-UI. */
    override fun close() {
        synchronized(guard) {
            if (!finished.compareAndSet(false, true)) return
            retention.requestEndPlayback()
            playbackLease.close()
        }
        scheduleShutdownIfIdle()
    }

    private fun scheduleShutdownIfIdle() {
        if (!retention.canDispose()) return
        // Only the final playback-owner + decoder release starts this work.
        // Activity executors may accept then DISCARD queued tasks on shutdownNow.
        // This dedicated worker has independent ownership and terminal ACK.
        cleanup.startOnce {
            // A failing server cleanup must never be replaced/silenced by
            // a later throwing native close (or vice versa).
            var failure: Throwable? = null
            try { server.close() } catch (error: Throwable) { failure = error }
            try { transfer.close() } catch (error: Throwable) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
            if (failure != null) throw IllegalStateException(
                "Native HTTP/transfer teardown incomplete", failure,
            )
        }
    }
}
