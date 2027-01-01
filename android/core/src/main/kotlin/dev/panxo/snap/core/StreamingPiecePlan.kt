package dev.panxo.snap.core

/**
 * A prioritized streaming window for a video contained in a torrent.
 * The head contains container headers, and the tail may contain the MP4 moov
 * atom or Matroska cues. Both must compete ahead of bulk sequential pieces.
 *
 * File offsets are torrent-relative. This remains correct for season packs
 * and files whose boundaries fall in the middle of shared torrent pieces.
 */
data class PieceRequest(val pieceIndex: Int, val deadlineMs: Int)

object StreamingPiecePlan {
    const val STARTUP_HEAD_PIECES = 4
    const val STARTUP_TAIL_PIECES = 3
    private const val DEFAULT_FORWARD_PIECES = 12
    private const val MAX_FORWARD_PIECES = 64
    private const val MIN_FORWARD_BYTES = 512 * 1024
    private const val MAX_FORWARD_BYTES = 12 * 1024 * 1024
    private const val TAIL_BYTES = 3 * 1024 * 1024

    fun startup(fileOffset: Long, fileSize: Long, pieceSize: Int, pieceCount: Int): List<PieceRequest> {
        require(fileOffset >= 0 && fileSize > 0 && pieceSize > 0 && pieceCount > 0)
        val first = PlaybackPolicy.pieceAt(fileOffset, 0, pieceSize)
        val last = PlaybackPolicy.pieceAt(fileOffset, fileSize - 1, pieceSize)
        require(last < pieceCount)
        val ahead = forwardPieceCount(pieceSize)
        val tail = (TAIL_BYTES / pieceSize).coerceIn(1, STARTUP_TAIL_PIECES)
        val deadlines = linkedMapOf<Int, Int>()
        for (piece in first..minOf(last, first + minOf(ahead, STARTUP_HEAD_PIECES) - 1)) {
            deadlines[piece] = (piece - first) * 120
        }
        // Request the tail as soon as the first header block is requested.
        for (piece in maxOf(first, last - tail + 1)..last) {
            deadlines.putIfAbsent(piece, 750 + (last - piece) * 120)
        }
        for (piece in first..minOf(last, first + ahead - 1)) {
            deadlines.putIfAbsent(piece, 1500 + (piece - first) * 200)
        }
        return deadlines.map { (piece, ms) -> PieceRequest(piece, ms) }
    }

    fun readAhead(first: Int, last: Int, pieceSize: Int): List<PieceRequest> {
        require(first >= 0 && last >= first && pieceSize > 0)
        val ahead = forwardPieceCount(pieceSize)
        return (first..minOf(last, first + ahead - 1)).map {
            PieceRequest(it, (it - first) * 150)
        }
    }

    private fun forwardPieceCount(pieceSize: Int): Int {
        // Tiny pieces need enough bytes ahead to keep the decoder fed between requests.
        val minimumPieces = (MIN_FORWARD_BYTES - 1) / pieceSize + 1
        val requested = maxOf(DEFAULT_FORWARD_PIECES, minimumPieces).coerceAtMost(MAX_FORWARD_PIECES)
        return minOf(requested, (MAX_FORWARD_BYTES / pieceSize).coerceAtLeast(1))
    }
}
