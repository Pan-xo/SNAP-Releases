package dev.panxo.snap

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Process-visible admission for native torrent sessions sharing a cache path.
 *
 * An Activity MUST reserve before constructing a TorrentPlaybackSession,
 * because its constructor may start the native manager before a production
 * decoder/playback lease exists. A reservation is held strongly by this
 * registry across Activity destruction and is never evicted on a timeout.
 *
 * Scope: one Android process. Process death/other processes require a
 * separate OS-level exclusion decision; no cache path is logged or exposed.
 */
internal object NativeCacheAdmission {
    enum class Verdict { GRANTED, BUSY, FAILED }
    enum class Phase { RESERVED, CONSTRUCTING, ACTIVE, ENDING, COMPLETED, FAILED, REJECTED }

    data class Attempt(
        val verdict: Verdict,
        val ticket: Ticket? = null,
        internal val blocker: Ticket? = null,
    )

    private val registryLock = Any()
    private val admissionAuthority = Any()
    private val active = HashMap<String, Ticket>()

    /** Atomic; never waits on native work and never starts a native manager. */
    fun reserve(cacheRoot: File): Attempt = reserveInternal(cacheRoot, null)

    /** Deterministic test-only pause at the old split-observation boundary.
     * The probe is invoked while holding BOTH the registry and ticket locks.
     * Production never injects a probe; no additional admission path exists.
     */
    internal fun reserveWithPhaseProbe(cacheRoot: File, probe: () -> Unit): Attempt =
        reserveInternal(cacheRoot, probe)

    private fun reserveInternal(cacheRoot: File, probe: (() -> Unit)?, group: String? = null): Attempt {
        val key = canonicalKey(cacheRoot) ?: return Attempt(Verdict.FAILED)
        if (group != null && File(key).parent != group) return Attempt(Verdict.FAILED)
        return synchronized(registryLock) {
            val prior = active[key]
            if (prior != null) {
                when (prior.phase(probe)) {
                    Phase.COMPLETED -> active.remove(key)
                    Phase.FAILED, Phase.REJECTED -> return@synchronized Attempt(Verdict.FAILED)
                    else -> return@synchronized Attempt(Verdict.BUSY, blocker = prior)
                }
            }
            if (group != null) {
                val retained = active.entries.filter { File(it.key).parent == group }
                    .mapNotNull { (path, ticket) ->
                        val phase = ticket.phase()
                        if (phase == Phase.COMPLETED) {
                            active.remove(path)
                            null
                        } else ticket to phase
                    }
                // One new transfer may overlap the old one. Rapid switching
                // must not create an unbounded number of native managers.
                if (retained.size >= 2) {
                    val blocker = retained.firstOrNull { (_, phase) ->
                        phase != Phase.FAILED && phase != Phase.REJECTED
                    }?.first
                    return@synchronized if (blocker == null) Attempt(Verdict.FAILED)
                    else Attempt(Verdict.BUSY, blocker = blocker)
                }
            }
            Ticket.newReservation(key, admissionAuthority).also { active[key] = it }.let { Attempt(Verdict.GRANTED, it) }
        }
    }

    /** Off-UI and interruptible. A slow close is pending, even after a wait expires. */
    fun reserveWhenAvailable(
        cacheRoot: File,
        isCurrent: () -> Boolean,
        onWaiting: () -> Unit,
        allowSourceOverlap: Boolean = false,
    ): Attempt? {
        if (!isCurrent()) return null
        val group = if (allowSourceOverlap) canonicalKey(requireNotNull(cacheRoot.parentFile)) else null
        if (allowSourceOverlap && group == null) return Attempt(Verdict.FAILED)
        var attempt = reserveInternal(cacheRoot, null, group)
        if (attempt.verdict == Verdict.BUSY) onWaiting()
        while (attempt.verdict == Verdict.BUSY) {
            if (!isCurrent()) return null
            requireNotNull(attempt.blocker).awaitPhase(1, TimeUnit.SECONDS)
            if (!isCurrent()) return null
            // Re-read the current owner, even if another Activity won admission
            // or the prior owner bound its decoder while we were waiting.
            attempt = reserveInternal(cacheRoot, null, group)
        }
        return attempt
    }

