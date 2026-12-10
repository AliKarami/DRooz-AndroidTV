package com.alikarami.drooz.data

import com.alikarami.drooz.site.model.TitleDetail
import com.alikarami.drooz.site.model.TitleRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** A title put on or taken off «لیست من» by this app; [inList] is null when the page didn't say what it was before. */
data class WatchlistChange(val ref: TitleRef, val inList: Boolean?)

/**
 * Title details cache: TTL, in-flight dedupe, at most 2 concurrent background fetches and 3 in all
 * ([get]'s priority callers take any free permit); failures are not cached.
 * A play changes the page (played ✓, next episode): [invalidate] makes the next [get] refetch while
 * [lastKnown] still serves the old detail for an instant display. [clear] forgets everything at a
 * session change (AppViewModel).
 */
class TitleInfoRepository(
    private val api: SiteApi,
    private val now: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 24L * 60 * 60 * 1000,
    fetchScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    // Supervisor child so one failed fetch cannot cancel the shared scope.
    private val scope = CoroutineScope(fetchScope.coroutineContext + SupervisorJob(fetchScope.coroutineContext[Job]))

    private class Entry(val detail: TitleDetail, val at: Long, val stale: Boolean = false)

    /** A fetch under way; [started] once it holds a permit (until then a priority caller overtakes it). */
    private class Fetch(val priority: Boolean) {
        @Volatile var started = false
        lateinit var job: Deferred<TitleDetail>
    }

    // Every critical section is non-suspending, so a plain lock (usable from non-suspend callers) is enough.
    private val lock = Any()
    // Concurrent: peek() is called from UI code while fetches write from IO threads.
    private val cache = java.util.concurrent.ConcurrentHashMap<TitleRef, Entry>()
    private val inFlight = HashMap<TitleRef, Fetch>()
    /** Bumped per title by [invalidate] and for all by [clear]: a fetch only caches if its stamp still holds. */
    private val versions = HashMap<TitleRef, Int>()
    private var epoch = 0
    /** Every fetch holds one of these; background ones first need one of [backgroundPermits]. */
    private val permits = Semaphore(3)
    /** At most 2 background fetches, so a focus-driven hero fetch always finds a free permit or the next one. */
    private val backgroundPermits = Semaphore(2)
    private val played = MutableStateFlow<Map<TitleRef, String>>(emptyMap())
    private val _invalidations = MutableStateFlow(0)
    private val _watchlistToggles = MutableStateFlow<Map<Long, Boolean?>>(emptyMap())
    private val _watchlistChanges = MutableStateFlow<List<WatchlistChange>>(emptyList())

    /** Stream-page backdrop paths recorded after playback. */
    val playedBackdrops: StateFlow<Map<TitleRef, String>> = played

    /** Counts [invalidate] calls (plays): home revalidates «ادامه تماشا» when it changed. */
    val invalidations: StateFlow<Int> = _invalidations

    /** «لیست من» toggles the site hasn't answered yet: postId → the state each will give (null: unknown). */
    val watchlistToggles: StateFlow<Map<Long, Boolean?>> = _watchlistToggles

    /** Every «لیست من» toggle the site accepted, oldest first: a showing watchlist grid follows them. */
    val watchlistChanges: StateFlow<List<WatchlistChange>> = _watchlistChanges

    /**
     * [maxAgeMs]: a cached detail older than this is refetched (a page the user opens must show new
     * episodes; the TTL suits glances like the hero). [priority]: the focused hero; takes any free permit
     * and does not wait behind a queued background fetch of the same title.
     */
    suspend fun get(ref: TitleRef, maxAgeMs: Long = ttlMs, priority: Boolean = false): TitleDetail {
        val job = synchronized(lock) {
            fresh(ref, maxAgeMs)?.let { return it }
            val current = inFlight[ref]
            if (current != null && (!priority || current.priority || current.started)) current.job
            else start(ref, maxAgeMs, priority).job
        }
        return job.await()
    }

    /** Under [lock]. A queued fetch overtaken by a newer one awaits that one once it gets its permit. */
    private fun start(ref: TitleRef, maxAgeMs: Long, priority: Boolean): Fetch {
        val stamp = epoch to (versions[ref] ?: 0)
        val fetch = Fetch(priority)
        inFlight[ref] = fetch
        fetch.job = scope.async {
            try {
                val newer = withPermit(priority) {
                    synchronized(lock) {
                        // Overtaken while queued: the newer fetch may be done already, or still under way.
                        fresh(ref, maxAgeMs)?.let { return@async it }
                        inFlight[ref]?.takeIf { it !== fetch }.also { fetch.started = it == null }
                    } ?: return@async fetch(ref, stamp)
                }
                newer.job.await()
            } finally {
                synchronized(lock) { if (inFlight[ref] === fetch) inFlight.remove(ref) }
            }
        }
        return fetch
    }

    /** The site's page; a watchlist toggle that landed meanwhile wins over the state the page was rendered with. */
    private suspend fun fetch(ref: TitleRef, stamp: Pair<Int, Int>): TitleDetail {
        val changesBefore = _watchlistChanges.value.size
        val page = api.title(ref)
        return synchronized(lock) {
            val change = _watchlistChanges.value.drop(changesBefore).lastOrNull { it.ref.postId == ref.postId }
            val d = if (change != null) page.copy(inWatchlist = change.inList) else page
            if (stamp == epoch to (versions[ref] ?: 0)) cache[ref] = Entry(d, now())
            d
        }
    }

    private suspend inline fun <T> withPermit(priority: Boolean, block: () -> T): T =
        if (priority) permits.withPermit(block)
        else backgroundPermits.withPermit { permits.withPermit(block) }

    /** A fresh, valid detail, or null. */
    fun peek(ref: TitleRef): TitleDetail? = fresh(ref)

    /** The cached detail even if [invalidate]d (within the TTL): shown at once while [get] revalidates. */
    fun lastKnown(ref: TitleRef): TitleDetail? = cache[ref]?.takeIf { now() - it.at < ttlMs }?.detail

    /** The title was played: its page changed. The next [get] refetches; a fetch under way is not reused. */
    fun invalidate(ref: TitleRef) {
        synchronized(lock) {
            versions[ref] = (versions[ref] ?: 0) + 1
            inFlight.remove(ref)
            cache.computeIfPresent(ref) { _, e -> Entry(e.detail, e.at, stale = true) }
        }
        _invalidations.update { it + 1 }
    }

    /** Applies a change the app made itself (e.g. the watchlist toggle) to the cached detail, if any. */
    fun patch(ref: TitleRef, f: (TitleDetail) -> TitleDetail) {
        cache.computeIfPresent(ref) { _, e -> Entry(f(e.detail), e.at, e.stale) }
    }

    /**
     * Toggles [ref] on the site's «لیست من» and records it; [inList] is the state that gives (null: unknown).
     * Runs in this repository's scope: leaving the page must neither cut off a request the site may already
     * have acted on nor leave the change unrecorded. The site flips on every request, so a title whose toggle
     * is still under way ([watchlistToggles]) is not toggled again, whichever page asks.
     */
    suspend fun toggleWatchlist(ref: TitleRef, inList: Boolean?) {
        synchronized(lock) {
            if (ref.postId in _watchlistToggles.value) return
            _watchlistToggles.update { it + (ref.postId to inList) }
        }
        scope.async {
            try {
                api.setWatchlist(ref.postId, "watch")
                watchlistChanged(ref, inList)
            } finally {
                _watchlistToggles.update { it - ref.postId }
            }
        }.await()
    }

    /** The app toggled [ref] on the site's «لیست من»; [inList] is its state now (null: unknown). */
    fun watchlistChanged(ref: TitleRef, inList: Boolean?) {
        // Together, so a page fetch finishing now either is patched or sees the change.
        synchronized(lock) {
            patch(ref) { it.copy(inWatchlist = inList) }
            _watchlistChanges.update { it + WatchlistChange(ref, inList) }
        }
    }

    /** Session change: forget every title, fetch under way and played backdrop. */
    fun clear() {
        synchronized(lock) {
            epoch++
            versions.clear()
            inFlight.clear()
            cache.clear()
        }
        played.value = emptyMap()
    }

    fun remember(ref: TitleRef, backdropPath: String) = played.update { it + (ref to backdropPath) }

    private fun fresh(ref: TitleRef, maxAgeMs: Long = ttlMs): TitleDetail? =
        cache[ref]?.takeIf { !it.stale && now() - it.at < minOf(maxAgeMs, ttlMs) }?.detail

    companion object {
        /** How old a title page may be when the user opens it (or «ادامه تماشا» decides what is next). */
        const val PAGE_MAX_AGE_MS = 15L * 60 * 1000
    }
}
