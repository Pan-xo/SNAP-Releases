package dev.panxo.snap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/** One explicitly requested download at a time, visible to Android and the viewer. */
class OfflineDownloadService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val store by lazy { OfflineDownloads(this) }
    private val network by lazy { DownloadNetwork(this) }
    private val work by lazy { TorrentFileWork(this) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    @Volatile private var stopped = false
    private var running = false
    private var startRequest = 0
    private var lastProgress: Pair<String, Int?>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startRequest = startId
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "SNAP downloads",
            NotificationManager.IMPORTANCE_LOW))
        val initial = notification("Preparing downloads")
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION, initial)
            }
        } catch (_: IllegalStateException) {
            pauseQueueAndStop()
            return START_NOT_STICKY
        }
        if (!running) runQueue()
        return START_STICKY
    }

    private fun runQueue() {
        running = true
        worker.execute {
            try {
                store.removeAbandonedCopies()
                while (!stopped) {
                    val pending = store.entries().filter { it.state.pending }
                    if (pending.isEmpty()) break
                    val playing = OfflineDownloads.playingTransfer.get()
                    val online = network.available()
                    val row = pending.firstOrNull { item ->
                        val sameTorrent = playing?.file?.hash == item.file.hash
                        if (sameTorrent) {
                            if (playing?.file?.video != item.file.video) {
                                store.update(item, DownloadState.WAITING_PLAYBACK)
                                false
                            } else online || runCatching { playing.transfer.verifiedSelectedFileBytes() }
                                .getOrNull() == item.file.video.size
                        } else online
                    }
                    if (row == null) {
                        pending.filter { !online && (playing?.file?.hash != it.file.hash ||
                            playing.file.video == it.file.video) }
                            .forEach { store.update(it, DownloadState.WAITING_NETWORK) }
                        val message = if (online) "Waiting for the player to release a torrent"
                            else if (network.wifiOnly) "Waiting for Wi-Fi" else "Waiting for a connection"
                        notifyProgress(message)
                        Thread.sleep(1_000)
                        continue
                    }
                    fetch(row)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                main.post {
                    running = false
                    if (!stopped) {
                        if (store.entries().any { it.state.pending }) runQueue()
                        else stopSelfResult(startRequest)
                    }
                }
            }
        }
    }

    private fun fetch(row: OfflineDownload) {
        val file = row.file
        fun pending() = !stopped && store.isPending(row) && !Thread.currentThread().isInterrupted
        fun progress(bytes: Long) {
            store.update(row, DownloadState.DOWNLOADING, bytes)
            notifyProgress("Downloading", (bytes.toDouble() / file.video.size * 100).toInt())
        }
        try {
            val playing = OfflineDownloads.playingTransfer.get()?.takeIf {
                it.file.key == file.key && it.file.video == file.video
            }
            if (playing != null) {
                fun stillPlaying() = pending() && OfflineDownloads.playingTransfer.get() === playing &&
                    (network.available() || playing.transfer.verifiedSelectedFileBytes() == file.video.size)
                if (work.awaitFile(playing.transfer, file.video, ::stillPlaying, ::progress)) {
                    try {
                        saveVideo(row, playing.transfer, ::stillPlaying)
                        return
                    } catch (failure: Exception) {
                        if (stillPlaying()) throw failure
                    }
                }
            }
            if (!pending()) return
            if (!network.available()) {
                store.update(row, DownloadState.WAITING_NETWORK)
                return
            }
            work.withTransfer(file.request, { pending() && network.available() }, onWaiting = {
                store.update(row, DownloadState.WAITING_PLAYBACK)
                notifyProgress("Waiting for this torrent")
            }) { transfer, videos ->
                require(file.video in videos) { "The file no longer matches its torrent metadata" }
                transfer.select(file.video, prioritizeForPlayback = false)
                if (work.awaitFile(transfer, file.video, { pending() && network.available() }, ::progress))
                    saveVideo(row, transfer, ::pending)
            }
            if (pending() && !network.available()) store.update(row, DownloadState.WAITING_NETWORK)
        } catch (interrupted: InterruptedException) {
            throw interrupted
        } catch (_: LinkageError) {
            store.update(row, DownloadState.FAILED, message = "Torrent support could not load")
        } catch (failure: Exception) {
            if (!pending()) return
            if (!network.available()) store.update(row, DownloadState.WAITING_NETWORK)
            else store.update(row, DownloadState.FAILED, message = when {
                failure.message?.let { "storage" in it.lowercase() || "no space" in it.lowercase() } == true ->
                    "Free up storage and try again"
                else -> "Download interrupted. Check the source and try again."
            })
        }
    }

    private fun saveVideo(row: OfflineDownload, transfer: TorrentPlaybackSession, pending: () -> Boolean) {
        val temporary = store.temporaryFile(row)
        try {
            store.update(row, DownloadState.DOWNLOADING, row.file.video.size, "Saving offline")
            notifyProgress("Saving for offline playback", 100)
            if (temporary.usableSpace <= row.file.video.size) throw IOException("Not enough storage")
            FileOutputStream(temporary).use { sink ->
                transfer.copyVerifiedVideo(row.file.video, sink) { !pending() }
                sink.fd.sync()
            }
            if (pending()) store.publish(row, temporary)
        } finally {
            temporary.delete()
        }
    }

    private fun notification(message: String, progress: Int? = null): Notification {
        val open = Intent(this, DownloadsActivity::class.java)
        val tap = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setContentTitle("SNAP downloads")
            .setContentText(message).setContentIntent(tap).setSmallIcon(android.R.drawable.stat_sys_download)
            .setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(if (progress == null) 0 else 100, progress ?: 0, progress == null)
            .build()
    }

    private fun notifyProgress(message: String, progress: Int? = null) {
        val next = message to progress
        if (!stopped && next != lastProgress) {
            lastProgress = next
            notifications.notify(NOTIFICATION, notification(message, progress))
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        pauseQueueAndStop()
    }

    private fun pauseQueueAndStop() {
        stopped = true
        store.entries().filter { it.state.pending }.forEach { store.pause(it.file.key) }
        stopSelf()
    }

    override fun onDestroy() {
        stopped = true
        worker.shutdownNow()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "snap_offline"
        const val NOTIFICATION = 31
    }
}
