package dev.panxo.snap.core

/** Pure MAL catalog normalization and bounds. No account or torrent data. */
object MalCatalogPolicy {
    fun episodes(raw: Int): Int? = raw.takeIf { it > 0 }
    fun score(raw: Double): Double? = raw.takeIf { it.isFinite() && it > 0.0 && it <= 10.0 }
    fun episodeAllowed(selected: Int, knownTotal: Int?): Boolean =
        selected in 1..9999 && (knownTotal == null || selected <= knownTotal)

    /** Follow MAL's paging marker, never an untrusted off-domain URL. */
    fun nextOffset(offset: Int, received: Int, hasNext: Boolean): Int? =
        if (hasNext && offset in 0..9999 && received in 1..100 &&
            offset + received <= 10_000) offset + received else null

    fun message(status: Int): String = when (status) {
        401 -> "MAL application authorization failed. Update the SNAP build configuration."
        403 -> "MAL denied this request. Try again later or verify app access."
        404 -> "This anime is no longer available from MAL."
        429 -> "MAL is rate-limiting requests. Please retry later."
        in 500..599 -> "MAL is temporarily unavailable. Please retry."
        else -> "MAL request failed (HTTP $status). Please retry."
    }
}
