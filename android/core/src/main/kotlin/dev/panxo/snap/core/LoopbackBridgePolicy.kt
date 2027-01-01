// SPDX-License-Identifier: GPL-3.0-or-later
package dev.panxo.snap.core

/** HTTP adapter policy: no torrent identifiers or capability URL in diagnostics.
 * One immutable file is exposed only through an unpredictable loopback path.
 */
data class LoopbackReply(
    val status: Int,
    val range: HttpByteRange? = null,
    val contentRange: String? = null,
    val contentLength: Long = 0,
    val sendBody: Boolean = false,
) {
    val accepted: Boolean get() = status == 200 || status == 206
}

object LoopbackBridgePolicy {
    fun plan(
        method: String,
        requestPath: String,
        capabilityPath: String,
        hostHeader: String?,
        loopbackAuthority: String,
        rawRange: String?,
        fileSize: Long,
        stopped: Boolean = false,
    ): LoopbackReply {
        if (stopped || requestPath != capabilityPath) return LoopbackReply(404)
        // Reject foreign Host headers (including DNS rebinding); permit absent
        // Host for legacy VLC HTTP/1.0 clients, still bound to 127.0.0.1.
        if (hostHeader != null &&
            !hostHeader.trim().equals(loopbackAuthority, ignoreCase = true) &&
            !hostHeader.trim().equals("127.0.0.1", ignoreCase = true)) {
            return LoopbackReply(404)
        }
        if (method != "GET" && method != "HEAD") return LoopbackReply(405)
        if (fileSize <= 0) return LoopbackReply(416, contentRange = "bytes */${fileSize.coerceAtLeast(0)}")
        val range = try { PlaybackPolicy.byteRange(rawRange, fileSize) }
        catch (_: IllegalArgumentException) {
            return LoopbackReply(416, contentRange = "bytes */$fileSize")
        } catch (_: IllegalStateException) {
            return LoopbackReply(416, contentRange = "bytes */$fileSize")
        } catch (_: ArithmeticException) {
            return LoopbackReply(416, contentRange = "bytes */$fileSize")
        }
        return LoopbackReply(
            status = if (rawRange == null) 200 else 206,
            range = range,
            contentRange = if (rawRange == null) null else "bytes ${range.start}-${range.end}/$fileSize",
            contentLength = range.length,
            sendBody = method == "GET",
        )
    }
}

/**
 * A playback owner survives sequential decoder replacement. Only one decoder
 * may hold the selected stream at once; neither may close the native owner.
 * No native IO or callbacks run while this monitor is held.
 */
class SharedBridgeRetention(private val selectedKey: String) {
    init { require(selectedKey.isNotBlank()) }
    private var playbackOwner = false
    private var decoder = false
    private var ending = false

    @Synchronized fun retainPlaybackOwner(key: String): AutoCloseable {
        require(key == selectedKey) { "Selected file changed" }
        check(!ending && !playbackOwner) { "Playback already owned or ending" }
        playbackOwner = true
        return Lease(this, decoderLease = false)
    }

    @Synchronized fun retainDecoder(key: String): AutoCloseable {
        require(key == selectedKey) { "Selected file changed" }
        check(playbackOwner && !ending) { "Playback is not available" }
        check(!decoder) { "Only one decoder may access the shared file at once" }
        decoder = true
        return Lease(this, decoderLease = true)
    }

    @Synchronized fun requestEndPlayback() { ending = true }
    @Synchronized fun canDispose(): Boolean = ending && !playbackOwner && !decoder
    @Synchronized fun activeLeases(): Int =
        (if (playbackOwner) 1 else 0) + (if (decoder) 1 else 0)
    @Synchronized fun hasPlaybackOwner(): Boolean = playbackOwner && !ending

    private class Lease(
        private val owner: SharedBridgeRetention, private val decoderLease: Boolean,
    ) : AutoCloseable {
        private var released = false
        override fun close() = synchronized(owner) {
            if (released) return@synchronized
            released = true
            if (decoderLease) owner.decoder = false else owner.playbackOwner = false
        }
    }
}
