package dev.panxo.snap.core

enum class WatchStatus(val wire: String, val label: String) {
    WATCHING("watching", "Watching"),
    PLAN_TO_WATCH("plan_to_watch", "Plan to Watch"),
    COMPLETED("completed", "Completed"),
    ON_HOLD("on_hold", "On Hold"),
    DROPPED("dropped", "Dropped");

    companion object {
        fun fromWire(wire: String): WatchStatus? = entries.firstOrNull { it.wire == wire }
    }
}

data class WatchProgress(val status: WatchStatus, val watched: Int = 0, val score: Int = 0) {
    init { require(score in 0..10) }
}

enum class WatchActionKind { SAVE, SET_STATUS, SET_SCORE, REMOVE, START, FINISH, SET_WATCHED }

data class WatchAction(
    val kind: WatchActionKind, val status: WatchStatus? = null, val episode: Int? = null, val score: Int? = null,
) {
    val explicit: Boolean get() = kind != WatchActionKind.START && kind != WatchActionKind.FINISH

    fun apply(current: WatchProgress?, total: Int): WatchProgress? = when (kind) {
        WatchActionKind.SAVE -> current ?: WatchProgress(WatchStatus.PLAN_TO_WATCH)
        WatchActionKind.SET_STATUS -> requireNotNull(status).let { selected ->
            val watched = current?.watched ?: 0
            WatchProgress(selected, if (selected == WatchStatus.COMPLETED) maxOf(watched, total) else watched,
                current?.score ?: 0)
        }
        WatchActionKind.SET_SCORE -> requireNotNull(score).let { rating ->
            if (current == null && rating == 0) null
            else (current ?: WatchProgress(WatchStatus.PLAN_TO_WATCH)).copy(score = rating)
        }
        WatchActionKind.SET_WATCHED -> {
            val count = episode?.takeIf { it in 0..9999 && (total <= 0 || it <= total) }
            if (count == null) current else (current ?: WatchProgress(WatchStatus.WATCHING)).copy(watched = count)
        }
        WatchActionKind.REMOVE -> null
        WatchActionKind.START -> if (current?.status == WatchStatus.COMPLETED) current
            else (current ?: WatchProgress(WatchStatus.WATCHING)).copy(status = WatchStatus.WATCHING)
        WatchActionKind.FINISH -> {
            val verified = episode?.takeIf { it in 1..9999 && (total <= 0 || it <= total) }
            if (current?.status == WatchStatus.WATCHING && verified != null && verified > current.watched)
                current.copy(status = if (verified == total) WatchStatus.COMPLETED else WatchStatus.WATCHING,
                    watched = verified)
            else current
        }
    }
}

enum class WatchlistResolution { APPLY, USE_MAL, REVIEW }

object WatchlistPolicy {
    fun reconcile(
        baseline: WatchProgress?, remote: WatchProgress?, desired: WatchProgress?,
        explicitEdits: Int, editedAtServerMs: Long?, remoteUpdatedAtMs: Long?,
        actions: List<WatchAction>,
    ): WatchlistResolution {
        if (desired == remote) return WatchlistResolution.USE_MAL
        if (baseline == remote) return WatchlistResolution.APPLY
        if (remote != null && actions.all { it.kind == WatchActionKind.SET_SCORE || it.kind == WatchActionKind.SAVE }) {
            // A guest import adds missing entries. An entry created on MAL in the meantime takes priority.
            if (baseline == null && explicitEdits == 0) return WatchlistResolution.USE_MAL
            if ((baseline?.score ?: 0) == remote.score) return WatchlistResolution.APPLY
        }
        if (baseline != null && remote != null && baseline.copy(score = remote.score) == remote &&
            actions.none { it.kind == WatchActionKind.SET_SCORE || it.kind == WatchActionKind.REMOVE }) {
            return WatchlistResolution.APPLY
        }
        if (actions.all { it.kind == WatchActionKind.SAVE || it.kind == WatchActionKind.FINISH }) {
            // A save cannot change membership that already exists. A finish only raises verified progress.
            return if (remote == null && baseline != null) WatchlistResolution.USE_MAL else WatchlistResolution.APPLY
        }
        if (explicitEdits > 1 || editedAtServerMs == null || remoteUpdatedAtMs == null ||
            kotlin.math.abs(remoteUpdatedAtMs - editedAtServerMs) <= 2_000L) {
            return if (explicitEdits > 0) WatchlistResolution.REVIEW else WatchlistResolution.USE_MAL
        }
        return if (editedAtServerMs > remoteUpdatedAtMs) WatchlistResolution.APPLY else WatchlistResolution.USE_MAL
    }
}
