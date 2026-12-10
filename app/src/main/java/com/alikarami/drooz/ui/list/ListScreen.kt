package com.alikarami.drooz.ui.list

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.alikarami.drooz.AppGraph
import com.alikarami.drooz.R
import com.alikarami.drooz.site.model.CategoryKind
import com.alikarami.drooz.site.model.TitleRef
import com.alikarami.drooz.ui.common.ErrorState
import com.alikarami.drooz.ui.common.requestFocusSoon
import com.alikarami.drooz.ui.home.HeroBackdrop
import com.alikarami.drooz.ui.home.HeroInfo
import com.alikarami.drooz.ui.theme.DroozColors

class ListViewModelFactory(
    private val graph: AppGraph,
    private val path: String,
    private val title: String,
    private val watchlist: Boolean = false,
    private val categories: CategoryKind? = null,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        ListViewModel(
            graph.siteApi, graph.titleInfo, path, title, reloadOnWatchlistChange = watchlist, categories = categories,
        ) as T
}

/** The compact hero strip: the grid starts at this fraction of the screen height. */
private const val HeroFraction = 0.35f

/**
 * A site list as a 7-column poster grid (RTL: the first column is on the right) under a compact
 * focus-following hero. Focus pins the focused row to the top of the grid; pages load as it nears the end.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ListScreen(vm: ListViewModel, onOpen: (TitleRef) -> Unit, emptyText: String? = null) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    // Back from a title page that changed «لیست من»: the grid reloads in place.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { vm.whileShowing() } }
    BoxWithConstraints(Modifier.fillMaxSize().background(DroozColors.Background)) {
        val gridTop = maxHeight * HeroFraction
        val cellWidth = gridCellWidth(maxWidth)
        HeroBackdrop(state.hero, Modifier.fillMaxWidth().height(maxHeight * 0.5f))
        Column(
            Modifier.align(Alignment.TopStart).padding(start = GridContentStart, top = 24.dp).width(520.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                state.title, color = DroozColors.Accent, fontWeight = FontWeight.ExtraBold,
                style = MaterialTheme.typography.labelLarge, maxLines = 1,
            )
            HeroInfo(state.hero, rowTitle = null, compact = true)
        }
        val hasChips = state.chips.isNotEmpty()
        // Plain holder: read when a grid or error first appears, so a focus move must not recompose.
        val chipFocus = remember { ChipFocus() }
        if (hasChips) {
            CategoryChipRow(
                state.chips, state.selectedChip, vm::selectChip,
                Modifier.fillMaxWidth().padding(top = gridTop).height(ChipRowHeight)
                    .onFocusChanged { chipFocus.focused = it.hasFocus },
            )
        }
        val content = Modifier.fillMaxSize().padding(top = if (hasChips) gridTop + ChipRowHeight else gridTop)
        when {
            // A new listing (another chip) is a new grid: scroll and focus memory start fresh, and it leaves
            // focus on the chips; a grid composed anew (first load, Back from a title) takes focus as before.
            state.items.isNotEmpty() -> ProvideGridPivot {
                key(state.chips.getOrNull(state.selectedChip)?.path) {
                    PosterGrid(
                        state.items, cellWidth, onOpen, vm::onFocusIndex, content,
                        entryIndex = vm.focusedIndex,
                        takeFocus = !chipFocus.focused,
                        loadingMore = state.loadingMore, pageError = state.pageError, onRetry = vm::retry,
                    )
                }
            }
            state.error != null -> {
                val requester = remember { FocusRequester() }
                LaunchedEffect(Unit) { if (!chipFocus.focused) requester.requestFocusSoon() }
                ErrorState(
                    stringResource(R.string.list_failed), stringResource(R.string.retry), vm::retry,
                    content.focusRequester(requester).focusGroup(),
                )
            }
            state.loading -> SkeletonGrid(cellWidth, content)
            else -> Box(content, contentAlignment = Alignment.TopCenter) {
                Text(emptyText ?: stringResource(R.string.list_empty), Modifier.padding(top = 48.dp),
                    style = MaterialTheme.typography.titleMedium, color = DroozColors.TextSecondary)
            }
        }
    }
}

/** Whether focus is in the chip row. */
private class ChipFocus {
    var focused = false
}

