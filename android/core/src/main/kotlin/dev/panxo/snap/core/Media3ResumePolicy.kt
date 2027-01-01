package dev.panxo.snap.core

/**
 * Decoder-independent checkpoint guard used by D04 Media3. A prepared
 * ExoPlayer may report 0 ms while it is still resolving a torrent seek;
 * persisting that 0 must never erase a previously confirmed 43,217 ms.
 *
 * All inputs are milliseconds. No disk, torrent, Android or player classes.
 */
object Media3ResumePolicy {
    sealed class Decision {
        data object Wait : Decision()
        data class Seek(val positionMs: Long) : Decision()
        data object SaveAllowed : Decision()
    }

    fun decide(
        requestedMs: Long,
        observedMs: Long,
        durationMs: Long?,
        seekable: Boolean,
        firstVideoFrameRendered: Boolean,
        explicitSeekAlreadyRequested: Boolean,
    ): Decision {
        require(requestedMs >= 0L && observedMs >= 0L)
        if (!firstVideoFrameRendered) return Decision.Wait
        if (requestedMs == 0L) return Decision.SaveAllowed
        val duration = durationMs?.takeIf { it > 2_000L } ?: return Decision.Wait
        if (!seekable) return Decision.Wait
        val target = requestedMs.coerceAtMost((duration - 2_000L).coerceAtLeast(0L))
        // Never infer a safe restart from an old position at/after the end.
        if (target <= 0L) return Decision.Wait
        if (kotlin.math.abs(target - observedMs) <= 2_000L)
            return Decision.SaveAllowed
        return if (!explicitSeekAlreadyRequested) Decision.Seek(target)
        else Decision.Wait
    }
}
