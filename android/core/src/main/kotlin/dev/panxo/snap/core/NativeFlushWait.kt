// SPDX-License-Identifier: GPL-3.0-or-later
package dev.panxo.snap.core

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A bounded, cancellation-aware wait for the native CACHE_FLUSHED alert.
 *
 * This does not verify pieces. libtorrent havePiece + a real cache-flushed
 * alert remain mandatory before bytes can be exposed to either decoder.
 * The caller must unregister the alert listener in a finally block.
 */
object NativeFlushWait {
    fun await(
        signal: CountDownLatch,
        cancelled: () -> Boolean,
        timeoutNanos: Long = TimeUnit.SECONDS.toNanos(10),
        pollMillis: Long = 100,
    ) {
        require(timeoutNanos > 0 && pollMillis > 0)
        val deadline = System.nanoTime() + timeoutNanos
        try {
            while (true) {
                if (cancelled() || Thread.currentThread().isInterrupted) {
                    throw IOException("Video disk flush interrupted")
                }
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) throw IOException("Video disk flush timed out")
                val waitNanos = minOf(remainingNanos, TimeUnit.MILLISECONDS.toNanos(pollMillis))
                if (signal.await(waitNanos, TimeUnit.NANOSECONDS)) {
                    if (cancelled()) throw IOException("Video disk flush interrupted")
                    return
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Video disk flush interrupted", interrupted)
        }
    }
}
