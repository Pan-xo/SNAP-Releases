package dev.panxo.snap

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import dev.panxo.snap.core.PlaybackPolicy
import java.io.File
import java.io.IOException

/** The exact file recovered from validated torrent metadata. */
internal data class ConfirmedEpisodeFile(
    val request: PlaybackRequest,
    val video: TorrentVideo,
) {
    val hash = PlaybackPolicy.magnetHash(request.magnet)
    val key = "$hash.${video.index}"

    init {
        require(request.localUri.isBlank() && request.fileIndex == video.index && video.index >= 0)
        require(video.size > 0 && PlaybackPolicy.safePath(video.path) && PlaybackPolicy.isVideo(video.path))
    }
}

internal fun Context.torrentWorkRoot() = File(filesDir, "torrent-cache")

/** Owns a native cache writer on the caller's background thread. */
internal class TorrentFileWork(context: Context) {
    private val app = context.applicationContext

    fun <T> withTransfer(
        request: PlaybackRequest,
        isCurrent: () -> Boolean,
        onWaiting: () -> Unit = {},
        block: (TorrentPlaybackSession, List<TorrentVideo>) -> T,
    ): T? {
        val hash = PlaybackPolicy.magnetHash(request.magnet)
        val root = app.torrentWorkRoot()
        val cache = TorrentPlaybackSession.sourceCache(root, hash)
        val attempt = NativeCacheAdmission.reserveWhenAvailable(cache, isCurrent, onWaiting,
            allowSourceOverlap = true) ?: return null
        val ticket = attempt.ticket ?: throw IOException("Another transfer still owns this release")
        try {
            if (!isCurrent()) return null
            val transfer = ticket.constructNativeSession(cache) {
                TorrentPlaybackSession(root, nyaaRoute = NyaaNetworkSettings(app).route(), admittedHash = hash)
            }
            val files = ticket.withTorrentStartup(transfer) {
                transfer.prepare(request.magnet, request.metadataUrl.ifBlank { null })
            }
            if (!isCurrent()) return null
            return block(transfer, files)
        } finally {
            ticket.endPlayback()
        }
    }

    fun awaitFile(
        transfer: TorrentPlaybackSession,
        video: TorrentVideo,
        isCurrent: () -> Boolean,
        onProgress: (Long) -> Unit = {},
    ): Boolean {
        var lastBytes = -1L
        var lastAdvance = SystemClock.elapsedRealtime()
        while (isCurrent()) {
            val bytes = transfer.verifiedSelectedFileBytes() ?: return false
            if (bytes > lastBytes) {
                lastBytes = bytes
                lastAdvance = SystemClock.elapsedRealtime()
                onProgress(bytes)
            }
            if (bytes == video.size) return true
            if (SystemClock.elapsedRealtime() - lastAdvance >= 120_000L)
                throw IOException("No verified file progress")
            Thread.sleep(750)
        }
        return false
    }
}

/**
 * A normal startup failure leaves an inspectable native session for the ticket to close.
 * Keep fail-closed behavior for unexpected exceptions during native mutation.
 */
internal fun <T> NativeCacheAdmission.Ticket.withTorrentStartup(
    transfer: TorrentPlaybackSession, operation: () -> T,
): T = withNativeSessionOperation(transfer) {
    try {
        Result.success(operation())
    } catch (failure: TorrentMetadataUnavailable) {
        Result.failure(failure)
    } catch (failure: TorrentCacheSpaceUnavailable) {
        Result.failure(failure)
    } catch (failure: InterruptedException) {
        Result.failure(failure)
    }
}.getOrThrow()

internal class DownloadNetwork(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val settings = context.getSharedPreferences("snap_download_settings", Context.MODE_PRIVATE)
    var wifiOnly: Boolean
        get() = settings.getBoolean("wifi_only", true)
        set(value) { settings.edit().putBoolean("wifi_only", value).apply() }

    fun connected(): Boolean = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    fun available(): Boolean {
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (!wifiOnly || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }
}
