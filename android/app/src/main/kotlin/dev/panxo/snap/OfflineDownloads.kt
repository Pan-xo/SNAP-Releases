package dev.panxo.snap

import android.content.Context
import android.content.Intent
import dev.panxo.snap.core.TorrentEpisodeOrder
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

internal enum class DownloadState {
    QUEUED, WAITING_NETWORK, WAITING_PLAYBACK, DOWNLOADING, PAUSED, READY, FAILED;

    val pending: Boolean
        get() = this == QUEUED || this == WAITING_NETWORK || this == WAITING_PLAYBACK || this == DOWNLOADING
}

internal data class OfflineDownload(
    val file: ConfirmedEpisodeFile,
    val revision: String,
    val createdAt: Long,
    val state: DownloadState,
    val received: Long = 0L,
    val message: String = "",
) {
    val percent: Int get() = (received.toDouble() / file.video.size * 100).toInt().coerceIn(0, 100)
    val episodeLabel: String
        get() {
            val path = file.video.path
            val episode = file.request.reviewedEpisodeFor(path)
            if (episode != null) return "Episode $episode"
            val numbered = TorrentEpisodeOrder.episode(path)
                ?: return path.substringAfterLast('/').substringBeforeLast('.')
            return numbered.season?.let { "Season $it · Episode ${numbered.number}" }
                ?: "Episode ${numbered.number}"
        }
    val seriesLabel: String get() = file.request.title.removeSuffix(" · selected release")
}

/** Device-only download index. A filename or progress counter alone cannot authorize offline playback. */
internal class OfflineDownloads(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("snap_offline_v1", Context.MODE_PRIVATE)
    private val directory = File(app.filesDir, "offline-downloads")
    private val partials = File(directory, "partial")

    companion object {
        private val lock = Any()
        private const val ENTRY = "download."
        val playingTransfer = AtomicReference<PlayingTransfer?>()
    }

    data class PlayingTransfer(
        val file: ConfirmedEpisodeFile,
        val transfer: TorrentPlaybackSession,
    )

    fun entries(): List<OfflineDownload> = synchronized(lock) {
        prefs.all.mapNotNull { (key, raw) ->
            if (key.startsWith(ENTRY)) parse(raw as? String)?.takeIf { ENTRY + it.file.key == key } else null
        }.sortedBy { it.createdAt }
    }

    fun read(key: String): OfflineDownload? = synchronized(lock) {
        parse(prefs.getString(ENTRY + key, null))?.takeIf { it.file.key == key }
    }

    fun enqueue(file: ConfirmedEpisodeFile): OfflineDownload {
        val row = synchronized(lock) {
            val existing = read(file.key)
            if (existing != null && (existing.state.pending || ready(file.key) != null)) return@synchronized existing
            OfflineDownload(file, UUID.randomUUID().toString(), existing?.createdAt ?: System.currentTimeMillis(),
                DownloadState.QUEUED).also(::save)
        }
        if (row.state.pending) start()
        return row
    }

    fun pause(key: String) {
        synchronized(lock) {
            val row = read(key)?.takeIf { it.state.pending } ?: return
            save(row.copy(state = DownloadState.PAUSED, revision = UUID.randomUUID().toString()))
        }
    }

    fun delete(key: String): Boolean = synchronized(lock) {
        val row = read(key) ?: return@synchronized true
        val media = mediaFile(row)
        if (media.exists() && !media.delete()) return@synchronized false
        prefs.edit().remove(ENTRY + key).apply()
        true
    }

    fun ready(key: String): OfflineDownload? = synchronized(lock) {
        val row = read(key)?.takeIf { it.state == DownloadState.READY } ?: return@synchronized null
        row.takeIf { mediaFile(it).let { file -> file.isFile && file.length() == it.file.video.size } }
    }

    fun mediaFile(row: OfflineDownload): File {
        val extension = row.file.video.path.substringAfterLast('.').lowercase(Locale.ROOT)
        return File(directory, "${row.file.key}.$extension")
    }

    fun isPending(row: OfflineDownload): Boolean = synchronized(lock) {
        read(row.file.key)?.let { it.revision == row.revision && it.state.pending } == true
    }

    fun update(row: OfflineDownload, state: DownloadState, bytes: Long? = null, message: String = "") {
        synchronized(lock) {
            val old = read(row.file.key)?.takeIf { it.revision == row.revision && it.state.pending } ?: return
            val next = old.copy(state = state, received = (bytes ?: old.received).coerceIn(0, row.file.video.size),
                message = message)
            if (next != old) save(next)
        }
    }

    fun temporaryFile(row: OfflineDownload): File {
        partials.mkdirs()
        return File.createTempFile(row.file.key + "-", ".partial", partials)
    }

    fun removeAbandonedCopies() {
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1_000L
        partials.listFiles()?.filter {
            it.isFile && it.extension == "partial" && it.lastModified() < cutoff
        }?.forEach { it.delete() }
    }

    fun publish(row: OfflineDownload, temporary: File): Boolean = synchronized(lock) {
        if (!isPending(row)) return@synchronized false
        require(temporary.length() == row.file.video.size)
        Files.move(temporary.toPath(), mediaFile(row).toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        save(row.copy(state = DownloadState.READY, received = row.file.video.size, message = ""))
        true
    }

    private fun start() {
        try {
            app.startForegroundService(Intent(app, OfflineDownloadService::class.java))
        } catch (_: IllegalStateException) {
            // A foreground launch can be rejected if Android backgrounds SNAP
            // between the tap and enqueue. Leave each item available to resume.
            entries().filter { it.state == DownloadState.QUEUED }.forEach {
                update(it, DownloadState.PAUSED, message = "Open Downloads and tap Resume")
            }
        }
    }

    private fun save(row: OfflineDownload) {
        val json = JSONObject().put("request", row.file.request.json())
            .put("path", row.file.video.path).put("size", row.file.video.size)
            .put("revision", row.revision).put("created", row.createdAt)
            .put("state", row.state.name).put("received", row.received).put("message", row.message)
        prefs.edit().putString(ENTRY + row.file.key, json.toString()).apply()
    }

    private fun parse(raw: String?): OfflineDownload? = raw?.let {
        runCatching {
            val json = JSONObject(it)
            val request = PlaybackRequest.parse(json.getString("request"))
            val video = TorrentVideo(request.fileIndex, json.getString("path"), json.getLong("size"))
            OfflineDownload(ConfirmedEpisodeFile(request, video), json.getString("revision"),
                json.getLong("created"), DownloadState.valueOf(json.getString("state")),
                json.optLong("received").coerceIn(0, video.size), json.optString("message"))
        }.getOrNull()
    }
}
