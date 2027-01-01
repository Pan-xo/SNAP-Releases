package dev.panxo.snap

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.panxo.snap.core.WatchAction
import dev.panxo.snap.core.WatchActionKind
import dev.panxo.snap.core.WatchProgress
import dev.panxo.snap.core.WatchlistPolicy
import dev.panxo.snap.core.WatchlistResolution
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Serializes the on-device outbox against one authenticated MyAnimeList account. */
internal class MalWatchlist private constructor(private val app: Context) {
    private val account = MalAccount.get(app)
    private val library = LocalLibraryStore(app)
    private val store = WatchlistStore(library)
    private val ui = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "snap-mal-watchlist").apply { isDaemon = true }
    }
    private val scheduled = AtomicBoolean(false)
    private val wake = AtomicBoolean(false)
    private val refresh = AtomicBoolean(false)
    private var retryAt = 0L
    private var nextOptionalProfileAttempt = 0L
    private var failures = 0
    @Volatile private var error: String? = null
    private var playback: PlaybackGrant? = null
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { refresh() }
    }

    class PlaybackGrant internal constructor(val anime: WatchlistAnime, internal val account: WatchlistAccount?,
        internal val ticket: Long)

    init {
        runCatching { connectivity?.registerDefaultNetworkCallback(networkCallback) }
    }

    fun observe(listener: () -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    fun accountReady(): Boolean = !account.connected() || account.watchlistAccount() != null
    fun connected(): Boolean = account.connected()
    fun version(): Long = account.version()
    fun hasRecommendationHistory(): Boolean = !connected() ||
        account.watchlistAccount()?.let { store.lastRefresh(it.scope) > 0L } == true

    fun items(): List<WatchlistItem> {
        val signedIn = account.watchlistAccount()
        if (signedIn != null) return store.items(signedIn.scope)
        if (account.connected()) return emptyList()
        return library.saved().map { saved ->
            WatchlistItem(WatchlistAnime(saved.malId, saved.title, saved.posterUrl),
                WatchProgress(saved.status, saved.watched, saved.score))
        }
    }

    fun item(anime: WatchlistAnime): WatchlistItem {
        val signedIn = account.watchlistAccount()
        if (signedIn != null) return store.item(signedIn.scope, anime)
        val saved = if (account.connected()) null else library.savedAnime(anime.id)
        return WatchlistItem(anime, saved?.let { WatchProgress(it.status, it.watched, it.score) })
    }

    fun message(): String? {
        if (!account.connected()) return null
        val signedIn = account.watchlistAccount()
        return error ?: when {
            signedIn == null -> "Connecting to MyAnimeList…"
            store.lastRefresh(signedIn.scope) == 0L -> "Syncing your MyAnimeList…"
            else -> null
        }
    }

    fun change(anime: WatchlistAnime, action: WatchAction): Boolean = synchronized(LocalLibraryStore.DATABASE_GATE) {
        if (playback?.anime?.id == anime.id && action.explicit && action.kind != WatchActionKind.SET_SCORE)
            playback = null
        submit(anime, action, account.watchlistAccount())
    }

    fun startWatching(anime: WatchlistAnime, deliberate: Boolean): PlaybackGrant? = synchronized(LocalLibraryStore.DATABASE_GATE) {
        if (anime.id <= 0 || !accountReady()) return@synchronized null
        val signedIn = account.watchlistAccount()
        if (deliberate) submit(anime, WatchAction(WatchActionKind.START), signedIn)
        PlaybackGrant(anime, signedIn, account.version()).also { playback = it }
    }

    fun finishEpisode(grant: PlaybackGrant?, episode: Int) = synchronized(LocalLibraryStore.DATABASE_GATE) {
        if (grant != null && playback === grant && account.isCurrent(grant.ticket) &&
            grant.account == account.watchlistAccount()) {
            submit(grant.anime, WatchAction(WatchActionKind.FINISH, episode = episode), grant.account)
        }
    }

    private fun submit(anime: WatchlistAnime, action: WatchAction, signedIn: WatchlistAccount?): Boolean {
        if (anime.id <= 0 || anime.title.isBlank()) return false
        if (signedIn == null && account.connected()) {
            refresh()
            return false
        }
        val changed = if (signedIn == null) {
            val saved = library.savedAnime(anime.id)
            val current = saved?.let { WatchProgress(it.status, it.watched, it.score) }
            val total = anime.total.takeIf { it > 0 } ?: MalCatalog.cachedDetails(anime.id)?.episodes ?: 0
            val next = action.apply(current, total)
            if (current == next) false else {
                if (next == null) library.removeAnime(anime.id)
                else library.saveAnime(anime.id, anime.title, anime.poster, next.status, next.watched, next.score)
                true
            }
        } else if (account.isCurrent(signedIn.ticket)) store.enqueue(
            signedIn.scope, anime, action, account.watchlistTime(signedIn.ticket),
        ) else false
        if (changed) {
            notifyChanged()
            if (signedIn != null) refresh()
        }
        return changed
    }

    fun resolveConflict(id: Long, apply: Boolean) {
        val signedIn = account.watchlistAccount() ?: return
        if (store.resolve(signedIn.scope, id, apply, account.watchlistTime(signedIn.ticket))) {
            notifyChanged()
            if (apply) refresh()
        }
    }

    fun disconnect() = synchronized(LocalLibraryStore.DATABASE_GATE) {
        val signedIn = account.watchlistAccount()
        account.logout()
        playback = null
        error = null
        if (signedIn != null) store.disconnect(signedIn.scope)
        notifyChanged()
    }

    fun refresh(force: Boolean = false) {
        if (!account.connected()) return
        if (force) refresh.set(true)
        wake.set(true)
        schedule()
    }

    private fun schedule(delay: Long = 0L) {
        if (worker.isShutdown || !scheduled.compareAndSet(false, true)) return
        worker.schedule({
            wake.set(false)
            val requested = refresh.getAndSet(false)
            val now = SystemClock.elapsedRealtime()
            var next = (retryAt - now).coerceAtLeast(0L)
            if (next == 0L) {
                next = try {
                    sync(requested).also { failures = 0 }
                } catch (failure: MalRequestFailed) {
                    error = if (failure.status == 429) "MyAnimeList is busy. Your changes are saved for retry."
                        else "Could not sync MyAnimeList. Your changes are saved for retry."
                    if (failure.status == 429 || failure.status in 500..599) failure.retryAfterMs else 0L
                } catch (_: Exception) {
                    error = if (account.connected()) "MyAnimeList is unavailable. Your changes are saved for retry." else null
                    failures++
                    if (account.connected() && failures <= 3) 15_000L * failures else 0L
                }
                retryAt = if (next > 0L) SystemClock.elapsedRealtime() + next else 0L
                notifyChanged()
            } else if (requested) refresh.set(true)
            scheduled.set(false)
            if (account.connected() && (next > 0L || wake.get())) schedule(next)
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun sync(force: Boolean): Long {
        if (!account.connected()) return 0L
        val ticket = account.version()
        if (account.watchlistAccount() == null || force) {
            account.refreshProfile(ticket)
        } else if (account.profileRefreshDue() && SystemClock.elapsedRealtime() >= nextOptionalProfileAttempt) {
            nextOptionalProfileAttempt = SystemClock.elapsedRealtime() + 60_000L
            runCatching { account.refreshProfile(ticket) }
        }
        val signedIn = account.watchlistAccount()?.takeIf { it.ticket == ticket } ?: return 0L
        val now = System.currentTimeMillis()
        val last = store.lastRefresh(signedIn.scope)
        if (force || last <= 0L || now - last !in 0..60_000L) {
            val snapshot = account.watchlistSnapshot(ticket)
            synchronized(LocalLibraryStore.DATABASE_GATE) {
                if (account.isCurrent(ticket)) store.replaceSnapshot(signedIn.scope, snapshot, now)
            }
        }
        val queued = store.pending(signedIn.scope)
        queued.take(12).forEach { edit ->
            if (!account.isCurrent(ticket) || !store.isCurrent(signedIn.scope, edit)) return@forEach
            val (title, existing) = try {
                account.watchlistTitle(ticket, edit.anime)
            } catch (failure: MalRequestFailed) {
                if (failure.status != 404) throw failure
                synchronized(LocalLibraryStore.DATABASE_GATE) {
                    if (account.isCurrent(ticket)) {
                        val removal = edit.actions.last().kind == WatchActionKind.REMOVE
                        store.acknowledge(signedIn.scope, edit, null, review = !removal, written = false)
                    }
                }
                return@forEach
            }
            val remote = existing?.progress
            val desired = edit.apply(remote, title.total)
            val resolution = WatchlistPolicy.reconcile(edit.baseline, remote, desired, edit.explicitEdits,
                edit.editedAt, existing?.updatedAt, edit.actions)
            if (!account.isCurrent(ticket) || !store.isCurrent(signedIn.scope, edit)) return@forEach
            val latest = if (resolution == WatchlistResolution.APPLY)
                account.writeWatchlist(ticket, title, remote, desired) else existing
            synchronized(LocalLibraryStore.DATABASE_GATE) {
                if (account.isCurrent(ticket)) store.acknowledge(signedIn.scope, edit, latest,
                    review = resolution == WatchlistResolution.REVIEW, written = resolution == WatchlistResolution.APPLY)
            }
        }
        error = null
        return if (queued.size > 12) 4_000L else 0L
    }

    private fun notifyChanged() { ui.post { listeners.forEach { it() } } }

    private fun close() {
        listeners.clear()
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
        worker.shutdownNow()
        library.close()
    }

    companion object {
        @Volatile private var instance: MalWatchlist? = null
        fun get(context: Context): MalWatchlist {
            val app = context.applicationContext
            return instance?.takeIf { it.app === app } ?: synchronized(LocalLibraryStore.DATABASE_GATE) {
                instance?.takeIf { it.app === app } ?: run {
                    instance?.close()
                    MalWatchlist(app).also { instance = it }
                }
            }
        }
    }
}
