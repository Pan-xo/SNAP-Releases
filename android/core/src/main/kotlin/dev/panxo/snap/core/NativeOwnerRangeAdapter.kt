package dev.panxo.snap.core

import java.util.concurrent.atomic.AtomicBoolean

/**
 * D04-side contract adapter for D05 ProductionTorrentLeaseOwner.
 *
 * Construct ONLY after D05 proves its native selected hash.index/path/size and
 * existing loopback bridge match the user-confirmed SelectedStreamFile. D01
 * supplies callbacks from ONE already-created D05 owner; this class never
 * creates a torrent, a server or a second decoder.
 *
 * No endpoint/capability token is included in toString() or exceptions.
 */
class NativeOwnerRangeAdapter(
    override val selected: SelectedStreamFile,
    private val pinnedEndpoint: String,
    private val ownerEndpoint: () -> String,
    private val ownerIsActive: () -> Boolean,
    private val ownerReadyForReplacement: () -> Boolean,
    private val acquireOwnerDecoderLease: () -> AutoCloseable,
    private val closePlaybackOwner: () -> Unit,
) : SharedRangeHandle {
    private val finished = AtomicBoolean(false)

    init {
        val prefix = "http://127.0.0.1:"
        val suffix = pinnedEndpoint.removePrefix(prefix)
        val port = suffix.substringBefore('/').toIntOrNull()
        val capabilityPath = suffix.substringAfter('/', "")
        require(pinnedEndpoint.startsWith(prefix) && port != null && port in 1..65535 &&
            capabilityPath.isNotBlank() && !capabilityPath.any {
                it.isWhitespace() || it == '?' || it == '#' || it.code == 0
            }) {
            "Requires a private loopback capability endpoint"
        }
    }

    override val productionLease: Boolean
        get() = !finished.get() && ownerIsActive()

    override val endpoint: String
        get() {
            check(productionLease && ownerEndpoint() == pinnedEndpoint) {
                "Production bridge lease is stale"
            }
            return pinnedEndpoint
        }

    override fun acquireDecoderLease(): AutoCloseable {
        // Only the native owner determines whether a decoder is already held;
        // D04 cannot fabricate or bypass that exclusive lease.
        check(productionLease && ownerEndpoint() == pinnedEndpoint) {
            "Production decoder owner is stale"
        }
        return acquireOwnerDecoderLease()
    }

    override fun replacementLeaseAvailable(): Boolean =
        runCatching {
            productionLease && ownerEndpoint() == pinnedEndpoint &&
                ownerReadyForReplacement()
        }.getOrDefault(false)

    override fun endPlayback() {
        if (finished.compareAndSet(false, true)) closePlaybackOwner()
    }

    override fun toString(): String =
        "NativeOwnerRangeAdapter(fileIndex=${selected.fileIndex}, productionLease=$productionLease)"
}
