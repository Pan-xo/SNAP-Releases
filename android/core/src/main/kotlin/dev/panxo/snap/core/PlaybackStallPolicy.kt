package dev.panxo.snap.core

enum class StallAction { NONE, PRIORITIZE_FILE, RETRY_DECODER, SHOW_RECOVERY }

/** Measures the active reader and playhead, independently of torrent-wide download statistics. */
class PlaybackStallPolicy {
    private var lastPosition: Long? = null
    private var lastReaderActivity = 0L
    private var lastProgress = 0L
    private var startedAt = 0L
    private var prioritized = false
    private var retried = false

    fun reset() { lastPosition = null }

    fun observe(now: Long, position: Long, readerActivity: Long, missingPiece: Boolean,
        canRetryDecoder: Boolean): StallAction {
        val previous = lastPosition
        if (previous == null || kotlin.math.abs(position - previous) >= 100L) {
            lastPosition = position
            lastReaderActivity = readerActivity
            lastProgress = now
            startedAt = now
            prioritized = false
            retried = false
            return StallAction.NONE
        }
        if (readerActivity > lastReaderActivity) {
            lastReaderActivity = readerActivity
            lastProgress = now
        }
        val waiting = now - lastProgress
        val idleLimit = if (missingPiece) 35_000L else 30_000L
        if (waiting >= idleLimit || now - startedAt >= 180_000L) return StallAction.SHOW_RECOVERY
        if (missingPiece && !prioritized && waiting >= 4_000L) {
            prioritized = true
            return StallAction.PRIORITIZE_FILE
        }
        if (!missingPiece && !retried && canRetryDecoder && waiting >= 8_000L) {
            retried = true
            return StallAction.RETRY_DECODER
        }
        return StallAction.NONE
    }
}
