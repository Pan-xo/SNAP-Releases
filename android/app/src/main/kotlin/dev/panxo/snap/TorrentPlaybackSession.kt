package dev.panxo.snap

import dev.panxo.snap.core.PlaybackPolicy
import dev.panxo.snap.core.StreamingPiecePlan
import dev.panxo.snap.core.NativeFlushWait
import dev.panxo.snap.core.NyaaHttpRoute
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.CacheFlushedAlert
import org.libtorrent4j.alerts.FilePrioAlert
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.partial_piece_info_vector
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_info

internal data class TorrentVideo(val index: Int, val path: String, val size: Long)
internal data class TorrentStartupReadiness(
    val connectedPeers: Int,
    val headVerified: Boolean,
    val tailVerified: Boolean,
)
internal data class SelectedFileReadProgress(val activity: Long, val awaitingPiece: Boolean)

internal class TorrentMetadataUnavailable : IOException("Torrent metadata was unavailable")
internal class TorrentCacheSpaceUnavailable : IOException("Not enough free storage for this episode")

/** One selected torrent, on the phone. No community-server or MAL dependency. */
internal class TorrentPlaybackSession(
    private val root: File,
    private val settings: SettingsPack = networkSettings(),
    private val nyaaRoute: NyaaHttpRoute = NyaaHttpRoute(),
    private val admittedHash: String? = null,
) : AutoCloseable {
    companion object {
        const val BRIDGE_READ_TIMEOUT_MS = 195_000
        private const val MAX_METADATA_BYTES = 4_194_304
        private const val PREFETCH_DEADLINE_OFFSET_MS = 20_000
        fun infoHash(data: ByteArray): String = withTorrentMetadata(data) { _, info -> info.infoHash().toHex() }

        fun networkSettings(interfaces: String = "0.0.0.0:0,[::]:0"): SettingsPack = SettingsPack()
            .connectionsLimit(96).activeDownloads(1).activeSeeds(1).downloadRateLimit(0)
            .listenInterfaces(interfaces).apply {
                setInteger(settings_pack.int_types.request_queue_time.swigValue(), 5)
                setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 1024)
            }

        fun sourceCache(root: File, infoHash: String): File {
            require(infoHash.matches(Regex("[a-f0-9]{40}")))
            return File(root, "content/$infoHash")
        }

        /** Keep the native owner of the decoded metadata alive through every use of its borrowed info. */
        internal fun <T> withTorrentMetadata(data: ByteArray, use: (AddTorrentParams, TorrentInfo) -> T): T {
            require(data.size in 1..MAX_METADATA_BYTES) { "Torrent metadata is too large" }
            val buffer = Vectors.bytes2byte_vector(data)
            val parseError = error_code()
            // Decode the complete buffer inside libtorrent. The Java TorrentInfo(byte[]) constructor
            // passes a borrowed bdecode child across JNI after its owning node can be collected.
            val native = try {
                add_torrent_params.load_torrent_buffer(buffer, parseError).also { params ->
                    if (parseError.value() != 0) {
                        params.delete()
                        throw IllegalArgumentException("Invalid torrent metadata")
                    }
                }
            } finally {
                parseError.delete()
                buffer.delete()
            }
            try {
                val params = AddTorrentParams(native)
                val info = requireNotNull(params.torrentInfo) { "Invalid torrent metadata" }
                require(info.hasV1()) { "This build requires a v1 or hybrid torrent" }
                return use(params, info)
            } finally {
                native.delete()
            }
        }

        fun cachedMetadata(root: File, hash: String): ByteArray? {
            require(hash.matches(Regex("[a-f0-9]{40}")))
            val file = File(root, "metadata/$hash.torrent")
            if (!file.isFile) return null
            return runCatching {
                file.inputStream().use { readBounded(it, MAX_METADATA_BYTES) }
                    .takeIf { infoHash(it) == hash }
            }.getOrNull()
        }

        private fun cacheMetadata(root: File, hash: String, bytes: ByteArray) {
            val target = File(root, "metadata/$hash.torrent")
            val directory = requireNotNull(target.parentFile).apply { mkdirs() }
            // A killed or cancelled process must leave the previous good metadata intact.
            val temporary = File.createTempFile("$hash-", ".tmp", directory)
            try {
                temporary.outputStream().use { it.write(bytes) }
                Files.move(temporary.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temporary.delete()
            }
        }
    }

    private val manager = SessionManager()
    private val closed = AtomicBoolean(false)
    private val interruptReaders = AtomicBoolean(false)
    private val waitingReads = ConcurrentHashMap<InputStream, Int>()
    private val readerActivity = AtomicLong()
    // A native torrent admits exactly one owner across all bridge instances.
    private val productionOwnerClaimed = AtomicBoolean(false)
    private val lifecycle = Any()
    private val diskLock = Any()
    @Volatile private var sessionFailed = false
    @Volatile private var handle: TorrentHandle? = null
    private lateinit var info: TorrentInfo
    private lateinit var torrentParams: AddTorrentParams
    private lateinit var directory: File
    private var suppliedPeers = emptyList<TcpEndpoint>()
    private var lastSelectedPiece = -1
    private var firstSelectedPiece = -1
    private var lastReadPiece = -1
    private var boundInterfaces = settings.listenInterfaces()
    private var nextPeerProbe = 0L
    @Volatile private var selectedVideo: TorrentVideo? = null
    @Volatile private var fullTorrentSize = 0L
    lateinit var hash: String
        private set

    init {
        manager.addListener(object : AlertListener {
            override fun types() = intArrayOf(AlertType.SESSION_ERROR.swig())
            override fun alert(alert: Alert<*>) { sessionFailed = true }
        })
    }

    private fun start() = synchronized(lifecycle) {
        check(!closed.get()) { "Transfer stopped" }
        if (!manager.isRunning) {
            root.mkdirs()
            // Android/sandboxed hosts may prohibit native route-notifier sockets.
            // PlayerActivity forwards Android connectivity changes explicitly.
            settings.setBoolean(settings_pack.bool_types.enable_ip_notifier.swigValue(), false)
            settings.setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(), true)
            settings.setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), true)
            // A completed selected file can be followed by another file in the same pack.
            settings.setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false)
            settings.setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 5)
            manager.start(SessionParams(settings).apply { setPosixDiskIO() })
        }
    }

    fun prepare(magnet: String, metadataUrl: String? = null): List<TorrentVideo> {
        val expected = PlaybackPolicy.magnetHash(magnet)
        require(admittedHash == null || admittedHash == expected) { "Torrent info hash did not match" }
        start()
        fun verified(data: ByteArray?): ByteArray? = data?.takeIf {
            runCatching { infoHash(it) == expected }.getOrDefault(false)
        }
        val data = cachedMetadata(root, expected)
            ?: verified(metadataUrl?.let { runCatching { downloadMetadata(it) }.getOrNull() })
            ?: synchronized(lifecycle) {
                check(!closed.get()) { "Transfer stopped" }
                // Native fetch and session destruction must not happen together.
                // Give stalled/no-peer releases a bounded retry rather than 90s.
                manager.fetchMagnet(magnet, 30, File(root, "metadata-temp/$expected").apply { mkdirs() })
            } ?: throw TorrentMetadataUnavailable()
        check(!closed.get()) { "Transfer stopped" }
        val playable = prepareTorrent(data, expected)
        val magnetParams = runCatching { AddTorrentParams.parseMagnetUri(magnet) }.getOrNull()
        val magnetTrackers = magnetParams?.trackers.orEmpty()
        val known = torrentParams.trackers
        val added = magnetTrackers.distinct().filterNot { it in known }
        if (added.isNotEmpty()) {
            val savedTiers = torrentParams.trackerTiers
            val tiers = known.indices.map { savedTiers.getOrNull(it) ?: it }
            val nextTier = (tiers.maxOrNull() ?: -1) + 1
            torrentParams.trackers = known + added
            torrentParams.trackerTiers = tiers + added.indices.map { nextTier + it }
        }
        torrentParams.urlSeeds = httpsWebSeeds(torrentParams.urlSeeds + magnetParams?.urlSeeds.orEmpty())
        return playable
    }

    /** Also used by SAF .torrent imports and the deterministic local-peer test. */
    fun prepareTorrent(data: ByteArray, expectedHash: String? = null): List<TorrentVideo> = withTorrentMetadata(data) { parsed, metadata ->
        val observedHash = metadata.infoHash().toHex()
        require((expectedHash == null || expectedHash == observedHash) &&
            (admittedHash == null || admittedHash == observedHash)) { "Torrent info hash did not match" }
        start()
        info = TorrentInfo(torrent_info(metadata.swig()))
        hash = observedHash
        val files = info.files()
        require(files.numFiles() in 1..20_000 && info.pieceLength() in 1..16_777_216)
        fullTorrentSize = (0 until files.numFiles()).sumOf { files.fileSize(it) }
        // Reject unsafe metadata before libtorrent can create any content files.
        for (i in 0 until files.numFiles()) {
            val normalizedPath = PlaybackPolicy.normalizeTorrentPath(files.filePath(i))
            require(PlaybackPolicy.safePath(normalizedPath)) { "Unsafe torrent filename" }
            require(!files.fileFlags(i).and_(org.libtorrent4j.FileStorage.FLAG_SYMLINK).non_zero()) {
                "Torrent symlinks are not supported"
            }
        }
        // Retain only the transport settings accepted by playback. Stream readers keep their own info copy.
        torrentParams = AddTorrentParams().apply {
            torrentInfo = info
            trackers = parsed.trackers
            trackerTiers = parsed.trackerTiers
            urlSeeds = httpsWebSeeds(parsed.urlSeeds)
        }
        directory = sourceCache(root, hash).apply { mkdirs() }
        (0 until files.numFiles()).map {
            it to PlaybackPolicy.normalizeTorrentPath(files.filePath(it))
        }.filter { (index, normalizedPath) ->
            !files.padFileAt(index) && files.fileSize(index) > 0 && PlaybackPolicy.isVideo(normalizedPath)
        }.map { (index, normalizedPath) -> TorrentVideo(index, normalizedPath, files.fileSize(index)) }
            .also {
                require(it.isNotEmpty()) { "No supported video files in this torrent" }
                // Playback remains usable when disk pressure prevents a metadata update.
                runCatching { cacheMetadata(root, hash, data) }
            }
    }

    /** Actual native metadata, including non-video entries so indices are never renumbered. */
    fun metadataFiles(): List<dev.panxo.snap.core.TorrentFileCandidate> = synchronized(lifecycle) {
        check(!closed.get()) { "Transfer stopped" }
        val files = info.files()
        (0 until files.numFiles()).map {
            dev.panxo.snap.core.TorrentFileCandidate(
                it, PlaybackPolicy.normalizeTorrentPath(files.filePath(it)), files.fileSize(it),
            )
        }
    }

    fun select(
        video: TorrentVideo, peers: List<TcpEndpoint>? = null, prioritizeForPlayback: Boolean = true,
    ) = synchronized(lifecycle) {
        check(!closed.get())
        check(!productionOwnerClaimed.get()) { "Cannot reselect a torrent owned by playback" }
        // D07 selection cannot spoof an index/path/size from a release title.
        // Hash identity is validated by prepareTorrent(expectedHash).
        require(matchesMetadata(video)) { "Selected torrent file does not match verified metadata" }
        if (directory.usableSpace < (video.size - File(directory, video.path).length()).coerceAtLeast(0L))
            throw TorrentCacheSpaceUnavailable()
        val priorities = Priority.array(Priority.IGNORE, info.numFiles())
        priorities[video.index] = Priority.DEFAULT
        suppliedPeers = peers.orEmpty()
        firstSelectedPiece = PlaybackPolicy.pieceAt(info.files().fileOffset(video.index), 0, info.pieceLength())
        lastSelectedPiece = PlaybackPolicy.pieceAt(info.files().fileOffset(video.index), video.size - 1, info.pieceLength())
        lastReadPiece = -1
        nextPeerProbe = 0L
        selectedVideo = video
        val infoHash = Sha1Hash.parseHex(hash)
        var existing = manager.find(infoHash)
        if (existing?.isValid == true && File(existing.savePath()).canonicalFile != directory.canonicalFile) {
            // A magnet lookup can still have its temporary handle in the native queue.
            // It writes outside the directory used by the selected-file bridge.
            manager.remove(existing)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                if (System.nanoTime() >= deadline) error("Temporary torrent metadata lookup did not close")
                Thread.sleep(25)
                existing = manager.find(infoHash)
            } while (existing?.isValid == true)
        }
        if (existing?.isValid == true) {
            existing.clearPieceDeadlines()
            applyFilePriorities(existing, priorities)
            suppliedPeers.forEach { existing.swig().connect_peer(it.swig()) }
        } else {
            torrentParams.savePath = directory.absolutePath
            torrentParams.filePriorities(priorities)
            torrentParams.peers(suppliedPeers)
            if (prioritizeForPlayback) torrentParams.flags = torrentParams.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            SessionHandle(manager.swig()).asyncAddTorrent(torrentParams)
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!closed.get() && System.nanoTime() < deadline) {
            val found = manager.find(infoHash)
            if (found != null && found.isValid) {
                handle = found
                // Manual lifecycle control: automatic queue management must never restart a paused transfer.
                found.unsetFlags(TorrentFlags.AUTO_MANAGED)
                // Prefer the earlier pieces for playback even after the urgent queue is full.
                // An offline download can use any available piece of its selected file.
                if (prioritizeForPlayback) found.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                else found.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                if (settings.downloadRateLimit() > 0) found.setDownloadLimit(settings.downloadRateLimit())
                found.resume()
                // Deadlines move the header, cues, and current read window ahead of other work.
                if (prioritizeForPlayback) prioritizeStartup(found, video)
                return@synchronized
            }
            Thread.sleep(50)
        }
        error("Unable to start torrent")
    }

    private fun matchesMetadata(video: TorrentVideo): Boolean =
        video.index in 0 until info.numFiles() && video.size > 0 &&
            PlaybackPolicy.safePath(video.path) && PlaybackPolicy.isVideo(video.path) &&
            PlaybackPolicy.normalizeTorrentPath(info.files().filePath(video.index)) == video.path &&
            info.files().fileSize(video.index) == video.size && !info.files().padFileAt(video.index)

    private fun prioritizeStartup(active: TorrentHandle, video: TorrentVideo) {
        StreamingPiecePlan.startup(info.files().fileOffset(video.index), video.size,
            info.pieceLength(), info.numPieces()).forEach { priority ->
            if (!active.havePiece(priority.pieceIndex))
                active.setPieceDeadline(priority.pieceIndex, priority.deadlineMs)
        }
    }

    /** libtorrent applies file priorities on its storage thread and resets piece priorities. */
    private fun applyFilePriorities(active: TorrentHandle, priorities: Array<Priority>) {
        if (active.filePriorities().contentEquals(priorities)) return
        val done = CountDownLatch(1)
        val listener = object : AlertListener {
            override fun types() = intArrayOf(AlertType.FILE_PRIO.swig(), AlertType.FILE_ERROR.swig())
            override fun alert(alert: Alert<*>) {
                if (alert is FilePrioAlert || alert.type() == AlertType.FILE_ERROR) done.countDown()
            }
        }
        manager.addListener(listener)
        try {
            active.prioritizeFiles(priorities)
            check(done.await(5, TimeUnit.SECONDS) && active.filePriorities().contentEquals(priorities) &&
                active.status(true).errorCode().value == 0) { "Episode file priorities could not be applied" }
        } finally {
            manager.removeListener(listener)
        }
    }

    /** Warm the next file in this session and leave the decoder on the selected file. */
    fun prefetch(video: TorrentVideo, fullFile: Boolean): Boolean = synchronized(lifecycle) {
        if (closed.get() || interruptReaders.get() || !manager.isRunning || !matchesMetadata(video))
            return@synchronized false
        val current = selectedVideo ?: return@synchronized false
        val active = handle ?: return@synchronized false
        if (current == video) return@synchronized false
        val verified = active.fileProgress(TorrentHandle.PIECE_GRANULARITY)
        val currentRemaining = current.size - (verified.getOrNull(current.index) ?: 0L).coerceIn(0L, current.size)
        val siblingRemaining = video.size - (verified.getOrNull(video.index) ?: 0L).coerceIn(0L, video.size)
        if (siblingRemaining == 0L) return@synchronized true
        if (fullFile && currentRemaining != 0L) return@synchronized false
        val offset = info.files().fileOffset(video.index)
        val pieceSize = info.pieceLength()
        val startup = StreamingPiecePlan.startup(offset, video.size, pieceSize, info.numPieces())
        val missingStartupPieces = startup.filterNot { active.havePiece(it.pieceIndex) }
        val bytesToCache = if (fullFile) siblingRemaining else
            minOf(siblingRemaining, missingStartupPieces.size.toLong() * pieceSize)
        if (directory.usableSpace - currentRemaining < bytesToCache) return@synchronized false

        val priorities = Priority.array(Priority.IGNORE, info.numFiles())
        priorities[current.index] = Priority.DEFAULT
        priorities[video.index] = if (fullFile) Priority.DEFAULT else Priority.LOW
        applyFilePriorities(active, priorities)
        if (!fullFile) {
            // Keep this file writable in the pack cache while requesting only its startup pieces.
            // A boundary piece can also cover part of the currently selected file.
            val pieces = active.piecePriorities()
            val startupIndices = startup.mapTo(HashSet()) { it.pieceIndex }
            val first = PlaybackPolicy.pieceAt(offset, 0, pieceSize)
            val last = PlaybackPolicy.pieceAt(offset, video.size - 1, pieceSize)
            for (piece in first..last) {
                if (piece !in firstSelectedPiece..lastSelectedPiece && piece !in startupIndices)
                    pieces[piece] = Priority.IGNORE
            }
            active.prioritizePieces(pieces)
        }
        missingStartupPieces.forEach { priority ->
            if (priority.pieceIndex !in firstSelectedPiece..lastSelectedPiece)
                active.setPieceDeadline(priority.pieceIndex, PREFETCH_DEADLINE_OFFSET_MS + priority.deadlineMs)
        }
        if (currentRemaining > 0L) {
            if (lastReadPiece >= 0) requestWindow(lastReadPiece) else prioritizeStartup(active, current)
            waitingReads.values.toSet().filterNot(active::havePiece).forEach { active.setPieceDeadline(it, 0) }
        }
        // The selected file may have entered libtorrent's finished state. Refresh peer
        // discovery once after making the sibling wanted and keep the original session.
        refreshPeers(active)
        true
    }

    private fun refreshPeers(active: TorrentHandle) {
        active.forceReannounce()
        if (!info.isPrivate) active.forceDHTAnnounce()
        suppliedPeers.forEach { active.swig().connect_peer(it.swig()) }
    }

    private fun refreshDisconnectedPeers(now: Long) = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning || interruptReaders.get() || now < nextPeerProbe)
            return@synchronized
        val active = handle ?: return@synchronized
        if (active.status(true).numPeers() == 0) {
            // One retry window for all decoder readers. Keep their leases, seek
            // position and buffered media while libtorrent rediscovers peers.
            nextPeerProbe = now + TimeUnit.SECONDS.toNanos(10)
            refreshPeers(active)
        }
    }

    private fun requestWindow(first: Int) = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning || interruptReaders.get()) return@synchronized
        val h = handle ?: return@synchronized
        lastReadPiece = first
        StreamingPiecePlan.readAhead(first, lastSelectedPiece, info.pieceLength()).forEach { candidate ->
            if (!h.havePiece(candidate.pieceIndex)) h.setPieceDeadline(candidate.pieceIndex, candidate.deadlineMs)
        }
    }

    fun readProgress(): SelectedFileReadProgress = SelectedFileReadProgress(readerActivity.get(), waitingReads.isNotEmpty())

    fun prioritizeActiveReaders() = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning || interruptReaders.get()) return@synchronized
        val active = handle ?: return@synchronized
        val blocked = waitingReads.values.toSet().filterNot(active::havePiece)
        if (blocked.isEmpty()) return@synchronized
        // An earlier demuxer probe can leave overdue deadlines on pieces the
        // decoder no longer needs. Give current requests the first slots.
        active.clearPieceDeadlines()
        blocked.forEach { active.setPieceDeadline(it, 0) }
        refreshPeers(active)
    }

    private fun receivedBlocks(piece: Int): Int = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning || interruptReaders.get()) return@synchronized 0
        val active = handle ?: return@synchronized 0
        val queue = partial_piece_info_vector()
        try {
            // The entries borrow native storage from the queue. Finish reading them before freeing it.
            active.swig().get_download_queue(queue)
            queue.firstOrNull { it.getPiece_index() == piece }
                ?.let { it.getFinished() + it.getWriting() } ?: 0
        } finally {
            queue.delete()
        }
    }

    private fun awaitReadPiece(reader: InputStream, piece: Int, cancelled: () -> Boolean) {
        if (pieceVerified(piece)) return
        waitingReads[reader] = piece
        try {
            val started = System.nanoTime()
            var inactivityDeadline = started + TimeUnit.SECONDS.toNanos(90)
            val limit = started + TimeUnit.SECONDS.toNanos(180)
            var nextProbe = started + TimeUnit.SECONDS.toNanos(2)
            var completedBlocks = 0
            while (true) {
                if (cancelled() || closed.get() || interruptReaders.get() || Thread.currentThread().isInterrupted)
                    throw IOException("Transfer stopped")
                if (sessionFailed) throw IOException("Torrent networking failed; reopen this episode")
                if (pieceVerified(piece)) return
                val now = System.nanoTime()
                if (now >= nextProbe) {
                    requestWindow(piece)
                    runCatching { refreshDisconnectedPeers(now) }
                    val blocks = runCatching { receivedBlocks(piece) }.getOrDefault(completedBlocks)
                    if (blocks > completedBlocks) {
                        readerActivity.incrementAndGet()
                        completedBlocks = blocks
                        inactivityDeadline = now + TimeUnit.SECONDS.toNanos(90)
                    }
                    nextProbe = now + TimeUnit.SECONDS.toNanos(2)
                }
                if (now >= minOf(limit, inactivityDeadline)) throw IOException("Buffering timed out; try another release")
                Thread.sleep(100)
            }
        } finally {
            waitingReads.remove(reader, piece)
        }
    }

    fun stream(video: TorrentVideo, start: Long, length: Long): InputStream {
        // An old engine must not read a new/other file from the cached pack.
        require(!interruptReaders.get() && selectedVideo == video) { "Selected file changed" }
        require(start >= 0 && length >= 0 && start <= video.size - length)
        val file = File(directory, video.path).canonicalFile
        require(file.toPath().startsWith(directory.canonicalFile.toPath()))
        return object : InputStream() {
            private var position = start
            private var remaining = length
            private var disk: RandomAccessFile? = null
            private var lastPiece = -1
            @Volatile private var ended = false

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }

            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                if (offset < 0 || count < 0 || offset > buffer.size - count) throw IndexOutOfBoundsException()
                if (count == 0) return 0
                if (remaining == 0L) return -1
                if (ended || closed.get() || interruptReaders.get()) throw IOException("Transfer stopped")
                val absolute = info.files().fileOffset(video.index) + position
                val piece = PlaybackPolicy.pieceAt(info.files().fileOffset(video.index), position, info.pieceLength())
                if (closed.get()) throw IOException("Transfer stopped")
                if (piece != lastPiece) {
                    // Do not clear outstanding start/tail requests: VLC may
                    // fetch both endpoints concurrently to read container cues.
                    requestWindow(piece)
                    awaitReadPiece(this, piece) { ended || selectedVideo != video }
                    // havePiece is the hash-verification gate. Wait for disk flush too;
                    // never serve zero-filled sparse regions as if they were video.
                    // The native flush itself remains bounded; caller close aborts promptly.
                    synchronized(diskLock) {
                        flushVerifiedData { ended || interruptReaders.get() || selectedVideo != video }
                    }
                    lastPiece = piece
                }
                // close() may run while piece verification or disk flush is waiting.
                // Serialize the final check and descriptor access so cancellation cannot
                // reopen a file after its sole close or leak it into the next decoder.
                return synchronized(this) {
                    if (ended || closed.get() || interruptReaders.get() || selectedVideo != video)
                        throw IOException("Transfer stopped")
                    val reader = disk ?: RandomAccessFile(file, "r").also { disk = it }
                    val wanted = minOf(count.toLong(), remaining,
                        info.pieceLength() - absolute % info.pieceLength()).toInt()
                    reader.seek(position)
                    val received = reader.read(buffer, offset, wanted)
                    if (received <= 0) throw IOException("Verified video data is not available on disk")
                    readerActivity.addAndGet(received.toLong())
                    position += received
                    remaining -= received
                    received
                }
            }

            override fun available(): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
            @Synchronized override fun close() {
                ended = true
                disk?.close()
                disk = null
            }
        }
    }

    private fun pieceVerified(piece: Int): Boolean = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning) throw IOException("Transfer stopped")
        handle?.havePiece(piece) ?: throw IOException("Torrent handle is unavailable")
    }

    private fun flushVerifiedData(cancelled: () -> Boolean) {
        val ready = CountDownLatch(1)
        val listener = object : AlertListener {
            override fun types() = intArrayOf(AlertType.CACHE_FLUSHED.swig())
            override fun alert(alert: Alert<*>) {
                // CacheFlushedAlert often wraps a fresh TorrentHandle object;
                // object equality is not a reliable native-handle identity test.
                // This SessionManager hosts exactly one torrent.
                if (alert is CacheFlushedAlert) ready.countDown()
            }
        }
        // Register/flush/remove must never overlap manager.stop(). Do not
        // block the lifecycle lock while awaiting the asynchronous alert.
        synchronized(lifecycle) {
            if (closed.get() || !manager.isRunning) throw IOException("Transfer stopped")
            manager.addListener(listener)
            try {
                val current = handle ?: throw IOException("Torrent handle unavailable")
                current.flushCache()
            } catch (failure: Throwable) {
                manager.removeListener(listener)
                throw failure
            }
        }
        try {
            // No lifecycle/reader lock while waiting: cancelled HTTP requests
            // release slots promptly; only a native cache-flush alert can
            // allow verified bytes to be read from disk.
            NativeFlushWait.await(ready, { cancelled() || closed.get() })
        } finally {
            synchronized(lifecycle) {
                if (manager.isRunning) manager.removeListener(listener)
            }
        }
    }

    /** Best-effort native status snapshot used for local, anonymous startup timing.
     * Never logs peer endpoints or stores torrent hashes.
     */
    fun startupReadiness(): TorrentStartupReadiness? = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning) return@synchronized null
        val h = handle ?: return@synchronized null
        if (firstSelectedPiece < 0 || lastSelectedPiece < 0) return@synchronized null
        TorrentStartupReadiness(
            connectedPeers = h.status(true).numPeers().coerceAtLeast(0),
            headVerified = h.havePiece(firstSelectedPiece),
            tailVerified = h.havePiece(lastSelectedPiece),
        )
    }

    fun stats(): String = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning) return@synchronized "Transfer stopped"
        if (sessionFailed) return@synchronized "Torrent networking failed. Reopen this episode."
        val h = handle ?: return@synchronized "Getting torrent metadata…"
        // libtorrent native status can be temporarily inaccessible during
        // metadata transition or session shutdown. The engine is independent
        // from this read: expose a partial, useful snapshot instead of
        // misleading users with the same generic error forever.
        val s = runCatching { h.status(true) }.getOrElse { failure ->
            val size = selectedVideo?.size ?: 0L
            return@synchronized "Torrent session active · Video ${size / 1_048_576} MiB · " +
                "Detailed peer statistics unavailable (${failure.javaClass.simpleName})"
        }
        val ratio = if (s.allTimeDownload() > 0) s.allTimeUpload().toDouble() / s.allTimeDownload() else 0.0
        val err = s.errorCode()
        if (err.value != 0) return@synchronized "Torrent error: ${err.message}"
        val selected = selectedVideo
        val sizeText = selected?.let { " · File ${it.size / 1_048_576} MiB" } ?: ""
        val done = selected?.let { " · Received ${minOf(it.size, s.totalWantedDone()) / 1_048_576} MiB" } ?: ""
        "${s.numSeeds()} seeds · ${s.numPeers()} peers · ↓ ${s.downloadRate() / 1024} KiB/s · " +
            "↑ ${s.uploadRate() / 1024} KiB/s · ${s.progressPpm() / 10000}% · ratio %.2f / 1.00".format(ratio) + sizeText + done
    }

    fun downloadedBytes(): Long = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning) 0L
        else handle?.status(true)?.totalWantedDone() ?: 0L
    }

    fun verifiedSelectedFileBytes(): Long? = synchronized(lifecycle) {
        val video = selectedVideo ?: return@synchronized null
        verifiedFileBytes(video)
    }

    fun verifiedFileBytes(video: TorrentVideo): Long? = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning || !matchesMetadata(video)) return@synchronized null
        handle?.fileProgress(TorrentHandle.PIECE_GRANULARITY)?.getOrNull(video.index)
            ?.coerceIn(0L, video.size)
    }

    /** Export only a fully verified file, after libtorrent has flushed it to disk. */
    fun copyVerifiedVideo(video: TorrentVideo, sink: OutputStream, cancelled: () -> Boolean) {
        synchronized(diskLock) {
            check(matchesSelected(video) && verifiedSelectedFileBytes() == video.size) {
                "Selected file is not fully verified"
            }
            flushVerifiedData { cancelled() || !matchesSelected(video) }
        }
        val file = File(directory, video.path).canonicalFile
        check(file.toPath().startsWith(directory.canonicalFile.toPath()) && file.length() == video.size) {
            "Verified video is incomplete on disk"
        }
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                if (cancelled() || !matchesSelected(video)) throw IOException("Transfer stopped")
                val count = input.read(buffer)
                if (count == -1) break
                sink.write(buffer, 0, count)
            }
        }
    }

    /** Claim one native playback owner; never permit two wrappers over one transfer. */
    fun claimProductionPlaybackOwner(candidate: TorrentVideo) = synchronized(lifecycle) {
        check(!closed.get() && selectedVideo == candidate) { "Native selected file changed" }
        check(productionOwnerClaimed.compareAndSet(false, true)) {
            "Native torrent session already has a playback owner"
        }
    }

    fun matchesSelected(candidate: TorrentVideo): Boolean =
        !closed.get() && selectedVideo == candidate

    fun selectedSizeBytes(): Long = selectedVideo?.size ?: 0

    fun torrentSizeBytes(): Long = fullTorrentSize

    fun cancelStreamReads() { interruptReaders.set(true) }

    fun firstPiecesReady(): Boolean = synchronized(lifecycle) {
        if (closed.get() || !manager.isRunning || firstSelectedPiece < 0) return@synchronized false
        handle?.havePiece(firstSelectedPiece) ?: false
    }

    /** Call before leaving the foreground; close() may finish off the UI thread. */
    fun pauseNow() { synchronized(lifecycle) { runCatching { if (!closed.get() && manager.isRunning) manager.pause() } } }

    fun networkChanged(interfaces: String) {
        synchronized(lifecycle) { runCatching {
            if (!closed.get() && manager.isRunning && interfaces != boundInterfaces) {
                manager.listenInterfaces(interfaces)
                manager.reopenNetworkSockets()
                boundInterfaces = interfaces
                nextPeerProbe = 0L
            }
        } }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lifecycle) {
            if (manager.isRunning) {
                manager.pause()
                manager.stop()
            }
            handle = null
        }
    }

    private fun downloadMetadata(raw: String): ByteArray {
        val uri = URI(raw)
        require(uri.scheme == "https" && uri.host == "nyaa.si" && uri.userInfo == null &&
            uri.port == -1 && uri.rawQuery == null && uri.rawFragment == null &&
            Regex("/download/[0-9]+\\.torrent").matches(uri.path))
        return nyaaRoute.execute(uri, closed::get) { connection ->
            require(connection.responseCode == 200)
            connection.inputStream.use { readBounded(it, MAX_METADATA_BYTES) }
        }
    }
}

/** Retain ordinary HTTPS seeds without forwarding embedded credentials or local endpoints. */
private fun httpsWebSeeds(urls: List<String>): List<String> = urls.asSequence().filter { raw ->
    val uri = runCatching { URI(raw) }.getOrNull() ?: return@filter false
    val host = uri.host?.lowercase(java.util.Locale.ROOT)?.trimEnd('.') ?: return@filter false
    uri.scheme == "https" && uri.port in setOf(-1, 443) && uri.userInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null && '.' in host &&
        host.any { it in 'a'..'z' } &&
        !host.endsWith(".local") && !host.endsWith(".localhost") && !host.endsWith(".internal")
}.distinct().take(8).toList()
