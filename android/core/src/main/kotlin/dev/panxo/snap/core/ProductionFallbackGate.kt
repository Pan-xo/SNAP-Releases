package dev.panxo.snap.core

/**
 * D04 source-safe handoff gate. A compatibility classifier alone is insufficient:
 * decoder switching requires D05's real refcounted production handle, the same
 * immutable native file and one-way escalation. No peer-loss or buffering fallback.
 */
class ProductionFallbackGate {
    private val oneWay = OneWayFallbackGate()
    /** Same object and private endpoint must survive both phases of the handoff. */
    private var authorizedHandle: SharedRangeHandle? = null
    private var authorizedEndpoint: String? = null
    val attempted: Boolean get() = oneWay.attempted

    /**
     * Second phase of the same one-shot grant. D04 must call this only after
     * Media3 has released its decoder lease, and BEFORE constructing LibVLC.
     * It proves D05 still owns the same file and can grant a replacement
     * without overlapping decoders. Never attempts a fresh torrent session.
     */
    fun replacementReady(
        handle: SharedRangeHandle?,
        current: SelectedStreamFile?,
        authorized: PlaybackSnapshot?,
    ): Boolean =
        oneWay.attempted && handle != null && handle === authorizedHandle &&
            handle.productionLease && authorized != null && current != null &&
            handle.selected == authorized.selected &&
            authorized.selected == current &&
            runCatching {
                handle.endpoint == authorizedEndpoint && handle.replacementLeaseAvailable()
            }.getOrDefault(false)

    fun request(
        handle: SharedRangeHandle?,
        snapshot: PlaybackSnapshot?,
        failure: PlaybackFailure,
        currentlySelected: SelectedStreamFile?,
    ): Boolean {
        if (handle == null || !handle.productionLease ||
            snapshot == null || currentlySelected == null ||
            handle.selected != snapshot.selected ||
            snapshot.selected != currentlySelected ||
            snapshot.activeEngine != EngineSelection.MEDIA3 ||
            snapshot.phase == PlaybackPhase.CLOSED ||
            snapshot.phase == PlaybackPhase.IDLE
        ) return false
        val pinned = runCatching { handle.endpoint }.getOrNull() ?: return false
        if (!oneWay.tryEscalate(
            EngineSelection.MEDIA3, failure, snapshot.selected, currentlySelected,
        )) return false
        authorizedHandle = handle
        authorizedEndpoint = pinned
        return true
    }
}
