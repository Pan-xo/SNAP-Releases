// SPDX-License-Identifier: GPL-3.0-or-later
package dev.panxo.snap

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.panxo.snap.core.EpisodeIdentity
import dev.panxo.snap.core.EpisodeKind
import dev.panxo.snap.core.SelectedStreamFile
import java.net.URI
import java.util.concurrent.Executors

internal data class EpisodeSignal(
    val malId: Long, val episode: Int, val infoHash: String, val fileIndex: Int, val wrongEpisode: Boolean,
) {
    init {
        require(malId in 1..9_007_199_254_740_991L && episode in 1..9999 && fileIndex >= 0 && hash.matches(infoHash))
    }

    val key get() = "${if (wrongEpisode) "wrong" else "match"}.$malId.$episode.$infoHash.$fileIndex"

    companion object {
        private val hash = Regex("[a-f0-9]{40}")
        private val nyaaMetadataPath = Regex("/download/[0-9]+[.]torrent")

        fun forPlayback(
            request: PlaybackRequest, file: SelectedStreamFile, wrongEpisode: Boolean,
            reviewedKey: String = request.episodeKey,
        ): EpisodeSignal? {
            val uri = runCatching { URI(request.metadataUrl) }.getOrNull() ?: return null
            if (uri.scheme != "https" || uri.host != "nyaa.si" || uri.port != -1 || uri.userInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null || !nyaaMetadataPath.matches(uri.rawPath) ||
                !file.selectedByUser || request.fileIndex != file.fileIndex || request.malId !in 1..9_007_199_254_740_991L ||
                !hash.matches(file.canonicalInfoHash)) return null
            val reviewed = EpisodeIdentity.parseCanonicalKey(reviewedKey)
                ?.takeIf { it.malId == request.malId && it.kind == EpisodeKind.REGULAR }?.episode
            val episode = if (wrongEpisode) request.episodeHint.takeIf { it in 1..9999 } ?: reviewed else reviewed
            return episode?.let { EpisodeSignal(request.malId, it, file.canonicalInfoHash, file.fileIndex, wrongEpisode) }
        }

        fun decode(key: String): EpisodeSignal? = runCatching {
            val fields = key.split('.')
            require(fields.size == 5 && fields[0] in setOf("match", "wrong"))
            EpisodeSignal(fields[1].toLong(), fields[2].toInt(), fields[3], fields[4].toInt(), fields[0] == "wrong")
        }.getOrNull()
    }
}

/** Measures real playback during this session. Initial restore and seeks never count. */
internal class CommunityWatchSample {
    private var time: Long? = null
    private var position = 0L
    private var playedMs = 0L

    fun breakSample() { time = null }

    fun reset() {
        breakSample()
        playedMs = 0
    }

    fun advance(now: Long, positionMs: Long, durationMs: Long): Boolean {
        if (durationMs < 2 || positionMs < 0) {
            breakSample()
            return false
        }
        val elapsed = time?.let { now - it }
        val advanced = positionMs - position
        time = now
        position = positionMs
        if (elapsed != null && elapsed in 1..5_000L && advanced in 1..(elapsed * 4 + 500)) {
            playedMs += minOf(advanced, elapsed)
        }
        return playedMs >= minOf(120_000L, durationMs / 2)
    }
}

