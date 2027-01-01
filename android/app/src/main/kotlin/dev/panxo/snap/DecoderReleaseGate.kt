package dev.panxo.snap

/**
 * Positive-close-only decoder ownership. An ExoPlayer release-timeout callback
 * occurs synchronously inside player.release() in pinned Media3 1.10.1, even
 * when release() itself returns normally. Never release a D05 decoder lease
 * on a throw or timeout; these failures require process restart.
 */
internal class DecoderReleaseGate {
    private var releasing = false
    private var timedOut = false
    private var failed = false

    @Synchronized fun onReleaseTimeout() {
        if (releasing) timedOut = true
    }

    /** Inject both callbacks for deterministic host tests; leaseRelease is never
     * invoked when nativeRelease throws or signals a timeout.
     */
    fun release(nativeRelease: () -> Unit, leaseRelease: () -> Unit) {
        synchronized(this) {
            check(!releasing && !timedOut && !failed) {
                "Decoder teardown is not acknowledged"
            }
            releasing = true
        }
        try {
            nativeRelease()
            check(synchronized(this) { !timedOut }) {
                "Media decoder release timed out; native owner must remain retained"
            }
            leaseRelease()
        } catch (error: Throwable) {
            // Do not let a later nominal retry erase uncertainty from the
            // first native close, lease close or callback-only timeout.
            synchronized(this) { failed = true }
            throw error
        } finally {
            synchronized(this) { releasing = false }
        }
    }
}

/** One failing or unobserved native/descriptor release permanently withholds
 * the lease. A best-effort later retry cannot turn an earlier failure into ACK.
 */
internal object DecoderClosePolicy {
    fun closeAllOrRetain(
        actions: List<() -> Unit>, lease: () -> Unit, knownComplete: Boolean = true,
    ): Boolean {
        var complete = knownComplete
        actions.forEach { action ->
            try { action() } catch (_: Throwable) { complete = false }
        }
        if (complete) {
            try { lease() } catch (_: Throwable) { return false }
        }
        return complete
    }
}