    /** Observe the prior ticket off-UI. Only a new atomic reservation grants ownership. */
    fun awaitPrior(cacheRoot: File, timeout: Long, unit: TimeUnit): Phase {
        val key = canonicalKey(cacheRoot) ?: return Phase.FAILED
        val prior = synchronized(registryLock) { active[key] } ?: return Phase.COMPLETED
        return prior.awaitPhase(timeout, unit)
    }

    /** Redacted status only: no canonical paths or capabilities leave D05. */
    fun phase(cacheRoot: File): Phase {
        val key = canonicalKey(cacheRoot) ?: return Phase.FAILED
        return synchronized(registryLock) { active[key] }?.phase() ?: Phase.COMPLETED
    }

    /** Null means no prior reservation, not an implied JNI close acknowledgement. */
    fun cleanupState(cacheRoot: File): NativeTeardownGate.State? {
        val key = canonicalKey(cacheRoot) ?: return null
        return synchronized(registryLock) { active[key] }?.cleanupState()
    }

    private fun canonicalKey(root: File): String? =
        try { root.canonicalFile.absolutePath } catch (_: IOException) { null }
        catch (_: SecurityException) { null }

    /**
     * Only this ticket may build and bind a manager for its root.
     * All operations are idempotent or fail closed; never manually free the key.
     */
    class Ticket private constructor(private val reservedRoot: String) {
        companion object {
            internal fun newReservation(rootKey: String, issuer: Any): Ticket {
                check(issuer === NativeCacheAdmission.admissionAuthority) {
                    "Native admission must originate at the process registry"
                }
                return Ticket(rootKey)
            }
        }
        private val lock = Any()
        private val resources = ArrayList<AutoCloseable>()
        private val earlyCleanup = NativeTeardownGate()
        private var constructing = false
        // Multi-step JNI/cache operations can outlive session construction.
        private var activeOperations = 0
        private var constructionFailed = false
        private var decoderReleaseFailed = false
        private var endRequested = false
        private var earlyCleanupScheduled = false
        private var owner: OwnerWitness? = null

        internal interface OwnerWitness {
            fun endPlayback()
            fun state(): NativeTeardownGate.State
            fun await(timeout: Long, unit: TimeUnit): Boolean
        }

        /** Verify the reserved canonical root at the native constructor boundary. */
        fun <T : AutoCloseable> constructNativeSession(root: File, factory: () -> T): T {
            check(canonicalKey(root) == reservedRoot) {
                "Native session root does not match the admitted cache"
            }
            return construct(factory)
        }

        /**
         * Pin an existing, pre-owner native session across multi-step JNI/cache
         * work (metadata preparation or selected-file setup). A stop request
         * does not close the cache until EVERY operation exits. No JNI work or
         * wait is performed here on behalf of the Activity UI thread.
         *
         * A thrown operation poisons the root even if cleanup later succeeds:
         * partial native mutation cannot be ruled out from this scope.
         */
        fun <T> withNativeSessionOperation(
            session: TorrentPlaybackSession, operation: () -> T,
        ): T = runPinnedOperation(session, operation)

        /** Test seam only; D04 must use the identity-checked session API. */
        internal fun <T> withNativeOperation(operation: () -> T): T =
            runPinnedOperation(null, operation)

        private fun <T> runPinnedOperation(
            requiredSession: TorrentPlaybackSession?, operation: () -> T,
        ): T {
            synchronized(lock) {
                check(!endRequested && !constructionFailed && !constructing &&
                    owner == null && resources.isNotEmpty()) {
                    "Native cache operation is not admitted"
                }
                if (requiredSession != null) {
                    check(resources.filterIsInstance<TorrentPlaybackSession>().singleOrNull() ===
                        requiredSession) { "Native session is not the admitted transfer" }
                }
                activeOperations++
            }
            try {
                return operation()
            } catch (failure: Throwable) {
                synchronized(lock) {
                    constructionFailed = true
                    endRequested = true
                }
                throw failure
            } finally {
                val cleanupNeeded = synchronized(lock) {
                    activeOperations--
                    check(activeOperations >= 0) { "Native cache operation underflow" }
                    endRequested && activeOperations == 0
                }
                if (cleanupNeeded) scheduleEarlyCleanup()
            }
        }