/** A small device-local outbox. It stores allowlisted mappings and expiry times only. */
internal class AnonymousEpisodeSignals(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("snap_episode_signals", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = synchronized(lock) {
            val editor = prefs.edit().putBoolean("enabled", value)
            if (!value) prefs.all.keys.filter { it.startsWith("pending.match.") }.forEach { editor.remove(it) }
            editor.apply()
        }

    var explained: Boolean
        get() = prefs.getBoolean("explained", false)
        set(value) { prefs.edit().putBoolean("explained", value).apply() }

    fun enqueue(signal: EpisodeSignal): Boolean {
        val accepted = synchronized(lock) {
            if (!signal.wrongEpisode && !enabled) return@synchronized false
            val items = prune()
            val pending = "pending.${signal.key}"
            val sent = "sent.${signal.key}"
            val opposite = signal.copy(wrongEpisode = true).key
            if (pending in items || sent in items || (!signal.wrongEpisode &&
                    ("pending.$opposite" in items || "sent.$opposite" in items))) return@synchronized true
            val editor = prefs.edit()
            if (signal.wrongEpisode) editor.remove("pending.${signal.copy(wrongEpisode = false).key}")
            val waiting = items.filterKeys { it.startsWith("pending.") }
            if (waiting.size >= 32) editor.remove(waiting.minBy { it.value }.key)
            editor.putLong(pending, now()).apply()
            true
        }
        if (accepted) schedule()
        return accepted
    }

    fun schedule() {
        if (synchronized(lock) { prune().keys.none { it.startsWith("pending.") } }) return
        val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
        synchronized(lock) {
            // A scheduler quota or disabled service must not prevent playback. Retry at resume.
            runCatching {
                if (scheduler.getPendingJob(jobId) == null) {
                    scheduler.schedule(JobInfo.Builder(jobId, ComponentName(app, EpisodeSignalsJob::class.java))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                        .build())
                }
            }
        }
    }

    /** Returns true if any work remains. Android retries with backoff after a failed run. */
    fun deliver(send: (EpisodeSignal) -> Unit): Boolean {
        repeat(4) {
            if (Thread.currentThread().isInterrupted) return true
            val entry = synchronized(lock) {
                prune().filterKeys { it.startsWith("pending.") }.minByOrNull { it.value }
            } ?: return false
            val signal = EpisodeSignal.decode(entry.key.removePrefix("pending."))
            val allowed = synchronized(lock) {
                signal != null && prefs.contains(entry.key) && (signal.wrongEpisode || enabled)
            }
            if (allowed && signal != null) {
                val problem = runCatching { send(signal) }.exceptionOrNull()
                if (problem != null && (problem as? CommunityHttpError)?.status != 400) return true
            }
            synchronized(lock) {
                val editor = prefs.edit().remove(entry.key)
                if (allowed && signal != null && (signal.wrongEpisode || enabled)) {
                    val sent = prefs.all.filterKeys { it.startsWith("sent.") }
                    if (sent.size >= 256) editor.remove(sent.minBy { it.value as? Long ?: 0L }.key)
                    editor.putLong("sent.${signal.key}", now())
                }
                editor.apply()
            }
        }
        return synchronized(lock) { prune().keys.any { it.startsWith("pending.") } }
    }

    private fun prune(): Map<String, Long> {
        val timestamp = now()
        val found = mutableMapOf<String, Long>()
        val editor = prefs.edit()
        for ((key, value) in prefs.all) {
            if (!key.startsWith("pending.") && !key.startsWith("sent.")) continue
            val ttl = if (key.startsWith("pending.")) 7 * day else 30 * day
            if (value is Long && value in (timestamp - ttl)..timestamp) found[key] = value else editor.remove(key)
        }
        editor.apply()
        return found
    }

    companion object {
        private val lock = Any()
        private const val jobId = 679162
        private const val day = 86_400_000L
    }
}

class EpisodeSignalsJob : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var active: JobParameters? = null
    private var work: java.util.concurrent.Future<*>? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!BuildConfig.SNAP_COMMUNITY_SIGNALS) return false
        active = params
        work = worker.submit {
            val client = CommunityClient(GuestTokenStore(applicationContext))
            val retry = runCatching {
                AnonymousEpisodeSignals(applicationContext).deliver(client::sendAnonymous)
            }.getOrDefault(true)
            handler.post {
                if (active === params) {
                    active = null
                    work = null
                    jobFinished(params, retry)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active = null
        work?.cancel(true)
        work = null
        return true
    }

    override fun onDestroy() {
        active = null
        worker.shutdownNow()
        super.onDestroy()
    }
}
