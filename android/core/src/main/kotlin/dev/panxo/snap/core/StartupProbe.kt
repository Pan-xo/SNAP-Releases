// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 SNAP contributors
package dev.panxo.snap.core

/**
 * Bounded, in-memory startup timing telemetry. Deliberately stores NO anime
 * titles, torrent hashes, peer addresses, MAL accounts or playback positions.
 * Values are shown locally only when the user opens diagnostics.
 */
enum class StartupStage {
    REQUESTED,
    METADATA_REQUESTED,
    METADATA_READY,
    VIDEO_SELECTED,
    PEER_DOWNLOAD_STARTED,
    HTTP_BRIDGE_READY,
    DECODER_REQUESTED,
    VIDEO_OUTPUT_AVAILABLE,
    FAILED,
    STOPPED,
}

enum class StartupStall { METADATA, PEERS_OR_PIECES, DECODER_OR_BRIDGE }

enum class StartupObservation { FIRST_CONNECTED_PEER, VERIFIED_HEAD_PIECE, VERIFIED_TAIL_PIECE }

data class StartupWarning(val reason: StartupStall, val elapsedMs: Long)

/** Separates an advisory delay from a deadline that offers playback recovery. */
class StartupProbe(private val nanoTime: () -> Long = System::nanoTime) {
    private val entered = linkedMapOf<StartupStage, Long>()
    private val observed = linkedMapOf<StartupObservation, Long>()
    private var current = StartupStage.REQUESTED
    private var lastStamp = nanoTime()
    private var lastDataAdvance: Long? = null
    private var verifiedBytes = 0L
    private var readerActivity = 0L
    private var pausedAt: Long? = null

    init { entered[current] = lastStamp }

    @Synchronized fun mark(stage: StartupStage) {
        if (current == StartupStage.STOPPED || current == StartupStage.FAILED) return
        if (current == StartupStage.VIDEO_OUTPUT_AVAILABLE &&
            stage != StartupStage.STOPPED) return
        val stamp = nanoTime()
        // Thread callbacks may report events late. Stages only move forward.
        if (stage.ordinal <= current.ordinal) return
        entered.putIfAbsent(stage, stamp)
        current = stage
        lastStamp = stamp
    }

    @Synchronized fun observe(observation: StartupObservation) {
        if (current == StartupStage.FAILED || current == StartupStage.STOPPED) return
        observed.putIfAbsent(observation, nanoTime())
    }

    @Synchronized fun beginFileSelection() {
        if (current.ordinal > StartupStage.VIDEO_SELECTED.ordinal) return
        mark(StartupStage.VIDEO_SELECTED)
        // Time spent choosing a file is user interaction, outside startup.
        lastStamp = nanoTime()
        lastDataAdvance = null
        verifiedBytes = 0L
        readerActivity = 0L
    }

    @Synchronized fun observeVerifiedFileBytes(bytes: Long) {
        if (current.ordinal !in StartupStage.VIDEO_SELECTED.ordinal until StartupStage.VIDEO_OUTPUT_AVAILABLE.ordinal ||
            bytes <= verifiedBytes) return
        verifiedBytes = bytes
        lastDataAdvance = nanoTime()
    }

    @Synchronized fun observeReaderActivity(activity: Long) {
        if (current.ordinal !in StartupStage.VIDEO_SELECTED.ordinal until StartupStage.VIDEO_OUTPUT_AVAILABLE.ordinal ||
            activity <= readerActivity) return
        readerActivity = activity
        lastDataAdvance = nanoTime()
    }

    @Synchronized fun setWaitingPaused(paused: Boolean) {
        val since = pausedAt
        val now = nanoTime()
        if (paused) {
            if (since == null) pausedAt = now
        } else if (since != null) {
            lastStamp += (now - maxOf(since, lastStamp)).coerceAtLeast(0L)
            lastDataAdvance = lastDataAdvance?.let { it + (now - maxOf(since, it)).coerceAtLeast(0L) }
            pausedAt = null
        }
    }

    @Synchronized fun warning(): StartupWarning? {
        val elapsed = elapsedSincePhase()
        val reason = when (current) {
            StartupStage.REQUESTED, StartupStage.METADATA_REQUESTED ->
                if (elapsed >= 40_000) StartupStall.METADATA else null
            StartupStage.METADATA_READY, StartupStage.VIDEO_SELECTED,
            StartupStage.PEER_DOWNLOAD_STARTED ->
                if (elapsed >= 45_000) StartupStall.PEERS_OR_PIECES else null
            StartupStage.HTTP_BRIDGE_READY, StartupStage.DECODER_REQUESTED ->
                if (elapsed >= 45_000) {
                    if (StartupObservation.VERIFIED_HEAD_PIECE !in observed)
                        StartupStall.PEERS_OR_PIECES
                    else StartupStall.DECODER_OR_BRIDGE
                } else null
            else -> null
        }
        return reason?.let { StartupWarning(it, elapsed) }
    }

    @Synchronized fun elapsedSincePhase(): Long =
        ((nanoTime() - lastStamp).coerceAtLeast(0) / 1_000_000).coerceAtMost(300_000)

    @Synchronized fun startupTimeout(): StartupStall? {
        if (pausedAt != null) return null
        val warning = warning() ?: return null
        if (warning.reason == StartupStall.METADATA)
            return warning.reason.takeIf { warning.elapsedMs >= 65_000L }
        val inactiveMs = (nanoTime() - maxOf(lastStamp, lastDataAdvance ?: lastStamp)) / 1_000_000
        return warning.reason.takeIf { inactiveMs >= 90_000L || warning.elapsedMs >= 180_000L }
    }

    @Synchronized fun diagnostics(): String {
        val now = nanoTime()
        val parts = entered.entries.mapIndexed { index, (phase, instant) ->
            val next = entered.values.elementAtOrNull(index + 1) ?: now
            val ms = ((next - instant).coerceAtLeast(0) / 1_000_000).coerceAtMost(300_000)
            "${phase.name.lowercase()}=${ms}ms"
        }
        val milestones = observed.keys.joinToString(", ") { it.name.lowercase() + "=observed" }
        return "Startup phases (local, bounded): " + parts.joinToString(", ") +
            if (milestones.isEmpty()) "" else " | readiness: $milestones"
    }

    @Synchronized fun phase(): StartupStage = current
}
