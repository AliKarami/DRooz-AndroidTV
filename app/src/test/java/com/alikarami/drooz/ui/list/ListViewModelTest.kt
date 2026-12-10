package com.alikarami.drooz.ui.list

import com.alikarami.drooz.data.Backdrop
import com.alikarami.drooz.data.SiteApi
import com.alikarami.drooz.data.TitleInfoRepository
import com.alikarami.drooz.site.model.*
import com.alikarami.drooz.ui.home.CardUi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ListViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private val path = "/archive/category/new-films/"

    private fun ref(id: Long) = TitleRef(TitleKind.FILM, id, "slug-$id")
    private fun card(id: Long) = TitleCard(ref(id), "Title $id", 2020, "ph$id", 100, Rating(7.5, 1000), null,
        listOf("Drama"), emptyList(), null, emptyList(), "syn $id", null, null)

    /** 20 cards per page; page n holds ids n*100 .. n*100+19. */
    private fun page(n: Int, last: Int) = ListPage((0 until 20).map { card(n * 100L + it) }, n, last)

    private class FakeApi(var onList: suspend (String, Int) -> ListPage) : SiteApi {
    override suspend fun subtitle(url: String): String = error("unused")
    override suspend fun reportStreamError(streamId: String, event: String, msg: String) {}
        val listCalls = mutableListOf<Pair<String, Int>>()
        var menu: List<SiteCategory> = emptyList()
        val menuCalls = mutableListOf<String>()
        override suspend fun list(path: String, page: Int): ListPage { listCalls += path to page; return onList(path, page) }
        override suspend fun listWithCategories(path: String): CategorizedListPage {
            menuCalls += path
            listCalls += path to 1
            return CategorizedListPage(onList(path, 1), menu)
        }
        override suspend fun home() = error("unused")
        override suspend fun title(ref: TitleRef): TitleDetail = error("no detail")
        override suspend fun search(query: String) = error("unused")
        override suspend fun openStream(episode: Episode, ref: TitleRef, lang: String, height: Int) = error("unused")
        override suspend fun setWatchlist(postId: Long, state: String) = error("unused")
    }

    private fun TestScope.vm(api: FakeApi) =
        ListViewModel(api, TitleInfoRepository(api, fetchScope = backgroundScope), path, "فیلم های جدید")

    @Test fun loadsFirstPage() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }
        val vm = vm(api); advanceUntilIdle()
        val s = vm.uiState.value
        assertEquals(listOf(path to 1), api.listCalls)
        assertEquals(20, s.items.size)
        assertEquals("Title 100", s.items[0].title)
        assertFalse(s.loading)
        assertNull(s.error)
        assertEquals("فیلم های جدید", s.title)
    }

    @Test fun loadsNextPageWhenNearEnd() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }
        val vm = vm(api); advanceUntilIdle()
        vm.onFocusIndex(vm.uiState.value.items.size - 6); advanceUntilIdle()
        assertEquals(listOf(path to 1, path to 2), api.listCalls)
        assertEquals(40, vm.uiState.value.items.size)
        assertEquals("Title 200", vm.uiState.value.items[20].title)
    }

    @Test fun doesNotLoadNextPageFarFromEnd() = runTest(dispatcher) {
        val api = FakeApi { _, p -> ListPage((0 until 40).map { card(p * 100L + it) }, p, 5) }
        val vm = vm(api); advanceUntilIdle()
        vm.onFocusIndex(0); advanceUntilIdle()
        assertEquals(listOf(path to 1), api.listCalls)
    }

    @Test fun keepsLoadingWhenFocusIsStillNearEndAfterPageLands() = runTest(dispatcher) {
        // Focus reached the end while page 2 was in flight; nothing else will re-trigger a load.
        val gate = CompletableDeferred<ListPage>()
        val api = FakeApi { _, p -> if (p == 2) gate.await() else page(p, 5) }
        val vm = vm(api); advanceUntilIdle()
        vm.onFocusIndex(19); runCurrent()
        gate.complete(ListPage((0 until 3).map { card(200L + it) }, 2, 5)); advanceUntilIdle()
        assertEquals(listOf(path to 1, path to 2, path to 3), api.listCalls)
        assertEquals(43, vm.uiState.value.items.size)
        assertFalse(vm.uiState.value.loadingMore)
    }

    @Test fun stopsAtLastPage() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 2) }
        val vm = vm(api); advanceUntilIdle()
        vm.onFocusIndex(vm.uiState.value.items.size - 6); advanceUntilIdle()
        vm.onFocusIndex(vm.uiState.value.items.size - 1); advanceUntilIdle()
        assertEquals(listOf(path to 1, path to 2), api.listCalls)
        assertTrue(vm.uiState.value.endReached)
    }

    @Test fun doesNotDoubleLoad() = runTest(dispatcher) {
        val gate = CompletableDeferred<ListPage>()
        val api = FakeApi { _, p -> if (p == 2) gate.await() else page(p, 5) }
        val vm = vm(api); advanceUntilIdle()
        vm.onFocusIndex(vm.uiState.value.items.size - 6); runCurrent()
        assertTrue(vm.uiState.value.loadingMore)
        vm.onFocusIndex(vm.uiState.value.items.size - 5); runCurrent()
        assertEquals(listOf(path to 1, path to 2), api.listCalls)
        gate.complete(page(2, 5)); advanceUntilIdle()
        assertEquals(40, vm.uiState.value.items.size)
        assertFalse(vm.uiState.value.loadingMore)
    }

    @Test fun pageErrorKeepsItemsAndShowsRetry() = runTest(dispatcher) {
        var fail = true
        val api = FakeApi { _, p -> if (p == 2 && fail) error("net") else page(p, 5) }
        val vm = vm(api); advanceUntilIdle()
        vm.onFocusIndex(vm.uiState.value.items.size - 6); advanceUntilIdle()
        val bad = vm.uiState.value
        assertEquals(20, bad.items.size)
        assertTrue(bad.pageError)
        assertFalse(bad.loadingMore)
        assertNull(bad.error)
        // Focus moving near the end again does not hammer the failing page; Retry does.
        vm.onFocusIndex(19); advanceUntilIdle()
        assertEquals(2, api.listCalls.size)
        fail = false
        vm.retry(); advanceUntilIdle()
        assertEquals(listOf(path to 1, path to 2, path to 2), api.listCalls)
        assertFalse(vm.uiState.value.pageError)
        assertEquals(40, vm.uiState.value.items.size)
    }

    @Test fun firstPageErrorIsScreenErrorAndRetryRecovers() = runTest(dispatcher) {
        var fail = true
        val api = FakeApi { _, p -> if (fail) error("offline") else page(p, 5) }
        val vm = vm(api); advanceUntilIdle()
        assertEquals("offline", vm.uiState.value.error)
        assertFalse(vm.uiState.value.loading)
        fail = false
        vm.retry(); advanceUntilIdle()
        assertNull(vm.uiState.value.error)
        assertEquals(20, vm.uiState.value.items.size)
    }

    @Test fun duplicateCardsAcrossPagesAreDropped() = runTest(dispatcher) {
        // The site's lists shift when new titles are added, so page 2 can repeat page 1's tail.
        val api = FakeApi { _, p -> if (p == 1) page(1, 5) else ListPage(listOf(card(119), card(300)), 2, 5) }
        val vm = vm(api); advanceUntilIdle()
        vm.onFocusIndex(19); advanceUntilIdle()
        assertEquals(21, vm.uiState.value.items.size)
        assertEquals(ref(300), vm.uiState.value.items.last().ref)
    }

    @Test fun sameTitleWithDifferentSlugIsDeduped() = runTest(dispatcher) {
        // The grid keys cards by kind + postId; a renamed/re-encoded slug must not slip through as a duplicate.
        val renamed = card(119).copy(ref = TitleRef(TitleKind.FILM, 119, "renamed-slug"))
        val api = FakeApi { _, p -> if (p == 1) page(1, 5) else ListPage(listOf(renamed, card(300)), 2, 5) }
        val vm = vm(api); advanceUntilIdle()
        vm.onFocusIndex(19); advanceUntilIdle()
        val keys = vm.uiState.value.items.map { it.ref.kind to it.ref.postId }
        assertEquals(keys.size, keys.toSet().size)
        assertEquals(21, keys.size)
    }

    @Test fun heroFollowsFocusAndIndexIsRemembered() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }
        val vm = vm(api); advanceUntilIdle()
        assertEquals(0, vm.focusedIndex)
        vm.onFocusIndex(3); runCurrent()
        val hero = vm.uiState.value.hero!!
        assertEquals("Title 103", hero.title)
        assertEquals("syn 103", hero.synopsis)
        assertTrue(hero.backdrop is Backdrop.BlurredPoster)
        assertEquals(3, vm.focusedIndex)
    }

    @Test fun emptyPage_reportsEmpty() = runTest(dispatcher) {
        val api = FakeApi { _, _ -> ListPage(emptyList(), 1, 1) }
        val vm = vm(api); advanceUntilIdle()
        assertTrue(vm.uiState.value.empty)
    }

    @Test fun errorPage_isNotEmpty() = runTest(dispatcher) {
        val api = FakeApi { _, _ -> error("offline") }
        val vm = vm(api); advanceUntilIdle()
        assertFalse(vm.uiState.value.empty)
        assertEquals("offline", vm.uiState.value.error)
    }

    // ── B5: «لیست من» follows toggles made on a title page ─────────────────────

    private fun TestScope.watchlistVm(api: FakeApi): Pair<ListViewModel, TitleInfoRepository> {
        val repo = TitleInfoRepository(api, fetchScope = backgroundScope)
        return ListViewModel(api, repo, "/user/watchlist/", "لیست من", reloadOnWatchlistChange = true) to repo
    }

    @Test fun watchlistReloadsAfterAToggle() = runTest(dispatcher) {
        var ids = listOf(1L, 2L, 3L)
        var gate: CompletableDeferred<Unit>? = null
        val api = FakeApi { _, p -> gate?.await(); ListPage(ids.map { card(it) }, p, 1) }
        val (vm, repo) = watchlistVm(api); advanceUntilIdle()
        vm.onFocusIndex(2)
        vm.onResume(); advanceUntilIdle()
        assertEquals(1, api.listCalls.size)                  // nothing toggled: no reload

        ids = listOf(1L, 2L)
        gate = CompletableDeferred()
        repo.watchlistChanged(ref(3), false)
        vm.onResume(); runCurrent()
        assertEquals(listOf("Title 1", "Title 2"), titles(vm)) // #12: the removed one is gone at once
        assertFalse(vm.uiState.value.loading)
        gate!!.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("/user/watchlist/" to 1, "/user/watchlist/" to 1), api.listCalls)
        assertEquals(listOf("Title 1", "Title 2"), vm.uiState.value.items.map { it.title })
        assertEquals(1, vm.focusedIndex)                     // the focused card is gone: its neighbour
        vm.onResume(); advanceUntilIdle()
        assertEquals(2, api.listCalls.size)                  // seen once
    }

    // Removing a title deep in the list keeps the user's place: every loaded page is reloaded, focus keeps
    // its index and the hero moves to the card now there (M3).
    @Test fun watchlistReloadKeepsLoadedPagesAndRefocusesHero() = runTest(dispatcher) {
        var ids = (0L until 60L).toList()
        val api = FakeApi { _, p ->
            ListPage(ids.drop((p - 1) * 20).take(20).map { card(it) }, p, (ids.size + 19) / 20)
        }
        val (vm, repo) = watchlistVm(api); advanceUntilIdle()
        vm.onFocusIndex(10); advanceUntilIdle()
        vm.onFocusIndex(30); advanceUntilIdle()
        vm.onFocusIndex(50); advanceUntilIdle()
        assertEquals(60, vm.uiState.value.items.size)
        assertEquals(ref(50), vm.uiState.value.hero?.ref)

        ids = ids - 50L
        repo.watchlistChanged(ref(50), false)
        api.listCalls.clear()
        vm.onResume(); advanceUntilIdle()
        assertEquals(listOf(1, 2, 3), api.listCalls.map { it.second })
        assertEquals(59, vm.uiState.value.items.size)
        assertEquals(50, vm.focusedIndex)
        assertEquals(ref(51), vm.uiState.value.hero?.ref)
    }

    @Test fun watchlistReloadFailureKeepsGrid() = runTest(dispatcher) {
        var fail = false
        val api = FakeApi { _, p -> if (fail) error("net") else ListPage(listOf(card(1), card(2)), p, 1) }
        val (vm, repo) = watchlistVm(api); advanceUntilIdle()
        fail = true
        repo.watchlistChanged(ref(1), false)
        vm.onResume(); advanceUntilIdle()
        assertEquals(listOf("Title 2"), titles(vm))          // only the removed title goes
        assertNull(vm.uiState.value.error)
    }

    @Test fun watchlistReloadToEmptyShowsEmpty() = runTest(dispatcher) {
        var ids = listOf(1L)
        val api = FakeApi { _, p -> ListPage(ids.map { card(it) }, p, 1) }
        val (vm, repo) = watchlistVm(api); advanceUntilIdle()
        ids = emptyList()
        repo.watchlistChanged(ref(1), false)
        vm.onResume(); advanceUntilIdle()
        assertTrue(vm.uiState.value.empty)
    }

    private fun titles(vm: ListViewModel) = vm.uiState.value.items.map { it.title }

    // #12: a failed reload is tried again the next time the grid shows, not forgotten until another toggle.
    @Test fun failedWatchlistReloadIsRetriedOnTheNextResume() = runTest(dispatcher) {
        var fail = false
        var ids = listOf(1L)
        val api = FakeApi { _, p -> if (fail) error("net") else ListPage(ids.map { card(it) }, p, 1) }
        val (vm, repo) = watchlistVm(api); advanceUntilIdle()
        ids = listOf(1L, 2L); fail = true
        repo.watchlistChanged(ref(2), true)
        vm.onResume(); advanceUntilIdle()
        assertEquals(listOf("Title 1"), titles(vm))
        fail = false
        vm.onResume(); advanceUntilIdle()
        assertEquals(listOf("Title 1", "Title 2"), titles(vm))
    }

    // #12: Back was faster than the site's answer: the toggle lands while the grid is already showing.
    @Test fun watchlistFollowsAToggleThatLandsWhileShowing() = runTest(dispatcher) {
        var ids = listOf(1L, 2L)
        val api = FakeApi { _, p -> ListPage(ids.map { card(it) }, p, 1) }
        val (vm, repo) = watchlistVm(api); advanceUntilIdle()
        val showing = launch { vm.whileShowing() }; advanceUntilIdle()
        assertEquals(1, api.listCalls.size)
        ids = listOf(2L)
        repo.watchlistChanged(ref(1), false); advanceUntilIdle()
        assertEquals(listOf("Title 2"), titles(vm))
        assertEquals(2, api.listCalls.size)
        showing.cancel()
    }

    // #12: a first page requested before the toggle landed may still hold the removed title.
    @Test fun toggleDuringTheFirstLoadRestartsIt() = runTest(dispatcher) {
        val old = CompletableDeferred<ListPage>()
        var calls = 0
        val api = FakeApi { _, p -> if (++calls == 1) old.await() else ListPage(listOf(card(2)), p, 1) }
        val (vm, repo) = watchlistVm(api); runCurrent()
        repo.watchlistChanged(ref(1), false)
        vm.onResume(); runCurrent()
        old.complete(ListPage(listOf(card(1), card(2)), 1, 1)); advanceUntilIdle()
        assertEquals(listOf("Title 2"), titles(vm))
    }

    // Showing again while the reload for the same toggle is under way must not start it over.
    @Test fun resumeDuringAWatchlistReloadKeepsIt() = runTest(dispatcher) {
        var gate: CompletableDeferred<Unit>? = null
        val api = FakeApi { _, p -> gate?.await(); ListPage(listOf(card(2)), p, 1) }
        val (vm, repo) = watchlistVm(api); advanceUntilIdle()
        gate = CompletableDeferred()
        repo.watchlistChanged(ref(1), false)
        vm.onResume(); runCurrent()
        vm.onResume(); runCurrent()
        gate!!.complete(Unit); advanceUntilIdle()
        assertEquals(2, api.listCalls.size)
    }

    // Other lists ignore watchlist toggles.
    @Test fun otherListsIgnoreToggles() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }
        val repo = TitleInfoRepository(api, fetchScope = backgroundScope)
        val vm = ListViewModel(api, repo, path, "فیلم های جدید"); advanceUntilIdle()
        repo.watchlistChanged(ref(1), false)
        vm.onResume(); advanceUntilIdle()
        assertEquals(1, api.listCalls.size)
    }

    // ── Category chips on the Series / Films pages ─────────────────────────────

    private val seriesPath = "/archive/series/"
    private val seriesMenu = listOf(
        SiteCategory("مینی سریال", "/archive/category/tv-mini-series/", CategoryKind.SERIES),
        SiteCategory("فیلم های جدید", "/archive/category/new-films/", CategoryKind.FILM),
        SiteCategory("سریال های بروز شده", seriesPath, CategoryKind.SERIES),
        SiteCategory("سريال‌های دوبله فارسی", "/archive/category/dubbed-series/", CategoryKind.SERIES),
        SiteCategory("متفرقه", "/archive/category/misc/", CategoryKind.BOTH),
    )

    private fun TestScope.seriesVm(api: FakeApi, kind: CategoryKind? = CategoryKind.SERIES) =
        ListViewModel(api, TitleInfoRepository(api, fetchScope = backgroundScope), seriesPath, "سریال‌ها", categories = kind)

    @Test fun chipsComeFromTheFirstPagesMenu() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }.apply { menu = seriesMenu }
        val vm = seriesVm(api); advanceUntilIdle()
        val s = vm.uiState.value
        assertEquals(listOf(seriesPath), api.menuCalls)
        assertEquals(listOf(seriesPath to 1), api.listCalls)
        // The default listing first (selected), then the page's kind and "both" in menu order, prefix trimmed.
        assertEquals(
            listOf(
                CategoryChip("بروز شده", seriesPath),
                CategoryChip("مینی سریال", "/archive/category/tv-mini-series/"),
                CategoryChip("دوبله فارسی", "/archive/category/dubbed-series/"),
                CategoryChip("متفرقه", "/archive/category/misc/"),
            ),
            s.chips,
        )
        assertEquals(0, s.selectedChip)
        assertEquals("سریال‌ها", s.title)
        assertEquals(20, s.items.size)
    }

    @Test fun noChipsWithoutACategoryKind() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }.apply { menu = seriesMenu }
        val vm = seriesVm(api, kind = null); advanceUntilIdle()
        assertEquals(emptyList<String>(), api.menuCalls)
        assertEquals(emptyList<CategoryChip>(), vm.uiState.value.chips)
    }

    @Test fun noChipsWhenTheMenuHasNothingElseForThePage() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }.apply { menu = seriesMenu.filter { it.kind == CategoryKind.FILM } }
        val vm = seriesVm(api); advanceUntilIdle()
        assertEquals(emptyList<CategoryChip>(), vm.uiState.value.chips)
        assertEquals(20, vm.uiState.value.items.size)
        // An unreadable menu (none at all) is the same: the page works as before.
        val bare = FakeApi { _, p -> page(p, 5) }
        val vm2 = seriesVm(bare); advanceUntilIdle()
        assertEquals(emptyList<CategoryChip>(), vm2.uiState.value.chips)
        assertEquals(20, vm2.uiState.value.items.size)
    }

    @Test fun defaultMissingFromTheMenuIsLabelledWithThePageTitle() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }.apply { menu = seriesMenu.filter { it.path != seriesPath } }
        val vm = seriesVm(api); advanceUntilIdle()
        assertEquals(CategoryChip("سریال‌ها", seriesPath), vm.uiState.value.chips.first())
    }

    @Test fun selectingAChipSwapsTheListingAndKeepsPaginating() = runTest(dispatcher) {
        val mini = "/archive/category/tv-mini-series/"
        val api = FakeApi { path, p -> if (path == mini) ListPage((0 until 20).map { card(9000L + p * 100 + it) }, p, 3) else page(p, 5) }
            .apply { menu = seriesMenu }
        val vm = seriesVm(api); advanceUntilIdle()
        vm.onFocusIndex(5); runCurrent()
        vm.selectChip(1)
        val loading = vm.uiState.value
        assertTrue(loading.loading)
        assertEquals(emptyList<CardUi>(), loading.items)
        assertNull(loading.hero)
        assertEquals(1, loading.selectedChip)
        assertEquals("سریال‌ها · مینی سریال", loading.title)
        advanceUntilIdle()
        assertEquals(mini to 1, api.listCalls.last())
        assertEquals(ref(9100), vm.uiState.value.items.first().ref)
        assertEquals(0, vm.focusedIndex)
        // Focus is still on the chips: the hero shows the first card instead of staying empty.
        assertEquals(ref(9100), vm.uiState.value.hero?.ref)
        vm.onFocusIndex(19); advanceUntilIdle()
        assertEquals(mini to 2, api.listCalls.last())
        assertEquals(40, vm.uiState.value.items.size)
        // The menu is read once; chips stay.
        assertEquals(1, api.menuCalls.size)
        assertEquals(4, vm.uiState.value.chips.size)

        vm.selectChip(0); advanceUntilIdle()
        assertEquals(seriesPath to 1, api.listCalls.last())
        assertEquals("سریال‌ها", vm.uiState.value.title)
        assertEquals(ref(100), vm.uiState.value.items.first().ref)
        assertEquals(1, api.menuCalls.size)
    }

    @Test fun reselectingTheSelectedChipDoesNothing() = runTest(dispatcher) {
        val api = FakeApi { _, p -> page(p, 5) }.apply { menu = seriesMenu }
        val vm = seriesVm(api); advanceUntilIdle()
        vm.selectChip(0); vm.selectChip(9); advanceUntilIdle()
        assertEquals(1, api.listCalls.size)
        assertEquals(20, vm.uiState.value.items.size)
    }

    @Test fun aPageOfTheOldChipArrivingLateIsDropped() = runTest(dispatcher) {
        val gate = CompletableDeferred<ListPage>()
        val api = FakeApi { path, p -> if (path == seriesPath && p == 2) gate.await() else page(p, 5) }
            .apply { menu = seriesMenu }
        val vm = seriesVm(api); advanceUntilIdle()
        vm.onFocusIndex(19); runCurrent()
        assertTrue(vm.uiState.value.loadingMore)
        vm.selectChip(2); advanceUntilIdle()
        gate.complete(page(2, 5)); advanceUntilIdle()
        val s = vm.uiState.value
        assertEquals(20, s.items.size)
        assertFalse(s.loadingMore)
        assertEquals("/archive/category/dubbed-series/" to 1, api.listCalls.last())
    }

    @Test fun aFailedChipIsAScreenErrorThatRetriesThatChip() = runTest(dispatcher) {
        var fail = true
        val dubbed = "/archive/category/dubbed-series/"
        val api = FakeApi { path, p -> if (path == dubbed && fail) error("net") else page(p, 5) }.apply { menu = seriesMenu }
        val vm = seriesVm(api); advanceUntilIdle()
        vm.selectChip(2); advanceUntilIdle()
        assertEquals("net", vm.uiState.value.error)
        assertEquals(4, vm.uiState.value.chips.size)
        fail = false
        vm.retry(); advanceUntilIdle()
        assertEquals(dubbed to 1, api.listCalls.last())
        assertNull(vm.uiState.value.error)
        assertEquals(1, api.menuCalls.size)
    }
}
