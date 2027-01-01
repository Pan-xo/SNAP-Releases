package dev.panxo.snap

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.panxo.snap.core.CommunityManifest
import dev.panxo.snap.core.DatasetBlob
import dev.panxo.snap.core.OfflineSyncPolicy
import dev.panxo.snap.core.SyncPlan
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * No guest-token handling exists in this class. Manifest only comes from the
 * audited primary publisher; mirror serves immutable content only after its
 * compressed-byte digest matches that trusted manifest.
 *
 * The release build flag enables the existing SNAP host when the reviewed
 * dataset route is deployed. A mirror remains optional.
 */
internal object PublicDatasetOrigins {
    val PRIMARY = if (BuildConfig.SNAP_COMMUNITY_DATASET) ApprovedCommunityOrigin.VALUE else ""
    const val MIRROR = ""
}

internal class CommunityDatasetSync(context: Context, private val cache: CommunityCache) {
    private val checks = context.getSharedPreferences("snap_community_dataset", Context.MODE_PRIVATE)

    companion object {
        private const val MAX_MANIFEST_BYTES = 262_144
        private const val MAX_COMPRESSED_BYTES = 8_000_000
        private const val MAX_UNCOMPRESSED_BYTES = 32_000_000
        private val syncLock = Any()

        fun intervalMillis(context: Context): Long {
            val value = context.getSharedPreferences("snap_community_dataset", Context.MODE_PRIVATE)
                .getLong("interval_seconds", OfflineSyncPolicy.DEFAULT_CHECK_SECONDS)
            return OfflineSyncPolicy.nextCheckSeconds(value) * 1_000L
        }

        fun isRecent(context: Context): Boolean {
            val cached = context.getSharedPreferences("snap_community_dataset", Context.MODE_PRIVATE)
                .getLong("checked_at", 0)
            return cached > 0 && System.currentTimeMillis() - cached in 0..604_800_000L
        }
    }

    private fun origin(value: String): URI {
        require(value.isNotBlank())
        val url = URI(value)
        require(url.scheme == "https" && url.host != null &&
            url.userInfo == null && (url.port == -1 || url.port == 443) &&
            (url.path.isNullOrBlank() || url.path == "/") &&
            url.query == null && url.fragment == null)
        return URI(url.scheme + "://" + url.host)
    }

    private data class Download(val bytes: ByteArray?, val etag: String?)

    private fun download(base: URI, path: String, limit: Int, etag: String? = null): Download {
        require(path.startsWith("/") && !path.contains("..") && !path.contains("//"))
        val url = base.resolve(path)
        require(url.scheme == base.scheme && url.host == base.host && url.port == base.port)
        val connection = url.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("Accept", "application/json, application/gzip")
            connection.setRequestProperty("User-Agent", "SNAP-Android")
            if (etag != null) connection.setRequestProperty("If-None-Match", etag)
            if (connection.responseCode == 304 && etag != null) return Download(null, etag)
            require(connection.responseCode == 200) { "Unexpected dataset response" }
            val data = connection.inputStream.use { readBounded(it, limit) }
            val validator = connection.getHeaderField("ETag")?.takeIf { it.length <= 128 &&
                it.all { char -> char.code in 33..126 } }
            return Download(data, validator)
        } finally { connection.disconnect() }
    }

    private fun manifest(json: JSONObject): CommunityManifest {
        fun blob(o: JSONObject): DatasetBlob = DatasetBlob(
            o.getLong("fromSeq"), o.getLong("toSeq"),
            o.getString("path"), o.getString("sha256"),
        )
        val deltas = json.getJSONArray("deltas")
        require(deltas.length() <= 128)
        return CommunityManifest(
            json.getInt("schemaVersion"), json.getString("datasetId"),
            json.getLong("headSeq"), json.getLong("minDeltaSeq"),
            blob(json.getJSONObject("snapshot")),
            (0 until deltas.length()).map { blob(deltas.getJSONObject(it)) },
            json.optLong("nextCheckAfterSeconds", OfflineSyncPolicy.DEFAULT_CHECK_SECONDS),
        )
    }

    private fun decompress(blob: DatasetBlob, bytes: ByteArray): JSONObject {
        val actualDigest = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        require(actualDigest == blob.sha256) { "Mirror or publisher returned modified data" }
        val raw = GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                require(out.size() + n <= MAX_UNCOMPRESSED_BYTES) {
                    "Decompressed dataset exceeds limit"
                }
                out.write(chunk, 0, n)
            }
            out.toString("UTF-8")
        }
        return JSONObject(raw)
    }

    /** Synchronous: must be invoked from background worker, never main thread. */
    fun sync(): Long = synchronized(syncLock) {
        val publisher = origin(PublicDatasetOrigins.PRIMARY)
        val sequence = cache.sequence()
        val savedEtag = checks.getString("manifest_etag", null)
            ?.takeIf { sequence > 0 && sequence == checks.getLong("manifest_sequence", -1) }
        val response = download(publisher, "/datasets/manifest.json", MAX_MANIFEST_BYTES, savedEtag)
        val update = checks.edit()
        if (response.bytes != null) {
            val metadata = manifest(JSONObject(String(response.bytes, Charsets.UTF_8)))
            val plan = OfflineSyncPolicy.plan(sequence, metadata)
            update.putLong("interval_seconds", OfflineSyncPolicy.nextCheckSeconds(metadata.nextCheckAfterSeconds))
            if (plan is SyncPlan.Download) {
                val mirror = runCatching { origin(PublicDatasetOrigins.MIRROR) }.getOrNull()
                    ?.takeIf { it != publisher }
                plan.blobs.forEachIndexed { index, blob ->
                    val data = try {
                        decompress(blob, requireNotNull(download(publisher, blob.path, MAX_COMPRESSED_BYTES).bytes))
                    } catch (failure: Exception) {
                        val fallback = mirror ?: throw failure
                        decompress(blob, requireNotNull(download(fallback, blob.path, MAX_COMPRESSED_BYTES).bytes))
                    }
                    cache.apply(data, blob.fromSeq, blob.toSeq, snapshot = plan.replacesSnapshot && index == 0)
                }
            }
        }
        val updated = cache.sequence()
        update.putString("manifest_etag", response.etag).putLong("manifest_sequence", updated)
            .putLong("checked_at", System.currentTimeMillis()).apply()
        updated
    }
}

class CommunityDatasetJob : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var current: JobParameters? = null
    private var task: java.util.concurrent.Future<*>? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (PublicDatasetOrigins.PRIMARY.isBlank()) return false
        current = params
        task = worker.submit {
            val retry = runCatching {
                CommunityCache(applicationContext).use { CommunityDatasetSync(applicationContext, it).sync() }
            }.isFailure
            handler.post {
                if (current === params) {
                    current = null
                    task = null
                    jobFinished(params, retry)
                    if (!retry) schedule(applicationContext)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        current = null
        task?.cancel(true)
        task = null
        return true
    }

    override fun onDestroy() {
        current = null
        worker.shutdownNow()
        super.onDestroy()
    }

    internal companion object {
        private const val jobId = 679163

        fun schedule(context: Context) {
            if (PublicDatasetOrigins.PRIMARY.isBlank()) return
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val interval = CommunityDatasetSync.intervalMillis(context)
            runCatching {
                if (scheduler.getPendingJob(jobId)?.intervalMillis == interval) return
                scheduler.schedule(JobInfo.Builder(jobId, ComponentName(context, CommunityDatasetJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .setPeriodic(interval, interval / 8)
                    .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build())
            }
        }
    }
}
