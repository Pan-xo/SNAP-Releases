package dev.panxo.snap

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Exactly-once native cleanup launcher owned by the torrent, NOT by an Activity.
 *
 * An Activity-owned Executor can accept a task and later discard it with
 * shutdownNow(), without throwing RejectedExecutionException. Instead, the
 * terminal owner directly starts a dedicated worker which no Activity can
 * cancel or drain. The only public acknowledgement is the final state; no
 * native file paths, capability URLs or exception messages are recorded.
 *
 * A process exit is outside this in-process guarantee (the OS releases sockets).
 */
internal class NativeTeardownGate(
    private val newWorker: (Runnable) -> Thread = {
        Thread(it, "SNAP-D05-native-teardown")
    },
) {
    enum class State { NEW, ACCEPTED, STARTED, COMPLETED, FAILED, REJECTED }

    private val state = AtomicReference(State.NEW)
    private val begun = AtomicBoolean(false)
    private val completion = CountDownLatch(1)
    private val recoveredFromRejection = AtomicBoolean(false)

    fun state(): State = state.get()
    fun recoveredRejection(): Boolean = recoveredFromRejection.get()

    /**
     * Returns false for duplicate calls; native cleanup runs at most once.
     * No caller thread (including Android UI) executes the cleanup body.
     */
    fun startOnce(cleanup: () -> Unit): Boolean {
        if (!state.compareAndSet(State.NEW, State.ACCEPTED)) return false

        val task = Runnable {
            if (!begun.compareAndSet(false, true)) return@Runnable
            state.set(State.STARTED)
            try {
                cleanup()
                state.set(State.COMPLETED)
            } catch (_: Throwable) {
                // The owner can observe FAILED without leaking exception text.
                state.set(State.FAILED)
            } finally {
                completion.countDown()
            }
        }
        try {
            val worker = newWorker(task)
            check(worker.state == Thread.State.NEW) { "Native cleanup requires a new worker" }
            worker.start()
        } catch (_: Throwable) {
            // A rejected factory/start is distinguishable from a task accepted
            // and subsequently canceled by an Activity executor. This fallback
            // never queues work on Activity and does not run JNI on its caller.
            recoveredFromRejection.set(true)
            try {
                Thread(task, "SNAP-D05-native-teardown-recovery").start()
            } catch (unrecoverable: Throwable) {
                state.set(State.REJECTED)
                completion.countDown()
                throw IllegalStateException("Unable to start native teardown worker", unrecoverable)
            }
        }
        return true
    }

    /**
     * Must be invoked on a non-UI coordination worker, never from Activity
     * onStop/onDestroy; returns false for an elapsed deadline.
     */
    fun awaitCompletion(timeout: Long, unit: TimeUnit): Boolean {
        require(timeout >= 0)
        return completion.await(timeout, unit)
    }
}