        /**
         * Use for EACH resource that may own JNI, a cache writer or a listener:
         * first TorrentPlaybackSession(root,...), later a started stream server.
         * Captures the successfully constructed resource *before* returning
         * to Activity code. A thrown constructor is unprovably safe: fail closed.
         */
        fun <T : AutoCloseable> construct(factory: () -> T): T =
            constructAndStart(factory) { }

        /**
         * For listeners requiring a separate start(): register the object
         * BEFORE start, and keep stop deferred until start returns or fails.
         * D04 uses this for NanoHTTPD, never a raw construct{server.start()}.
         */
        fun <T : AutoCloseable> constructAndStart(
            factory: () -> T, start: (T) -> Unit,
        ): T {
            synchronized(lock) {
                check(!endRequested && !constructionFailed && owner == null &&
                    !constructing && activeOperations == 0) {
                    "Native cache admission is not live"
                }
                constructing = true
            }
            val resource = try { factory() } catch (failure: Throwable) {
                synchronized(lock) {
                    constructing = false
                    constructionFailed = true // even a partial JNI constructor may have side effects
                    endRequested = true
                }
                scheduleEarlyCleanup()
                throw failure
            }
            synchronized(lock) { resources.add(resource) }
            try {
                start(resource)
            } catch (failure: Throwable) {
                synchronized(lock) {
                    constructing = false
                    constructionFailed = true
                    endRequested = true
                }
                scheduleEarlyCleanup() // registered listener closes off-UI, even if start throws
                throw failure
            }
            val shouldClose = synchronized(lock) {
                constructing = false
                endRequested
            }
            if (shouldClose) scheduleEarlyCleanup()
            return resource
        }

        /**
         * Atomically cover creation AND registration of the production owner.
         * If onStop races its constructor, stop waits for ownership binding
         * before triggering the single native cleanup path.
         */
        fun constructOwner(factory: () -> ProductionTorrentLeaseOwner): ProductionTorrentLeaseOwner {
            val expected = synchronized(lock) {
                // Production binding may only transfer the EXACT registered
                // native manager + HTTP listener. Never discard tracked
                // resources for a different owner which merely shares a hash.
                val session = resources.filterIsInstance<TorrentPlaybackSession>().singleOrNull()
                val server = resources.filterIsInstance<TorrentStreamServer>().singleOrNull()
                check(session != null && server != null) {
                    "Native cache owner requires the registered session and listener"
                }
                session to server
            }
            return constructWitness {
                val constructed = factory()
                if (!constructed.ownsNativeResources(expected.first, expected.second)) {
                    // Invalid owner is already constructed; request its own
                    // off-main teardown and POISON this root via factory throw.
                    // The original captured resources are cleaned separately.
                    runCatching { constructed.close() }
                    throw IllegalArgumentException("Playback owner resources differ from reservation")
                }
                constructed
            }
        }

        /**
         * Test seam also used by production owners: the constructed object
         * ITSELF is the retained witness, without a second fallible wrapper.
         */
        internal fun <T : OwnerWitness> constructWitness(factory: () -> T): T {
            synchronized(lock) {
                check(!endRequested && !constructionFailed && !constructing &&
                    activeOperations == 0 && owner == null && resources.isNotEmpty()) {
                    "Native cache owner cannot be constructed"
                }
                constructing = true
            }
            val value = try { factory() } catch (failure: Throwable) {
                synchronized(lock) {
                    constructing = false
                    constructionFailed = true
                    endRequested = true
                }
                // A throwing JNI/owner constructor may have partially allocated
                // resources. Release returned pre-owner handles off-main, but
                // NEVER free the cache root after this uncertain failure.
                scheduleEarlyCleanup()
                throw failure
            }
            val needsClose = synchronized(lock) {
                owner = value
                resources.clear() // this exact owner now owns the registered resources
                constructing = false
                endRequested
            }
            if (needsClose) safeEndOwner()
            return value
        }

