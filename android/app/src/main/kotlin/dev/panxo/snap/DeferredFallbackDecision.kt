package dev.panxo.snap

/**
 * Decoder replacement is never allowed from inside Media3's onPlayerError
 * dispatch. Post to the next UI-loop turn, and verify the exact decoder and
 * session are still current when that turn runs. One callback can queue once.
 *
 * The caller must provide an actual event-loop post, not inline execution.
 */
internal class DeferredFallbackDecision {
    private var queued = false

    fun defer(
        post: ((() -> Unit) -> Unit),
        stillCurrent: () -> Boolean,
        action: () -> Unit,
    ) {
        if (queued) return
        queued = true
        post { if (stillCurrent()) action() }
    }
}
