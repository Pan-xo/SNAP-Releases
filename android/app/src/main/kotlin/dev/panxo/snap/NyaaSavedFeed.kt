package dev.panxo.snap

import android.content.Context
import android.util.AtomicFile
import dev.panxo.snap.core.NyaaRelease
import dev.panxo.snap.core.NyaaRssAdapter
import dev.panxo.snap.core.NyaaSourceSelection
import java.io.File
import java.io.InputStream

/** The last feed the user explicitly imported, stored in app-private storage. */
internal class NyaaSavedFeed(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "saved-nyaa-rss.xml"))

    fun saveFrom(input: InputStream): List<NyaaRelease> {
        val bytes = readBounded(input, MAX_BYTES)
        val releases = playable(bytes)
        require(releases.isNotEmpty()) { "Feed has no usable releases" }
        synchronized(lock) {
            val output = file.startWrite()
            try {
                output.write(bytes)
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
        }
        return releases
    }

    fun load(): List<NyaaRelease> = runCatching {
        val bytes = synchronized(lock) { file.openRead().use { readBounded(it, MAX_BYTES) } }
        playable(bytes)
    }.getOrDefault(emptyList())

    private fun playable(bytes: ByteArray): List<NyaaRelease> =
        NyaaRssAdapter.parse(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
            .filter { NyaaSourceSelection.prepare(it) != null }

    companion object {
        private const val MAX_BYTES = 2_000_000
        private val lock = Any()
    }
}
