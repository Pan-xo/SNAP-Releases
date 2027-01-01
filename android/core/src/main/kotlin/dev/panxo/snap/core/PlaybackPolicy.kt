package dev.panxo.snap.core

import java.net.URI
import java.net.URLDecoder

data class HttpByteRange(val start: Long, val end: Long) {
    val length: Long get() = end - start + 1
}

/** Exact byte ranges are required for MKV headers, cues and seeks. */
object PlaybackPolicy {
    fun byteRange(header: String?, size: Long): HttpByteRange {
        require(size > 0)
        if (header == null) return HttpByteRange(0, size - 1)
        val match = Regex("bytes=(\\d*)-(\\d*)").matchEntire(header) ?: error("Invalid range")
        val (first, last) = match.destructured
        require(first.isNotEmpty() || last.isNotEmpty())
        if (first.isEmpty()) {
            val suffix = last.toLong()
            require(suffix > 0)
            return HttpByteRange((size - suffix).coerceAtLeast(0), size - 1)
        }
        val start = first.toLong()
        val end = if (last.isEmpty()) size - 1 else minOf(last.toLong(), size - 1)
        require(start in 0 until size && end >= start)
        return HttpByteRange(start, end)
    }

    fun pieceAt(fileOffset: Long, filePosition: Long, pieceLength: Int): Int {
        require(fileOffset >= 0 && filePosition >= 0 && pieceLength > 0)
        val piece = Math.addExact(fileOffset, filePosition) / pieceLength
        require(piece <= Int.MAX_VALUE)
        return piece.toInt()
    }

    fun magnetHash(magnet: String): String {
        val uri = URI(magnet.trim())
        require(uri.scheme == "magnet" && magnet.length <= 8192)
        val query = uri.rawQuery ?: uri.rawSchemeSpecificPart.removePrefix("?")
        val hash = query.split('&').asSequence().map { URLDecoder.decode(it, "UTF-8") }
            .firstOrNull { it.startsWith("xt=urn:btih:", ignoreCase = true) }
            ?.substringAfterLast(':') ?: error("Use a BitTorrent v1 magnet link")
        require(Regex("[a-fA-F0-9]{40}").matches(hash)) { "Use a 40-character v1 info hash" }
        return hash.lowercase()
    }

    fun isVideo(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in
        setOf("mkv", "mp4", "webm", "avi", "mov", "m4v", "ts", "m2ts", "ogv")

    fun safePath(path: String): Boolean = path.isNotBlank() && !path.startsWith('/') &&
        !path.contains('\\') && !path.contains('\u0000') && !path.contains(':') &&
        path.split('/').none { it == ".." || it == "." || it.isEmpty() }

    fun normalizeTorrentPath(path: String): String = path.replace('\\', '/')
}