        /**
         * Call on every stop/cancel/early failure. Before owner binding the
         * captured resources are closed in reverse acquisition order, off UI.
         * After binding, owner refcounts defer close until the final decoder.
         */
        fun endPlayback() {
            val target = synchronized(lock) {
                if (endRequested) return
                endRequested = true
                owner
            }
            if (target != null) safeEndOwner()
            else scheduleEarlyCleanup()
        }

        /** A failed decoder close can retain its lease indefinitely. */
        fun markDecoderReleaseFailed() = synchronized(lock) {
            decoderReleaseFailed = true
        }

        private fun safeEndOwner() {
            val target = synchronized(lock) { owner } ?: return
            try { target.endPlayback() } catch (_: Throwable) {
                synchronized(lock) { constructionFailed = true }
            }
        }

        /** Exact finalizer state for sanitized D04 lifecycle diagnostics. */
        fun cleanupState(): NativeTeardownGate.State {
            val witness = synchronized(lock) { owner }
            return witness?.state() ?: earlyCleanup.state()
        }

        /** Only COMPLETED admits a new, DISTINCT same-cache manager. */
        private data class Snapshot(
            val witness: OwnerWitness?,
            val failed: Boolean,
            val ending: Boolean,
            val creating: Boolean,
            val hasResources: Boolean,
        )

        fun phase(probe: (() -> Unit)? = null): Phase = synchronized(lock) {
            // Admission must observe the poison bit and finalizer state under ONE
            // ticket lock. An old success snapshot must never evict a ticket
            // poisoned while the finalizer publishes COMPLETED.
            val snap = Snapshot(
                owner, constructionFailed || decoderReleaseFailed, endRequested, constructing, resources.isNotEmpty(),
            )
            probe?.invoke() // test interleaving; still under ticket+registry locks
            if (snap.failed) return@synchronized Phase.FAILED
            val state = snap.witness?.state() ?: earlyCleanup.state()
            when (state) {
                NativeTeardownGate.State.COMPLETED ->
                    if (snap.ending) Phase.COMPLETED else Phase.FAILED
                NativeTeardownGate.State.FAILED -> Phase.FAILED
                NativeTeardownGate.State.REJECTED -> Phase.REJECTED
                NativeTeardownGate.State.NEW ->
                    if (snap.creating) Phase.CONSTRUCTING else if (snap.ending) Phase.ENDING
                    else if (snap.witness != null || snap.hasResources) Phase.ACTIVE
                    else Phase.RESERVED
                else -> Phase.ENDING
            }
        }

        /**
         * A true latch return may mean FAILED/REJECTED. Always examine phase.
         * Intended only for D04's separate coordination worker, NOT main UI.
         */
        fun awaitPhase(timeout: Long, unit: TimeUnit): Phase {
            require(timeout >= 0)
            val witness = synchronized(lock) { owner }
            if (witness != null) witness.await(timeout, unit)
            else earlyCleanup.awaitCompletion(timeout, unit)
            return phase()
        }

        private fun scheduleEarlyCleanup() {
            val captured = synchronized(lock) {
                if (!endRequested || constructing || activeOperations != 0 ||
                    owner != null || earlyCleanupScheduled) return
                // Claim the ONE full resource snapshot under the same lock.
                // An empty competing snapshot must never win startOnce() first.
                earlyCleanupScheduled = true
                resources.asReversed().toList().also { resources.clear() }
            }
            try {
                earlyCleanup.startOnce {
                    var failed = false
                    for (resource in captured) {
                        try { resource.close() } catch (_: Throwable) { failed = true }
                    }
                    if (failed) throw IllegalStateException("Native cache cleanup incomplete")
                }
            } catch (_: IllegalStateException) {
                // NativeTeardownGate already recorded REJECTED. Retain the
                // cache-root reservation permanently; never run JNI on caller.
            }
        }
    }
}
