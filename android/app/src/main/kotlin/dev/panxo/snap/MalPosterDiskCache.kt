package dev.panxo.snap

import android.content.Context
import dev.panxo.snap.core.MalPosterPolicy
import java.io.File
import java.security.MessageDigest

/**
 * Bounded on-device cache of PUBLIC MAL poster bytes, not personal account data.
 * Unlike metadata URLs, bytes survive process death and a disconnected relaunch.
 */
internal class MalPosterDiskCache(
    private val directory: File,
    private val maxEntries: Int = 80,
    private val maxBytes: Long = 12L * 1024L * 1024L,
) {
    companion object {
        private val fileLock = Any()
        private const val MAX_POSTER_BYTES = 1_500_000
        fun from(context: Context) = MalPosterDiskCache(
            File(context.applicationContext.filesDir, "mal_public_posters_v1"))
    }

    init {
        require(maxEntries > 0 && maxBytes >= 1L)
        directory.mkdirs()
    }

    private fun fileFor(url: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "$digest.img")
    }

    private fun accepts(url: String): Boolean =
        MalPosterPolicy.accepts(url) || MalPosterPolicy.acceptsCharacter(url)

    fun read(url: String): ByteArray? = synchronized(fileLock) {
        if (!accepts(url)) return@synchronized null
        val file = fileFor(url)
        if (!file.isFile) return@synchronized null
        if (file.length() !in 1L..MAX_POSTER_BYTES.toLong()) {
            file.delete()
            return@synchronized null
        }
        val result = runCatching { file.readBytes() }.getOrNull()
        if (result == null) file.delete()
        else touch(file)
        result
    }

    fun write(url: String, data: ByteArray): Boolean = synchronized(fileLock) {
        if (!accepts(url) ||
            data.isEmpty() || data.size > MAX_POSTER_BYTES ||
            data.size.toLong() > maxBytes) return@synchronized false
        val dest = fileFor(url)
        val temporary = File(directory, dest.name + ".tmp")
        val committed = runCatching {
            directory.mkdirs()
            temporary.outputStream().use { it.write(data) }
            if (dest.exists() && !dest.delete()) return@runCatching false
            if (!temporary.renameTo(dest)) return@runCatching false
            touch(dest)
            true
        }.getOrDefault(false)
        if (!committed) temporary.delete()
        if (committed) prune()
        committed
    }

    fun invalidate(url: String) = synchronized(fileLock) {
        if (accepts(url)) fileFor(url).delete()
        Unit
    }

    fun entryCount(): Int = synchronized(fileLock) { imageFiles().size }

    private fun imageFiles(): List<File> =
        directory.listFiles()?.filter { it.isFile && it.name.endsWith(".img") }
            .orEmpty()

    /** Monotonic access ordering even when several images arrive in one millisecond. */
    private fun touch(file: File) {
        val newest = imageFiles().maxOfOrNull { it.lastModified() } ?: 0L
        file.setLastModified(maxOf(System.currentTimeMillis(), newest + 1))
    }

    private fun prune() {
        var retainedCount = 0
        var retainedBytes = 0L
        imageFiles().sortedByDescending { it.lastModified() }.forEach { file ->
            val length = file.length()
            if (length !in 1L..MAX_POSTER_BYTES.toLong() ||
                retainedCount >= maxEntries || retainedBytes + length > maxBytes) {
                file.delete()
            } else {
                retainedCount++
                retainedBytes += length
            }
        }
    }
}
